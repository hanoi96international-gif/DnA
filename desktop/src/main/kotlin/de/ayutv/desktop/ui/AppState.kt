package de.ayutv.desktop.ui

import de.ayutv.data.security.writeSealed
import de.ayutv.data.security.readSealed
import de.ayutv.desktop.data.display
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import de.ayutv.data.Languages
import de.ayutv.data.net.AppProxy
import de.ayutv.data.net.ProviderTls
import de.ayutv.player.dna.engine.SenderCheck
import de.ayutv.player.dna.engine.VpnRefusal
import de.ayutv.data.parse.XtreamEpisode
import de.ayutv.data.repo.Translator
import de.ayutv.data.translate.DeepLTranslator
import de.ayutv.data.translate.DeepLUsage
import de.ayutv.desktop.data.BackupImport
import de.ayutv.desktop.data.Channel
import de.ayutv.desktop.data.numberOf
import de.ayutv.desktop.data.liveLanguage
import de.ayutv.desktop.data.openSubtitles
import de.ayutv.desktop.data.GroupRef
import de.ayutv.desktop.data.Network
import de.ayutv.desktop.data.Series
import de.ayutv.desktop.data.Store
import de.ayutv.desktop.data.SubtitleTranslation
import de.ayutv.desktop.data.Sync
import de.ayutv.desktop.data.TimingMark
import de.ayutv.desktop.data.VpnSwitch
import de.ayutv.desktop.data.withEncryption
import de.ayutv.desktop.input.RemoteInput
import de.ayutv.desktop.player.BufferProfile
import de.ayutv.desktop.player.SubtitleFiles
import de.ayutv.desktop.player.Subtitles
import de.ayutv.desktop.player.TrackAlign
import de.ayutv.desktop.player.VideoPlayer
import de.ayutv.desktop.remote.PhoneRemote
import de.ayutv.desktop.translate.DeepLUsageFile
import de.ayutv.desktop.translate.FilmMemory
import de.ayutv.desktop.translate.LiveTranslation
import de.ayutv.desktop.translate.PcOcr
import de.ayutv.desktop.translate.PcTranslator
import de.ayutv.player.SpeechSync
import de.ayutv.player.SubtitleTiming
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class Screen(val label: String, val icon: String) {
    HOME("Start", NavIcons.HOME),
    LIVE("Live TV", NavIcons.LIST),
    GUIDE("TV-Guide", NavIcons.DATE),
    SPORT("Sport", NavIcons.THUMB),
    MOVIES("Filme", NavIcons.PLAY),
    SERIES("Serien", NavIcons.STAR),
    SEARCH("Suche", NavIcons.SEARCH),
    APPS("Apps", NavIcons.EXIT),
    SETTINGS("Einstellungen", NavIcons.GEAR),
}

/** Was gerade läuft. */
sealed interface Playback {
    val title: String

    /** Live-Sender; [list] ist die Liste, in der gezappt wird. */
    data class Live(val channel: Channel, val list: List<Channel>) : Playback {
        override val title get() = channel.name
    }

    /** Film oder Folge. [key] merkt den Wiedergabestand. */
    data class Vod(
        val key: String,
        override val title: String,
        val url: String,
        val startMs: Long = 0,
        val series: Series? = null,
        val episodes: List<Pair<XtreamEpisode, String>> = emptyList(),
        val episodeId: String? = null,
        /** Aus dem Archiv (Catch-up): kein Wiedergabestand, „Live“ springt zum Sender zurück. */
        val archive: Channel? = null,
    ) : Playback
}

/** Film oder Folge; null bei Sendern und bei Sendungen aus ihrem Archiv (gleiche Spuren, keine Dateien im Internet). */
val Playback.film: Playback.Vod? get() = (this as? Playback.Vod)?.takeIf { it.archive == null }

/** Zustand der ganzen App (eine Instanz je Fenster). */
class AppState(val store: Store, val sync: Sync, val scope: CoroutineScope, val input: RemoteInput = RemoteInput()) {
    val player = VideoPlayer(de.ayutv.desktop.player.PlayerOptions.engine(store.user.value)).also { p ->
        p.audioDelayMs = store.user.value.audioDelayMs
        p.equalizerBands = de.ayutv.desktop.player.PlayerOptions.equalizer(store.user.value)
    }
    val backup = BackupImport(store)
    val subtitles = Subtitles(sync.http, java.io.File(store.dir, "subtitles"))
    val remote = PhoneRemote(
        store, input,
        onPlay = { key -> store.channel(key)?.let { play(Playback.Live(it, store.allVisible())) } },
        onText = { text, submit -> receiveText(text, submit) },
    )

    /** Text, den die Suche übernehmen soll (vom Handy, wenn gerade kein Feld ausgewählt war). */
    var phoneSearch by mutableStateOf<String?>(null)
    /** Tabelle auf der Sport-Seite (Kürzel der Liga), null = die Spiele. */
    var sportLeague by mutableStateOf<String?>(null)
    /** Einstellungen: gewählter Bereich und aufgeklappter Abschnitt, damit es nach dem Schauen dort weitergeht. */
    var settingsPage by mutableStateOf(SettingsPage.PLAYLISTS)
    var settingsGroup by mutableStateOf<String?>(null)
    /** Ab welcher Zeile die Einstellungen aufgehen (für den Foto-Rundgang). */
    internal var settingsStart = 0
    /** Das Fenster: Vollbild, Größe, Monitor. null in Tests ohne Fenster. */
    var window: de.ayutv.desktop.WindowControl? = null

    /**
     * Text von der Handy-Fernbedienung: ins ausgewählte Feld; ist keins ausgewählt und läuft nichts, in die Suche.
     * Beim Fernsehen bleibt das Bild (das Handy zeigt dann nur passende Sender).
     */
    private fun receiveText(text: String, submit: Boolean) {
        val target = TextTarget.current
        if (target != null) {
            target.set(text)
            if (submit) target.submit()
            return
        }
        if (playing != null || multiview != null) return
        screen = Screen.SEARCH
        phoneSearch = text
    }
    var remoteAddress by mutableStateOf<String?>(null); private set
    val updater = de.ayutv.desktop.update.Updater(sync.http)
    val fireTv = de.ayutv.desktop.data.FireTvLink(store, sync.http)
    val deviceSync = de.ayutv.desktop.data.DeviceSync(store)
    val recorder = de.ayutv.desktop.player.Recorder()
    val channelCheck = de.ayutv.desktop.player.ChannelCheck(store) { sync.userAgent }
    /** Zuletzt etwas abgespielt (der Sender-Check wartet danach 5 Minuten). */
    @Volatile private var lastPlaybackAt = System.currentTimeMillis()
    val encryptionSource = de.ayutv.desktop.data.EncryptionSource(store, { sync.userAgent }, { maxOf(lastPlaybackAt, Pointing.usedAt) }) {
        // Eine Taste genügt: Wer blättert, startet vielleicht gleich einen Sender, und dann muss die Verbindung frei sein.
        playing != null || multiview != null || castTarget != null || channelCheck.running || VpnSwitch.blocking.value || System.currentTimeMillis() - Pointing.usedAt < 1_000 ||
            store.user.value.recordings.any { it.state == de.ayutv.desktop.data.Recording.RUNNING }
    }
    /** Sucht für Videos, die lesbar ankommen, von selbst einen ganz verschlüsselten Weg. */
    private val encryption = de.ayutv.data.net.EncryptionSearch(encryptionSource) { de.ayutv.desktop.Log.info(it) }
    /** Ergebnis des letzten Abgleichs mit dem Fire TV (für die Einstellungen). */
    var deviceSyncStatus by mutableStateOf<String?>(null); private set

    /** Der Sender-Check läuft gerade, von Hand gestartet (Einstellungen). */
    var checkingChannels by mutableStateOf(false); private set

    fun checkChannelsNow() {
        if (checkingChannels || channelCheck.running) return toast("Der Sender-Check läuft schon")
        if (playing != null) return toast("Erst die Wiedergabe beenden")
        checkingChannels = true
        scope.launch {
            toast("Sender-Check läuft im Hintergrund")
            runCatching { channelCheck.run { playing == null && !VpnSwitch.blocking.value } }.onFailure { de.ayutv.desktop.Log.warn("Sender-Check", it) }
            checkingChannels = false
            toast("Sender-Check fertig")
        }
    }

    /** Zugang zu OpenSubtitles prüfen (Einstellungen). */
    suspend fun checkOpenSubtitles(): String = withContext(Dispatchers.IO) {
        val user = store.user.value
        de.ayutv.data.setup.OpenSubtitlesCheck(sync.http, updater.currentVersion).run(user.openSubtitlesKey, user.openSubtitlesUser, user.openSubtitlesPassword)
            .let { (if (it.ok) "✓ " else "✗ ") + it.text }
    }

    suspend fun checkDeepL(): String {
        val usage = DeepLTranslator(sync.http, store.user.value.deeplKey.trim(), null, deeplBase).usage()
        return "✓ DeepL: Schlüssel gültig, %,d von %,d Zeichen in diesem Monat verbraucht".format(java.util.Locale.GERMANY, usage.used, usage.limit)
    }

    /** Einen Satz auf dem PC übersetzen und die Zeit messen (das Laden des Modells zählt nicht mit). */
    suspend fun testTranslator(): String {
        val target = store.user.value.subtitleLanguage.ifBlank { "de" }
        val language = if (target == "en" || !pcTranslator.supports(target)) "de" else target
        val sentence = "Where have you been? I was waiting for you all night."
        try {
            pcTranslator.translate(listOf(sentence), language, "en")
            val started = System.nanoTime()
            val text = pcTranslator.translate(listOf("$sentence "), language, "en").first()
            return "✓ „$text“ (${(System.nanoTime() - started) / 1_000_000} ms für eine Zeile)"
        } finally {
            pcTranslator.release()
        }
    }

    /** Aufräumen von Hand; liefert, was es gebracht hat. */
    suspend fun cleanStorage(): String = withContext(Dispatchers.IO) {
        updater.tidy()
        val freed = de.ayutv.desktop.data.StorageCleaner.clean(store.dir)
        if (freed < 500_000) "nichts zu löschen, alles wird noch gebraucht" else "${de.ayutv.desktop.data.StorageCleaner.format(freed)} freigegeben"
    }

    /** Handy-Fernbedienung ein-/ausschalten (Windows fragt beim ersten Mal nach der Firewall-Freigabe). */
    fun setPhoneRemote(on: Boolean) {
        runCatching { if (on) remote.start() else remote.stop() }
            .onFailure { toast("Fernbedienung lässt sich nicht starten: ${it.message}") }
        store.updateUser { it.copy(phoneRemote = on && remote.running) }
        remoteAddress = remote.address()
    }

    var screen by mutableStateOf(if (store.playlists.value.isEmpty()) Screen.SETTINGS else Screen.HOME)
    var playing by mutableStateOf<Playback?>(null); private set
    /** Geöffnete Serie (Folgenansicht), auch aus der Suche heraus. */
    var openSeries by mutableStateOf<Series?>(null)
    var message by mutableStateOf<String?>(null); private set
    private var messageJob: Job? = null
    /** Live TV: zuletzt gewählte Gruppe und Sender (nach dem Schauen geht es dort weiter). */
    var liveGroup: GroupRef? = null
    var liveFocus: String? = null
    /** Erinnerung, die gerade fällig ist (Dialog „Umschalten?“). */
    var dueReminder by mutableStateOf<de.ayutv.desktop.data.Reminder?>(null)
    private val shownReminders = HashSet<String>()
    /** Profilauswahl zeigen (beim Start, wenn es mehrere Profile gibt, und aus der Navigation). */
    var choosingProfile by mutableStateOf(store.profiles.value.size > 1)

    /** Zu einem anderen Profil wechseln (Wiedergabe endet, Startseite). false = falsche PIN. */
    fun switchProfile(id: Long, pin: String = ""): Boolean {
        if (id == store.profile.value) { choosingProfile = false; return true }
        if (playing != null) stopPlayback()
        if (!store.switchProfile(id, pin)) return false
        liveGroup = null
        liveFocus = null
        openSeries = null
        applyBuffer()
        applyProxy()
        screen = Screen.HOME
        choosingProfile = false
        toast("Profil: ${store.currentProfile().name}")
        return true
    }

    /** Länderauswahl anbieten (nach dem ersten Laden). */
    var askCountries by mutableStateOf(false)

    /** Zurück-Aktionen, die neueste zuerst (Dialog, Unterseite, Player). */
    private val backStack = mutableStateListOf<() -> Boolean>()

    /** Spielplan und Stände (OpenLigaDB). */
    val liveScores = de.ayutv.data.sport.LiveScores(sync.http)
    /** Vereinswappen für die Anzeigetafel (gemerkt in crests.tsv). */
    val crests = de.ayutv.data.sport.Crests(sync.http, java.io.File(store.dir, "crests.tsv"))

