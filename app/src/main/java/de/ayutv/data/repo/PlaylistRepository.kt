package de.ayutv.data.repo

import de.ayutv.data.net.AnswerLimit
import de.ayutv.data.net.unpacked
import de.ayutv.data.net.upTo
import de.ayutv.data.net.withinMemory
import de.ayutv.data.security.readSealedLines
import de.ayutv.data.security.readSealed
import de.ayutv.data.security.writeSealed
import de.ayutv.data.parse.Hid

import android.os.Process
import de.ayutv.Log
import android.util.Xml
import de.ayutv.data.LiveFormat
import de.ayutv.data.SettingsStore
import de.ayutv.data.UserFirst
import de.ayutv.data.toTheEnd
import de.ayutv.data.db.ChannelEntity
import de.ayutv.data.db.ChannelRef
import de.ayutv.data.db.EpgChannel
import de.ayutv.data.db.AyuDatabase
import de.ayutv.data.db.PlaylistEntity
import de.ayutv.data.db.PlaylistType
import de.ayutv.data.db.ProgrammeEntity
import de.ayutv.data.db.SeriesEntity
import de.ayutv.data.db.VodEntity
import de.ayutv.data.parse.EpgMatcher
import de.ayutv.data.parse.KeyRescue
import de.ayutv.data.parse.ListDiff
import de.ayutv.data.parse.EpgSources
import de.ayutv.data.parse.GuideChoice
import de.ayutv.data.parse.SparseSync
import de.ayutv.data.parse.M3uParser
import de.ayutv.data.parse.XmltvParser
import kotlinx.coroutines.Dispatchers
import de.ayutv.data.security.Credentials
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.io.InputStream
import de.ayutv.data.parse.XtreamParsing
import java.util.concurrent.TimeUnit
import java.io.File
import java.util.concurrent.Executors

sealed interface SyncState {
    data object Idle : SyncState
    data class Running(val message: String) : SyncState
    data class Failed(val message: String) : SyncState
}

/**
 * Lädt Playlists und EPG, blockierend auf einem eigenen Thread. Geschrieben wird nur, was sich geändert hat ([ListDiff]): Sender in
 * einer einzigen Transaktion (die Oberfläche sieht nie eine halbe Senderliste), Filme, Serien und den TV-Guide in kurzen
 * Schritten. So lange eine Transaktion läuft, warten Favoriten, Verlauf und neu geöffnete Seiten.
 */
