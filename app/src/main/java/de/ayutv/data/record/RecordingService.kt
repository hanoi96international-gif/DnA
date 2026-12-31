package de.ayutv.data.record

import de.ayutv.data.security.writeSealed
import de.ayutv.data.security.readSealed
import de.ayutv.data.security.SealedMedia
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import de.ayutv.Log
import de.ayutv.AyuApp
import de.ayutv.R
import de.ayutv.player.RecordVersions
import de.ayutv.player.TsContinuity
import de.ayutv.player.TsReplayFilter
import de.ayutv.player.dna.engine.HlsCopy
import de.ayutv.player.dna.engine.SenderCheck
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Nimmt auf und lädt herunter, auch wenn DnA-TV nicht offen ist (Dienst im Vordergrund mit Hinweis).
 * Live: der Stream des Senders wird von Beginn bis Ende in eine Datei geschrieben, abgerissene
 * Verbindungen werden neu aufgebaut. Download: die Datei des Films, nach Abbruch ab der letzten Stelle.
 * Zählt beim Anbieter als eigene Verbindung (wie ein zweites Gerät).
 */
class RecordingService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + de.ayutv.BackgroundErrors.handler)
    private val jobs = HashMap<String, Job>()
    private var watcher: Job? = null
    @Volatile private var lastStartId = 0
    private var wakeLock: PowerManager.WakeLock? = null
    /** Sonst drosselt das Gerät im Standby das WLAN, und die Aufnahme reißt ab. */
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null

    private val recordings get() = (application as AyuApp).container.recordings
    private val http by lazy {
        (application as AyuApp).container.http.newBuilder()
            .readTimeout(20, TimeUnit.SECONDS)
            .connectTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        goForeground("Aufnahmen werden vorbereitet")
        if (wakeLock == null) {
            wakeLock = getSystemService(PowerManager::class.java)?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "dnatv:recording")?.apply {
                setReferenceCounted(false)
                acquire(12 * 60 * 60_000L)
            }
        }
        if (wifiLock == null) {
            @Suppress("DEPRECATION")
            wifiLock = runCatching {
                applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)
                    ?.createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "dnatv:recording")?.apply {
                        setReferenceCounted(false)
                        acquire()
                    }
            }.getOrNull()
        }
        if (watcher == null) watcher = scope.launch { recordings.all.collectLatest { refresh(it) } }
        else scope.launch { refresh(recordings.all.value) }
        return START_STICKY
    }

    /** Fällige Aufträge starten, entfernte beenden; ohne Arbeit den Dienst beenden. */
    private suspend fun refresh(list: List<Recording>) {
        val now = System.currentTimeMillis()
        val ids = list.mapTo(HashSet()) { it.id }
        synchronized(jobs) {
            jobs.keys.filter { it !in ids }.forEach { jobs.remove(it)?.cancel() }
        }
        val due = list.filter { (it.state == Recording.State.SCHEDULED || it.state == Recording.State.RUNNING) && it.from <= now + 1_000 }
        for (r in due) synchronized(jobs) {
            if (jobs[r.id]?.isActive != true) jobs[r.id] = scope.launch { run(r) }
        }
        val running = synchronized(jobs) { jobs.values.count { it.isActive } }
        if (running == 0) {
            // Spätere Aufträge weckt der Wecker; bis dahin kein Dienst im Vordergrund.
            // Nur bis zu diesem Startbefehl: Kommt gerade ein neuer (Wecker), läuft der Dienst weiter – sonst beendet Android die App.
            stopSelf(lastStartId)
            return
        }
        goForeground(
            list.filter { it.state == Recording.State.RUNNING }.joinToString(" · ") { it.title }.ifEmpty { "Aufnahme läuft" }
        )
        // Später fällige Aufträge, solange der Dienst ohnehin läuft.
        list.filter { it.state == Recording.State.SCHEDULED && it.from > now }.minOfOrNull { it.from }?.let { next ->
            delay((next - now).coerceAtMost(60_000))
            refresh(recordings.all.value)
        }
    }

    private suspend fun run(r: Recording) {
        recordings.update(r.id) { it.copy(state = Recording.State.RUNNING, error = null) }
        val result = runCatching { if (r.kind == Recording.Kind.RECORDING) record(r) else download(r) }
        // Dienst beendet (System, Gerät aus): Der Auftrag bleibt „läuft“ und geht beim nächsten Start weiter. Bisher galt die
        // halbe Aufnahme hier als fertig.
        // Ebenso ein abgelöster Auftrag: Er darf den neuen mit derselben Kennung nicht als fertig eintragen.
        if (result.exceptionOrNull() is kotlinx.coroutines.CancellationException) return
        if (kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.isActive == false) return
        val error = result.exceptionOrNull()
        if (recordings.all.value.none { it.id == r.id }) return
        val bytes = SealedMedia.length(recordings.file(r))
        recordings.update(r.id) {
            when {
                error != null && !(r.kind == Recording.Kind.RECORDING && bytes > MIN_USEFUL) ->
                    it.copy(state = Recording.State.FAILED, error = error.message ?: error.javaClass.simpleName, bytes = bytes)
                bytes == 0L -> it.copy(state = Recording.State.FAILED, error = "Nichts aufgenommen (Gerät aus oder Sender gestört?)")
                else -> it.copy(state = Recording.State.DONE, bytes = bytes, error = error?.message)
            }
        }
        synchronized(jobs) { jobs.remove(r.id) }
        refresh(recordings.all.value)
    }

    private suspend fun record(r: Recording) {
        val file = recordings.file(r)
        var failures = 0
        // Nach dem Neuverbinden schicken viele Server die letzten Sekunden noch einmal: nicht doppelt aufnehmen.
        val replay = TsReplayFilter()
        // Beginnt die Uhr des Senders neu, läuft sie in der Datei trotzdem weiter (sonst falsche Dauer und Rücksprünge).
        val continuity = TsContinuity()
        runCatching { continuity.resume(file) }.onFailure { Log.w(TAG, "Ende der Aufnahme nicht lesbar", it) }
        // Ende laut Liste, nicht laut Auftrag: Von Hand beendet oder gelöscht gilt sofort. Gelöscht und gleich wieder angelegt
        // steht dieselbe Kennung wieder in der Liste: Dann hört dieser alte Auftrag auf, sonst belegte er weiter die Verbindung.
        val job = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
        fun wanted() = job?.isActive != false && System.currentTimeMillis() < (recordings.all.value.firstOrNull { it.id == r.id }?.until ?: 0L)
        fun clocked(b: ByteArray, o: Int, l: Int, write: (ByteArray, Int, Int) -> Unit) = if (replay.isTs) continuity.process(b, o, l, write) else write(b, o, l)
        val content = (application as AyuApp).container.content
        val versions = RecordVersions(RecordVersions.Version(r.subtitle ?: r.title, r.url, r.userAgent)) {
            kotlinx.coroutines.runBlocking { r.channelKey?.let { content.channel(it) }?.let { content.variantsOf(it) }.orEmpty() }
                .map { RecordVersions.Version(it.name, it.url, it.userAgent ?: r.userAgent) }
        }
        var version = versions.current
        fun newHls() = HlsCopy(http, version.userAgent, continuity, running = ::wanted)
        // Kommt der Sender nur als HLS ganz verschlüsselt, wird er auch so aufgenommen.
        var source = de.ayutv.data.net.ProviderTls.playable(version.url)
        var hls = if (Recordings.isHls(source)) newHls() else null
        var askedAt = 0L
        var substitutes = 0
        /** Von dieser Fassung kommt nichts: gleich mit der nächsten weiter, wenn es eine gibt. */
        fun switched(times: Int, why: String?): Boolean {
            val other = versions.next(times, android.os.SystemClock.elapsedRealtime() - askedAt, SealedMedia.length(file) == 0L)
            if (versions.current === version) return false
            Log.w(TAG, "Aufnahme ${r.title}: $why, ${if (other) "weiter" else "wieder"} mit ${versions.current.name}")
            version = versions.current
            source = de.ayutv.data.net.ProviderTls.playable(version.url)
            hls = if (Recordings.isHls(source)) newHls() else null
            substitutes = 0
            return other
        }
        while (scope.isActive && wanted()) {
            if (recordings.freeBytes() < MIN_FREE) throw StorageFull()
            replay.reconnected()
            askedAt = android.os.SystemClock.elapsedRealtime()
            try {
                SealedMedia.writer(file).use { out ->
                    val before = out.length
                    var written = before
                    var reported = 0L
                    val write: (ByteArray, Int, Int) -> Unit = { b, o, l ->
                        out.write(b, o, l)
                        written += l
                    }
                    suspend fun report() {
                        if (written > before) {
                            failures = 0
                            substitutes = 0
                            versions.works()
                        }
                        if (written - reported > REPORT_EVERY) {
                            reported = written
                            recordings.update(r.id) { it.copy(bytes = written) }
                            if (recordings.freeBytes() < MIN_FREE) throw StorageFull()
                        }
                    }
                    val parts = hls
                    if (parts != null) {
                        try {
                            parts.open(source, write)
                            while (parts.step()) report()
                        } finally {
                            parts.close()
                        }
                    } else {
                        val request = Request.Builder().url(source).header("User-Agent", version.userAgent).build()
                        http.newCall(request).execute().use { response ->
                            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                            // Aufgenommen wird nur der Sender, nie der Ersatzfilm des Anbieters.
                            val input = SenderCheck.admit(source, response.body.byteStream())
                            val buffer = ByteArray(64 * 1024)
                            var first = before == 0L
                            while (wanted()) {
                                val n = input.read(buffer)
                                if (n < 0) break
                                // Die Adresse verrät es nicht immer: Es kommt nur die Liste der Teile.
                                if (first && HlsCopy.isList(buffer, n)) {
                                    hls = newHls()
                                    return@use
                                }
                                first = false
                                replay.process(buffer, 0, n) { b, o, l -> clocked(b, o, l, write) }
                                report()
                            }
                            continuity.flush(write)
                        }
                        if (hls != null) return@use
                    }
                    // Leere Antwort (Sender gestört, Anbieter-Limit): als Fehlversuch mit Pause zählen. Sonst fragte die
                    // Aufnahme bis zu ihrem Ende ohne Pause neu an.
                    if (written == before && wanted()) throw IOException("Sender liefert nichts")
                }
            } catch (e: StorageFull) {
                throw e
            } catch (e: SenderCheck.Substitute) {
                // Der Sender ist in Ordnung, nur die Verbindung ist noch belegt: Das zählt nicht als Ausfall.
                Log.w(TAG, "Aufnahme ${r.title}: ${e.message}")
                val pause = SenderCheck.rejected(source, http, version.userAgent, alive = ::wanted)
                // Kommt er immer wieder, obwohl der Zugang frei ist, gibt es den Sender in dieser Fassung gerade nicht.
                if (++substitutes < SUBSTITUTES || !switched(Int.MAX_VALUE, e.message)) delay(pause)
            } catch (e: IOException) {
                // Kam noch nie etwas, ist der Fehler echt. Läuft die Aufnahme schon, nach langem Ausfall jede Minute weiter
                // versuchen: Bisher endete eine Aufnahme nach gut vier Minuten Störung, der Rest der Sendung fehlte.
                if (waitedForGate(version.url, ::wanted)) {
                    if (!wanted() && SealedMedia.length(file) == 0L) throw e
                    continue
                }
                // Zweimal nichts: Vielleicht gibt es ihn doch nicht als HLS.
                if (source != version.url && failures > 0 && SealedMedia.length(file) == 0L) {
                    de.ayutv.data.net.ProviderTls.noHls(version.url)
                    source = version.url
                    hls = null
                    continue
                }
                failures++
                if (Recordings.givesUp(failures, SealedMedia.length(file) == 0L, r.start, System.currentTimeMillis())) throw e
                if (switched(failures, e.message)) continue
                Log.w(TAG, "Aufnahme ${r.title}: ${e.message}, neuer Versuch")
                // Vor der ersten Minute Bild höchstens 20 s Pause, sonst fehlt der Anfang eines spät beginnenden Senders.
                val pause = if (failures > MAX_FAILURES) (if (SealedMedia.length(file) == 0L) 20_000L else 60_000L) else minOf(1_000L * failures, 10_000L)
                // In kurzen Schritten: Von Hand beendet soll nicht noch eine Minute „läuft“ heißen.
                val until = System.currentTimeMillis() + pause
                while (System.currentTimeMillis() < until && wanted()) delay(500)
            }
        }
        // Das letzte Bild wartete noch auf seine Fortsetzung. Eine gelöschte Aufnahme nicht wieder anlegen.
        if (file.exists()) SealedMedia.writer(file).use { out ->
            val write: (ByteArray, Int, Int) -> Unit = { b, o, l -> out.write(b, o, l) }
            replay.flush { b, o, l -> clocked(b, o, l, write) }
            continuity.flush(write)
        }
    }

    private suspend fun download(r: Recording) {
        // Hinter so einer Adresse steckt nur die Liste der Teile: Gespeichert wären es ein paar Zeilen Text statt des Films.
        if (Recordings.isHls(r.url)) return downloadParts(r)
        val file = recordings.file(r)
        val job = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
        fun wanted() = job?.isActive != false && recordings.all.value.any { it.id == r.id }
        var failures = 0
        // Weitester Stand: Nur ein Stück darüber hinaus zählt als Fortschritt. Erlaubt der Anbieter kein Fortsetzen und bricht
        // immer an derselben Stelle ab, fing der Download sonst endlos von vorn an.
        var best = SealedMedia.length(file)
        while (scope.isActive && wanted()) {
            val have = SealedMedia.length(file)
            try {
                val request = Request.Builder().url(r.url).header("User-Agent", r.userAgent)
                    .apply { if (have > 0) header("Range", "bytes=$have-") }
                    .build()
                http.newCall(request).execute().use { response ->
                    if (response.code == 416) return
                    if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                    val append = have > 0 && response.code == 206
                    val total = (response.body.contentLength().takeIf { it > 0 } ?: 0L) + if (append) have else 0L
                    if (total > 0 && total - (if (append) have else 0) > recordings.freeBytes() - MIN_FREE) throw StorageFull()
                    recordings.update(r.id) { it.copy(totalBytes = total) }
                    val input = response.body.byteStream()
                    SealedMedia.writer(file, if (append) have else 0).use { out ->
                        val buffer = ByteArray(64 * 1024)
                        var written = if (append) have else 0L
                        var reported = 0L
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            if (written == 0L && HlsCopy.isList(buffer, n)) throw IOException("Der Anbieter schickt nur eine Liste statt des Films")
                            out.write(buffer, 0, n)
                            written += n
                            if (written > best) {
                                best = written
                                failures = 0
                            }
                            if (written - reported > REPORT_EVERY) {
                                reported = written
                                recordings.update(r.id) { it.copy(bytes = written) }
                                if (recordings.freeBytes() < MIN_FREE) throw StorageFull()
                                if (job?.isActive == false || recordings.all.value.none { it.id == r.id }) return
                            }
                        }
                        if (total > 0 && written < total) throw IOException("Verbindung abgebrochen")
                    }
                }
                return
            } catch (e: StorageFull) {
                // Wird nicht von selbst besser: gleich sagen statt eine Viertelstunde lang neu versuchen.
                throw e
            } catch (e: IOException) {
                if (waitedForGate(r.url, ::wanted)) continue
                if (++failures > MAX_FAILURES) throw e
                delay(minOf(2_000L * failures, 30_000L))
            }
        }
    }

    /** Film, der in Teilen kommt (HLS): nacheinander in eine Datei. Wie weit er ist, steht daneben – nach einem Neustart geht es dort weiter. */
    private suspend fun downloadParts(r: Recording) {
        val file = recordings.file(r)
        val mark = recordings.progressFile(r)
        val job = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
        fun wanted() = job?.isActive != false && recordings.all.value.any { it.id == r.id }
        val continuity = TsContinuity()
        val parts = HlsCopy(http, r.userAgent, continuity, running = ::wanted)
        val (done, size) = runCatching { mark.readSealed().split(' ').let { it[0].toLong() to it[1].toLong() } }.getOrNull()
            ?.takeIf { (_, size) -> size in 1..SealedMedia.length(file) } ?: (-1L to 0L)
        // Halb geschriebenes von zuletzt fällt weg.
        SealedMedia.writer(file, size).close()
        parts.position = done
        if (size > 0) runCatching { continuity.resume(file) }
        var failures = 0
        while (wanted()) {
            try {
                SealedMedia.writer(file).use { out ->
                    var written = out.length
                    var reported = 0L
                    try {
                        parts.open(r.url) { b, o, l ->
                            out.write(b, o, l)
                            written += l
                        }
                        while (parts.step()) {
                            failures = 0
                            // Erst der Film, dann der Stand: Er darf nie weiter sein als die Datei.
                            out.flush()
                            mark.writeSealed("${parts.position} $written", sync = false)
                            if (recordings.freeBytes() < MIN_FREE) throw StorageFull()
                            if (written - reported > REPORT_EVERY) {
                                reported = written
                                val whole = if (parts.progress > 0f) (written / parts.progress).toLong() else 0L
                                recordings.update(r.id) { it.copy(bytes = written, totalBytes = whole) }
                            }
                        }
                    } finally {
                        parts.close()
                    }
                }
                if (!parts.finished) return
                mark.delete()
                recordings.update(r.id) { it.copy(totalBytes = SealedMedia.length(file)) }
                return
            } catch (e: StorageFull) {
                throw e
            } catch (e: IOException) {
                if (waitedForGate(r.url, ::wanted)) continue
                if (++failures > MAX_FAILURES) throw e
                delay(minOf(2_000L * failures, 30_000L))
            }
        }
    }

    /**
     * Lag es nur am fehlenden VPN, ist das keine Störung des Anbieters: warten, bis es wieder läuft, und sofort weitermachen. Ein Download
     * gab sonst nach gut zwei Minuten auf, eine Aufnahme verschlief nach der Rückkehr noch bis zu einer Minute.
     */
    private suspend fun waitedForGate(url: String, wanted: () -> Boolean): Boolean {
        if (!de.ayutv.data.net.AppProxy.stoppedByGate(url)) return false
        Log.w(TAG, "VPN weg, warte darauf")
        // Immer mit Pause: Geht eine Verbindung trotz VPN an ihm vorbei, scheitert sie sofort wieder.
        do delay(1_000) while (scope.isActive && wanted() && !de.ayutv.data.net.AppProxy.gateOpen())
        return true
    }

    /** Zu wenig Platz: Sonst liefe der Speicher ganz voll, und die App könnte nicht einmal mehr Einstellungen sichern. */
    private class StorageFull : IOException("Nicht genug Speicher frei")

    private fun goForeground(text: String) {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager?.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Aufnahmen und Downloads", NotificationManager.IMPORTANCE_LOW))
        }
        @Suppress("DEPRECATION")
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, CHANNEL_ID) else Notification.Builder(this)
        val notification = builder
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("DnA-TV nimmt auf")
            .setContentText(text)
            .setOngoing(true)
            .build()
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        }.onFailure { Log.w(TAG, "Vordergrund nicht möglich", it) }
    }

    /** Ab Android 15 nach 6 Stunden am Tag: ohne Vordergrund weiter aufnehmen, sonst beendete Android die ganze App. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        @Suppress("DEPRECATION")
        stopForeground(true)
    }

    override fun onDestroy() {
        scope.cancel()
        runCatching { wakeLock?.release() }
        runCatching { wifiLock?.release() }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "Recording"
        const val ACTION_CHECK = "de.ayutv.RECORDING_CHECK"
        private const val CHANNEL_ID = "recordings"
        private const val NOTIFICATION_ID = 4711
        private const val MIN_FREE = 500L * 1024 * 1024
        private const val MIN_USEFUL = 5L * 1024 * 1024
        private const val REPORT_EVERY = 4L * 1024 * 1024
        private const val MAX_FAILURES = Recordings.MAX_FAILURES
        /** So oft nacheinander ein Ersatzfilm statt des Senders, dann ist eine andere Fassung dran. */
        private const val SUBSTITUTES = 3

        fun start(context: Context) {
            val intent = Intent(context, RecordingService::class.java).setAction(ACTION_CHECK)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent) else context.startService(intent)
            }.onFailure { Log.w(TAG, "Dienst nicht gestartet", it) }
        }
    }
}