    init {
        if (store.user.value.phoneRemote) setPhoneRemote(true)
        applyBuffer()
        DeepLUsage.init(DeepLUsageFile(java.io.File(store.dir, "deepl.json")))
        // Spielplan für die Partie im TV-Guide und in der Vorschau, wenn der TV-Guide nur „Live: 2. BL“ nennt.
        de.ayutv.data.sport.MatchHints.install(liveScores)
        scope.launch {
            while (true) {
                // Laufende Sport-Sendungen: welche Ligen gebraucht werden, dann Spielpläne laden und alle gemeinsam
                // zuordnen (per Ausschluss über alle Sender) – auch ohne Besuch im Sport-Bereich steht die Partie.
                val shows = runCatching {
                    withContext(Dispatchers.Default) {
                        de.ayutv.desktop.data.SportEvents.of(store.listedChannels(), store.guide.value, store.user.value.favorites.toSet(), hours = 3)
                    }.map { e -> e.programme.let { de.ayutv.data.sport.LiveScores.Show(it.title, it.subtitle, it.description, it.start, it.stop, e.pairing) } }
                }.getOrDefault(emptyList())
                liveScores.want(shows.map { de.ayutv.data.sport.LiveScores.leagueOf(it.title + " " + it.subtitle.orEmpty()) })
                runCatching { de.ayutv.data.sport.MatchHints.update(liveScores.current()) }
                runCatching { de.ayutv.data.sport.MatchHints.learn(shows) }
                delay(if (de.ayutv.data.sport.MatchHints.matches.isEmpty()) 60_000L else 10 * 60_000L)
            }
        }
        // Updates: kurz nach dem Start bei GitHub nachsehen, danach jede halbe Stunde (siehe Updater.check).
        scope.launch {
            delay(20_000)
            var announced = ""
            while (true) {
                updater.check()?.takeIf { it.version != announced }?.let {
                    announced = it.version
                    toast("Update auf ${it.version} verfügbar: Einstellungen → Netz & Daten")
                }
                delay(10 * 60_000L)
            }
        }
        // Sender-Check in der Ruhezeit (nichts läuft seit 5 Minuten), höchstens alle 12 Stunden.
        scope.launch {
            delay(5 * 60_000L)
            while (true) {
                fun idle() = playing == null && !VpnSwitch.blocking.value && System.currentTimeMillis() - lastPlaybackAt > 5 * 60_000L &&
                    store.user.value.recordings.none { it.state == de.ayutv.desktop.data.Recording.RUNNING }
                if (store.user.value.channelCheck && idle() && System.currentTimeMillis() - channelCheck.lastRun > de.ayutv.desktop.player.ChannelCheck.EVERY_MS) {
                    runCatching { channelCheck.run(::idle) }.onFailure { de.ayutv.desktop.Log.warn("Sender-Check", it) }
                }
                delay(5 * 60_000L)
            }
        }
        scope.launch {
            // Erst müssen die Playlists geladen sein.
            delay(15_000)
            encryption.run()
        }
        scope.launch(Dispatchers.IO) { updater.tidy(); runCatching { de.ayutv.desktop.data.StorageCleaner.clean(store.dir) } }
        // VPN auf dem PC: Fällt es aus, geht nichts mehr hinaus; ist es wieder da, gleich nachholen, was in der Zeit nicht ging.
        scope.launch {
            while (true) {
                val event = withContext(Dispatchers.IO) {
                    // Offene Verbindungen liefen noch über den bisherigen Weg.
                    VpnSwitch.look().also { if (it != VpnSwitch.Event.NONE) Network.http.connectionPool.evictAll() }
                }
                if (event == VpnSwitch.Event.BACK) launch { refresh() }
                delay(1_000)
            }
        }
        // Abgleich mit dem Fire TV alle 30 Minuten (wenn eingeschaltet).
        scope.launch {
            delay(30_000)
            while (true) {
                val u = store.user.value
                if (u.autoSync && fireTv.ready) syncDevices(quiet = true)
                delay(30 * 60_000L)
            }
        }
        // Erinnerungen: kurz vor Beginn fragen; Spiele gefolgter Vereine alle 30 Minuten einplanen.
        scope.launch {
            var lastTeams = 0L
            while (true) {
                val now = System.currentTimeMillis()
                if (now - lastTeams > 30 * 60_000L) {
                    lastTeams = now
                    planReminders(now)
                }
                val due = store.user.value.reminders.firstOrNull { r ->
                    r.start - REMINDER_AHEAD_MS <= now && now < r.start + 10 * 60_000L && "${r.channelKey}@${r.start}" !in shownReminders
                }
                if (due != null && dueReminder == null) {
                    shownReminders += "${due.channelKey}@${due.start}"
                    dueReminder = due
                    runCatching { input.window?.toFront() }
                }
                runCatching { withContext(Dispatchers.IO) { runRecordings(now) } }.onFailure { de.ayutv.desktop.Log.warn("Aufnahmen", it) }
                // Vorbei: aufräumen.
                val old = store.user.value.reminders.filter { now > it.start + 30 * 60_000L }
                if (old.isNotEmpty()) store.updateUser { it.copy(reminders = it.reminders - old.toSet()) }
                delay(15_000)
            }
        }
        // Wie auf dem Fire TV: Playlists alle 12 Stunden, TV-Guide alle 8 Stunden nachladen, auch wenn DnA-TV läuft.
        scope.launch {
            delay(1_500)
            while (true) {
                refresh()
                delay(REFRESH_CHECK_MS)
            }
        }
    }

    private val refreshing = kotlinx.coroutines.sync.Mutex()

    /** Fällige Playlists und den TV-Guide nachladen. Ohne das verlangte VPN erst, wenn es wieder läuft. */
    private suspend fun refresh() {
        if (!refreshing.tryLock()) return
        try {
            if (withContext(Dispatchers.IO) { AppProxy.gateClosed }) return
            val first = store.playlists.value.any { it.enabled && it.lastSync == 0L }
            val problems = runCatching { sync.refreshDue() }.getOrElse { listOf(de.ayutv.data.net.NetError.tell(it)) }
            applyProxy()
            if (problems.isNotEmpty()) {
                problems.forEach { de.ayutv.desktop.Log.warn("Aktualisieren: $it") }
                toast("Aktualisieren: ${problems.first()}")
            }
            if (first && !store.user.value.countriesAsked && store.countries().size > 1) askCountries = true
        } finally {
            refreshing.unlock()
        }
    }

    /**
     * Klick auf „Aktiv“ einer Playlist. Wieder eingeschaltet, holt sie gleich, was ihr fehlt. Bis 0.80.5 kamen die Sender einer nie geladenen erst nach bis
     * zu 15 Minuten und ihr Programm nach bis zu 8 Stunden.
     */
    fun switchPlaylist(id: Long) {
        if (!store.togglePlaylist(id)) return
        scope.launch {
            // Ohne das verlangte VPN lädt sie mit allem anderen, sobald es wieder läuft.
            if (withContext(Dispatchers.IO) { AppProxy.gateClosed }) return@launch
            runCatching { sync.switchedOn(id) }.onFailure { toast(de.ayutv.data.net.NetError.tell(it)) }
            applyProxy()
        }
    }

    private var guideJob: Job? = null

    /** TV-Guide nach einem Wechsel der Quelle neu laden, sobald eine Weile nichts mehr umgeschaltet wurde. */
    fun reloadGuideSoon() {
        guideJob?.cancel()
        guideJob = scope.launch {
            delay(2_500)
            guideJob = null
            launch { runCatching { sync.syncGuide() }.onFailure { toast("TV-Guide: ${de.ayutv.data.net.NetError.tell(it)}") } }
        }
    }

    /** Dieses Mal ohne VPN weitermachen (Hinweis auf jeder Seite). */
    fun withoutVpn() {
        VpnSwitch.waive()
        toast("Weiter ohne VPN, bis es wieder läuft oder DnA-TV neu startet")
    }

    /** Proxy geändert (Einstellungen, Sicherung) oder neue Sender geladen: Wege neu festlegen. */
    fun applyProxy() = Network.apply(store)

    /** Pufferprofil aus den Einstellungen an den Player geben. */
    fun applyBuffer() {
        player.networkCacheMs = BufferProfile.of(store.user.value.bufferProfile).cacheMs
        player.hdrMode = store.user.value.hdrMode
        player.videoLayout = store.user.value.videoLayout
    }

    /** Einstellung ändern und sofort übernehmen (die DNA Engine braucht dafür nie einen Neustart). */
    fun updateSettings(transform: (de.ayutv.desktop.data.UserData) -> de.ayutv.desktop.data.UserData) {
        store.updateUser(transform)
        val user = store.user.value
        applySync()
        player.equalizerBands = de.ayutv.desktop.player.PlayerOptions.equalizer(user)
        if (!user.matchFrameRate) scope.launch(Dispatchers.IO) { de.ayutv.desktop.player.DisplayRate.restore() }
        player.reconfigure(de.ayutv.desktop.player.PlayerOptions.engine(user))
    }

    /** Ton-Bild-Abgleich nur für den laufenden Sender bzw. Film (ms, positiv = Ton später); kommt zu dem für alle dazu. */
    val sourceSyncMs: Long get() = playing?.let { store.user.value.sourceSync[syncKey(it)] } ?: 0

    fun setSourceSync(ms: Long) {
        val key = syncKey(playing ?: return)
        val value = ms.coerceIn(-1_000, 1_000)
        store.updateUser { user ->
            // Höchstens 500 merken, die ältesten fallen heraus.
            user.copy(sourceSync = ((user.sourceSync - key).entries.toList().takeLast(499).associate { it.key to it.value }).let { if (value == 0L) it else it + (key to value) })
        }
        applySync()
    }

    /** Serien: Alle Folgen kommen aus derselben Quelle und sind gleich versetzt. */
    private fun syncKey(playback: Playback): String = (playback as? Playback.Vod)?.series?.key ?: keyOf(playback)

    private fun applySync() { player.audioDelayMs = store.user.value.audioDelayMs + sourceSyncMs }

    fun toast(text: String) {
        message = text
        messageJob?.cancel()
        messageJob = scope.launch {
            delay(4_000)
            message = null
        }
    }

    // ---------------------------------------------------------------- Schlaf-Timer

    /** Zeitpunkt, an dem die Wiedergabe endet (0 = aus). */
    var sleepAt by mutableStateOf(0L); private set
    /** Im TV-Modus danach auch den PC in den Energiesparmodus legen. */
    var sleepPc by mutableStateOf(false); private set
    private var sleepJob: Job? = null

    /** Schlaf-Timer: um [at] anhalten (0 = aus); mit [pc] danach den PC schlafen legen. Eine Minute vorher kommt ein Hinweis. */
    fun setSleepTimer(at: Long, pc: Boolean = false) {
        sleepJob?.cancel()
        sleepJob = null
        sleepAt = at.coerceAtLeast(0)
        sleepPc = pc && at > 0
        if (at <= 0) {
            toast("Schlaf-Timer aus")
            return
        }
        toast("Schlaf-Timer: Ende um ${clockText(at)}" + if (sleepPc) ", danach schläft der PC" else "")
        sleepJob = scope.launch {
            var warned = false
            while (true) {
                val left = sleepAt - System.currentTimeMillis()
                if (left <= 0) break
                if (!warned && left <= 60_000) {
                    warned = true
                    toast("Schlaf-Timer: noch 1 Minute (☰ → Schlaf-Timer zum Verlängern)")
                }
                delay(minOf(left, 5_000))
            }
            val pcToo = sleepPc
            sleepAt = 0
            sleepPc = false
            sleepJob = null
            // Alles aus: auch Multiview und der Fernseher, auf den gerade übertragen wird.
            multiview?.let { closeMultiview(null) }
            stopPreview()
            stopCast(resumeHere = false)
            stopPlayback()
            if (pcToo) de.ayutv.desktop.TvMode.sleep()
        }
    }

    // ---------------------------------------------------------------- Wiedergabe

    /** Vorher geschauter Sender (◀ bzw. „Letzter Sender“ springt zurück). */
    var previousChannel by mutableStateOf<Channel?>(null); private set
    /** Was der Player gerade versucht (Neu verbinden, Ausweichen); null = nichts. */
    var playerStatus by mutableStateOf<String?>(null); private set
    /** „Durchgehend“ sperrt den Sender oder Film, mit „An“ liefe er – verschlüsselt bis hierhin („VPN-Server“ oder „Proxy“). Wie auf dem Fire TV. */
    var encryptOffer by mutableStateOf<String?>(null); private set

    /** Angebot angenommen: „Nur verschlüsselt“ auf „An“ stellen und gleich abspielen. */
    fun acceptEncryptOffer() {
        val end = encryptOffer ?: return
        encryptOffer = null
        store.updateUser { it.withEncryption(de.ayutv.data.net.OnlyEncrypted.ON) }
        applyProxy()
        triedVariants.clear()
        restartPlayback()
        toast("„Nur verschlüsselt“ steht jetzt auf „An“: bis zum $end verschlüsselt")
    }