class PlaylistRepository(
    private val db: AyuDatabase,
    private val http: OkHttpClient,
    private val settings: SettingsStore,
    cacheDir: File,
    private val overrides: de.ayutv.data.EpgOverrides? = null,
    private val limits: de.ayutv.data.AccountLimits? = null,
) {
    /** Downloads landen hier vollständig, bevor importiert wird (keine offene Verbindung während der Transaktion). */
    private val importDir = File(cacheDir, "import")
    /** Schlüssel der gerade heruntergeladenen Dateien (Pfad → Schlüssel, nur im Arbeitsspeicher). */
    private val sealed = java.util.concurrent.ConcurrentHashMap<String, de.ayutv.data.security.StreamSeal>()
    /** Freie EPG-Dateien bleiben einen Tag liegen (nicht bei jedem Laden neu holen). */
    private val publicDir = File(cacheDir, "epg-public")
    private val statusDir = File(cacheDir, "epg-status")

    /** Für Importe: eingestellter User-Agent (viele Anbieter sperren den von OkHttp) und langer Lese-Timeout. */
    @Volatile
    private var importHttp: OkHttpClient = http

    /** Eigene Liste der laufenden Abrufe: [cancelImport] kappte sonst auch Senderlogos, Untertitel und was die App gerade noch lädt. */
    private val importCalls = de.ayutv.data.net.LoadCalls { importJob?.isActive == false }

    private suspend fun prepareImportClient() {
        val userAgent = settings.current().userAgent
        importHttp = http.newBuilder()
            .addInterceptor(importCalls)
            .readTimeout(120, TimeUnit.SECONDS)
            // Obergrenze je Datei: Ein Server, der nur tröpfelt, hält den Import sonst ewig fest.
            .callTimeout(20, TimeUnit.MINUTES)
            .addInterceptor { chain ->
                val request = chain.request()
                chain.proceed(if (request.header("User-Agent") == null) request.newBuilder().header("User-Agent", userAgent).build() else request)
            }
            .build()
    }
    private val mutex = Mutex()

    /**
     * Eigener Thread mit Hintergrund-Priorität: Ein großer EPG-Import soll der laufenden
     * Wiedergabe auf dem schwachen Fire-TV-Prozessor keine Rechenzeit wegnehmen.
     */
    private val importDispatcher = Executors.newSingleThreadExecutor { task ->
        Thread({
            // Knapp über "Hintergrund": nicht in die stark gedrosselte Hintergrundgruppe von Fire OS,
            // gibt der Wiedergabe aber trotzdem Vorrang.
            Process.setThreadPriority(IMPORT_PRIORITY)
            task.run()
        }, "ayu-import")
    }.asCoroutineDispatcher()
    private val _state = MutableStateFlow<SyncState>(SyncState.Idle)
    val state: StateFlow<SyncState> = _state.asStateFlow()

    /** Gelöschte Playlists: Sie stehen vom Tastendruck an nirgends mehr, auch wenn die Datenbank noch wartet (Nummern kommen nie wieder). */
    private val gone = MutableStateFlow<Set<Long>>(emptySet())
    /** Zu welcher Playlist die letzte Meldung gehört. */
    @Volatile private var told: Long? = null

    /**
     * Meldung zu einer Playlist, nur solange es sie gibt. Bis 0.80.5 stand nach dem Löschen oben noch „… wird geladen“, bis der laufende Schritt
     * des Ladens zu Ende war – auf einem Stick mit großer Playlist 2 bis 3 s, als wäre nichts passiert (Messung vom 31.12.).
     */
    private fun tell(playlistId: Long, state: SyncState) {
        told = playlistId
        if (playlistId !in gone.value) _state.value = state
        // Noch einmal: Vielleicht wurde sie eben erst gelöscht.
        if (playlistId in gone.value) _state.value = SyncState.Idle
    }

    private val switch = PlaylistSwitch(object : PlaylistSwitch.Target {
        override suspend fun enabled(id: Long) = db.playlists().byId(id)?.enabled
        override suspend fun store(id: Long, on: Boolean) {
            db.playlists().setEnabled(id, on)
            db.changes.touch("playlists")
        }
        override suspend fun leave(id: Long) {
            offs.merge(id, 1, Int::plus)
            stopImport(id)
            // Ausgeschaltet: auch ihr Programm weg, sonst erscheinen Sendungen doppelt (gleiche Sender-Kennung).
            withContext(Dispatchers.IO) { clear(id, db.programmes()::deleteSome) }
            db.playlists().setLastEpgSync(id, 0)
        }
    })

    // Gelesen wird nach den Schaltern: Ist einer gespeichert und deshalb nicht mehr dabei, steht er schon in der Datenbank. Umgekehrt spränge er kurz zurück.
    val playlists: Flow<List<PlaylistEntity>> = combine(db.playlists().observeAll(), gone, switch.wishes) { _, gone, wishes ->
        db.playlists().all().filter { it.id !in gone }.map { p -> wishes[p.id]?.let { p.copy(enabled = it) } ?: p }
    }.distinctUntilChanged()

    /**
     * Playlist speichern. Gibt es denselben Zugang schon (gleicher Server und Benutzer bzw. gleiche Adresse, siehe
     * [de.ayutv.data.parse.PlaylistIdentity]), wird der vorhandene aktualisiert (Passwort, EPG-Adresse, eingeschaltet)
     * und seine Nummer zurückgegeben: Eigene Gruppen, Favoriten und Ausblendungen bleiben so an ihm hängen.
     */
    suspend fun add(playlist: PlaylistEntity): Long {
        val password = withContext(Dispatchers.Default) { Credentials.protect(playlist.password) }
        val same = findSame(playlist)
        if (same == null) return db.playlists().insert(playlist.copy(password = password)).also { db.changes.touch("playlists") }
        db.playlists().entered(same.id, password, playlist.epgUrl)
        db.changes.touch("playlists")
        return same.id
    }

    /** Vorhandene Playlist mit demselben Zugang, sonst null. Eine, die gerade gelöscht wird, zählt nicht: Sonst verschwände die neue mit ihr. */
    suspend fun findSame(playlist: PlaylistEntity): PlaylistEntity? = db.playlists().all().firstOrNull {
        it.id !in gone.value && de.ayutv.data.parse.PlaylistIdentity.same(it.type.name, it.url, it.username, playlist.type.name, playlist.url, playlist.username)
    }

    /** Einmalig: Passwörter aus älteren Versionen verschlüsselt ablegen. */
    suspend fun protectStoredPasswords() = withContext(Dispatchers.Default) {
        for (p in db.playlists().all()) {
            val plain = p.password
            if (plain.isNullOrEmpty() || Credentials.isProtected(plain)) continue
            val protected = Credentials.protect(plain)
            if (Credentials.isProtected(protected)) db.playlists().setPassword(p.id, plain, protected)
        }
    }

    /** Playlist umbenennen (nur der angezeigte Name; Zugang und Inhalte bleiben). */
    suspend fun rename(id: Long, name: String) {
        val trimmed = name.trim().take(60)
        if (trimmed.isEmpty()) return
        db.playlists().rename(id, trimmed)
    }

    /** Playlist ein- oder ausschalten. Daten bleiben erhalten; eine nie geladene Playlist wird jetzt geladen. */
    suspend fun setEnabled(id: Long, enabled: Boolean) = switched(id) { enabled }

    /** Ein Druck auf den Schalter: umschalten, was jetzt gilt. */
    suspend fun toggle(id: Long) = switched(id) { !it }

    private suspend fun switched(id: Long, wanted: (Boolean) -> Boolean) {
        if (!switch.switch(id, wanted)) return
        // Erst der Auftrag, dann nachsehen: Wird sie dazwischen wieder ausgeschaltet, merkt es eins von beiden.
        val order = Order(id)
        val playlist = db.playlists().byId(id)?.takeIf { it.enabled } ?: return
        if (playlist.lastSync == 0L) sync(id, order, withEpg = true, periodic = false, rematch = false, waiting = true)
        else if (playlist.lastEpgSync == 0L) syncEpg(id, order, periodic = false, rematch = false, waiting = true)
    }

    /**
     * Playlist löschen: Sie verschwindet sofort, ihre Einträge danach in kurzen Schritten. Bis 0.80.5 lief alles in einem einzigen Zug,
     * nach dem Ende eines laufenden Ladens – bei 17.831 Sendern stand die Playlist so lange da, als wäre nichts passiert (Rückmeldung
     * 31.12.2026: „Ich kann nicht mal mehr eine Playlist löschen“). Lädt sie gerade, wird das Laden abgebrochen.
     */
    suspend fun delete(id: Long) = toTheEnd {
        gone.update { it + id }
        // Auch eine Fehlermeldung zu ihr: Sie gilt einer Playlist, die es nicht mehr gibt.
        if (told == id) _state.value = SyncState.Idle
        try {
            stopImport(id)
            withContext(Dispatchers.IO) {
                // Ab hier zeigt sie keine Liste mehr: Alle lesen nur, was zu einer eingeschalteten Playlist gehört.
                db.runInTransaction(Runnable {
                    db.playlists().delete(id)
                    db.hiddenGroups().deleteForPlaylist(id)
                })
                db.changes.touch(*AyuDatabase.OBSERVED)
            }
        } catch (e: Exception) {
            gone.update { it - id }
            throw e
        }
        withContext(Dispatchers.IO) {
            // Gedächtnis des Abgleichs.
            runCatching { File(statusDir, "sync-$id.txt").delete(); File(statusDir, "ids-$id.bin").delete() }
            clearAll(id)
        }
    }

    /** Lädt diese Playlist gerade, das Laden abbrechen und auf sein Ende warten. */
    private suspend fun stopImport(id: Long) {
        if (importing != id) return
        cancelImport()
        mutex.withLock {}
    }

    /** Einträge einer Playlist in kurzen Schritten löschen: Dazwischen kommen Favoriten, Gruppen und neu geöffnete Seiten dran. */
    private fun clear(id: Long, deleteSome: (playlistId: Long, limit: Int) -> Int) {
        while (deleteSome(id, CLEAR_STEP) == CLEAR_STEP) Thread.yield()
    }

    private fun clearAll(id: Long) {
        clear(id, db.programmes()::deleteSome)
        clear(-id, db.programmes()::deleteSome)
        clear(id, db.channels()::deleteSome)
        clear(id, db.vod()::deleteSome)
        clear(id, db.series()::deleteSome)
    }

    /** Endete die App, bevor alle Einträge einer gelöschten Playlist weg waren: den Rest jetzt. */
    private suspend fun clearLeftovers() = withContext(Dispatchers.IO) {
        val stored = (db.channels().playlistIds() + db.programmes().playlistIds() + db.vod().playlistIds() + db.series().playlistIds()).mapTo(HashSet()) { kotlin.math.abs(it) }
        // Danach gelesen: Eine Playlist, die eben dazukam, zählt so nie als gelöscht.
        val known = db.playlists().all().mapTo(HashSet()) { it.id }
        for (id in stored - known) clearAll(id)
    }

    /** Laufenden Import abbrechen (auch blockierende Downloads). */
    private fun cancelImport() {
        importJob?.cancel()
        importCalls.cancelAll()
    }

    /** Playlist, die gerade lädt (Sender oder TV-Guide), und der Ladevorgang selbst. */
    @Volatile private var importing: Long? = null
    @Volatile private var importJob: kotlinx.coroutines.Job? = null

    /**
     * Der laufende Import wurde abgebrochen (Playlist gelöscht): hier aufhören. Der Import läuft auf einem eigenen Thread, der
     * vom Abbruch sonst nichts merkt – [fetch] hielt die gekappte Verbindung für eine Störung und lud alles noch einmal, so
     * lange blieb die gelöschte Playlist stehen.
     */
    private fun stopIfCancelled() {
        if (importJob?.isActive == false) throw kotlinx.coroutines.CancellationException("Import abgebrochen")
    }

    /** Playlists, auf deren Laden jemand wartet: von Hand angestoßen oder noch nie geladen. Sie machen nur kurze Pausen. */
    private val awaited = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
    private val someoneWaits get() = importing?.let(awaited::contains) == true

    /** Die Sender einer neuen Playlist: Vorher gibt es nichts zu bedienen, also ohne Pausen laden. */
    @Volatile private var firstChannels = false

    /**
     * Zwischen zwei Schritten: aufhören, falls abgebrochen, und warten, solange jemand die App bedient ([UserFirst]). In einer Transaktion
     * nicht warten: So lange kämen weder Favoriten noch neu geöffnete Seiten an die Datenbank.
     */
    private fun step() {
        stopIfCancelled()
        if (firstChannels || UserFirst.quietMs() >= UserFirst.QUIET_MS || db.inTransaction()) return
        if (someoneWaits) UserFirst.share() else UserFirst.giveWay { stopIfCancelled() }
    }

    /** Prüft Xtream-Zugangsdaten, bevor die Playlist gespeichert wird. Liefert eine Fehlermeldung oder null. */
    suspend fun verifyXtream(server: String, username: String, password: String): String? = withContext(Dispatchers.IO) {
        try {
            val account = XtreamClient(http, server, username, password).account()
                ?: return@withContext "Anmeldung fehlgeschlagen. Bitte Benutzername und Passwort prüfen."
            if (account.status != null && !account.status.equals("Active", ignoreCase = true)) {
                "Konto ist nicht aktiv (Status: ${account.status})."
            } else {
                null
            }
        } catch (e: Exception) {
            de.ayutv.data.net.NetError.tell(e)
        }
    }

    /** Nach Änderung der Zeitverschiebung: alle TV-Guides neu laden. */
    suspend fun reloadAllEpg() {
        for (playlist in db.playlists().all()) if (playlist.enabled) syncEpg(playlist.id)
    }

    suspend fun syncAll(force: Boolean = false) {
        clearLeftovers()
        val now = System.currentTimeMillis()
        // Neue Version mit besserer Senderzuordnung: TV-Guide sofort neu zuordnen statt erst nach 8 Stunden.
        val versionFile = File(statusDir, "match-version")
        val rematch = runCatching { versionFile.readSealed().trim() }.getOrNull() != EPG_MATCH_VERSION
        for (playlist in db.playlists().all()) {
            // Ausgeschaltete Playlists kosten keine Zeit und keine Verbindung beim Anbieter.
            if (!playlist.enabled) continue
            // Nach neuen Sendern immer auch den TV-Guide neu zuordnen: Beim Neuladen der Senderliste gehen
            // Kennungen verloren, die erst über den Namen gefunden wurden.
            // Regelmäßiger Abgleich (nicht von Hand): Unveränderte Listen bleiben, wie sie sind (siehe SparseSync).
            // Der TV-Guide kommt dabei gleich mit. Bis 0.75.0 las ihn eine neue App-Fassung direkt danach noch einmal ein: auf dem Stick
            // Minuten, in denen die Menüs langsamer waren, ohne dass sich etwas änderte.
            if ((force || SparseSync.due(playlist.lastSync, CONTENT_MAX_AGE, now)) &&
                sync(playlist.id, withEpg = true, periodic = !force && !rematch && playlist.lastSync != 0L, rematch = rematch, waiting = force || playlist.lastSync == 0L)
            ) continue
            val fresh = db.playlists().byId(playlist.id) ?: continue
            if (rematch || SparseSync.due(fresh.lastEpgSync, EPG_MAX_AGE, now)) {
                syncEpg(fresh.id, periodic = !force && !rematch && fresh.lastEpgSync != 0L, rematch = rematch, unlessSince = now, waiting = force)
            }
        }
        if (rematch) runCatching { statusDir.mkdirs(); versionFile.writeSealed(EPG_MATCH_VERSION) }
        // Programm ausgeschalteter Playlists entfernen (ältere Versionen ließen es liegen: doppelte Sendungen).
        for (playlist in db.playlists().all()) if (!playlist.enabled) withContext(Dispatchers.IO) { clear(playlist.id, db.programmes()::deleteSome) }
        val archiveDays = db.channels().maxCatchupDaysAll().coerceIn(0, MAX_ARCHIVE_DAYS)
        val ended = now - maxOf(6 * HOUR, archiveDays * 24 * HOUR)
        withContext(Dispatchers.IO) { while (db.programmes().deleteEnded(ended, CLEAR_STEP) == CLEAR_STEP) Thread.yield() }
    }

    /** Was der letzte Abgleich dieser Playlist eingetragen hat (siehe [SparseSync]). */
    private fun memory(playlistId: Long) = SparseSync.Memory(File(statusDir, "sync-$playlistId.txt"))

    /** Nach einem erfolgreichen Import mit neu eingetragenen Sendern (z. B. kurzer Sender-Check). */
    @Volatile var onImported: (() -> Unit)? = null

    /**
     * Hat der laufende Import die Sender neu eingetragen? Nur dann den kurzen Sender-Check (bis zu 40 Sender, 5 Minuten
     * unsichtbar angespielt) und die eigenen Sendernummern – bei unveränderter Liste ist beides schon erledigt.
     */
    @Volatile private var channelsRewritten = false

    /** Wie oft jede Playlist schon ausgeschaltet wurde. */
    private val offs = java.util.concurrent.ConcurrentHashMap<Long, Int>()

    /**
     * Ein Auftrag zu laden. Gelöscht oder ausgeschaltet heißt: Er gilt nicht mehr, auch wenn er noch hinter einer anderen Playlist wartete. Bis 0.80.5
     * lud sie dann trotzdem, und ihre Sendungen standen doppelt im TV-Guide.
     */
    private inner class Order(private val id: Long) {
        private val at = offs[id]
        val stands get() = id !in gone.value && offs[id] == at
    }

    /** Playlists, die gerade geladen werden: ein zweiter Klick auf „Aktualisieren“ startet keinen zweiten Import. */
    private val syncing = java.util.concurrent.ConcurrentHashMap<Long, Order>()

    /**
     * Senderliste, Filme und Serien laden, danach den TV-Guide. true = auch der TV-Guide war dran (auch wenn er misslang). [waiting]: Jemand
     * wartet darauf (siehe [awaited]) – das gilt auch, wenn sie im Hintergrund schon lädt.
     */
    suspend fun sync(playlistId: Long, withEpg: Boolean = true, periodic: Boolean = false, rematch: Boolean = false, waiting: Boolean = !periodic && !rematch): Boolean =
        sync(playlistId, Order(playlistId), withEpg, periodic, rematch, waiting)

    private suspend fun sync(playlistId: Long, order: Order, withEpg: Boolean, periodic: Boolean, rematch: Boolean, waiting: Boolean): Boolean {
        if (waiting) awaited += playlistId
        // Ein Auftrag von vor dem Ausschalten zählt nicht: Er hört gleich auf, und wer sie wieder einschaltet, will sie haben.
        if (syncing.compute(playlistId) { _, old -> old?.takeIf { it.stands } ?: order } !== order) return false
        return try {
            syncNow(playlistId, order, withEpg, periodic, rematch)
        } finally {
            if (syncing.remove(playlistId, order)) awaited -= playlistId
        }
    }

    /**
     * Ein Ladevorgang, den [cancelImport] für sich allein abbrechen kann. false = abgebrochen (Playlist gelöscht oder ausgeschaltet); wer
     * mehrere Playlists nacheinander lädt, macht mit der nächsten weiter.
     */
    private suspend fun importing(playlistId: Long, order: Order, work: suspend () -> Unit): Boolean = try {
        kotlinx.coroutines.coroutineScope {
            importJob = coroutineContext[kotlinx.coroutines.Job]
            importing = playlistId
            // Gelöscht oder ausgeschaltet, kurz bevor es losging: [stopImport] sah da noch keinen Ladevorgang.
            if (!order.stands) throw kotlinx.coroutines.CancellationException("Playlist gelöscht oder ausgeschaltet")
            work()
        }
        true
    } catch (e: kotlinx.coroutines.CancellationException) {
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        false
    } finally {
        withContext(kotlinx.coroutines.NonCancellable + importDispatcher) { ahead.close() }
        importing = null
        importJob = null
    }

    private suspend fun syncNow(playlistId: Long, order: Order, withEpg: Boolean, periodic: Boolean, rematch: Boolean): Boolean {
        // Noch unter der Sperre lesen: Danach kann schon der nächste Import laufen.
        var rewritten = false
        val ok = mutex.withLock {
            // Erst hier lesen: Während auf die Sperre gewartet wurde, kann die Playlist gelöscht worden sein.
            val playlist = db.playlists().byId(playlistId)?.takeIf { order.stands } ?: return false
            channelsRewritten = false
            firstChannels = playlist.lastSync == 0L
            prepareImportClient()
            tell(playlist.id, SyncState.Running("${playlist.name}: Sender werden geladen …"))
            try {
                importing(playlistId, order) {
                    val updated = withContext(importDispatcher) {
                        when (playlist.type) {
                            PlaylistType.M3U -> importM3u(playlist, periodic)
                            PlaylistType.XTREAM -> importXtream(playlist, periodic)
                        }
                    }
                    // Während des Imports geändert (umgeschaltet, umbenannt, neues Passwort, andere EPG-Adresse)? Den aktuellen Stand
                    // behalten und nur eintragen, was der Import herausgefunden hat.
                    db.playlists().loaded(playlistId, updated.lastSync, updated.timezone, updated.epgUrl)
                    rewritten = channelsRewritten
                    if (rewritten) db.changes.touch("channels")
                }.also { _state.value = SyncState.Idle }
            } catch (e: kotlinx.coroutines.CancellationException) {
                _state.value = SyncState.Idle
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Sync fehlgeschlagen", e)
                // Abgebrochen, weil die Playlist gelöscht wurde: keine Fehlermeldung.
                tell(playlistId, SyncState.Failed("${playlist.name}: ${de.ayutv.data.net.NetError.tell(e)}"))
                false
            } finally {
                firstChannels = false
            }
        }
        if (ok && rewritten) onImported?.invoke()
        if (ok && withEpg) syncEpg(playlistId, order, periodic = periodic, rematch = rematch, waiting = playlistId in awaited)
        return ok && withEpg
    }

    /**
     * Eigene Gruppen, Favoriten und Reihenfolgen behalten ihre Sender, auch wenn der Anbieter beim neuen Laden
     * Adresse, Token oder Stream-Nummer geändert hat (sonst sähen eigene Gruppen nach dem Aktualisieren leer aus).
     */
    private fun rescueKeys(before: List<ChannelRef>, playlistId: Long) {
        if (before.isEmpty()) return
        fun ChannelRef.ref() = KeyRescue.Ref(key, name, epgId, groupTitle)
        val moves = KeyRescue.remap(before.map { it.ref() }, db.channels().refs(playlistId).map { it.ref() })
        for ((old, new) in moves) {
            db.channels().moveFavorite(old, new)
            db.channels().moveCustomItem(old, new)
            db.channels().moveOrder(old, new)
        }
        if (moves.isNotEmpty()) Log.i(TAG, "${moves.size} Einträge in Favoriten/eigenen Gruppen neuen Sendern zugeordnet")
    }

    /**
     * Verglichene Senderliste eintragen: nur die Unterschiede, in einem Zug – die Oberfläche sieht nie eine halbe Senderliste. Bis
     * 0.74.8 wurde jedes Mal alles gelöscht und neu geschrieben, das Lesen der Datei inbegriffen; so lange wartete jeder Favorit.
     */
    private fun takeOverChannels(playlist: PlaylistEntity, channels: Taking<ChannelEntity>, links: KeptLinks, memory: SparseSync.Memory) {
        val plan = channels.plan
        // Neue oder geänderte Sender brauchen eine Zuordnung: den TV-Guide danach auf jeden Fall einlesen (siehe [guideInputs]).
        if (plan.writes > 0) forget(memory, "epg_inputs")
        if (!plan.nothing) {
            val referenced = db.channels().referenced(playlist.id)
            db.runInTransaction(Runnable {
                channels.write(channelShelf.put)
                channels.remove()
                rescueKeys(referenced, playlist.id)
            })
        }
        links.save()
        channelsRewritten = true
    }

    /** Sender behalten beim Neueintragen ihre Zuordnung zum TV-Guide ([ProviderIds]); von Hand neu geladen ([periodic] = false) nicht. */
    private inner class KeptLinks(playlistId: Long, periodic: Boolean) {
        private val provider = ProviderIds(File(statusDir, "ids-$playlistId.bin"))
        private val links = if (periodic) db.channels().links(playlistId).associateBy { it.key } else emptyMap()

        fun keep(channel: ChannelEntity): ChannelEntity {
            if (!provider.same(channel.key, channel.epgId)) return channel
            val link = links[channel.key] ?: return channel
            return channel.copy(epgId = link.epgId, logo = channel.logo?.takeIf { it.isNotEmpty() } ?: link.logo)
        }

        fun save() = provider.save()
    }

    private fun importM3u(playlist: PlaylistEntity, periodic: Boolean = false): PlaylistEntity {
        var detectedEpg: String? = null
        val source = fetch(playlist.url, "playlist-${playlist.id}.m3u")
        val memory = memory(playlist.id)
        try {
            fun entries() = db.channels().countFor(playlist.id) + db.vod().countFor(playlist.id)
            val digest = SparseSync.digest(rawFile(source))
            if (periodic && SparseSync.unchanged(memory["m3u"], digest, entries())) {
                Log.i(TAG, "Playlist ${playlist.id}: Playlist unverändert – nicht neu eingetragen")
                return playlist.copy(lastSync = System.currentTimeMillis())
            }
            val before = entries()
            forget(memory, "m3u")
            val links = KeptLinks(playlist.id, periodic)
            var position = 0
            fun read(onChannel: (ChannelEntity) -> Unit, onFilm: (VodEntity) -> Unit) {
                position = 0
                reading(source) { input ->
                    val header = M3uParser.parse(input.bufferedReader()) { entry ->
                        position++
                        if (entry.isVod) onFilm(
                            VodEntity(
                                key = "${playlist.id}:v:${entry.url}",
                                playlistId = playlist.id,
                                name = entry.name,
                                category = entry.groupTitle.ifEmpty { "Filme" },
                                poster = entry.logo,
                                rating = null,
                                url = entry.url,
                                added = 0,
                            )
                        ) else onChannel(
                            links.keep(ChannelEntity(
                                key = "${playlist.id}:c:${entry.tvgId ?: entry.name}:${entry.url}",
                                playlistId = playlist.id,
                                name = entry.name,
                                groupTitle = entry.groupTitle.ifEmpty { "Ohne Gruppe" },
                                logo = entry.logo,
                                url = entry.url,
                                epgId = entry.tvgId,
                                number = entry.number ?: position,
                                catchupDays = entry.catchupDays,
                                userAgent = entry.userAgent,
                                catchupType = entry.catchupType,
                                catchupSource = entry.catchupSource,
                            ))
                        )
                        if (position % 5000 == 0) tell(playlist.id, SyncState.Running("${playlist.name}: $position Einträge …"))
                    }
                    detectedEpg = header.epgUrls.joinToString(",").ifEmpty { null }
                }
            }
            val channels = Taking(playlist, "Sender", channelShelf) { onChannel -> read(onChannel) {} }
            val films = Taking(playlist, "Filme", vodShelf) { onFilm -> read({}, onFilm) }
            read(channels::add, films::add)
            SparseSync.requireNotLost(position, before, "Sender")
            takeOverChannels(playlist, channels, links, memory)
            firstChannels = false
            // Filme einer M3U für sich: Scheitert das (Speicher voll), sind die Sender trotzdem neu.
            if (takeOver(playlist, films)) {
                memory["m3u"] = SparseSync.stored(digest, entries())
                memory.save()
            }
        } finally { discard(source) }
        return playlist.copy(lastSync = System.currentTimeMillis(), epgUrl = playlist.epgUrl ?: detectedEpg)
    }

    private fun importXtream(playlist: PlaylistEntity, periodic: Boolean = false): PlaylistEntity {
        val client = XtreamClient.of(importHttp, playlist)
        val memory = memory(playlist.id)
        val liveCategories = client.liveCategories()

        // Sender zuerst und sofort eintragen, dann Filme, dann Serien – jeweils für sich. Früher wurde alles erst
        // heruntergeladen und dann gemeinsam eingetragen: Die Serienliste ist bei vielen Anbietern riesig, über einen
        // langsamen Proxy hing der Import minutenlang bei „Serien werden geladen“, und ein neu eingerichtetes Gerät
        // hatte bis dahin gar keine Sender (Fire TV am Beamer, 17.11.). Scheitern Filme oder Serien, bleiben die
        // bisherigen erhalten.
        val liveFile = fetch(client.apiUrl("get_live_streams"), "xtream-${playlist.id}-live.json", "${playlist.name}: Sender werden geladen")
        // Gruppen und Zugangsdaten zählen mit: Ändert sich nur der Name einer Gruppe oder das Passwort, neu eintragen.
        val liveDigest = runCatching {
            SparseSync.digest(rawFile(liveFile), liveCategories.entries.sortedBy { it.key }.joinToString("\u0001") { "${it.key}=${it.value}" } + "\u0002" + client.liveUrl("0", LiveFormat.TS))
        }.getOrNull()
        if (periodic && liveDigest != null && SparseSync.unchanged(memory["live"], liveDigest, db.channels().countFor(playlist.id))) {
            Log.i(TAG, "Playlist ${playlist.id}: Senderliste unverändert – nicht neu eingetragen")
            discard(liveFile)
        } else try {
            forget(memory, "live")
            val before = db.channels().countFor(playlist.id)
            val links = KeptLinks(playlist.id, periodic)
            val channels = Taking(playlist, "Sender", channelShelf) { onChannel ->
                var position = 0
                reading(liveFile) { input -> XtreamParsing.liveStreams(input) { live ->
                    position++
                    onChannel(
                        links.keep(ChannelEntity(
                            key = "${playlist.id}:c:${live.streamId}",
                            playlistId = playlist.id,
                            name = live.name,
                            groupTitle = liveCategories[live.categoryId] ?: "Ohne Gruppe",
                            logo = live.icon,
                            url = client.liveUrl(live.streamId, LiveFormat.TS),
                            epgId = live.epgId,
                            number = live.number ?: position,
                            catchupDays = live.archiveDays,
                        ))
                    )
                } }
            }
            channels.compare(before)
            takeOverChannels(playlist, channels, links, memory)
            firstChannels = false
            memory["live"] = liveDigest?.let { SparseSync.stored(it, db.channels().countFor(playlist.id)) }
            memory.save()
        } finally { discard(liveFile) }

        // Filme und Serien ändern sich seltener als Sender, die Listen sind aber oft riesig: im regelmäßigen Abgleich
        // höchstens einmal am Tag laden, und nur neu eintragen, was sich geändert hat. Von Hand: immer.
        val libraryAt = memory["library_at"]?.toLongOrNull() ?: 0L
        val libraryDue = !periodic || System.currentTimeMillis() - libraryAt !in 0 until SparseSync.LIBRARY_MAX_AGE_MS
        if (libraryDue) importLibrary(playlist, client, memory, periodic)
        else Log.i(TAG, "Playlist ${playlist.id}: Filme und Serien vor ${(System.currentTimeMillis() - libraryAt) / 3_600_000} h geladen – diesmal nicht")
        // Zeitzone des Servers merken: Archiv-Adressen werden in Serverzeit angegeben.
        val account = runCatching { client.account() }.getOrNull()
        val timezone = account?.timezone ?: playlist.timezone
        // Verbindungslimit merken: Davor warnt die App, bevor eine Aufnahme die einzige Verbindung belegt.
        account?.maxConnections?.let { limits?.set(playlist.id, it) }
        return playlist.copy(lastSync = System.currentTimeMillis(), timezone = timezone)
    }

    /** Sender, Filme oder Serien in der Datenbank: was [Taking] davon braucht. */
    private class Shelf<T>(
        val id: (T) -> Long,
        val key: (T) -> String,
        val content: (T) -> Long,
        val numbered: (T, Long) -> T,
        val rowsAfter: (playlistId: Long, after: Long, limit: Int) -> List<T>,
        val put: (List<T>) -> Unit,
        val delete: (List<Long>) -> Unit,
    )

    private val channelShelf = Shelf<ChannelEntity>(
        { it.id }, { it.key },
        { with(it) { ListDiff.hash(name, groupTitle, logo, url, epgId, number, catchupDays, userAgent, catchupType, catchupSource) } },
        { channel, id -> channel.copy(id = id) }, db.channels()::rowsAfter, db.channels()::putAll, db.channels()::deleteRows,
    )

    private val vodShelf = Shelf<VodEntity>(
        { it.id }, { it.key }, { ListDiff.hash(it.name, it.category, it.poster, it.rating, it.url, it.added) }, { film, id -> film.copy(id = id) },
        db.vod()::rowsAfter, db.vod()::putAll, db.vod()::deleteRows,
    )

    private val seriesShelf = Shelf<SeriesEntity>(
        { it.id }, { it.key }, { ListDiff.hash(it.seriesId, it.name, it.category, it.cover, it.plot, it.rating, it.added) }, { series, id -> series.copy(id = id) },
        db.series()::rowsAfter, db.series()::putAll, db.series()::deleteRows,
    )

    /**
     * Eine geladene Liste übernehmen: jeden Eintrag [add]en (oder [compare]), dann schreiben, was sich geändert hat. [read] liest die
     * Liste Eintrag für Eintrag vor. Das zweite Mal nur, wenn sich zu viel geändert hat, um es bis zum Schreiben zu behalten ([READY_MAX]):
     * So stehen nie alle Einträge im Speicher, und meist genügt ein Durchgang.
     */
    private inner class Taking<T>(private val playlist: PlaylistEntity, val what: String, val shelf: Shelf<T>, private val read: ((T) -> Unit) -> Unit) {
        private val began = System.nanoTime()
        private val diff = ListDiff(playlist.id)
        private var count = 0
        /** Neue und geänderte Einträge mit ihrer Stelle in der Liste; null = zu viele. */
        private var ready: ArrayList<IndexedValue<T>>? = ArrayList()

        init {
            var after = Long.MIN_VALUE
            do {
                step()
                val rows = shelf.rowsAfter(playlist.id, after, BATCH)
                for (row in rows) diff.stored(shelf.key(row), shelf.content(row), shelf.id(row))
                if (rows.isNotEmpty()) after = shelf.id(rows.last())
            } while (rows.size == BATCH)
        }

        fun add(item: T) {
            if (count % STEP_ITEMS == 0) step()
            if (diff.loaded(shelf.key(item), shelf.content(item))) ready?.let { if (it.size < READY_MAX) it += IndexedValue(count, item) else ready = null }
            count++
        }

        /** Die ganze Liste lesen. Eine unlesbare oder leere ([before] war sie es nicht) scheitert hier: Die bisherige bleibt vollständig. */
        fun compare(before: Int) {
            read(::add)
            SparseSync.requireNotLost(count, before, what)
        }

        val plan: ListDiff.Plan by lazy(LazyThreadSafetyMode.NONE) {
            diff.plan().also {
                Log.i(TAG, "Playlist ${playlist.id}: $what $count, neu oder geändert ${it.writes}, entfernt ${it.delete.size}, verglichen in ${(System.nanoTime() - began) / 1_000_000} ms")
            }
        }

        /** Neues und Geändertes, in Stücken an [put]. */
        fun write(put: (List<T>) -> Unit) {
            if (plan.writes == 0) return
            val batch = ArrayList<T>(SHELF_STEP)
            fun one(at: Int, item: T) {
                val id = plan.write[at]
                if (id != 0L) batch += shelf.numbered(item, id)
                if (batch.size >= SHELF_STEP) { step(); put(batch.drain()) }
            }
            // Nur Verschobenes fehlt in [ready]: Kommt das vor, noch einmal lesen.
            val known = ready?.takeIf { it.size == plan.writes }
            if (known != null) for ((at, item) in known) one(at, item)
            else {
                var at = 0
                read { one(at++, it) }
            }
            if (batch.isNotEmpty()) put(batch)
        }

        fun remove() {
            for (ids in plan.delete.asList().chunked(SHELF_STEP)) { step(); shelf.delete(ids) }
        }
    }

    /**
     * Filme oder Serien eintragen: in kurzen Schritten, Favoriten, Verlauf und neu geöffnete Seiten kommen dazwischen dran.
     * [before]: vorher vergleichen, so viele Einträge gab es bisher (null = schon verglichen). false = nicht übernommen: Die Liste
     * ist leer oder unlesbar, die bisherigen Einträge bleiben.
     */
    private fun <T> takeOver(playlist: PlaylistEntity, list: Taking<T>, before: Int? = null): Boolean = try {
        if (before != null) list.compare(before)
        var written = 0
        list.write { rows ->
            list.shelf.put(rows)
            written += rows.size
            if (written % 5000 == 0) tell(playlist.id, SyncState.Running("${playlist.name}: ${list.what}, $written von ${list.plan.writes} …"))
        }
        list.remove()
        true
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        // Früher galt dann der ganze Abgleich als gescheitert: kein TV-Guide, und alles von vorn.
        Log.w(TAG, "Playlist ${playlist.id}: ${list.what} nicht übernommen", e)
        false
    }

    /** Vor dem Schreiben: Endet die App mittendrin, gilt die Liste nicht als eingetragen, und der nächste Abgleich bringt sie in Ordnung. */
    private fun forget(memory: SparseSync.Memory, key: String) {
        if (memory[key] == null) return
        memory[key] = null
        memory.save()
    }

    /** Filme und Serien eines Xtream-Kontos laden und eintragen (unverändert im regelmäßigen Abgleich: nicht neu). */
    private fun importLibrary(
        playlist: PlaylistEntity,
        client: XtreamClient,
        memory: SparseSync.Memory,
        periodic: Boolean,
    ) {
        val vodBefore = db.vod().countFor(playlist.id)
        val seriesBefore = db.series().countFor(playlist.id)
        // Gruppen nicht geladen: die bisherige Liste behalten, sonst landeten alle Filme in einer einzigen Gruppe.
        var complete = true
        fun categoriesOf(what: String, before: Int, load: () -> Map<String, String>): Map<String, String>? = runCatching(load)
            .onFailure { Log.w(TAG, "Gruppen ($what) konnten nicht geladen werden", it) }.getOrNull()
            ?: if (before == 0) emptyMap() else null.also { complete = false }
        val loadedVodCategories = categoriesOf("Filme", vodBefore) { client.vodCategories() }
        val loadedSeriesCategories = categoriesOf("Serien", seriesBefore) { client.seriesCategories() }
        val vodCategories = loadedVodCategories.orEmpty()
        val seriesCategories = loadedSeriesCategories.orEmpty()
        fun categories(map: Map<String, String>) = map.entries.sortedBy { it.key }.joinToString("\u0001") { "${it.key}=${it.value}" }
        val vodExtra = categories(vodCategories) + "\u0002" + client.vodUrl("0", "mp4")
        val seriesExtra = categories(seriesCategories)
        tell(playlist.id, SyncState.Running("${playlist.name}: Filme werden geladen …"))
        val vodFile = if (loadedVodCategories == null) null else runCatching {
            fetch(client.apiUrl("get_vod_streams"), "xtream-${playlist.id}-vod.json", "${playlist.name}: Filme werden geladen", attempts = 2, limitMinutes = LIBRARY_LIMIT_MIN)
        }.onFailure { Log.w(TAG, "Filme konnten nicht geladen werden", it) }.getOrNull()
        val vodDigest = vodFile?.let { f -> runCatching { SparseSync.digest(rawFile(f), vodExtra) }.getOrNull() }
        if (vodFile != null && periodic && vodDigest != null && SparseSync.unchanged(memory["vod"], vodDigest, db.vod().countFor(playlist.id))) {
            Log.i(TAG, "Playlist ${playlist.id}: Filme unverändert – nicht neu eingetragen")
            discard(vodFile)
        } else if (vodFile != null) try {
            forget(memory, "vod")
            val films = Taking(playlist, "Filme", vodShelf) { onFilm ->
                reading(vodFile) { input -> XtreamParsing.vodStreams(input) { item ->
                    onFilm(
                        VodEntity(
                            key = "${playlist.id}:v:${item.streamId}",
                            playlistId = playlist.id,
                            name = item.name,
                            category = vodCategories[item.categoryId] ?: "Filme",
                            poster = item.icon,
                            rating = item.rating,
                            url = client.vodUrl(item.streamId, item.extension),
                            added = item.added,
                        )
                    )
                } }
            }
            if (takeOver(playlist, films, vodBefore)) memory["vod"] = vodDigest?.let { SparseSync.stored(it, db.vod().countFor(playlist.id)) } else complete = false
        } finally { discard(vodFile) }

        tell(playlist.id, SyncState.Running("${playlist.name}: Serien werden geladen …"))
        val seriesFile = if (loadedSeriesCategories == null) null else runCatching {
            fetch(client.apiUrl("get_series"), "xtream-${playlist.id}-series.json", "${playlist.name}: Serien werden geladen", attempts = 2, limitMinutes = LIBRARY_LIMIT_MIN)
        }.onFailure { Log.w(TAG, "Serien konnten nicht geladen werden", it) }.getOrNull()
        val seriesDigest = seriesFile?.let { f -> runCatching { SparseSync.digest(rawFile(f), seriesExtra) }.getOrNull() }
        if (seriesFile != null && periodic && seriesDigest != null && SparseSync.unchanged(memory["series"], seriesDigest, db.series().countFor(playlist.id))) {
            Log.i(TAG, "Playlist ${playlist.id}: Serien unverändert – nicht neu eingetragen")
            discard(seriesFile)
        } else if (seriesFile != null) try {
            forget(memory, "series")
            val series = Taking(playlist, "Serien", seriesShelf) { onSeries ->
                reading(seriesFile) { input -> XtreamParsing.series(input) { item ->
                    onSeries(
                        SeriesEntity(
                            key = "${playlist.id}:s:${item.seriesId}",
                            playlistId = playlist.id,
                            seriesId = item.seriesId,
                            name = item.name,
                            category = seriesCategories[item.categoryId] ?: "Serien",
                            cover = item.cover,
                            plot = item.plot,
                            rating = item.rating,
                            added = item.added,
                        )
                    )
                } }
            }
            if (takeOver(playlist, series, seriesBefore)) memory["series"] = seriesDigest?.let { SparseSync.stored(it, db.series().countFor(playlist.id)) } else complete = false
        } finally { discard(seriesFile) }
        // Erst wenn beide Listen kamen, gilt die Bibliothek als geladen (sonst beim nächsten Abgleich wieder versuchen).
        if (complete && vodFile != null && seriesFile != null) memory["library_at"] = System.currentTimeMillis().toString()
        memory.save()
    }

    /**
     * TV-Guide einlesen. [periodic]: regelmäßiger Abgleich – sind die Quellen, die Senderliste, die Zuordnungen von Hand und
     * die Einstellungen unverändert, bleibt der gespeicherte TV-Guide (siehe [SparseSync]). [rematch]: neue Zuordnungsregeln,
     * auch pausierte Quellen wieder versuchen. [unlessSince]: nichts tun, wenn er seit diesem Zeitpunkt schon eingelesen wurde – die
     * App und der Abgleich im Hintergrund fangen beim Öffnen oft gleichzeitig damit an. [waiting]: wie bei [sync].
     */
    suspend fun syncEpg(
        playlistId: Long, periodic: Boolean = false, rematch: Boolean = false, unlessSince: Long = Long.MAX_VALUE, waiting: Boolean = !periodic && !rematch,
    ) = syncEpg(playlistId, Order(playlistId), periodic, rematch, unlessSince, waiting)

    private suspend fun syncEpg(
        playlistId: Long, order: Order, periodic: Boolean, rematch: Boolean, unlessSince: Long = Long.MAX_VALUE, waiting: Boolean,
    ) {
        if (waiting) awaited += playlistId
        try {
            syncEpgNow(playlistId, order, periodic, rematch, unlessSince)
        } finally {
            awaited -= playlistId
        }
    }

    private suspend fun syncEpgNow(playlistId: Long, order: Order, periodic: Boolean, rematch: Boolean, unlessSince: Long) {
        mutex.withLock {
            // Erst hier lesen: Während auf die Sperre gewartet wurde, kann die Playlist geändert oder gelöscht worden sein. Eine ausgeschaltete
            // bekommt kein Programm, auch nicht über „Aktualisieren“: Ihre Sendungen stünden doppelt da.
            val playlist = db.playlists().byId(playlistId)?.takeIf { it.enabled && order.stands } ?: return
            if (playlist.lastEpgSync >= unlessSince) return
            val current = settings.current()
            // Standard: nur der eigene TV-Guide (freies EPG). Der des Anbieters hat oft falsche Zeiten
            // (z. B. eine Stunde daneben nach der Zeitumstellung) und wird dann gar nicht geladen.
            val own = if (current.ownGuideOnly) emptyList() else when (playlist.type) {
                PlaylistType.M3U -> EpgSources.forM3u(playlist.epgUrl, playlist.url)
                PlaylistType.XTREAM -> EpgSources.forXtream(playlist.epgUrl, XtreamClient.of(http, playlist).epgUrl)
            }
            val extra = if (current.ownGuideOnly || current.internetGuide) EpgSources.PUBLIC.filter { it !in own } else emptyList()
            if (own.isEmpty() && extra.isEmpty()) return
            val memory = memory(playlist.id)
            // Von Hand zugeordnete Sender: Ihre Kennung gilt, egal was der Anbieter liefert. Dahinter, was der Strom gezeigt hat.
            val byHand = overrides?.let { o ->
                withContext(Dispatchers.IO) { o.dropOldAutomatic(playlist.id, db.channels().refs(playlist.id).associate { it.key to it.name }) }
                    .let { if (it > 0) Log.i(TAG, "$it alte automatische TV-Guide-Zuordnungen aufgehoben") }
                o.all()
            }.orEmpty()
            // Gelerntes nur, solange eine Quelle den Eintrag noch kennt – sonst stünde der Sender ganz ohne Programm da.
            val learned = overrides?.learned().orEmpty().takeIf { it.isNotEmpty() }?.let { all ->
                val known = withContext(Dispatchers.IO) { guideChannels(playlist.id).mapTo(HashSet()) { it.id } }
                if (known.isEmpty()) all else all.filterValues { it in known }
            }.orEmpty()
            val chosen = learned + byHand
            val forced = HashMap<Long, String>()
            val manual = HashSet<Long>()
            if (chosen.isNotEmpty()) for (k in db.channels().keysFor(playlist.id)) chosen[k.key]?.let {
                forced[k.id] = it
                if (k.key in byHand) manual += k.id
            }
            val channels = db.channels().forEpg(playlist.id).map { c -> forced[c.id]?.let { c.copy(epgId = it) } ?: c }
            val preferExtra = current.ownGuideOnly || current.internetGuide && current.preferInternetGuide
            val settingsKey = listOf(EPG_MATCH_VERSION, current.epgShiftHours, preferExtra, own, extra).joinToString("|")
            // Nichts Neues: Die freien Quellen kommen höchstens alle 20 Stunden neu, eingelesen wurde bisher etwa zweimal am
            // Tag – jedes zweite Mal dieselben Dateien, mit Zehntausenden Sendungen gelöscht und neu geschrieben.
            if (periodic && db.programmes().countFor(playlist.id) > 0 &&
                SparseSync.guideUnchanged(memory["epg_inputs"], memory["epg_at"], guideInputs(memory, own, channels, forced, settingsKey), System.currentTimeMillis())
            ) {
                Log.i(TAG, "Playlist ${playlist.id}: TV-Guide unverändert – nicht neu eingelesen")
                db.playlists().setLastEpgSync(playlist.id, System.currentTimeMillis())
                return
            }
            prepareImportClient()
            tell(playlist.id, SyncState.Running("${playlist.name}: TV-Guide wird geladen …"))
            try {
                importing(playlistId, order) {
                    val visible = db.channels().visibleIds(playlist.id).toHashSet()
                    val shift = current.epgShiftHours * HOUR
                    val run = withContext(importDispatcher) {
                        for ((id, guideId) in forced) db.channels().setEpgId(id, guideId)
                        importEpg(playlist, own, extra, channels, visible, shift, preferExtra, forced.keys, manual, memory, ignorePauses = rematch)
                    }
                    memory["epg_used"] = run.used.joinToString(USED_SEPARATOR)
                    memory["epg_at"] = System.currentTimeMillis().toString()
                    // Fiel eine Quelle aus, beim nächsten Abgleich auf jeden Fall wieder versuchen.
                    memory["epg_inputs"] = if (run.complete) guideInputs(memory, own, channels, forced, settingsKey) else null
                    memory.save()
                    db.playlists().setLastEpgSync(playlist.id, System.currentTimeMillis())
                    db.changes.touch("channels") // Zuordnung zum TV-Guide
                }
                _state.value = SyncState.Idle
            } catch (e: kotlinx.coroutines.CancellationException) {
                _state.value = SyncState.Idle
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "EPG fehlgeschlagen", e)
                tell(playlistId, SyncState.Failed("TV-Guide: ${de.ayutv.data.net.NetError.tell(e)}"))
            }
        }
    }

    /**
     * Was das Einlesen des TV-Guides bestimmt, ohne etwas zu laden: die zuletzt genutzten freien Quellen (Datei, Größe,
     * Stand), Einstellungen, Zuordnungen von Hand, pausierte Quellen und die Senderliste. Wurden Sender neu eingetragen, fehlen
     * ihre Zuordnungen: Dann vergisst [takeOverChannels] diesen Stand, und es wird immer neu eingelesen. null = nicht ohne Laden zu prüfen.
     */
    private fun guideInputs(memory: SparseSync.Memory, own: List<String>, channels: List<EpgChannel>, forced: Map<Long, String>, settingsKey: String): String? {
        // TV-Guide des Anbieters: Ob er neu ist, zeigt erst das Laden.
        if (own.isNotEmpty()) return null
        val used = memory["epg_used"]?.split(USED_SEPARATOR)?.filter { it.isNotEmpty() } ?: return null
        val now = System.currentTimeMillis()
        val parts = ArrayList<String>()
        for (url in used) {
            val file = File(publicDir, EpgSources.cacheName(url))
            if (file.length() <= 0 || now - file.lastModified() !in 0 until PUBLIC_MAX_AGE) return null
            parts += "$url\t${file.length()}\t${file.lastModified()}"
        }
        parts += settingsKey
        parts += forced.entries.sortedBy { it.key }.joinToString(",") { "${it.key}=${it.value}" }
        parts += memory.keys("pause:").sorted().joinToString(",")
        channels.sortedBy { it.id }.mapTo(parts) { "${it.id}\t${it.groupTitle}\t${it.name}" }
        return SparseSync.digest(parts)
    }

    /** Wie gut der TV-Guide einer Playlist zu ihren Sendern passt (nach dem letzten Laden). */
    data class EpgStatus(
        val withGuide: Int,
        val total: Int,
        val sources: List<Pair<String, Int>>,
        /** Sender ohne Programm, die keines haben können (24/7, Event ohne Spiel, Trennzeilen), je Grund. */
        val excluded: List<Pair<String, Int>> = emptyList(),
        /** Sender ohne Programm (Zeile in der Datenbank beim letzten Laden, Gruppe, Name). */
        val missingChannels: List<MissingChannel>,
    ) {
        val missingInGroups: List<Pair<String, String>> get() = missingChannels.map { it.group to it.name }

        /**
         * Einmal beim Lesen gebildet (abseits des Hauptfadens), nicht bei jedem Zugriff: Die Seite „Playlists“ fragt bei jedem Neuzeichnen
         * dreimal danach, und das können 17.000 Namen je Playlist sein. Bis 0.80.5 stand die Seite deshalb bei jedem Tastendruck.
         */
        val missing: List<String> = missingChannels.mapTo(LinkedHashSet()) { it.name }.toList()
    }

    data class MissingChannel(val rowId: Long?, val group: String, val name: String)

    fun epgStatus(playlistId: Long): EpgStatus? = runCatching {
        val lines = File(statusDir, "epg-$playlistId.txt").readSealedLines()
        val (withGuide, total) = lines.first().split('\t').map { it.toInt() }
        EpgStatus(
            withGuide, total,
            lines.filter { it.startsWith("S\t") }.map { it.split('\t').let { p -> p[1] to p[2].toInt() } },
            excluded = lines.filter { it.startsWith("X\t") }.mapNotNull { it.split('\t').takeIf { p -> p.size >= 3 }?.let { p -> p[1] to (p[2].toIntOrNull() ?: 0) } },
            missingChannels = lines.filter { it.startsWith("M\t") }.map {
                it.split('\t').let { p -> if (p.size >= 3) MissingChannel(p.getOrNull(3)?.toLongOrNull(), p[1], p[2]) else MissingChannel(null, "", p.last()) }
            },
        )
    }.getOrNull()

    /**
     * Quellen nacheinander: Die erste ersetzt den alten TV-Guide, jede weitere füllt nur Sender, für die
     * noch nichts da ist. Eine Quelle, die nicht lädt, hält die anderen nicht auf. Die freien Quellen
     * ([extra]) kommen zuletzt, nur wenn noch Sender aus dem deutschsprachigen Raum fehlen, und werden
     * höchstens einmal am Tag geladen.
     */
    private fun importEpg(
        playlist: PlaylistEntity,
        own: List<String>,
        extra: List<String>,
        channels: List<EpgChannel>,
        visible: Set<Long>,
        shift: Long,
        preferExtra: Boolean = false,
        forced: Set<Long> = emptySet(),
        /** Davon wirklich von Hand: Diese Wahl gilt auch für die anderen Fassungen des Senders. */
        manual: Set<Long> = emptySet(),
        memory: SparseSync.Memory? = null,
        ignorePauses: Boolean = false,
    ): GuideRun {
        val covered = HashSet<Long>()
        // Quellen, die diesmal eingelesen wurden (für den nächsten Abgleich: Haben sie sich seitdem geändert?).
        val used = ArrayList<String>()
        // Freie Quellen ohne einen einzigen Treffer (Kurzbericht 12.12.: 6 von 11, jeden Tag geladen und eingelesen):
        // 7 Tage Pause, solange die Senderliste gleich bleibt. Fällt eine Quelle davor aus, kommen sie gleich wieder dran.
        val names = SparseSync.namesKey(channels.map { it.groupTitle to it.name })
        val now = System.currentTimeMillis()
        var degraded = false
        // Alle EPG-Sender aller Quellen, für die Auswahl „Programm zuordnen“.
        val guideIndex = ArrayList<String>()
        val taken = HashSet<String>()
        // Jeden Namen einmal zerlegen, nicht je Quelle.
        val analysed = EpgMatcher.Names()
        // Mit Archiv (Catch-up) auch vergangene Tage behalten, sonst nur die letzten 2 Stunden. Einmal fragen: Dafür liest die Datenbank alle Sender.
        val keepBack = maxOf(2 * HOUR, db.channels().maxCatchupDays(playlist.id).coerceIn(0, MAX_ARCHIVE_DAYS) * 24 * HOUR)
        val landOf = if (extra.isEmpty()) emptyMap() else channels.associate { it.id to analysed[it.name].key.country }
        // Sender, deren TV-Guide eine spätere freie Quelle noch verbessern darf: falsche Kennung des Anbieters, Eintrag aus einem
        // anderen Land, falsche Sportart, tagelang nur „Sendepause“ (siehe [GuideChoice]).
        val grades = HashMap<Long, GuideChoice.Grade>()
        // Aus welcher Quelle das Programm unter einer Kennung kommt (frühere sind verlässlicher, siehe [unifyVariants]).
        val origin = HashMap<String, Int>()
        val counts = ArrayList<Pair<String, Int>>()
        // Einem TV-Guide-Sender zugeordnet, der im Zeitraum keine Sendungen hat (für den Bericht, siehe [writeStatus]).
        val idle = HashSet<Long>()
        var cleared = false
        var empty = false
        var firstError: Exception? = null
        // Bis hierher reicht der bisherige TV-Guide. Reste eines abgebrochenen Einlesens (siehe [publish]) zuerst weg.
        clear(-playlist.id, db.programmes()::deleteSome)
        val lastOld = db.programmes().lastId()
        // Mit „Internet bevorzugen“ kommt das freie EPG zuerst, der Anbieter füllt nur noch auf.
        val sources = if (preferExtra) extra.map { it to true } + own.map { it to false } else own.map { it to false } + extra.map { it to true }
        for ((index, entry) in sources.withIndex()) {
            step()
            val (url, isPublic) = entry
            fun paused(url: String) = memory != null && !ignorePauses && !degraded && SparseSync.paused(memory["pause:$url"], names, now)
            val lands = if (isPublic) EpgSources.countries(url) else null
            val open = (channels.filter { it.id !in covered } +
                // Ohne die fragliche Kennung: Ein Treffer im freien EPG bekommt dessen Kennung (setEpgId).
                if (isPublic) channels.filter { it.id in grades }.map { it.copy(epgId = null) } else emptyList())
                // Sender aus anderen Ländern: Die Quelle kennt höchstens einen gleichnamigen mit anderem Programm.
                .filter { lands == null || it.id in forced || landOf[it.id] in lands }
            if (open.isEmpty()) continue
            if (isPublic && !EpgSources.relevant(url, open.asSequence().filter { it.id in visible }.map { landOf[it.id] })) continue
            if (isPublic && paused(url)) {
                counts += "${EpgSources.label(url)} (pausiert, zuletzt ohne Treffer)" to 0
                continue
            }
            val source = try {
                if (isPublic) ahead.take(url) else fetch(url, "epg-${playlist.id}-$index.xml")
            } catch (e: IOException) {
                Log.w(TAG, "EPG-Quelle ${index + 1} nicht erreichbar", e)
                if (isPublic && (e as? Refused)?.gone == true) {
                    // Die Datei gibt es nicht mehr: Darauf zu warten bringt nichts. Bis 0.74.8 galt der TV-Guide dann als unvollständig und
                    // wurde bei jedem Abgleich ganz neu eingelesen, auch wenn sich nichts geändert hatte.
                    counts += "${EpgSources.label(url)} (gibt es nicht mehr)" to 0
                    memory?.set("pause:$url", SparseSync.pause(now, names))
                    continue
                }
                counts += "${EpgSources.label(url)} (nicht erreichbar${(e as? Refused)?.let { ", HTTP ${it.code}" }.orEmpty()})" to 0
                if (!isPublic) firstError = firstError ?: e
                degraded = true
                continue
            }
            // Während diese Quelle eingelesen wird, kommt die nächste freie schon herunter – dieselbe Auswahl wie oben, nach dem Stand von jetzt.
            sources.subList(index + 1, sources.size).firstOrNull { (next, public) ->
                public && !paused(next) && !isFresh(next) && EpgSources.relevant(next, channels.asSequence().filter { it.id !in covered && it.id in visible }.map { landOf[it.id] })
            }?.let { ahead.begin(it.first) }
            try {
                val began = android.os.SystemClock.elapsedRealtime()
                val found = HashSet<Long>()
                // Nicht „used“: So verdeckte es die Liste der Quellen oben, die dadurch immer leer blieb – der nächste Abgleich
                // merkte nicht, dass die Dateien veraltet waren.
                val storages = HashSet<String>()
                val links = GuideLinks()
                importEpgSource(
                    playlist, source, open, shift, keepBack, taken, found, storages, links, forced, guideIndex, EpgSources.label(url), idle = idle,
                    // Nur freie Quellen (Standard): Jeder Sender hängt an der Kennung der Quelle, nie an einer übrig gebliebenen.
                    nameFirst = isPublic, guideIds = isPublic && own.isEmpty(), number = index, analysed = analysed,
                )
                val hits = found.isNotEmpty()
                step()
                val judged = judge(playlist.id, open, links, found, forced)
                val worse = found.filter { id -> grades[id]?.let { old -> judged[id]?.let { !GuideChoice.better(it, old) } } == true }
                if (worse.isNotEmpty()) {
                    found -= worse.toSet()
                    val kept = found.mapNotNullTo(HashSet()) { links.storages[it] }
                    storages.retainAll(kept)
                    Log.i(TAG, "EPG-Quelle ${index + 1}: für ${worse.size} Sender nicht besser als das bisherige Programm")
                }
                // Lesbar, aber ohne eine einzige Sendung (Anbieter liefert gerade einen leeren TV-Guide): Der bisherige bleibt.
                if (!cleared && found.isEmpty()) throw NothingInGuide()
                val read = android.os.SystemClock.elapsedRealtime()
                publish(playlist.id, storages, links, found)
                cleared = true
                covered += found
                taken += storages
                for (storage in storages) origin.putIfAbsent(storage, index)
                // Was nicht rundum passt, darf die nächste freie Quelle verbessern. Hat sie nichts Besseres, bleibt es, wie es ist.
                for (id in found) {
                    val grade = judged[id]?.takeIf { !it.settled }
                    if (grade == null) grades -= id else grades[id] = grade
                }
                counts += EpgSources.label(url) to found.count { it in visible }
                Log.i(TAG, "EPG-Quelle ${index + 1} (${EpgSources.label(url)}): ${found.size} von ${open.size} Sendern, gelesen in ${(read - began) / 1000} s, übernommen in ${(android.os.SystemClock.elapsedRealtime() - read) / 1000} s")
                if (isPublic && !hits && memory != null) {
                    memory["pause:$url"] = SparseSync.pause(now, names)
                    // Datei nicht aufheben: Sie würde nur Platz belegen, bis die Pause vorbei ist.
                    runCatching { File(publicDir, EpgSources.cacheName(url)).delete() }
                    Log.i(TAG, "EPG-Quelle ${EpgSources.label(url)} ohne Treffer – 7 Tage Pause")
                } else {
                    memory?.set("pause:$url", null)
                    used += url
                }
            } catch (e: NothingInGuide) {
                Log.i(TAG, "EPG-Quelle ${index + 1} (${EpgSources.label(url)}): keine Sendung für ${open.size} Sender")
                counts += EpgSources.label(url) to 0
                empty = true
                if (isPublic && memory != null) {
                    memory["pause:$url"] = SparseSync.pause(now, names)
                    runCatching { File(publicDir, EpgSources.cacheName(url)).delete() }
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.w(TAG, "EPG-Quelle ${index + 1} nicht lesbar", e)
                degraded = true
                if (!isPublic) firstError = firstError ?: e
            } finally {
                discard(source)
                // Was nicht übernommen wurde (abgebrochen, unlesbar, leer). Speicher voll: spätestens beim nächsten Einlesen.
                runCatching { clear(-playlist.id, db.programmes()::deleteSome) }.onFailure { Log.w(TAG, "TV-Guide aufräumen", it) }
            }
        }
        // Was nach der letzten Quelle noch kommt, einzeln gestoppt (Kurzbericht).
        val after = StringBuilder()
        var last = android.os.SystemClock.elapsedRealtime()
        fun done(what: String) {
            val at = android.os.SystemClock.elapsedRealtime()
            after.append(if (after.isEmpty()) "" else ", ").append(what).append(' ').append(at - last).append(" ms")
            last = at
        }
        if (!cleared) {
            // Nichts zu tun (keine Live-Sender, keine eigene Quelle, keine passende freie): kein Fehler.
            if (firstError == null && !empty) return GuideRun(used, complete = !degraded)
            firstError?.let { throw it }
            // Alle Quellen waren leer: Der bisherige TV-Guide bleibt, solange er noch etwas zeigt, und beim nächsten Abgleich
            // wird neu geladen. Vorher löschte eine leere Antwort des Anbieters das ganze Programm.
            if (db.programmes().realCountsByChannel(playlist.id, now, now + 24 * HOUR).isNotEmpty()) return GuideRun(emptyList(), complete = false)
            clear(playlist.id, db.programmes()::deleteSome)
        } else {
            // Sender, die in keiner Quelle mehr vorkommen: ihr bisheriges Programm.
            while (db.programmes().deleteOldRest(playlist.id, lastOld, BATCH) > 0) step()
        }
        done("Altes entfernt")
        // Event-Sender (PPV): das Spiel aus dem Sendernamen als Programm, damit es im TV-Guide und im Sport erscheint.
        val events = runCatching { eventProgrammes(playlist, channels.filter { it.id !in covered }, taken) }
            .onFailure { Log.w(TAG, "Events aus Sendernamen", it) }.getOrDefault(emptySet())
        if (events.isNotEmpty()) {
            covered += events
            counts += "Events aus dem Sendernamen" to events.count { it in visible }
        }
        done("Events")
        step()
        // Angeglichene Fassungen haben jetzt ein Programm: nicht mehr als „ohne TV-Guide“ melden.
        runCatching { covered += unifyVariants(playlist.id, forced, manual, grades, origin, analysed) }.onFailure { Log.w(TAG, "TV-Guide der Fassungen angleichen", it) }
        done("Fassungen")
        step()
        writeStatus(playlist.id, channels, visible, covered, counts, idle - covered)
        runCatching { File(statusDir, "epg-guide-${playlist.id}.tsv").writeSealed(guideIndex.joinToString("\n")) }
        done("Übersicht")
        Log.i(TAG, "TV-Guide nach der letzten Quelle: $after")
        return GuideRun(used, complete = !degraded)
    }

    /** Zuordnungen und Logos aus einer Quelle; eingetragen erst, wenn sie ganz gelesen ist (siehe [publish]). */
    private class GuideLinks {
        val epgIds = ArrayList<Pair<Long, String>>()
        val logos = ArrayList<Pair<Long, String>>()
        /** Unter welcher Kennung die Sendungen eines Senders liegen. */
        val storages = HashMap<Long, String>()
        /** Zugeordnet, aber der Name passt nicht zum EPG-Sender (nur die Kennung) bzw. er gehört in ein anderes Land. */
        val misfits = HashSet<Long>()
        val foreign = HashSet<Long>()
    }

    /**
     * Die eingelesenen Sendungen einer Quelle übernehmen, wenige Sender auf einmal: Bis 0.74.7 lief das ganze Einlesen in einer
     * einzigen Transaktion. So lange (auf dem Stick eine Minute und mehr) konnte niemand sonst schreiben – ein Favorit wurde erst
     * danach gespeichert, und neu geöffnete Seiten blieben leer. Jeder Sender wechselt in einem Schritt vom bisherigen zum neuen
     * Programm; die übrigen behalten ihres, bis ihre Quelle gelesen ist.
     */
    private fun publish(playlistId: Long, storages: Set<String>, links: GuideLinks, found: Set<Long>) {
        for (part in storages.chunked(PUBLISH_CHANNELS)) {
            step()
            db.runInTransaction(Runnable {
                db.programmes().deleteFor(playlistId, part)
                db.programmes().publish(playlistId, part)
            })
        }
        step()
        // In einem Schritt: Jede Änderung an den Sendern lässt die offenen Listen neu laden.
        db.runInTransaction(Runnable {
            for ((channelId, guideId) in links.epgIds) if (channelId in found) db.channels().setEpgId(channelId, guideId)
            // Sender ohne Logo vom Anbieter: das Logo aus dem TV-Guide (statt eines Kästchens mit „HD“).
            for ((channelId, logo) in links.logos) if (channelId in found) db.channels().setLogoIfMissing(channelId, logo)
        })
    }

    /** Eine Quelle ohne Sendung für die offenen Sender: Der bisherige TV-Guide bleibt (siehe [importEpg]). */
    private class NothingInGuide : RuntimeException()

    /** Ergebnis eines Einlesens: genutzte Quellen; [complete] = keine Quelle fiel aus (sonst beim nächsten Mal sicher neu). */
    private class GuideRun(val used: List<String>, val complete: Boolean)

    /**
     * Noten für die gerade eingelesenen, noch nicht übernommenen Zuordnungen (siehe [GuideChoice]). Von Hand zugeordnete Sender
     * bekommen keine: Bei ihnen gibt es nichts zu verbessern.
     */
    private fun judge(playlistId: Long, open: List<EpgChannel>, links: GuideLinks, found: Set<Long>, forced: Set<Long>): Map<Long, GuideChoice.Grade> {
        val now = System.currentTimeMillis()
        val candidates = open.filter { it.id in found && it.id !in forced }
        val sport = candidates.filter { de.ayutv.data.parse.GuidePlausibility.isSportChannel(it.name) }
        val heads = sport.mapNotNull { links.storages[it.id] }.distinct().chunked(500)
            .flatMap { db.programmes().headsFor(-playlistId, it, now, now + GuideChoice.WINDOW_MS) }
            .groupBy({ it.channelEpgId }) { de.ayutv.data.parse.GuidePlausibility.Item(it.title, it.subtitle, it.category, it.start, it.stop) }
        return candidates.associate { c ->
            c.id to GuideChoice.grade(c.name, c.id !in links.misfits, c.id !in links.foreign, heads[links.storages[c.id]].orEmpty(), now)
        }
    }

    private val UHD_GUIDE = Regex("""(?i)(^|[^a-z])(uhd|4k)([^a-z]|$)""")
    private val NUMBERED = Regex("""\d""")
    /** Zahlen, die nur die Technik beschreiben (4K, 2160p, 50 fps, H.265) – keine Sendernummer. */
    private val TECH_NUMBERS = Regex("""(?i)\b(4k|8k|2160p?|3840p?|1080[pi]?|720p?|576[pi]?|\d+\s*fps|h\.?26[45]|x26[45]|5\.1|7\.1)\b|[\u00B2\u00B3\u00B9\u2070-\u209F]+""")

    /**
     * Ein Sender, ein Programm: Die Fassungen eines Senders („Sendername“, „… 4K“, „… (SAT)“, „… RAW“,
     * „Sendername“) bekamen ihr Programm teils aus verschiedenen Quellen (die mit Kennung vom Anbieter, die ohne aus dem
     * freien TV-Guide) – mit anderen Titeln und Zeiten. Jetzt bekommen alle Fassungen das Programm der Fassung mit dem
     * vollständigsten TV-Guide (meisten Sendungen in den nächsten 24 Stunden). Von Hand zugeordnete bleiben, wie sie sind.
     *
     * Bei Sport-Sendern zählt nicht die Menge, sondern die Herkunft ([grades], dann die frühere Quelle [origin]): Steht heute richtig
     * „Sendepause“, gewänne sonst jede Fassung mit einem fremden, vollen Programm.
     */
    private fun unifyVariants(
        playlistId: Long, forced: Set<Long>, manual: Set<Long>, grades: Map<Long, GuideChoice.Grade>, origin: Map<String, Int>,
        analysed: EpgMatcher.Names,
    ): Set<Long> {
        val now = System.currentTimeMillis()
        // Gezählt ohne Platzhalter: Eine Fassung mit lauter „Sendepause“ soll nicht das Programm für alle liefern.
        val counts = db.programmes().realCountsByChannel(playlistId, now, now + 24 * HOUR).associate { it.name to it.count }
        if (counts.isEmpty()) return emptySet()
        val all = db.channels().forEpgNow(playlistId)
        val sporty = all.mapNotNullTo(HashSet()) { c -> c.id.takeIf { de.ayutv.data.parse.GuidePlausibility.isSportChannel(c.name) } }
        val groups = all
            .groupBy { c ->
                // Sport-Sender sind im deutschsprachigen Raum dieselben. Andere gleichnamige zeigen in jedem Land etwas Eigenes.
                de.ayutv.data.parse.ChannelVariants.key(c.name, analysed)?.let { key ->
                    key to if (c.id in sporty) null else analysed[c.name].key.country ?: "de"
                }
            }
        val changed = HashMap<Long, String>()
        for ((group, members) in groups) {
            if (group == null || members.size < 2) continue
            val key = de.ayutv.data.parse.ChannelVariants.core(group.first)
            // Eigene UHD-Sender im TV-Guide („Sendername“ zeigt nur ausgewählte Spiele) behalten ihr Programm.
            // Nur ohne Nummer im Namen; „… 2 4K“ ist dasselbe Programm wie „… 2 HD“.
            fun ownUhd(m: de.ayutv.data.db.EpgChannel) = m.epgId != null && UHD_GUIDE.containsMatchIn(m.epgId!!) &&
                ((counts[m.epgId] ?: 0) > 0 || m.epgId in origin && m.id !in grades) && !NUMBERED.containsMatchIn(m.name.replace(TECH_NUMBERS, " "))
            // Nur Kennungen mit derselben Sendernummer wie die Gruppe („… 3“ bekommt nie das Programm von „… 2“).
            val ids = members.filterNot { ownUhd(it) }.mapNotNull { it.epgId?.takeIf { id -> id.isNotBlank() } }.distinct()
                .filterNot { id -> de.ayutv.data.parse.EpgMatcher.numberConflict(de.ayutv.data.parse.EpgMatcher.analyse(id, isId = true).strong, key) }
            // Von Hand zugeordnet (eine Fassung): Diese Wahl gilt für alle Fassungen des Senders.
            val chosen = members.filter { it.id in manual }.mapNotNull { it.epgId?.takeIf { id -> (counts[id] ?: 0) > 0 } }.distinct().singleOrNull()
            val sport = members.any { it.id in sporty }
            val lead = chosen
                ?: (if (sport) GuideChoice.lead(ids.mapNotNull { id ->
                    // Nur Fassungen, die ihr Programm selbst gefunden haben; was der Strom gezeigt hat, gilt für genau einen Sender.
                    val holders = members.filter { it.epgId == id && it.id !in forced }
                    if (id !in origin || holders.isEmpty()) return@mapNotNull null
                    GuideChoice.Candidate(id, holders.firstNotNullOfOrNull { grades[it.id] }, origin.getValue(id), counts[id] ?: 0)
                }) else null)
                ?: ids.maxByOrNull { counts[it] ?: 0 }?.takeIf { (counts[it] ?: 0) > 0 } ?: continue
            for (m in members) {
                if (m.id in forced || m.epgId == lead || ownUhd(m)) continue
                changed[m.id] = lead
            }
        }
        if (changed.isEmpty()) return emptySet()
        // In einem Schritt: Jede einzelne Änderung ließ die offenen Senderlisten neu laden.
        db.runInTransaction(Runnable { for ((id, lead) in changed) db.channels().setEpgId(id, lead) })
        Log.i(TAG, "TV-Guide: ${changed.size} Fassungen auf das Programm ihres Senders angeglichen")
        return changed.keys
    }

    /**
     * Event-Sender ohne TV-Guide, deren Name das Spiel nennt („NEXT | HSV II VS HANNOVER 96 II | Sun 01 Nov 14:00 CET“):
     * ein Programmeintrag (Sport, live) unter einer eigenen Kennung je Sender. Liefert die versorgten Sender.
     */
    private fun eventProgrammes(playlist: PlaylistEntity, open: List<EpgChannel>, taken: Set<String>): Set<Long> {
        val now = System.currentTimeMillis()
        val found = HashSet<Long>()
        val rows = ArrayList<ProgrammeEntity>()
        val assign = ArrayList<Pair<Long, String>>()
        // Teilen sich mehrere Event-Sender eine Kennung des Anbieters, bekäme jeder alle Spiele: dann eine eigene.
        val shared = open.mapNotNull { it.epgId?.takeIf { id -> id.isNotBlank() } }.groupingBy { it }.eachCount()
        // Fassungen ohne Spiel im Namen („Sendername“) übernehmen das Spiel ihrer Schwester („Sendername“).
        val named = HashMap<String, de.ayutv.data.parse.EventNames.Event>()
        val events = HashMap<Long, de.ayutv.data.parse.EventNames.Event>()
        for (channel in open) {
            val event = de.ayutv.data.parse.EventNames.parse(channel.name, now) ?: continue
            events[channel.id] = event
            de.ayutv.data.parse.EventNames.baseKey(channel.name)?.let { named.putIfAbsent(it, event) }
        }
        if (events.isNotEmpty()) for (channel in open) {
            val event = events[channel.id]
                ?: de.ayutv.data.parse.EventNames.baseKey(channel.name)?.takeIf { !de.ayutv.data.parse.EventNames.isIdle(channel.name) }?.let(named::get)
                ?: continue
            if (event.stop < now) continue
            val own = channel.epgId?.takeIf { it.isNotBlank() && shared[it] == 1 && it !in taken }
            val storage = own ?: "event:${channel.id}"
            rows += ProgrammeEntity(
                playlistId = playlist.id, channelEpgId = storage, start = event.start, stop = event.stop,
                title = event.title, description = null, category = "Sport", flags = de.ayutv.data.db.ProgrammeFlags.LIVE,
            )
            if (own == null) assign += channel.id to storage
            found += channel.id
        }
        if (rows.isNotEmpty()) db.runInTransaction(Runnable {
            db.programmes().insertAll(rows)
            for ((id, storage) in assign) db.channels().setEpgId(id, storage)
        })
        if (found.isNotEmpty()) Log.i(TAG, "Events aus Sendernamen: ${found.size} Sender")
        return found
    }

    /** Ein Sender aus einem der geladenen EPGs (für die Auswahl „Programm zuordnen“). */
    data class GuideChannel(val id: String, val name: String, val source: String)

    /** Alle EPG-Sender, die beim letzten Laden für diese Playlist in den Quellen standen. */
    fun guideChannels(playlistId: Long): List<GuideChannel> = runCatching {
        File(statusDir, "epg-guide-$playlistId.tsv").readSealedLines().mapNotNull { line ->
            val p = line.split('\t')
            if (p.size >= 3) GuideChannel(p[0], p[1], p[2]) else null
        }.distinctBy { it.id to it.name }
    }.getOrDefault(emptyList())

    private fun writeStatus(
        playlistId: Long, channels: List<EpgChannel>, visible: Set<Long>, covered: Set<Long>, counts: List<Pair<String, Int>>,
        idle: Set<Long> = emptySet(),
    ) {
        // Ohne Programm, aber ohne eines haben zu können (Trennzeilen, 24/7-Schleifen, Event-Sender ohne Spiel):
        // nicht als „fehlt“ zählen, sondern getrennt nennen. So steht im Bericht nur, was sich verbessern lässt.
        // Ebenso Sender, die einem TV-Guide-Sender zugeordnet sind, der gerade keine Sendungen hat (nummerierte
        // Sport-Sender außerhalb der Spieltage): Kurzbericht 04.12. – unter den 422 „ohne TV-Guide“ standen solche neben
        // Sendern, die sich wirklich nicht zuordnen ließen, und waren davon nicht zu unterscheiden.
        val visibleChannels = channels.filter { it.id in visible }
        val groups = HashMap<String, de.ayutv.data.parse.EventNames.GroupHints>()
        val reasons = visibleChannels.filter { it.id !in covered }
            .associate { it.id to (de.ayutv.data.parse.EventNames.noGuideReason(it.name, groups.getOrPut(it.groupTitle) { de.ayutv.data.parse.EventNames.GroupHints(it.groupTitle) }) ?: IDLE_GUIDE.takeIf { _ -> it.id in idle }) }
        val shown = visibleChannels.filter { reasons[it.id] == null }
        val excluded = reasons.values.filterNotNull().groupingBy { it }.eachCount()
        val missing = shown.filter { it.id !in covered }.distinctBy { it.groupTitle.trim() to it.name.trim() }
        runCatching {
            statusDir.mkdirs()
            File(statusDir, "epg-$playlistId.txt").writeSealed(buildString {
                append("${shown.count { it.id in covered }}\t${shown.size}\n")
                for ((label, count) in counts) append("S\t${label.replace('\t', ' ')}\t$count\n")
                for ((label, count) in excluded) append("X\t$label\t$count\n")
                for (c in missing.take(MAX_MISSING_LISTED)) append("M\t${c.groupTitle.trim().clean()}\t${c.name.trim().clean()}\t${c.id}\n")
            })
        }
    }

    /**
     * Eine Quelle einlesen. [taken]: Kennungen, unter denen eine frühere Quelle schon Sendungen gespeichert hat;
     * zurück kommen die versorgten Sender ([found]), die hier belegten Kennungen ([used]) und die Zuordnungen ([links]). Die
     * Sendungen liegen danach unter der negativen Nummer der Playlist, wo sie niemand sieht, bis [publish] sie übernimmt.
     */
    private fun importEpgSource(
        playlist: PlaylistEntity,
        source: File,
        open: List<EpgChannel>,
        shift: Long,
        /** So weit zurück (ms) werden vergangene Sendungen behalten. */
        keepBack: Long,
        taken: Set<String>,
        found: MutableSet<Long>,
        used: MutableSet<String>,
        links: GuideLinks,
        /** Von Hand zugeordnete Sender: nur über genau ihre Kennung, nie über den Namen. */
        forced: Set<Long> = emptySet(),
        guideIndex: MutableList<String>? = null,
        sourceLabel: String = "",
        /** Zweiter Durchgang: nur diese EPG-Sender (die mit Sendungen) zuordnen. */
        onlyGuides: Set<String>? = null,
        /** Hier eintragen, wer einem EPG-Sender ohne Sendungen im Zeitraum zugeordnet blieb (null = nicht sammeln). */
        idle: MutableSet<Long>? = null,
        /** Der Name zählt vor der Kennung (siehe [EpgMatcher.match]). */
        nameFirst: Boolean = false,
        /** Sendungen unter der Kennung der Quelle ablegen statt unter der des Senders (die danach die der Quelle bekommt). */
        guideIds: Boolean = false,
        /** Die wievielte Quelle das ist. */
        number: Int = 0,
        /** Zweiter Durchgang: Kennungen, deren Sendungen der erste schon abgelegt hat. */
        stored: Set<String> = emptySet(),
        analysed: EpgMatcher.Names = EpgMatcher.Names(),
    ) {
        val now = System.currentTimeMillis()
        val from = now - keepBack
        val until = now + EPG_DAYS * 24 * HOUR
        val parser = XmltvParser(Xml.newPullParser())

        // EPG-Sender → Kennungen, unter denen seine Sendungen gespeichert werden: die Kennung der Playlist
        // (auch wenn sie anders lautet als im EPG), bei Sendern ohne Kennung die des EPGs.
        val targets = HashMap<String, MutableList<String>>()
        val owner = HashMap<String, String>()
        val channelsOf = HashMap<String, MutableList<Long>>()
        val assign = ArrayList<Pair<Long, String>>()
        fun ownId(channel: EpgChannel) = channel.epgId?.takeIf { it.isNotBlank() && (!guideIds || channel.id in forced) }
        fun link(guideId: String, channel: EpgChannel) {
            // Genau die gespeicherte Kennung des Senders: Unter ihr sucht die Oberfläche die Sendungen.
            val own = ownId(channel)
            // Teilen sich Sender verschiedener EPG-Sender eine Kennung des Anbieters (Kurzbericht 12.12.: „Sendername“ 1–10
            // mit derselben): Wer nicht zu ihrem ersten EPG-Sender gehört, bekommt die Kennung seines eigenen – sonst
            // zeigten alle das Programm des ersten.
            val shared = own != null && owner[own].let { it != null && it != guideId }
            val plain = if (shared) guideId else own ?: guideId
            // Dieselbe Kennung führte schon eine frühere Quelle (andere Sendungen): daneben ablegen.
            val storage = if (guideIds && plain in taken && channel.id !in forced) "$guideId@$number" else plain
            if (guideIds && storage in stored) {
                assign += channel.id to storage
                links.storages[channel.id] = storage
                found += channel.id
                return
            }
            if (storage in taken || storage in stored) return
            // Eine Kennung gehört genau einem EPG-Sender, sonst mischten sich zwei Programme.
            val current = owner.getOrPut(storage) { guideId.also { targets.getOrPut(it) { ArrayList(1) } += storage } }
            if (own == null || shared) {
                if (current != guideId) return
                assign += channel.id to storage
            }
            channelsOf.getOrPut(storage) { ArrayList(1) } += channel.id
            links.storages[channel.id] = storage
        }
        // <channel> steht in XMLTV vor den Programmen: Beim ersten Programm sind alle Namen bekannt.
        var prepared = false
        // Welchem EPG-Sender jeder Sender zugeordnet wurde, und welche EPG-Sender im Zeitraum Sendungen haben.
        val matchedGuide = HashMap<Long, String>()
        val withProgrammes = HashSet<String>()
        // Zeitversatz-Sender ohne eigenes Programm („Sendername“, „Sendername“): das Programm des Hauptsenders,
        // verschoben. EPG-Sender → (Kennung, unter der gespeichert wird; Versatz in ms).
        val shiftedTargets = HashMap<String, MutableList<Pair<String, Long>>>()
        // Nur für Sendungen eines EPG-Senders ohne eigenen Eintrag: Alle anderen sind oben schon zugeordnet, auch die, bei denen der
        // Name mehr zählte als die Kennung.
        val byLowerId = open.filter { !it.epgId.isNullOrBlank() }.groupBy { it.epgId!!.trim().lowercase() }
        val unknown = HashSet<String>()
        fun storageFor(id: String): List<String>? {
            if (!prepared) {
                prepared = true
                val matcher = EpgMatcher(names = analysed)
                for ((guideId, names) in parser.channels) {
                    if (onlyGuides != null && guideId !in onlyGuides) continue
                    matcher.addGuideChannel(guideId, names)
                    guideIndex?.add("${guideId.clean()}\t${(names.firstOrNull() ?: guideId).clean()}\t${sourceLabel.clean()}")
                }
                // Alle Sender gegen alle Namen der Quelle: auf dem Stick das längste Stück Rechnen am ganzen TV-Guide.
                if (!matcher.isEmpty) for ((at, original) in open.withIndex()) {
                    if (at % 25 == 0) step()
                    // Kennung des Anbieters mit falscher Sendernummer („… 3“ mit der von „… 2“): nicht
                    // unter ihr speichern (sonst teilten sich zwei Sender ein Programm), sondern wie ohne Kennung zuordnen.
                    val wrongId = original.id !in forced &&
                        (matcher.idConflicts(original.epgId, original.name) || matcher.idNumberDiffers(original.epgId, original.name))
                    if (wrongId) Log.i(TAG, "Kennung „${original.epgId}“ hat eine andere Nummer als „${original.name}“ – Zuordnung nach Namen")
                    val channel = if (wrongId) original.copy(epgId = null) else original
                    // Von Hand zugeordnet: genau dieser EPG-Sender, auch mit anderer Nummer als im Namen (Abgleich mit dem
                    // Strom: „… 3“ zeigt laut Sender das Programm von „… 5“). Nach dem Namen fände er nur „… 3“ und bliebe leer.
                    val pinned = if (channel.id in forced) matcher.known(channel.epgId) else null
                    val guideId = pinned ?: matcher.match(channel.epgId, channel.name, nameFirst)
                    if (guideId == null) {
                        val (hours, base) = EpgMatcher.timeShift(channel.name) ?: continue
                        if (channel.id in forced) continue
                        val baseId = matcher.match(null, base) ?: continue
                        val storage = ownId(channel) ?: "$baseId+${hours}h"
                        if (storage in taken || storage in stored || storage in owner) continue
                        shiftedTargets.getOrPut(baseId) { ArrayList(1) } += storage to hours * HOUR
                        channelsOf.getOrPut(storage) { ArrayList(1) } += channel.id
                        if (ownId(channel) == null) assign += channel.id to storage
                        links.storages[channel.id] = storage
                        matchedGuide[channel.id] = baseId
                        continue
                    }
                    if (channel.id in forced && guideId != pinned) continue
                    matchedGuide[channel.id] = guideId
                    link(guideId, channel)
                    links.misfits -= channel.id
                    links.foreign -= channel.id
                    if (channel.id in forced) continue
                    if (matcher.foreign(guideId, channel.name)) links.foreign += channel.id
                    if (!channel.epgId.isNullOrBlank() && !matcher.fitsName(guideId, channel.name)) {
                        Log.i(TAG, "Kennung „${channel.epgId}“ passt nicht zu „${channel.name}“ (EPG-Sender $guideId)")
                        links.misfits += channel.id
                    }
                }
            }
            targets[id]?.let { return it }
            if (id in unknown) return null
            if (onlyGuides != null) return null.also { unknown += id }
            // Programme eines Senders ohne <channel>-Eintrag: nur über die Kennung.
            if (id !in parser.channels) byLowerId[id.lowercase()]?.forEach { if (it.id !in matchedGuide) link(id, it) }
            return targets[id] ?: null.also { unknown += id }
        }

        val batch = ArrayList<ProgrammeEntity>(BATCH)
        var count = 0
        var seen = 0
        reading(source) { input ->
            parser.parse(
                input,
                wanted = { id, start, stop ->
                    // Auch die vielen Sendungen fremder Sender, die nur überlesen werden.
                    if (++seen % STEP_ITEMS == 0) step()
                    val inRange = stop + shift > from && start + shift < until
                    if (inRange) withProgrammes += id
                    // Zuerst zuordnen (auch für die Zeitversatz-Sender, deren Sendungen außerhalb des Zeitraums liegen können).
                    val own = storageFor(id)
                    (inRange && own != null) ||
                        shiftedTargets[id]?.any { (_, offset) -> stop + shift + offset > from && start + shift + offset < until } == true
                },
            ) { p ->
                fun emit(storage: String, offset: Long) {
                    batch += ProgrammeEntity(
                        playlistId = -playlist.id,
                        channelEpgId = storage,
                        start = p.start + shift + offset,
                        stop = p.stop + shift + offset,
                        title = p.title,
                        description = p.description,
                        category = p.category,
                        subtitle = p.subtitle,
                        icon = p.icon,
                        flags = p.flags,
                    )
                    channelsOf[storage]?.let(found::addAll)
                    used += storage
                }
                if (p.stop + shift > from && p.start + shift < until) {
                    for (storage in storageFor(p.channelId).orEmpty()) emit(storage, 0L)
                }
                shiftedTargets[p.channelId]?.forEach { (storage, offset) ->
                    if (p.stop + shift + offset > from && p.start + shift + offset < until) emit(storage, offset)
                }
                if (batch.size >= BATCH) {
                    step()
                    count += batch.size
                    db.programmes().insertAll(batch.drain())
                    if (count % 10_000 < BATCH) tell(playlist.id, SyncState.Running("${playlist.name}: TV-Guide, $count Sendungen …"))
                }
            }
        }
        if (parser.skipped > 0) Log.w(TAG, "TV-Guide ${sourceLabel.ifEmpty { "des Anbieters" }}: ${parser.skipped} kaputte Stellen übersprungen")
        db.programmes().insertAll(batch)
        links.epgIds += assign
        for ((channelId, guideId) in matchedGuide) parser.channelIcons[guideId]?.let { links.logos += channelId to it }
        // Einem leeren EPG-Eintrag zugeordnet (z. B. „Sendername“ ohne Sendungen neben „Sendername“ mit
        // Programm): noch einmal nur unter den Einträgen mit Sendungen suchen.
        if (onlyGuides == null) {
            val retry = open.filter { it.id !in found && it.id !in forced && matchedGuide[it.id]?.let { g -> g !in withProgrammes } == true }
            if (retry.isNotEmpty() && withProgrammes.isNotEmpty()) {
                importEpgSource(
                    playlist, source, retry, shift, keepBack, taken, found, used, links, forced, null, sourceLabel,
                    onlyGuides = withProgrammes.toHashSet(), nameFirst = nameFirst, guideIds = guideIds, number = number, stored = used.toHashSet(), analysed = analysed,
                )
            }
        }
        // Auch danach ohne Sendungen, aber einem EPG-Sender zugeordnet, der im Zeitraum keine hat.
        idle?.let { set -> for ((channelId, guideId) in matchedGuide) if (channelId !in found && guideId !in withProgrammes) set += channelId }
    }

    private fun <T> ArrayList<T>.drain(): List<T> = toList().also { clear() }

    private class NoRoom : IOException("Speicher des Geräts fast voll – Laden abgebrochen")

    /** Der Server antwortet, gibt die Datei aber nicht her. */
    private class Refused(val code: Int, url: String) : IOException("HTTP $code beim Laden von ${url.substringBefore('?')}" + (if (de.ayutv.player.dna.engine.VpnRefusal.code("HTTP $code", url) != null) de.ayutv.data.net.AppProxy.restHint else "")) {
        val gone get() = code == 404 || code == 410
    }

    /**
     * Lädt eine Adresse vollständig in eine Datei (bis zu 3 Versuche mit Pause; ohne [insist] nicht noch einmal, wenn der Server
     * ablehnt: Freie Dienste erlauben nur wenige Abrufe am Tag). So bricht ein kurzer
     * Netzaussetzer nicht den ganzen Import ab, und die Datenbank-Transaktion hält keine Verbindung offen.
     * Lokale Pfade werden direkt verwendet.
     */
    private fun fetch(url: String, name: String, progress: String? = null, attempts: Int = 3, limitMinutes: Long = 0, insist: Boolean = true, public: Boolean = false): File {
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return File(url.removePrefix("file://"))
        importDir.mkdirs()
        val target = File(importDir, name)
        var wait = 2_000L
        var patience = DOWNLOAD_PATIENCE_MS
        repeat(attempts) { attempt ->
            stopIfCancelled()
            // Die Liste des Anbieters enthält in jeder Zeile die Zugangsdaten: nur verschlüsselt auf den Speicher, mit einem Schlüssel,
            // den es allein im Arbeitsspeicher gibt (je Versuch ein neuer). Freie Programmdaten aus dem Internet sind öffentlich.
            val seal = if (public) null else de.ayutv.data.security.StreamSeal()
            if (seal == null) sealed.remove(target.path) else sealed[target.path] = seal
            try {
                val call = importHttp.newCall(Request.Builder().url(url).build())
                if (limitMinutes > 0) call.timeout().timeout(limitMinutes, TimeUnit.MINUTES)
                call.execute().use { response ->
                    if (!response.isSuccessful) throw Refused(response.code, url)
                    target.outputStream().use { out ->
                        val input = response.body.byteStream().upTo()
                        val buffer = ByteArray(64 * 1024)
                        var total = 0L
                        var shown = 0L
                        var checked = 0L
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            seal?.apply(buffer, 0, n, total)
                            out.write(buffer, 0, n)
                            total += n
                            // Auch Herunterladen kostet Rechenzeit (entschlüsseln, verschlüsseln, schreiben). Nur kurz warten: Bekommt der Server
                            // lange nichts los, legt er auf.
                            if (total - checked >= DOWNLOAD_STEP) {
                                checked = total
                                stopIfCancelled()
                                if (importDir.usableSpace < AnswerLimit.KEEP_FREE) throw NoRoom()
                                if (patience > 0 && !firstChannels && !someoneWaits) patience -= UserFirst.giveWay(minOf(patience, DOWNLOAD_PAUSE_MS)) { stopIfCancelled() }
                            }
                            // Fortschritt zeigen: Große Listen brauchen Minuten, so sieht man, dass es weitergeht.
                            if (progress != null && total - shown >= 1_000_000) {
                                shown = total
                                importing?.let { tell(it, SyncState.Running("$progress … ${"%.1f".format(java.util.Locale.GERMANY, total / 1e6)} MB")) }
                            }
                        }
                    }
                }
                return target
            } catch (e: IOException) {
                if (importJob?.isActive == false || attempt == attempts - 1) target.delete()
                stopIfCancelled()
                // Beim nächsten Versuch wäre sie genauso groß.
                val hopeless = e is AnswerLimit.TooLarge || e is NoRoom
                if (hopeless) target.delete()
                if (hopeless || attempt == attempts - 1 || !insist && e is Refused && e.code in 400..499) throw e
                // Kurz schlafen, nicht am Stück: Ein Abbruch soll gleich gelten.
                repeat((wait / 100).toInt()) { Thread.sleep(100); stopIfCancelled() }
                wait *= 3
            }
        }
        throw IOException("Download fehlgeschlagen")
    }

    /** Lädt die nächste freie Quelle, während die jetzige eingelesen wird. */
    private val ahead = de.ayutv.data.LoadAhead(abort = importCalls::cancelAll) { url ->
        Process.setThreadPriority(IMPORT_PRIORITY)
        fetchCached(url, PUBLIC_MAX_AGE)
    }

    /** Liegt die freie Quelle [url] schon in einer Fassung von heute bereit? */
    private fun isFresh(url: String) = File(publicDir, EpgSources.cacheName(url)).let { it.length() > 0 && System.currentTimeMillis() - it.lastModified() < PUBLIC_MAX_AGE }

    /** Freie Quelle aus dem Zwischenspeicher, wenn jünger als [maxAge], sonst neu laden (alte Datei bleibt bei Fehlern). */
    private fun fetchCached(url: String, maxAge: Long): File {
        publicDir.mkdirs()
        // Reste der früheren Quellen Dienst und Sender (bis 0.45.2) wegräumen.
        for (old in listOf(Hid.s("KQ8mSDoidi61JCMbKEkxeG83rw=="), "dyn-guide.xml")) File(publicDir, old).takeIf { it.exists() }?.delete()
        val target = File(publicDir, de.ayutv.data.parse.EpgSources.cacheName(url))
        if (target.length() > 0 && System.currentTimeMillis() - target.lastModified() < maxAge) return target
        val downloaded = try {
            fetch(url, "public-" + target.name, insist = false, public = true)
        } catch (e: IOException) {
            if (target.length() > 0) return target
            throw e
        }
        if (!downloaded.renameTo(target)) {
            downloaded.copyTo(target, overwrite = true)
            downloaded.delete()
        }
        return target
    }

    /** Heruntergeladene Zwischendateien wieder löschen (eigene Dateien des Nutzers bleiben). */
    private fun discard(file: File) {
        if (file.parentFile == importDir) {
            sealed.remove(file.path)
            file.delete()
        }
    }

    /** Inhalt einer Datei, wie er vom Server kam. */
    private fun rawFile(file: File): InputStream = file.inputStream().let { sealed[file.path]?.open(it) ?: it }

    /** Öffnet eine Datei und entpackt sie, wenn sie gepackt ist. */
    private fun openFile(file: File): InputStream = rawFile(file).unpacked()

    private inline fun <T> reading(file: File, block: (InputStream) -> T): T = withinMemory { openFile(file).use(block) }

    companion object {
        /** Filme und Serien: höchstens so viele Minuten je Datei (die Sender stehen dann längst bereit). */
        private const val LIBRARY_LIMIT_MIN = 8L
        private const val TAG = "PlaylistRepository"
        private const val IMPORT_PRIORITY = Process.THREAD_PRIORITY_BACKGROUND + Process.THREAD_PRIORITY_MORE_FAVORABLE
        private const val BATCH = 1000
        /** So viele Filme oder Serien je Schreibvorgang (höchstens 999: Grenze von SQLite für eine Abfrage). */
        private const val SHELF_STEP = 500
        /** So viele Einträge auf einmal löschen: in kleineren Schritten schriebe die Datenbank ein Mehrfaches. */
        private const val CLEAR_STEP = 2_000
        /** So oft beim Lesen nachsehen, ob jemand die App bedient (siehe [step]). */
        private const val STEP_ITEMS = 250
        /** Beim Herunterladen: alle so viele Bytes nachsehen, je Pause höchstens so lange warten, je Datei zusammen höchstens so lange. */
        private const val DOWNLOAD_STEP = 512 * 1024L
        private const val DOWNLOAD_PAUSE_MS = 5_000L
        private const val DOWNLOAD_PATIENCE_MS = 30_000L
        /** Bis zu so viele neue und geänderte Einträge einer Liste bleiben bis zum Schreiben im Speicher (rund 10 MB). */
        private const val READY_MAX = 20_000
        /** So viele Sender wechseln in einem Schritt zum neuen TV-Guide (siehe [publish]). */
        private const val PUBLISH_CHANNELS = 25
        private const val HOUR = 3_600_000L
        private const val EPG_DAYS = 7L
        private const val MAX_ARCHIVE_DAYS = 7
        private const val CONTENT_MAX_AGE = 12 * HOUR
        private const val EPG_MAX_AGE = 8 * HOUR
        private const val PUBLIC_MAX_AGE = 20 * HOUR
        private const val MAX_MISSING_LISTED = 20_000
        /** Grund im Bericht: zugeordnet, aber der TV-Guide-Sender hat im Zeitraum keine Sendungen. */
        private const val IDLE_GUIDE = "im TV-Guide, gerade ohne Sendungen"
        private fun String.clean() = replace('\t', ' ').replace('\n', ' ')
        /** Erhöhen, wenn sich die Senderzuordnung verbessert: Dann wird nach dem Update neu zugeordnet. */
        private const val EPG_MATCH_VERSION = "13"
        /** Trennt die Adressen der zuletzt genutzten TV-Guide-Quellen im Gedächtnis des Abgleichs. */
        private const val USED_SEPARATOR = "\u001f"
    }
}