    /** Der Anbieter lehnt den VPN-Server ab (HTTP-Code), und die Proxys ruhen: Der Player bietet an, sie zu benutzen. Wie auf dem Fire TV. */
    var proxyOffer by mutableStateOf<Int?>(null); private set

    /** Angebot angenommen: „Proxys ohne Verschlüsselung“ auf „Benutzen“ stellen. Mit „Durchgehend“ gälte das nicht, deshalb dann auch „An“. */
    fun acceptProxyOffer() {
        proxyOffer ?: return
        proxyOffer = null
        store.updateUser {
            it.copy(proxy = it.proxy.copy(evenOpen = true)).let { u -> if (ProviderTls.throughout) u.withEncryption(de.ayutv.data.net.OnlyEncrypted.ON) else u }
        }
        applyProxy()
        triedVariants.clear()
        restartPlayback()
        toast("Läuft jetzt über ${VpnRefusal.proxies("deinen Proxy", "deine Proxys")}. Zurückstellen: Einstellungen → Netz & Daten → Proxy")
    }

    /** Fassungen, die für den laufenden Sender schon versucht wurden. */
    private var triedVariants = mutableSetOf<String>()
    /** Der selbst gewählte Sender: Läuft auch keine andere Fassung, geht es nach einer Pause wieder mit ihm los. */
    private var chosen: Playback.Live? = null
    /** So oft fing es nach einer Pause schon von vorn an ([de.ayutv.player.LiveRetry]). */
    private var slowRetries = 0
    /** Welche Sender wirklich gestört sind, zeigt sich erst, wenn gleich danach ein anderer läuft. */
    private val failedChannels = de.ayutv.player.FailedChannels()
    /** Sender und Filme, für die seit dem Start schon ein Zuschauer auf einen verschlüsselten Weg wartete. */
    private val searchedEncrypted = HashSet<String>()
    private var watchdog: Job? = null

    fun play(playback: Playback) {
        // Vorschau und Multiview vorher beenden: Viele Konten erlauben nur eine Verbindung gleichzeitig.
        stopPreview()
        multiview?.let { closeMultiview(null) }
        stopAligning()
        // Aus einem Film heraus umgeschaltet (Erinnerung, andere Folge): dessen Stand merken.
        if (playing?.let(::keyOf) != keyOf(playback)) savePosition()
        val before = (playing as? Playback.Live)?.channel
        // Ton nur abgreifen, wenn Untertitel ausgerichtet werden sollen (sonst gibt VLC den Ton selbst aus).
        player.tapAudio = false
        playerStatus = null
        liveDelayMs = 0
        pausedAt = 0
        if (playback is Playback.Live) {
            if (before != null && before.key != playback.channel.key) previousChannel = before
            triedVariants = mutableSetOf(playback.channel.key)
            chosen = playback
            slowRetries = 0
        }
        lastPlaybackAt = System.currentTimeMillis()
        (playing as? Playback.Live)?.let { previous ->
            player.streamInfo()?.let { info -> if (info.height > 0) de.ayutv.data.parse.ChannelQuality.recordPlayback(previous.channel.key, info.height, info.startupMs) ; de.ayutv.data.parse.ChannelQuality.recordBitrate(previous.channel.key, info.inputKbps) }
        }
        if (playing?.let(::keyOf) != keyOf(playback)) {
            stopTranslating()
            loadedSubtitles.clear()
            shownSubtitle = null
            subtitleCues = emptyList()
            subtitleDelayMs = 0
            subtitleVariant = 0
            autoSubtitlesFor = null
        }
        playing = playback
        applySync()
        // Läuft es auf einem Fernseher: den neuen Sender bzw. Film direkt dorthin, Windows spielt nicht mit
        // (viele Konten erlauben nur eine Verbindung).
        castTarget?.let { tv ->
            watchdog?.cancel()
            player.stop()
            sendToTv(tv, playback, switching = true)
            return
        }
        start(playback)
        watch(playback)
        matchFrameRate(keyOf(playback))
    }

    // ---------------------------------------------------------------- Auf Fernseher abspielen (LG/DLNA, Fire TV)

    val tvCast = de.ayutv.desktop.remote.TvCast(sync.http, fireTv)
    /** Fernseher, auf dem gerade gespielt wird; Windows ist dann die Fernbedienung. */
    var castTarget by mutableStateOf<de.ayutv.desktop.remote.CastTarget?>(null); private set
    /** Gefundene Fernseher (Auswahl offen); null = keine Auswahl. */
    var castChoices by mutableStateOf<List<de.ayutv.desktop.remote.CastTarget>?>(null)
    /** Was gerade passiert („Suche …“, „Schalte um auf …“). */
    var castStatus by mutableStateOf<String?>(null); private set
    var castVolume by mutableStateOf<Int?>(null); private set
    private var castRelay: de.ayutv.data.net.DlnaRelay? = null
    private var castJob: Job? = null
    /** Stelle im Film, an der ihn der Fernseher übernommen hat. */
    private var castStartMs = 0L

    private fun tvId(target: de.ayutv.desktop.remote.CastTarget) = when (target) {
        is de.ayutv.desktop.remote.CastTarget.Dlna -> "dlna:${target.renderer.host}|${target.renderer.name}"
        is de.ayutv.desktop.remote.CastTarget.FireTv -> "firetv"
    }

    /**
     * Fernseher suchen. Ist der zuletzt benutzte dabei, gleich dorthin (ohne Auswahl); mit [choose] immer zur Auswahl
     * („Anderer Fernseher“).
     */
    fun openCastPicker(choose: Boolean = false) {
        toast("Suche Fernseher im Netz …")
        scope.launch {
            val user = store.user.value
            val found = tvCast.discover()
            val last = found.firstOrNull { tvId(it) == user.lastCastTv }
            if (!choose && last != null) {
                castTo(last)
                return@launch
            }
            if (found.isEmpty()) {
                toast("Kein Fernseher gefunden. LG: eingeschaltet, gleiches Netz, Einstellungen → Allgemein → Geräte → Teilen von Medien an. " +
                    "Fire TV: unter Einstellungen → Netz & Daten → Abgleich mit dem Fire TV Adresse und PIN eintragen.")
            } else castChoices = found
        }
    }

    fun castTo(target: de.ayutv.desktop.remote.CastTarget) {
        castChoices = null
        val playback = playing ?: return
        if (target is de.ayutv.desktop.remote.CastTarget.Dlna) ProviderTls.castStopped?.let { return toast(it) }
        // Wechsel auf einen anderen Fernseher: den bisherigen (DLNA) anhalten, ohne zurück auf den PC.
        castTarget?.takeIf { it != target }?.let { old ->
            if (old is de.ayutv.desktop.remote.CastTarget.Dlna) scope.launch { runCatching { de.ayutv.data.net.DlnaCast.stop(sync.http, old.renderer) } }
            castTarget = null
        }
        sendToTv(target, playback, switching = false)
    }

    private fun sendToTv(target: de.ayutv.desktop.remote.CastTarget, playback: Playback, switching: Boolean) {
        castJob?.cancel()
        castStatus = if (switching) "Schalte um auf ${playback.title} …" else "Starte auf ${target.name} …"
        castJob = scope.launch {
            castRelay?.close()
            castRelay = null
            val live = playback is Playback.Live
            val url = when (playback) {
                is Playback.Live -> playback.channel.url
                is Playback.Vod -> playback.url
            }
            // Umgeschaltet: Der Player am PC steht noch beim vorigen Film, dessen Stelle gilt hier nicht.
            val position = if (playback !is Playback.Vod) 0L else if (switching) playback.startMs else player.positionMs.coerceAtLeast(playback.startMs)
            castStartMs = position
            if (!switching) {
                savePosition()
                watchdog?.cancel()
                player.stop()
            }
            val error = when (target) {
                is de.ayutv.desktop.remote.CastTarget.FireTv -> tvCast.playOnFireTv(
                    live, url, playback.title, keyOf(playback), position, sync.userAgent,
                )
                is de.ayutv.desktop.remote.CastTarget.Dlna -> castDlna(target.renderer, url, playback.title, live)
            }
            if (error != null) {
                if (switching) {
                    // Beim Umschalten bleibt Windows die Fernbedienung: einfach einen anderen Sender wählen.
                    castStatus = "${playback.title}: $error"
                } else {
                    castStatus = null
                    toast("${target.name}: $error")
                    start(playback, atMs = position)
                    watch(playback)
                }
                return@launch
            }
            castTarget = target
            if (store.user.value.lastCastTv != tvId(target)) store.updateUser { it.copy(lastCastTv = tvId(target)) }
            castStatus = when {
                target is de.ayutv.desktop.remote.CastTarget.FireTv -> "läuft auf dem Fire TV"
                else -> "über diesen PC weitergeleitet – DnA-TV offen lassen"
            }
            if (!switching) toast("📺 Läuft auf ${target.name}")
        }
    }

    /**
     * DLNA (LG & Co.): immer über diesen PC, unverändert weitergeleitet. Selbst abholen darf der Fernseher nicht: Dafür bräuchte er die
     * Adresse des Anbieters samt Zugangsdaten, und er verbände sich an Proxy und VPN vorbei. Liefert null bei Erfolg.
     */
    private suspend fun castDlna(renderer: de.ayutv.data.net.DlnaCast.Renderer, source: String, title: String, live: Boolean): String? {
        val http = sync.http
        runCatching { de.ayutv.data.net.DlnaCast.stop(http, renderer) }
        val local = withContext(Dispatchers.IO) { de.ayutv.data.net.DlnaCast.localAddressFor(renderer.host) }
            ?: return "PC ist nicht im selben Netz wie ${renderer.name}"
        val relay = runCatching { de.ayutv.data.net.DlnaRelay(http, source, sync.userAgent, live, local) }.getOrElse {
            return "Weiterleiten nicht möglich (${it.message})"
        }
        castStatus = "Leite über diesen PC zu ${renderer.name} weiter …"
        val relayError = de.ayutv.data.net.DlnaCast.play(http, renderer, relay.url, title, live, relay.mime)
        val result = if (relayError == null) de.ayutv.data.net.DlnaCast.awaitPlaying(http, renderer, 18_000) else null
        if (result == de.ayutv.data.net.DlnaCast.Playback.PLAYING ||
            (result == de.ayutv.data.net.DlnaCast.Playback.UNKNOWN && relay.bytes.get() > 0)
        ) {
            castRelay = relay
            return null
        }
        relay.close()
        runCatching { de.ayutv.data.net.DlnaCast.stop(http, renderer) }
        return relayError ?: relay.lastError?.let { "Weiterleiten: $it" } ?: "${renderer.name} spielt den Stream nicht ab"
    }

    /** Zurück auf den PC: Fernseher anhalten (DLNA) und hier weiterschauen. */
    fun stopCast(resumeHere: Boolean = true) {
        val target = castTarget ?: return
        castJob?.cancel()
        castTarget = null
        castStatus = null
        castVolume = null
        val relay = castRelay
        castRelay = null
        relay?.close()
        scope.launch {
            // Fire TV mit DnA-TV läuft weiter (wie vom Handy); ein DLNA-Fernseher hält an, damit die Verbindung frei wird.
            if (target is de.ayutv.desktop.remote.CastTarget.Dlna) runCatching { de.ayutv.data.net.DlnaCast.stop(sync.http, target.renderer) }
            // Filme dort, wo der PC sie abgegeben hat (früher begannen sie wieder am Anfang).
            if (resumeHere) playing?.let { p ->
                start(p, atMs = castStartMs)
                watch(p)
            }
        }
    }

    fun castVolumeStep(delta: Int) {
        val target = castTarget as? de.ayutv.desktop.remote.CastTarget.Dlna ?: return
        scope.launch { de.ayutv.data.net.DlnaCast.changeVolume(sync.http, target.renderer, delta)?.let { castVolume = it } }
    }

    fun castPlayPause() {
        val target = castTarget as? de.ayutv.desktop.remote.CastTarget.Dlna ?: return
        scope.launch {
            val state = de.ayutv.data.net.DlnaCast.state(sync.http, target.renderer)?.uppercase()
            if (state == "PLAYING") de.ayutv.data.net.DlnaCast.pause(sync.http, target.renderer) else de.ayutv.data.net.DlnaCast.resume(sync.http, target.renderer)
        }
    }

    private fun keyOf(p: Playback) = when (p) {
        is Playback.Live -> p.channel.key
        is Playback.Vod -> p.key
    }

    private var rateJob: Job? = null

    /**
     * Bildwiederholrate des Bildschirms an das Video anpassen (Einstellung, wie auf dem Fire TV): bekannte Rate vom
     * letzten Mal gleich beim Laden, sonst sobald VLC sie kennt; je Sender bzw. Film gemerkt.
     */
    private fun matchFrameRate(key: String) {
        rateJob?.cancel()
        val user = store.user.value
        if (!user.matchFrameRate || !de.ayutv.desktop.player.DisplayRate.supported) return
        rateJob = scope.launch {
            user.frameRates[key]?.let { known ->
                withContext(Dispatchers.IO) { de.ayutv.desktop.player.DisplayRate.match(known) }?.let { toast("Bildschirm auf $it Hz") }
            }
            repeat(30) {
                delay(500)
                val fps = player.streamInfo()?.fps ?: 0.0
                if (fps <= 0) return@repeat
                withContext(Dispatchers.IO) { de.ayutv.desktop.player.DisplayRate.match(fps) }?.let { toast("Bildschirm auf $it Hz") }
                if (store.user.value.frameRates[key] != fps) store.updateUser { u ->
                    val rates = u.frameRates - key + (key to fps)
                    u.copy(frameRates = if (rates.size > 3_000) rates.entries.drop(rates.size - 3_000).associate { it.key to it.value } else rates)
                }
                return@launch
            }
        }
    }

    // ---------------------------------------------------------------- Multiview und Vorschau

    /** Multiview offen (bis zu vier Sender gleichzeitig); null = nicht. */
    var multiview by mutableStateOf<Multiview?>(null); private set

    /** Multiview aus dem laufenden Sender öffnen: der kommt ins erste Feld (mit Ton). */
    fun openMultiview() {
        val live = playing as? Playback.Live ?: return
        stopPlayback()
        val mv = Multiview(live.list)
        multiview = mv
        setTile(0, live.channel)
    }

    fun setTile(index: Int, channel: Channel) {
        val mv = multiview ?: return
        val tile = mv.tiles[index]
        val p = tile.player ?: VideoPlayer(alone = false).also { created ->
            created.networkCacheMs = BufferProfile.of(store.user.value.bufferProfile).cacheMs
            created.hdrMode = store.user.value.hdrMode
            created.videoLayout = store.user.value.videoLayout
            tile.player = created
        }
        p.muted = mv.audio != index
        tile.channel = channel
        p.play(sync.liveUrl(channel), sync.userAgent, 0)
        lastPlaybackAt = System.currentTimeMillis()
        watchTile(tile, p, channel)
    }

    /** Läuft ein Feld nicht an oder bricht es ab: andere Fassung, danach in Abständen wieder die gewählte. Bis 0.80.5 blieb es einfach stehen. */
    private fun watchTile(tile: MultiTile, p: VideoPlayer, channel: Channel) {
        tile.watch?.cancel()
        tile.watch = scope.launch {
            val tried = mutableSetOf(channel.key)
            var slow = 0
            while (true) {
                delay(1_000)
                if (p.error == null) {
                    if (p.hasFrame) slow = 0
                    continue
                }
                // Daran ändert ein neuer Versuch nichts.
                if (p.error == de.ayutv.player.dna.engine.LiveStart.FULL || ProviderTls.blocked(p.error) != null) break
                val next = store.alternatives(channel).firstOrNull { it.key !in tried }
                if (next == null) {
                    delay((de.ayutv.player.LiveRetry.waitSeconds(slow++, 2_001) ?: break) * 1_000L)
                    tried.retainAll(setOf(channel.key))
                } else tried += next.key
                p.play(sync.liveUrl(next ?: channel), sync.userAgent, 0)
            }
        }
    }

    fun clearTile(index: Int) {
        val mv = multiview ?: return
        val tile = mv.tiles[index]
        tile.watch?.cancel()
        tile.player?.stop()
        tile.channel = null
        if (mv.audio == index) mv.tiles.indexOfFirst { it.channel != null }.takeIf { it >= 0 }?.let { setMultiviewAudio(it) }
    }

    fun zapTile(index: Int, step: Int) {
        val mv = multiview ?: return
        val from = mv.tiles[index].channel ?: return
        val list = mv.list.takeIf { it.size > 1 } ?: return
        val at = list.indexOfFirst { it.key == from.key }.coerceAtLeast(0)
        setTile(index, list[(at + step).mod(list.size)])
    }

    /** Ton zu Feld [index]; die anderen stumm. */
    fun setMultiviewAudio(index: Int) {
        val mv = multiview ?: return
        if (mv.tiles[index].channel == null) return
        mv.audio = index
        mv.tiles.forEachIndexed { i, t -> t.player?.muted = i != index }
    }

    /** Multiview schließen; mit [fullscreen] diesen Sender danach groß weiterschauen. */
    fun closeMultiview(fullscreen: Channel?) {
        val mv = multiview ?: return
        multiview = null
        mv.tiles.forEach { it.watch?.cancel() }
        // Erst alle Verbindungen schließen (Kontolimit), dann die Player im Hintergrund freigeben.
        mv.tiles.forEach { it.player?.stop() }
        scope.launch(kotlinx.coroutines.Dispatchers.IO) { mv.tiles.forEach { t -> t.player?.let { p -> runCatching { p.release() } } } }
        if (fullscreen != null) play(Playback.Live(fullscreen, mv.list))
    }

    /** Mini-Vorschau in der Senderliste (stumm, kleiner Puffer); erst bei Bedarf angelegt. */
    var preview by mutableStateOf<VideoPlayer?>(null); private set
    var previewKey by mutableStateOf<String?>(null); private set

    fun showPreview(channel: Channel?) {
        if (channel == null || playing != null || multiview != null || !store.user.value.livePreview) return stopPreview()
        // Eine Aufnahme braucht die Verbindung: Bei Konten mit nur einer risse die Vorschau sie ab.
        if (recorder.busy) return stopPreview()
        if (previewKey == channel.key) return
        val p = preview ?: VideoPlayer(aside = true).also { created ->
            created.muted = true
            created.networkCacheMs = 1_200
            created.videoLayout = store.user.value.videoLayout
            preview = created
        }
        previewKey = channel.key
        p.play(sync.liveUrl(channel), sync.userAgent, 0)
    }

    fun stopPreview() {
        if (previewKey == null) return
        previewKey = null
        preview?.stop()
    }

    /** Laufende Wiedergabe neu starten (z. B. nach Wechsel der Videoausgabe), Filme an derselben Stelle. */
    fun restartPlayback() {
        val current = playing ?: return
        start(current, atMs = (current as? Playback.Vod)?.let { player.positionMs })
        watch(current)
    }

    /** Was der Player am PC zuletzt geladen hat (beim Übertragen auf einen Fernseher bleibt er dort stehen). */
    private var playerKey: String? = null

    private fun start(playback: Playback, atMs: Long? = null) {
        playerKey = keyOf(playback)
        encryptOffer = null
        proxyOffer = null
        when (playback) {
            is Playback.Live -> {
                store.rememberWatched(playback.channel.key)
                // Neu verbunden heißt wieder live, nicht mehr zeitversetzt.
                liveDelayMs = 0
                pausedAt = 0
                player.play(sync.liveUrl(playback.channel), sync.userAgent, 0)
            }
            is Playback.Vod -> player.play(playback.url, sync.userAgent, atMs ?: playback.startMs, live = false)
        }
    }

    /**
     * Watchdog wie auf dem Fire TV: Fehler oder stehendes Bild (Dauer-Puffern) → neu verbinden, bis zu drei Mal mit
     * wachsender Pause; danach bei Live-TV auf die nächste Fassung desselben Senders ausweichen („Sendername“ → „Sendername“).
     */
    private fun watch(playback: Playback) {
        accompany(playback)
        watchdog?.cancel()
        watchdog = scope.launch {
            var attempts = 0
            var healthySince = System.currentTimeMillis()
            while (playing === playback) {
                delay(1_000)
                if (playing !== playback) break
                val now = System.currentTimeMillis()
                val live = playback as? Playback.Live
                val start = if (live == null) null else player.liveStart?.takeIf { !it.started }
                // Radiosender haben kein Bild: die zählen nicht als eingefroren, solange der Ton läuft.
                val stalled = !player.paused && now - player.lastFrameAt > (if (start != null) START_STALL_MS else STALL_MS) && !(player.playing && !player.hasVideo)
                val failed = player.error != null
                // Statt des Senders kam ein Ersatzfilm, der Leser holt ihn gerade neu: Von vorn anzufangen hielte das nur auf.
                if (!failed && live != null && SenderCheck.waiting(sync.liveUrl(live.channel))) {
                    healthySince = now
                    val busy = SenderCheck.busyMs(sync.liveUrl(live.channel)) > BUSY_NOTE_MS
                    if (busy) playerStatus = BUSY else if (playerStatus == BUSY) playerStatus = null
                    continue
                }
                if (playerStatus == BUSY) playerStatus = null
                val trouble = start?.trouble
                if (!failed && !stalled && trouble != null) playerStatus = "${trouble.text} – neuer Versuch läuft …"
                // Der Anbieter hat für diesen Sender wirklich nur ein stehendes Bild: Eine andere Fassung ist besser, wenn es eine gibt.
                val standing = !failed && live != null && SenderCheck.stands(sync.liveUrl(live.channel)) &&
                    store.alternatives(live.channel).any { it.key !in triedVariants }
                if (standing) attempts = MAX_RETRIES
                if (!failed && !stalled && !standing) {
                    if (player.playing && now - healthySince > HEALTHY_MS) attempts = 0
                    if (player.playing && now - player.lastFrameAt < 1_000) {
                        playerStatus = null
                        slowRetries = 0
                        live?.let { l -> failedChannels.works(l.channel.key, now).forEach { de.ayutv.data.parse.ChannelQuality.recordFailure(it) } }
                    }
                    continue
                }
                healthySince = now
                // Am Sender oder Film ist nichts: Es fehlt nur das VPN. Warten, dann an derselben Stelle weiter.
                if (withContext(Dispatchers.IO) { needsVpn(playback) }) {
                    val at = (playback as? Playback.Vod)?.let { player.positionMs }
                    playerStatus = VpnSwitch.PROBLEM + " Es geht dann von selbst weiter."
                    while (playing === playback && withContext(Dispatchers.IO) { AppProxy.gateClosed }) delay(1_000)
                    if (playing !== playback) break
                    playerStatus = "VPN läuft wieder – verbinde neu …"
                    attempts = 0
                    healthySince = System.currentTimeMillis()
                    start(playback, atMs = at)
                    continue
                }
                de.ayutv.desktop.Log.warn("Watchdog: ${playback.title}: ${player.error ?: "Bild steht"} (Versuch ${attempts + 1})")
                // Der Anbieter lässt die Adresse des VPN-Servers nicht zu: Neu verbinden ändert daran nichts, die Proxys schon.
                val source = if (playback is Playback.Vod) playback.url else live?.let { sync.liveUrl(it.channel) }
                val refused = if (player.hasFrame) null else VpnRefusal.code(player.error, source)
                if (refused != null && VpnRefusal.certain(player.error, source, if (attempts >= 1) MAX_RETRIES else 1)) {
                    playerStatus = null
                    player.stopWithError(VpnRefusal.reason(refused))
                    proxyOffer = refused
                    break
                }
                // „Nur verschlüsselt“ sperrt ihn, und dabei bleibt es: Einmal neu verbinden genügt, vielleicht schickt der Anbieter dann zu einem
                // Server, der HTTPS kann.
                val blocked = ProviderTls.blocked(player.error)?.takeIf(ProviderTls::blockedForGood)
                if (blocked != null && live != null) {
                    val before = sync.liveUrl(live.channel)
                    ProviderTls.noHls(live.channel.url)
                    if (sync.liveUrl(live.channel) != before) {
                        start(playback)
                        continue
                    }
                }
                // Zweimal kein Bild: Vielleicht gibt es den Sender nicht als HLS. Dann der nächste Versuch wie in der Playlist.
                if (!player.hasFrame && attempts == 1) live?.let { ProviderTls.noHls(it.channel.url) }
                // Schon der Anbieter war nicht zu erreichen: An der Fassung liegt es nicht, und nur eine von einem anderen Server kann helfen.
                val way = trouble?.way == true
                // Der Leser hat es selbst schon mehrmals versucht: nicht noch dreimal dasselbe von vorn, sondern gleich eine andere Fassung.
                val inVain = live != null && blocked == null && (player.gaveUp || start != null)
                if (!inVain && attempts < if (blocked == null) MAX_RETRIES else 1) {
                    attempts++
                    playerStatus = (if (failed) "Stream unterbrochen" else "Bild steht") + " – verbinde neu ($attempts/$MAX_RETRIES) …"
                    delay(500L shl (attempts - 1))
                    if (playing !== playback) break
                    start(playback, atMs = (playback as? Playback.Vod)?.let { player.positionMs })
                    continue
                }
                // Kommt von diesem Anbieter ohnehin nichts ganz verschlüsselt, hilft auch keine andere Fassung.
                val next = live?.takeIf { blocked == null || !ProviderTls.hopeless(it.channel.url) }?.let { l ->
                    val host = AppProxy.hostOf(l.channel.url)
                    store.alternatives(l.channel).firstOrNull { it.key !in triedVariants && (!way || AppProxy.hostOf(it.url) != host) }
                }
                if (blocked == null && !way) live?.let { failedChannels.failed(it.channel.key, now) }
                if (live != null && next != null) {
                    de.ayutv.desktop.Log.info("Ausweichen: ${live.channel.name} → ${next.name}")
                    triedVariants.add(next.key)
                    playerStatus = "Weiche aus auf „${next.name}“ …"
                    // In der Liste bleibt der ursprüngliche Sender stehen (Zappen geht von dort weiter).
                    val switched = Playback.Live(next, live.list.map { if (it.key == live.channel.key) next else it }.distinctBy { it.key })
                    playing = switched
                    start(switched)
                    watch(switched)
                    return@launch
                }
                val url = if (playback is Playback.Vod) playback.url else live?.channel?.url
                if (blocked != null && url != null && searchedEncrypted.add(url)) {
                    playerStatus = "Suche einen verschlüsselten Weg …"
                    val way = encryption.now(url) { playing !== playback }
                    if (playing !== playback) {
                        searchedEncrypted -= url
                        break
                    }
                    if (way) {
                        attempts = 0
                        healthySince = System.currentTimeMillis()
                        start(playback, atMs = (playback as? Playback.Vod)?.let { player.positionMs })
                        continue
                    }
                }
                // Live-Sender fallen oft nur ein paar Minuten aus: in größeren Abständen von selbst weiter, statt aufzugeben. Wie auf dem Fire TV.
                val wait = if (live == null || blocked != null) null else de.ayutv.player.LiveRetry.waitSeconds(slowRetries, if (inVain) 2_001 else 2_000)
                if (wait != null) {
                    val reason = (if (inVain) trouble?.text ?: player.error else null) ?: "Der Sender liefert kein Bild"
                    de.ayutv.desktop.Log.warn("${playback.title}: $reason, neuer Versuch in $wait s")
                    player.stopWithError(reason)
                    playerStatus = "$reason – neuer Versuch in $wait s (↑/↓ anderer Sender)"
                    slowRetries++
                    delay(wait * 1_000L)
                    if (playing !== playback) break
                    val again = chosen ?: live ?: break
                    triedVariants = mutableSetOf(again.channel.key)
                    playerStatus = "$reason – neuer Versuch läuft …"
                    playing = again
                    start(again)
                    watch(again)
                    return@launch
                }
                playerStatus = null
                if (blocked != null) encryptOffer = url?.let(ProviderTls::wouldPlayOn)
                if (player.error == null) player.stopWithError("Der Stream liefert kein Bild. Später noch einmal versuchen oder einen anderen Sender wählen." + if (blocked == null) de.ayutv.data.net.AppProxy.restHint else "")
                break
            }
        }
    }

    private var companion: Job? = null
    /** Ergebnis des Abgleichs von TV-Guide und Sender (für die Stream-Info), leer = noch keins. */
    var guideCheckNote by mutableStateOf(""); private set

    /** Neben der Wiedergabe her: Untertitel, die von selbst angehen, und der Abgleich des TV-Guides mit dem Sender. */
    private fun accompany(playback: Playback) {
        companion?.cancel()
        guideCheckNote = ""
        companion = scope.launch {
            var title: String? = null
            var since = 0L
            var checked = false
            while (playing === playback) {
                delay(1_000)
                if (playing !== playback) break
                if (castTarget != null || !player.playing) continue
                autoSubtitles(playback)
                // Zeitversetzt nennt der Strom die Sendung von vorhin.
                val event = player.streamNow
                if (playback !is Playback.Live || event == null || liveDelayMs > 0) continue
                if (event.title != title) {
                    title = event.title
                    since = System.currentTimeMillis()
                    checked = false
                }
                // Erst wenn der Sender eine Weile läuft: beim schnellen Durchzappen nichts tun.
                if (checked || System.currentTimeMillis() - since < GUIDE_CHECK_DELAY_MS) continue
                checked = true
                val outcome = withContext(Dispatchers.Default) { runCatching { store.checkGuide(playback.channel, event.title, event.startMs) } }
                    .onFailure { de.ayutv.desktop.Log.warn("TV-Guide-Abgleich: $it") }.getOrNull() ?: continue
                if (playing !== playback) break
                guideCheckNote = outcome.note
                de.ayutv.desktop.Log.info("TV-Guide-Abgleich ${playback.channel.name}: ${outcome.note}")
                if (outcome.moves.isNotEmpty()) toast("TV-Guide angepasst – laut Sender läuft „${event.title}“")
            }
        }
    }

    /** Sender oder Film, bei dem die Untertitel schon von selbst angingen oder von Hand gewählt wurden (je Wiedergabe einmal). */
    private var autoSubtitlesFor: String? = null

    /**
     * Einstellung „Untertitel automatisch“: die Spur in der gewünschten Sprache einschalten. Gibt es keine, wird bei Filmen eine Datei
     * geladen (mit Zugang für OpenSubtitles), sonst die vorhandene Spur übersetzt.
     */
    private fun autoSubtitles(playback: Playback) {
        val user = store.user.value
        val key = keyOf(playback)
        if (!user.subtitlesAutoOn || playback is Playback.Live && !user.liveSubtitlesAuto || autoSubtitlesFor == key) return
        if (player.subtitleTrack >= 0 || shownSubtitle != null || translating != null || subtitleBusy != null) {
            autoSubtitlesFor = key
            return
        }
        val language = if (playback is Playback.Live) user.liveLanguage else user.subtitleLanguage.ifBlank { "de" }
        val track = player.subtitleIn(language)
        if (track != null) {
            autoSubtitlesFor = key
            player.selectSubtitle(track)
            de.ayutv.desktop.Log.info("Untertitel von selbst an: ${de.ayutv.desktop.data.languageName(language)}")
            return
        }
        val vod = playback as? Playback.Vod
        if (vod == null || vod.archive != null) {
            // Bei Sendern kommt die Spur manchmal erst nach einer Weile, darum wird dort weiter gesucht.
            if (translateTrack(language)) autoSubtitlesFor = key
            return
        }
        autoSubtitlesFor = key
        if (user.openSubtitles.isNotBlank() || player.translationSource(language) != null && user.subtitleTranslation != SubtitleTranslation.OFF) loadSubtitles(vod, language)
    }

    /** Untertitel von Hand gewählt: Von selbst ändert sich daran nichts mehr, bei Sendern gilt „Aus“ bzw. „An“ künftig für alle. */
    private fun subtitlesByHand(on: Boolean) {
        val playback = playing ?: return
        autoSubtitlesFor = keyOf(playback)
        if (playback is Playback.Live && store.user.value.let { it.subtitlesAutoOn && it.liveSubtitlesAuto != on }) {
            store.updateUser { it.copy(liveSubtitlesAuto = on) }
        }
    }

    /** Steht die Wiedergabe nur, weil das verlangte VPN fehlt? Dateien auf dem PC und Geräte im Heimnetz brauchen keines. */
    private fun needsVpn(playback: Playback): Boolean {
        val url = when (playback) {
            is Playback.Live -> playback.channel.url
            is Playback.Vod -> playback.url
        }
        return url.startsWith("http", ignoreCase = true) && AppProxy.hostOf(url)?.let { !AppProxy.isLocal(it) } == true && AppProxy.gateClosed
    }

    /** Ziel beim schnellen Umschalten (wird erst nach kurzer Pause gestartet). */
    var zapTarget by mutableStateOf<Channel?>(null); private set
    private var zapJob: Job? = null
    private var lastZapAt = 0L

    /** Umschalten in der laufenden Liste; schnell hintereinander gedrückt wird nur der letzte Sender gestartet. */
    fun zap(step: Int) {
        val live = playing as? Playback.Live ?: return
        val list = live.list
        if (list.size < 2) return
        val from = zapTarget ?: live.channel
        val index = list.indexOfFirst { it.key == from.key }.coerceAtLeast(0)
        val target = list[(index + step).mod(list.size)]
        val now = System.currentTimeMillis()
        val burst = now - lastZapAt < ZAP_BURST_MS
        lastZapAt = now
        if (!burst && zapJob == null) {
            play(live.copy(channel = target))
            return
        }
        zapTarget = target
        zapJob?.cancel()
        zapJob = scope.launch {
            delay(ZAP_SETTLE_MS)
            zapJob = null
            zapTarget = null
            val current = playing as? Playback.Live ?: return@launch
            play(current.copy(channel = target))
        }
    }

    /** Erinnerungen, die niemand von Hand setzt: Spiele gefolgter Vereine und Sendungen mit einem Stichwort. */
    private suspend fun planReminders(now: Long) {
        if (store.user.value.followedTeams.isNotEmpty()) runCatching { planTeamReminders(now) }.onFailure { de.ayutv.desktop.Log.warn("Vereins-Erinnerungen", it) }
        if (store.user.value.alertKeywords.isNotEmpty()) runCatching { planKeywordReminders(now) }.onFailure { de.ayutv.desktop.Log.warn("Stichwort-Alarm", it) }
    }

    private suspend fun planKeywordReminders(now: Long) {
        val words = store.user.value.alertKeywords
        val found = withContext(Dispatchers.Default) { de.ayutv.desktop.data.KeywordAlarm.find(words, store.listedChannels(), store.guide.value, now) }
        store.addReminders(found)
    }

    /** Einem Verein folgen: Was schon im TV-Guide steht, bekommt gleich seine Erinnerung. */
    fun follow(team: String) {
        if (!store.toggleTeam(team)) return
        toast("Du folgst $team: vor jedem Spiel kommt eine Erinnerung")
        scope.launch { runCatching { planTeamReminders(System.currentTimeMillis()) }.onFailure { de.ayutv.desktop.Log.warn("Vereins-Erinnerungen", it) } }
    }

    /** Stichwörter ändern; was dazu schon im TV-Guide steht, bekommt gleich seine Erinnerung. */
    fun setAlertKeywords(words: Set<String>) {
        store.updateUser { it.copy(alertKeywords = words) }
        if (words.isEmpty()) return
        scope.launch {
            runCatching { planKeywordReminders(System.currentTimeMillis()) }.onFailure { de.ayutv.desktop.Log.warn("Stichwort-Alarm", it) }
        }
    }

    /** Spiele der gefolgten Vereine in den nächsten 7 Tagen als Erinnerungen eintragen (wie auf dem Fire TV). */
    private suspend fun planTeamReminders(now: Long) {
        val teams = store.user.value.followedTeams
        val events = withContext(Dispatchers.Default) {
            de.ayutv.desktop.data.SportEvents.of(store.listedChannels(), store.guide.value, store.user.value.favorites.toSet(), hours = 7 * 24, now = now)
        }
        val fresh = events.filter { e ->
            val pairing = e.pairing ?: return@filter false
            e.programme.start > now && teams.any { de.ayutv.data.parse.Teams.plays(it, pairing, e.programme.title + " " + e.programme.subtitle.orEmpty()) }
        }.map { de.ayutv.desktop.data.Reminder(it.channel.key, it.channel.name, it.headline, it.programme.start, team = true) }
        store.addReminders(fresh)
    }

    /** Mit dem Fire TV abgleichen (Favoriten, Verlauf). */
    suspend fun syncDevices(quiet: Boolean = false) {
        deviceSyncStatus = "Gleiche ab …"
        runCatching { deviceSync.withFireTv(fireTv) }
            .onSuccess { r ->
                deviceSyncStatus = "${clock(System.currentTimeMillis())}: ${r.text}"
                if (!quiet || r.favorites + r.history > 0) toast("Abgleich mit dem Fire TV: ${r.text}")
            }
            .onFailure {
                de.ayutv.desktop.Log.warn("Abgleich mit dem Fire TV", it)
                deviceSyncStatus = "Fehlgeschlagen: ${de.ayutv.data.net.NetError.tell(it)}"
                if (!quiet) toast("Abgleich fehlgeschlagen: ${de.ayutv.data.net.NetError.tell(it)}")
            }
    }

    // ---------------------------------------------------------------- Aufnahmen

    /** Sendung aufnehmen (geplant oder laufend). Läuft sie schon, beginnt die Aufnahme sofort. */
    fun record(channel: Channel, programme: de.ayutv.desktop.data.Programme) {
        val states = de.ayutv.desktop.data.Recording
        store.user.value.recordings.firstOrNull {
            it.channelKey == channel.key && it.start == programme.start && (it.state == states.PLANNED || it.state == states.RUNNING)
        }?.let { return toast(if (it.state == states.RUNNING) "Diese Sendung wird schon aufgenommen" else "Diese Aufnahme ist schon geplant") }
        val r = de.ayutv.desktop.data.Recording(
            id = System.currentTimeMillis(),
            channelKey = channel.key, channelName = channel.name, title = programme.title,
            start = programme.start, stop = programme.stop,
            file = recorder.fileFor(channel.name, programme.title, programme.start).absolutePath,
        )
        store.updateUser { it.copy(recordings = it.recordings + r) }
        toast(if (programme.start <= System.currentTimeMillis()) "⏺ Aufnahme läuft: ${programme.title}" else "⏺ Aufnahme geplant: ${programme.title} um ${clock(programme.start)}")
        scope.launch { withContext(Dispatchers.IO) { runRecordings(System.currentTimeMillis()) } }
    }

    /** Aufnahme beenden bzw. Planung löschen; [deleteFile] löscht auch die Datei. */
    fun removeRecording(r: de.ayutv.desktop.data.Recording, deleteFile: Boolean): Unit = synchronized(recorder) {
        recorder.stop(r.id)
        if (!deleteFile && r.state == de.ayutv.desktop.data.Recording.RUNNING) {
            // Laufende Aufnahme beenden: was bisher aufgenommen ist, bleibt.
            store.updateUser { u -> u.copy(recordings = u.recordings.map { if (it.id == r.id) it.copy(state = de.ayutv.desktop.data.Recording.DONE, stop = System.currentTimeMillis()) else it }) }
            return@synchronized
        }
        if (deleteFile) java.io.File(r.file).delete()
        store.updateUser { u -> u.copy(recordings = u.recordings.filterNot { it.id == r.id }) }
    }

    fun playRecording(r: de.ayutv.desktop.data.Recording) {
        val file = java.io.File(r.file)
        if (!file.isFile) return toast("Datei fehlt: ${file.name}")
        play(Playback.Vod("rec:${r.id}", "${r.channelName}: ${r.title}", file.absolutePath, store.user.value.positions["rec:${r.id}"] ?: 0))
    }

    /** Aufnahmen, zu denen „kein Platz mehr“ schon gemeldet wurde. */
    private val toldFull = HashSet<Long>()

    /** Kommt vom Sender nichts, nimmt die Aufnahme eine andere Fassung, wie der Player. */
    private fun startRecording(r: de.ayutv.desktop.data.Recording, channel: Channel): Boolean = recorder.start(r, sync.liveUrl(channel), sync.userAgent) {
        store.alternatives(channel).map { de.ayutv.player.RecordVersions.Version(it.name, sync.liveUrl(it), sync.userAgent) }
    }

    /** Fällige Aufnahmen starten (1 Minute vorher) und beenden (2 Minuten nach Ende). */
    private fun runRecordings(now: Long) = synchronized(recorder) {
        val list = store.user.value.recordings
        if (list.isEmpty()) return@synchronized
        val changes = HashMap<Long, String>()
        for (r in list) {
            when (r.state) {
                de.ayutv.desktop.data.Recording.PLANNED -> if (r.start - 60_000 <= now && now < r.stop) {
                    val channel = store.channel(r.channelKey)
                    val ok = channel != null && startRecording(r, channel)
                    changes[r.id] = if (ok) de.ayutv.desktop.data.Recording.RUNNING else de.ayutv.desktop.data.Recording.FAILED
                    if (!ok) toast("Aufnahme „${r.title}“ ließ sich nicht starten" + if (recorder.full(java.io.File(r.file))) ": kein Platz auf dem Laufwerk" else "")
                } else if (now >= r.stop) changes[r.id] = de.ayutv.desktop.data.Recording.FAILED
                de.ayutv.desktop.data.Recording.RUNNING -> {
                    if (now > r.stop + de.ayutv.desktop.player.Recorder.AFTER_END_MS) {
                        recorder.stop(r.id)
                        val size = java.io.File(r.file).length()
                        changes[r.id] = if (size > 100_000) de.ayutv.desktop.data.Recording.DONE else de.ayutv.desktop.data.Recording.FAILED
                        toast(if (size > 100_000) "⏺ Aufnahme fertig: ${r.title}" else "Aufnahme „${r.title}“ ist leer geblieben")
                    } else if (!recorder.isRunning(r.id)) {
                        // Nach einem Neustart von DnA-TV weiter aufnehmen, in dieselbe Datei (der Recorder hängt an). Eine
                        // zweite Datei stand nirgends in der Liste, und „fertig“ richtete sich nach der ersten.
                        val channel = store.channel(r.channelKey)
                        if (channel != null && !startRecording(r, channel) && toldFull.add(r.id)) {
                            toast("Aufnahme „${r.title}“ angehalten: kein Platz mehr auf dem Laufwerk")
                        }
                    }
                }
            }
        }
        if (changes.isNotEmpty()) store.updateUser { u -> u.copy(recordings = u.recordings.map { r -> changes[r.id]?.let { r.copy(state = it) } ?: r }) }
    }

    /** Fällige Erinnerung annehmen: zum Sender umschalten. */
    fun acceptReminder(reminder: de.ayutv.desktop.data.Reminder) {
        dueReminder = null
        val channel = store.channel(reminder.channelKey) ?: return toast("Sender „${reminder.channelName}“ gibt es nicht mehr")
        play(Playback.Live(channel, store.allVisible().takeIf { list -> list.any { it.key == channel.key } } ?: listOf(channel)))
    }

    /** Sendung aus dem Archiv (Catch-up) abspielen; false = Sender hat kein Archiv dafür. */
    fun playArchive(channel: Channel, programme: de.ayutv.desktop.data.Programme): Boolean {
        val url = store.archiveUrl(channel, programme.start, programme.stop) ?: return false
        play(Playback.Vod("archive:${channel.key}:${programme.start}", "${channel.name}: ${programme.title}", url, archive = channel))
        return true
    }

    /** Zeitversetzt (Live angehalten und weiter): so weit liegt das Bild hinter dem Sender. */
    var liveDelayMs by mutableStateOf(0L); private set
    private var pausedAt = 0L

    /** Live anhalten/fortsetzen (VLC puffert dabei weiter, danach läuft das Bild zeitversetzt). */
    fun toggleLivePause() {
        if (player.paused) {
            if (pausedAt > 0) liveDelayMs += System.currentTimeMillis() - pausedAt
            pausedAt = 0
            player.resume()
        } else {
            pausedAt = System.currentTimeMillis()
            player.pause()
        }
    }

    /** Zurück zum Live-Bild (nach Pause) bzw. bei Archiv zum laufenden Sender. */
    fun backToLive(): Boolean {
        val live = playing as? Playback.Live
        if (live != null && (liveDelayMs > 0 || player.paused)) {
            play(live)
            return true
        }
        val archive = (playing as? Playback.Vod)?.archive ?: return false
        play(Playback.Live(archive, store.allVisible()))
        return true
    }

    /** Zum vorher geschauten Sender (und wieder zurück). */
    fun backZap(): Boolean {
        val live = playing as? Playback.Live ?: return false
        val previous = previousChannel?.takeIf { it.key != live.channel.key } ?: return false
        val list = if (live.list.any { it.key == previous.key }) live.list else store.allVisible()
        play(Playback.Live(previous, list))
        toast("◀ Zurück: ${previous.name}")
        return true
    }

    /** Eingetippte Sendernummer (Zifferntasten im Bild). */
    var typedNumber by mutableStateOf("")
        private set
    private var numberJob: Job? = null

    fun typeDigit(digit: Int) {
        val live = playing as? Playback.Live ?: return
        typedNumber = (typedNumber + digit).takeLast(4)
        val typed = typedNumber
        val user = store.user.value
        // Eigene Sendernummern zuerst (auch für Sender außerhalb der aktuellen Liste), dann die der Liste.
        val custom = user.channelNumbers.mapNotNull { (key, n) -> (live.list.firstOrNull { it.key == key } ?: store.channel(key))?.let { n to it } }
        val numbers = custom + live.list.mapIndexed { i, c -> user.numberOf(c, i + 1) to c }
        val canGrow = numbers.any { (n, _) -> n.toString().let { it.length > typed.length && it.startsWith(typed) } }
        numberJob?.cancel()
        numberJob = scope.launch {
            if (canGrow) delay(1_500)
            val wanted = typed.toIntOrNull()
            typedNumber = ""
            val target = numbers.firstOrNull { it.first == wanted }?.second
            if (target == null) toast("Kein Sender mit der Nummer $typed") else if ((playing as? Playback.Live)?.channel?.key != target.key) {
                play(live.copy(channel = target))
            }
        }
    }

    fun stopPlayback() {
        savePosition()
        // Player verlassen: Übertragung beenden; über diesen PC weitergeleitet hört sie damit auf, direkt läuft der
        // Fernseher weiter.
        if (castTarget != null) {
            if (castRelay != null) stopCast(resumeHere = false) else {
                castJob?.cancel()
                castTarget = null
                castStatus = null
                castVolume = null
            }
        }
        lastPlaybackAt = System.currentTimeMillis()
        ProviderTls.viewerLeft()
        (playing as? Playback.Live)?.let { live ->
            // Beim Schauen gemessen: Auflösung und Startzeit fließen in die Wahl der besten Fassung ein.
            player.streamInfo()?.let { info -> if (info.height > 0) de.ayutv.data.parse.ChannelQuality.recordPlayback(live.channel.key, info.height, info.startupMs) ; de.ayutv.data.parse.ChannelQuality.recordBitrate(live.channel.key, info.inputKbps) }
            channelCheck.save()
        }
        stopAligning()
        stopTranslating()
        // Modelle brauchen Arbeitsspeicher; beim nächsten Film sind sie in ein, zwei Sekunden wieder da.
        scope.launch {
            pcTranslator.release()
            pcOcr.release()
        }
        watchdog?.cancel()
        zapJob?.cancel()
        zapJob = null
        zapTarget = null
        playerStatus = null
        player.stop()
        playing = null
        rateJob?.cancel()
        scope.launch(Dispatchers.IO) { de.ayutv.desktop.player.DisplayRate.restore() }
    }

    /** Taste Home: wie auf dem Fire TV zur Startseite (Wiedergabe und offene Dialoge schließen). */
    fun goHome() {
        multiview?.let { closeMultiview(null) }
        stopPreview()
        if (playing != null) stopPlayback()
        openSeries = null
        // Offene Dialoge und Unterseiten schließen (begrenzt: ein Handler bleibt bis zum nächsten Zeichnen aktiv).
        repeat(minOf(backStack.size, 8)) {
            for (i in backStack.indices.reversed()) if (backStack[i]()) break
        }
        screen = Screen.HOME
    }

    /** Wiedergabestand des laufenden Films merken (fast am Ende = gesehen, beim nächsten Mal von vorn). */
    fun savePosition() {
        val vod = playing as? Playback.Vod ?: return
        if (vod.archive != null) return
        // Auf einem Fernseher weitergeschaltet: Der Player am PC steht noch beim vorigen Film.
        if (vod.key != playerKey) return
        val position = player.positionMs
        val duration = player.durationMs
        if (position < 10_000) return
        store.savePosition(vod.key, if (duration > 0 && position > duration - 60_000) 0 else position, duration)
    }

    /** Stand der Ausrichtung am Ton (für die Leiste im Player; null = keine Untertitel geladen). */
    var subtitleSync by mutableStateOf<String?>(null); private set
    private var alignJob: Job? = null

    private fun stopAligning() {
        alignJob?.cancel()
        alignJob = null
        subtitleSync = null
    }

    /**
     * Untertitel in [language] für den laufenden Film: eine fertige Datei (OpenSubtitles), sonst eine vollständige Spur des Films
     * übersetzen, sonst die englische Datei. [wanted]: die wievielte Datei der Suche, null = die vom letzten Mal, sonst die beste.
     */
    fun loadSubtitles(vod: Playback.Vod, language: String = store.user.value.subtitleLanguage.ifBlank { "de" }, wanted: Int? = null) = scope.launch {
        stopTranslating()
        val missing = showSubtitleFile(vod, language, wanted, translateTo = null) ?: return@launch
        if ((playing as? Playback.Vod)?.key != vod.key) return@launch
        if (store.user.value.subtitleTranslation != SubtitleTranslation.OFF && wanted == null) {
            // Die Zeiten der eigenen Spur stimmen immer. Zeigt sie nur einzelne Stellen, taugt sie nicht als Vorlage für den ganzen Film.
            if (player.translationSource(language)?.forced == false && translateTrack(language)) return@launch
            if (language != "en" && store.user.value.openSubtitles.isNotBlank() && showSubtitleFile(vod, "en", null, translateTo = language) == null) return@launch
            if (translateTrack(language)) return@launch
        }
        toast(missing)
    }

    /**
     * Datei in [language] suchen, einblenden und ausrichten; liefert, woran es fehlt (null = eingeblendet). Hat der Film eigene
     * Untertitel, gleich an ihnen ([showAlignedToFilm]), sonst am Ton: Wie auf dem Fire TV werden die Sprechpausen des Films mit den
     * Einblendungen verglichen; nach rund einer Minute Gespräch sitzt der Versatz (auch bei anderer Bildrate). Die Ausrichtung wird
     * je Film gemerkt. [translateTo]: Die Datei ist nur die Vorlage, gezeigt wird ihre Übersetzung.
     */
    private suspend fun showSubtitleFile(vod: Playback.Vod, language: String, wanted: Int?, translateTo: String?): String? {
        val user = store.user.value
        val mark = user.subtitleTimings[vod.key]?.takeIf { it.language == null || it.language == language }
        var variant = wanted ?: mark?.variant ?: 0
        subtitleBusy = "Untertitel ${de.ayutv.desktop.data.languageName(language)} werden gesucht …"
        suspend fun find(number: Int) = subtitles.find(
            vod.key, vod.title, vod.url, language,
            de.ayutv.desktop.player.Subtitles.Account(user.openSubtitles, user.openSubtitlesUser, user.openSubtitlesPassword),
            number,
        ) { subtitleBusy = it }
        val found = try {
            try {
                find(variant)
            } catch (e: java.io.IOException) {
                // Die Datei vom letzten Mal gibt es nicht mehr: wieder die beste.
                if (wanted != null || variant == 0) throw e
                variant = 0
                find(0)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return de.ayutv.data.net.NetError.tell(e)
        } finally {
            subtitleBusy = null
        }
        if ((playing as? Playback.Vod)?.key != vod.key) return null
        alignJob?.cancel()
        subtitleVariant = variant
        showFound(vod, language, found, variant, mark, translateTo) { find(it) }
        return null
    }

    private suspend fun showFound(
        vod: Playback.Vod, language: String, found: de.ayutv.desktop.player.Subtitles.Found, variant: Int, mark: TimingMark?, translateTo: String?,
        another: suspend (Int) -> de.ayutv.desktop.player.Subtitles.Found,
    ) {
        val text = withContext(Dispatchers.IO) { found.file.readSealed() }
        if ((playing as? Playback.Vod)?.key != vod.key) return
        val what = if (translateTo == null) "Untertitel eingeblendet (${found.source})" else {
            startTranslating(translateTo, language, de.ayutv.desktop.player.VideoPlayer.EXTERNAL)
            "Übersetze die englischen Untertitel (${found.source})"
        }
        if (showAlignedToFilm(vod, language, variant, found, text, what, another)) return
        if ((playing as? Playback.Vod)?.key != vod.key) return
        val cues = SubtitleFiles.cues(text)
        val texts = filmTexts(vod)
        val few = withContext(Dispatchers.Default) { if (TrackAlign.fit(texts, cues.map { it.first }) == null) TrackAlign.sparse(texts, cues) else null }
        val position = player.positionMs
        val spotted = few?.let { withContext(Dispatchers.Default) { it.fit(position) } }
        if ((playing as? Playback.Vod)?.key != vod.key) return
        if (spotted != null) {
            de.ayutv.desktop.Log.info("Untertitel $language: ${spotted.matched} von ${spotted.references} wenigen Einblendungen des Films haben eine Zeile, ${spotted.timing}")
            showSubtitles(vod, language, found.file, text, spotted.timing)
            rememberTiming(vod, spotted.timing, language)
            subtitleSync = "An den wenigen Einblendungen des Films ausgerichtet"
            toast("$what, am Film ausgerichtet.")
            return
        }
        val known = mark?.takeIf { it.variant == variant }?.let { SubtitleTiming(it.ratio, it.offsetMs) }
        if (known != null) {
            showSubtitles(vod, language, found.file, text, known)
            toast("$what, wie beim letzten Mal ausgerichtet.")
            subtitleSync = "Ausgerichtet (gemerkt)"
            return
        }
        showFile(language, found.file, text)
        toast("$what. Sie richten sich gleich am Ton aus.")
        // Wird sie gerade übersetzt, ist sie nur die Vorlage: Ein Wechsel finge die Übersetzung von vorn an.
        align(vod, language, found.file, text, cues, few, if (translateTo == null) another else null)
    }

    /**
     * Hat der Film eigene Untertitel (in irgendeiner Sprache), steht sofort fest, ob die gefundene Datei zu ihm passt und wo jede Zeile
     * hingehört. Passt sie nicht, werden die nächsten Treffer geprüft ([another]). false = am Ton ausrichten (nichts zum Vergleichen,
     * oder keine Datei passt).
     */
    private suspend fun showAlignedToFilm(
        vod: Playback.Vod, language: String, first: Int, found: de.ayutv.desktop.player.Subtitles.Found, text: String, what: String,
        another: suspend (Int) -> de.ayutv.desktop.player.Subtitles.Found,
    ): Boolean {
        val texts = filmTexts(vod)
        if (texts.isEmpty()) return false
        // Ohne Konto gibt es nur 5 Dateien am Tag.
        val tries = if (store.user.value.openSubtitlesUser.isBlank()) 2 else 3
        class Candidate(val number: Int, val file: java.io.File, val source: String, val text: String, val fit: TrackAlign.Fit)
        var best: Candidate? = null
        var file = found
        var content = text
        for (number in first until first + tries) {
            if (number > first) {
                subtitleBusy = "Die Datei passt nicht zum Film, die nächste wird geprüft …"
                file = try {
                    another(number)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    break
                } finally {
                    subtitleBusy = null
                }
                content = withContext(Dispatchers.IO) { file.file.readSealed() }
            }
            val fit = withContext(Dispatchers.Default) { TrackAlign.fit(texts, SubtitleFiles.cues(content).map { it.first }) } ?: break
            de.ayutv.desktop.Log.info("Untertitel $language, Datei ${number + 1}: passt zu ${fit.percent} % zur Spur des Films")
            if (best == null || fit.percent > best.fit.percent) best = Candidate(number, file.file, file.source, content, fit)
            if (fit.sure) break
        }
        if ((playing as? Playback.Vod)?.key != vod.key) return true
        val chosen = best?.takeIf { it.fit.usable } ?: return false
        val shown = java.io.File(chosen.file.parentFile, chosen.file.nameWithoutExtension + ".sync.srt")
        val aligned = SubtitleFiles.aligned(chosen.text, chosen.fit.timing!!)
        withContext(Dispatchers.IO) { shown.writeSealed(aligned) }
        subtitleVariant = chosen.number
        showFile(language, shown, aligned)
        chosen.fit.global?.let { rememberTiming(vod, it, language) }
        subtitleSync = "An den Untertiteln des Films ausgerichtet, passt zu ${chosen.fit.percent} %"
        toast("$what, am Film ausgerichtet – passt zu ${chosen.fit.percent} %.")
        return true
    }

    /** Zeiten der eigenen Untertitel des laufenden Films. Öffnet er gerade erst, kurz darauf warten. */
    private suspend fun filmTexts(vod: Playback.Vod): List<de.ayutv.player.dna.engine.TextIndex> {
        // Läuft der Film auf einem Fernseher, steht der Player hier noch beim vorigen.
        if (playerKey != vod.key) return emptyList()
        repeat(100) {
            if (player.textIndexes.isNotEmpty() || player.hasFrame || player.error != null) return player.textIndexes
            delay(100)
        }
        return player.textIndexes
    }

    private fun rememberTiming(vod: Playback.Vod, timing: SubtitleTiming, language: String) {
        val mark = TimingMark(timing.ratio, timing.offsetMs, language, subtitleVariant)
        store.updateUser { it.copy(subtitleTimings = it.subtitleTimings + (vod.key to mark)) }
    }

    /** Untertitel-Suche läuft (Text für die Anzeige im Player). */
    var subtitleBusy by mutableStateOf<String?>(null); private set
    /** Geladene Untertitel-Dateien des laufenden Films (Sprache → Datei, wie eingeblendet). */
    val loadedSubtitles = androidx.compose.runtime.mutableStateMapOf<String, java.io.File>()
    /** Sprache der gerade eingeblendeten Datei (null = keine Datei, sondern Spur des Films oder aus). */
    var shownSubtitle by mutableStateOf<String?>(null); private set
    private var subtitleVariant = 0
    /** Einblendungen der gezeigten Datei (Beginn in ms, Text) für „Untertitel-Zeit einstellen“. */
    var subtitleCues by mutableStateOf<List<Pair<Long, String>>>(emptyList()); private set
    /** Von Hand eingestellte Verschiebung der Untertitel (ms, positiv = später). */
    var subtitleDelayMs by mutableStateOf(0L); private set

    fun setSubtitleDelay(ms: Long) {
        subtitleDelayMs = ms.coerceIn(-600_000, 600_000)
        player.subtitleDelay(subtitleDelayMs)
    }

    private suspend fun showFile(language: String, file: java.io.File, text: String? = null) {
        val content = text ?: withContext(Dispatchers.IO) { file.readSealed() }
        player.addSubtitles(content)
        player.subtitleDelay(subtitleDelayMs)
        loadedSubtitles[language] = file
        shownSubtitle = language
        subtitleCues = withContext(Dispatchers.Default) {
            de.ayutv.data.parse.Srt.parse(content).mapNotNull { c ->
                SubtitleFiles.parseMs(c.start)?.let { it to c.text.replace(Regex("<[^>]+>"), "").replace('\n', ' ') }
            }
        }
    }

    /** Schon geladene Sprache wieder einblenden. */
    fun showLoaded(language: String) = scope.launch {
        val file = loadedSubtitles[language] ?: return@launch
        stopTranslating()
        showFile(language, file)
    }

    /** Untertitel aus (auch eine geladene Datei). */
    fun subtitlesOff() {
        subtitlesByHand(on = false)
        stopTranslating()
        player.selectSubtitle(-1)
        shownSubtitle = null
    }

    /** Spur des Films wählen (statt einer geladenen Datei). */
    fun selectSubtitleTrack(id: Int) {
        subtitlesByHand(on = true)
        stopTranslating()
        player.selectSubtitle(id)
        shownSubtitle = null
    }

    // ---------------------------------------------------------------- Übersetzen beim Schauen

    /** Sprache, in die gerade übersetzt wird (null = nein). */
    var translating by mutableStateOf<String?>(null); private set
    /** Was der Übersetzer gerade lädt oder warum es nicht geht (für Bild und Menü). */
    var translationNote by mutableStateOf<String?>(null); private set
    private var translateJob: Job? = null
    val pcTranslator = PcTranslator(java.io.File(store.dir, "uebersetzer"), sync.http)
    private val pcOcr = PcOcr(java.io.File(store.dir, "texterkennung"), sync.http)

    private fun translator(purpose: DeepLUsage.Purpose): Translator? {
        val user = store.user.value
        return when (user.subtitleTranslation) {
            SubtitleTranslation.OFF -> null
            SubtitleTranslation.PC -> pcTranslator
            SubtitleTranslation.AUTO -> if (user.deeplKey.isBlank()) pcTranslator else DeepLTranslator(sync.http, user.deeplKey.trim(), pcTranslator, deeplBase, purpose)
        }
    }

    /** Nur für Tests: eigener Server statt deepl.com. */
    internal var deeplBase: String? = null

    /** Untertitel, die der Sender oder Film mitbringt, beim Schauen nach [language] übersetzen (Menü). */
    fun translateSubtitles(language: String) {
        subtitlesByHand(on = true)
        if (!translateTrack(language)) toast("Keine Untertitel zum Übersetzen vorhanden")
    }

    /** Womit übersetzt würde bzw. wird („DeepL“, „auf dem PC“). */
    val translatorName: String
        get() = translationVia ?: store.user.value.let { if (it.subtitleTranslation == SubtitleTranslation.AUTO && it.deeplKey.isNotBlank()) "DeepL" else "auf dem PC" }

    /** Sprache für den laufenden Film (Menü → Sprache wählen): seine Spur in dieser Sprache, sonst eine Datei oder eine Übersetzung. */
    fun chooseLanguage(vod: Playback.Vod, language: String) {
        subtitlesByHand(on = true)
        val track = player.subtitleIn(language)
        if (track != null) selectSubtitleTrack(track) else loadSubtitles(vod, language)
    }

    /** Untertitel-Sprache für alle Sender: Spur in dieser Sprache, sonst die Untertitel des Senders übersetzen. */
    fun chooseLiveLanguage(language: String) {
        store.updateUser { it.copy(liveSubtitleLanguage = language, liveSubtitlesAuto = true) }
        subtitlesByHand(on = true)
        val label = Languages.label(language)
        val track = player.subtitleIn(language)
        when {
            track != null -> { selectSubtitleTrack(track); toast("Untertitel: $label (für alle Sender)") }
            store.user.value.subtitleTranslation == SubtitleTranslation.OFF -> toast("Kein Untertitel in $label – Übersetzung ist in den Einstellungen aus")
            translateTrack(language) -> toast("Übersetze live in $label ($translatorName) – gilt für alle Sender")
            else -> toast("Dieser Sender schickt gerade keine Untertitel. $label gilt für alle Sender, sobald einer welche schickt")
        }
    }

    /** Übersetzung beenden: Die Vorlage (Spur oder Datei) bleibt zu sehen. */
    fun endTranslation() {
        subtitlesByHand(on = true)
        stopTranslating()
    }

    /** false: Es gibt keine Spur zum Übersetzen, oder das Übersetzen ist ausgeschaltet. */
    private fun translateTrack(language: String): Boolean {
        val track = player.translationSource(language) ?: return false
        if (store.user.value.subtitleTranslation == SubtitleTranslation.OFF) return false
        stopAligning()
        player.selectSubtitle(track.id)
        shownSubtitle = null
        return startTranslating(language, Languages.normalize(track.language), track.id)
    }

    /** [trackId]: Spur oder geladene Datei ([de.ayutv.desktop.player.VideoPlayer.EXTERNAL]), die als Vorlage dient. */
    private fun startTranslating(language: String, source: String?, trackId: Int): Boolean {
        stopTranslating()
        val playback = playing ?: return false
        val vod = playback.film
        val translator = translator(if (vod == null) DeepLUsage.Purpose.LIVE else DeepLUsage.Purpose.FILM) ?: return false
        val memory = vod?.let { FilmMemory(java.io.File(store.dir, "subtitles"), it.key, it.series?.key ?: it.key, language) }
        val translation = LiveTranslation(
            target = Languages.normalize(language) ?: language, source = source, translator = translator,
            recognize = pcOcr::recognize,
            cues = { from, max -> player.cues(trackId, from, max) },
            positionMs = { player.subtitlePositionMs },
            memory = memory,
            onSameLanguage = {
                // Spur ohne Angabe, erst an den Zeilen erkannt: Sie ist schon in der gewünschten Sprache.
                scope.launch { if (translating == language) stopTranslating() }
            },
            onFailed = { reason ->
                scope.launch {
                    if (translating != language) return@launch
                    stopTranslating()
                    toast("Übersetzen geht gerade nicht: $reason")
                }
            },
        )
        val progress: (String?) -> Unit = { text -> scope.launch { if (translating == language) translationNote = text } }
        pcTranslator.onProgress = progress
        pcOcr.onProgress = progress
        player.translation = translation
        translating = language
        de.ayutv.desktop.Log.info("Übersetze Untertitel (${source ?: "Sprache unbekannt"}) nach $language, ${translation.via}")
        translateJob = scope.launch(Dispatchers.Default) { translation.run() }
        return true
    }

    private fun stopTranslating() {
        translateJob?.cancel()
        translateJob = null
        player.translation = null
        translating = null
        translationNote = null
    }

    /** Womit gerade übersetzt wird („DeepL“, „auf dem PC“), null = es wird nicht übersetzt. */
    val translationVia: String? get() = if (translating == null) null else player.translation?.via

    /** Die geladene Datei passt nicht: nächstbeste Datei derselben Sprache. */
    fun otherSubtitleFile(vod: Playback.Vod) {
        val language = shownSubtitle ?: return
        val target = translating
        scope.launch { showSubtitleFile(vod, language, subtitleVariant + 1, translateTo = target)?.let(::toast) }
    }

    private suspend fun showSubtitles(vod: Playback.Vod, language: String, file: java.io.File, text: String, timing: SubtitleTiming) {
        val aligned = java.io.File(file.parentFile, file.nameWithoutExtension + ".sync.srt")
        val shifted = SubtitleFiles.shifted(text, timing)
        withContext(Dispatchers.IO) { aligned.writeSealed(shifted) }
        if ((playing as? Playback.Vod)?.key == vod.key) showFile(language, aligned, shifted)
    }

    /** Eine weitere Datei im Vergleich am Ton ([de.ayutv.desktop.player.SoundCompare]). */
    private class Other(val file: java.io.File, val text: String) { val cues = SubtitleFiles.cues(text) }

    /**
     * [few]: wenige Einblendungen des Films, die allein nicht genügen – zusammen mit ihnen reicht weniger Ton. [another] holt weitere Treffer der Suche:
     * Passt diese Datei nicht zum Ton, gewinnt die, die es tut.
     */
    private fun align(
        vod: Playback.Vod, language: String, firstFile: java.io.File, firstText: String, firstCues: List<Pair<Long, Long>>, fewTexts: de.ayutv.player.SparseAlign?,
        another: (suspend (Int) -> de.ayutv.desktop.player.Subtitles.Found)?,
    ) {
        var file = firstFile
        var text = firstText
        var cues = firstCues
        var few = fewTexts
        val firstVariant = subtitleVariant
        // Ohne Konto gibt es nur 5 Dateien am Tag.
        var compare = another?.let {
            de.ayutv.desktop.player.SoundCompare<Other>(cues, if (store.user.value.openSubtitlesUser.isBlank()) 1 else 2, { other -> other.cues }) { number ->
                subtitleBusy = "Die Datei passt nicht zum Ton, die nächste wird geprüft …"
                try {
                    it(firstVariant + number).let { found -> Other(found.file, withContext(Dispatchers.IO) { found.file.readSealed() }) }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    de.ayutv.desktop.Log.info("Untertitel $language: keine weitere Datei zum Vergleichen (${e.javaClass.simpleName})")
                    null
                } finally {
                    subtitleBusy = null
                }
            }
        }
        alignJob?.cancel()
        alignJob = scope.launch {
            if (cues.size < 20) {
                subtitleSync = "Zu wenige Einblendungen zum Ausrichten"
                return@launch
            }
            // Für die Auswertung den Ton selbst ausgeben: kurz an derselben Stelle neu starten.
            if (!player.tapAudio) {
                player.tapAudio = true
                val position = player.positionMs
                player.play(vod.url, sync.userAgent, position, live = false)
                delay(1_500)
                showFile(language, file, text)
            }
            var applied: SubtitleTiming? = null
            // Nur ein knapper Treffer: Er gilt, aber gemerkt wird er erst, wenn mehr Ton ihn klar bestätigt (SpeechSync.marginal).
            var marginal = false
            var lastHeard = -1
            while (true) {
                // Bis zum ersten Treffer alle 5 s prüfen, danach alle 10 s nach.
                delay(if (applied == null) 5_000 else 10_000)
                if (!player.playing) continue
                val heard = player.speech.seconds()
                val needed = if (few != null && applied == null) SPARSE_MIN_SECONDS else SpeechSync.MIN_SECONDS
                if (heard < needed) {
                    if (applied == null) subtitleSync = "Hört zu: $heard von $needed Sekunden Ton"
                    continue
                }
                if (heard == lastHeard) continue
                lastHeard = heard
                val position = player.positionMs
                // Noch kein Treffer oder nur ein knapper: Passt eine andere Datei besser?
                val comparing = compare
                if (comparing != null && (applied == null || marginal) && comparing.due(heard)) {
                    val signal = withContext(Dispatchers.Default) { player.speech.signal(position - WINDOW_MS, position + 5_000) }
                    val best = withContext(Dispatchers.Default) { comparing.round(heard, signal) }
                    if ((playing as? Playback.Vod)?.key != vod.key) return@launch
                    if (best != null) {
                        compare = null
                        best.file?.let { other ->
                            de.ayutv.desktop.Log.info("Untertitel $language: Datei ${firstVariant + best.number + 1} passt zum Ton, die geladene nicht (${best.timing})")
                            file = other.file
                            text = other.text
                            cues = other.cues
                            few = null
                            subtitleVariant = firstVariant + best.number
                        }
                        showSubtitles(vod, language, file, text, best.timing)
                        rememberTiming(vod, best.timing, language)
                        applied = best.timing
                        marginal = false
                        subtitleSync = if (best.file == null) "Am Ton ausgerichtet" else "Andere Datei passt besser, am Ton ausgerichtet"
                        toast(if (best.file == null) "Untertitel am Ton ausgerichtet" else "Die Untertitel gehörten nicht zu diesem Film. Jetzt läuft eine passende Datei, am Ton ausgerichtet.")
                        continue
                    }
                }
                val (timing, unsure) = withContext(Dispatchers.Default) {
                    val signal = player.speech.signal(position - WINDOW_MS, position + 5_000)
                    val fit = if (heard < SpeechSync.MIN_SECONDS) null else SpeechSync.trusted(SpeechSync.estimateAt(signal, cues, position), cues)
                    if (fit != null) fit.timing to SpeechSync.marginal(fit)
                    else few?.takeIf { applied == null }?.fit(position, SpeechSync.voiceScores(signal, cues, SPARSE_MIN_SECONDS))?.timing to false
                }
                if (timing == null) {
                    if (applied == null) subtitleSync = "$heard s Ton geprüft, noch kein eindeutiger Takt – prüft weiter"
                    continue
                }
                // Nur neu einblenden, wenn sich an der aktuellen Stelle wirklich etwas ändert.
                val now = applied
                if (now != null && kotlin.math.abs(timing.toVideo(position) - now.toVideo(position)) < 400) {
                    if (marginal && !unsure) {
                        marginal = false
                        rememberTiming(vod, now, language)
                    }
                    continue
                }
                showSubtitles(vod, language, file, text, timing)
                applied = timing
                marginal = unsure
                if (!unsure) rememberTiming(vod, timing, language)
                val shift = "%+.1f s".format(java.util.Locale.GERMAN, timing.offsetMs / 1000.0) + if (timing.ratio != 1.0) ", Bildrate angepasst" else ""
                subtitleSync = "Am Ton ausgerichtet ($shift)"
                toast("Untertitel am Ton ausgerichtet ($shift)")
            }
        }
    }

    fun back(): Boolean {
        for (i in backStack.indices.reversed()) if (backStack[i]()) return true
        if (playing != null) {
            stopPlayback(); return true
        }
        return false
    }

    /** Zurück auf oberster Ebene: zur Startseite (wie die Zurück-Taste auf dem Fire TV-Startbildschirm). */
    fun backToHome(): Boolean {
        if (back()) return true
        if (screen != Screen.HOME && store.playlists.value.isNotEmpty()) {
            screen = Screen.HOME
            return true
        }
        return false
    }

    /** Esc: schließt erst, was offen ist (Menü, Unterseite), führt dann aus dem Vollbild und sonst zurück wie die Zurück-Taste. */
    fun escape(): Boolean {
        for (i in backStack.indices.reversed()) if (backStack[i]()) return true
        window?.takeIf { it.escapeLeaves }?.let { it.leave(); return true }
        return backToHome()
    }

    internal fun pushBack(handler: () -> Boolean) = backStack.add(handler)
    internal fun popBack(handler: () -> Boolean) = backStack.remove(handler)

    fun syncNow() = scope.launch {
        val problems = runCatching { sync.syncAll() }.getOrElse { listOf(de.ayutv.data.net.NetError.tell(it)) }
        problems.firstOrNull()?.let { toast("Laden fehlgeschlagen: $it") }
        applyProxy()
    }

    private companion object {
        /** So viel gehörter Ton (rückwärts ab jetzt) zählt für die Ausrichtung. */
        const val WINDOW_MS = 15 * 60_000L
        /** Zusammen mit wenigen Einblendungen des Films genügt so viel Ton (Sekunden). */
        const val SPARSE_MIN_SECONDS = 15
        const val REFRESH_CHECK_MS = 15 * 60_000L
        /** So lange ohne neues Bild gilt ein Stream als eingefroren. */
        const val STALL_MS = 12_000L
        /** Sender, dessen Leser noch auf das erste Datenstück wartet: Er gibt selbst auf ([VideoPlayer.gaveUp]), das hier ist nur das letzte Netz. */
        const val START_STALL_MS = 45_000L
        /** So lange ist der Zugang belegt, bis der Player es sagt. */
        const val BUSY_NOTE_MS = 12_000L
        const val BUSY = "Dein Anbieter meldet deinen Zugang noch als belegt. Der Sender startet von selbst, sobald er frei ist."
        const val HEALTHY_MS = 30_000L
        const val MAX_RETRIES = 3
        /** So lange läuft ein Sender, bevor der TV-Guide mit ihm verglichen wird. */
        const val GUIDE_CHECK_DELAY_MS = 12_000L
        const val ZAP_BURST_MS = 700L
        const val ZAP_SETTLE_MS = 450L
        const val REMINDER_AHEAD_MS = 60_000L
    }

    /** Installer der neuen Version starten und DnA-TV beenden (der Installer ersetzt die App). */
    fun installUpdate(release: de.ayutv.desktop.update.Updater.Release) = scope.launch {
        updater.install(release) {
            close()
            kotlin.system.exitProcess(0)
        }
    }

    fun close() {
        savePosition()
        de.ayutv.desktop.player.KeepAwake.set(de.ayutv.desktop.player.KeepAwake.Need.NOTHING)
        stopTranslating()
        de.ayutv.desktop.player.DisplayRate.restore()
        watchdog?.cancel()
        remote.stop()
        input.stop()
        recorder.release()
        channelCheck.save()
        channelCheck.release()
        multiview?.tiles?.forEach { t -> t.player?.let { runCatching { it.release() } } }
        preview?.let { runCatching { it.release() } }
        player.release()
        if (store.user.value.wipeOnClose) runCatching { de.ayutv.desktop.Log.wipe() }
    }
}

/** Esc/Zurück abfangen, solange [enabled]. */
@Composable
fun BackHandler(app: AppState, enabled: Boolean = true, onBack: () -> Unit) {
    val current by rememberUpdatedState(onBack)
    val active by rememberUpdatedState(enabled)
    DisposableEffect(app) {
        val handler: () -> Boolean = { if (active) { current(); true } else false }
        app.pushBack(handler)
        onDispose { app.popBack(handler) }
    }
}

/** Uhrzeit „21:45“ für Hinweise. */
fun clockText(at: Long): String =
    java.time.format.DateTimeFormatter.ofPattern("HH:mm").format(java.time.Instant.ofEpochMilli(at).atZone(java.time.ZoneId.systemDefault()))
