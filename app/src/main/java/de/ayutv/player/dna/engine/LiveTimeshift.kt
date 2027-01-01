package de.ayutv.player.dna.engine

import android.os.SystemClock
import de.ayutv.Log
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Zeitversatz der DNA Engine: zeichnet den laufenden Sender (MPEG-TS, direkt vom Anbieter über den Proxy der App) in
 * einen Ringspeicher auf dem Gerät auf und liefert ihn der Engine über 127.0.0.1 – ab jeder Stelle im Speicher. So lässt
 * sich Live-TV anhalten (die Aufzeichnung läuft weiter, beim Weiterschauen geht es genau dort weiter), zurückspulen und
 * wieder zu Live springen. Zum Anbieter besteht dabei nur die eine Verbindung der Aufzeichnung.
 *
 * Die Zeit einer Stelle kommt aus Marken (Uhrzeit des Empfangs ↔ Byte im Strom), alle halbe Sekunde gesetzt.
 */
class LiveTimeshift(
    /** Adresse des Senders beim Anbieter. */
    private val source: String,
    /** Abruf beim Anbieter (Proxy der App). */
    private val upstream: OkHttpClient,
    private val userAgent: String?,
    dir: File,
    /** Größe des Ringspeichers (wird kleiner, wenn der Speicher des Geräts vorher voll wird, siehe [write]). */
    @Volatile private var capacity: Long,
    /** Höchstens so weit zurück (ms). */
    private val maxBackMs: Long,
    /**
     * Erst nach so vielen ms beim Anbieter abrufen: Übernimmt die Aufzeichnung eine laufende direkte Verbindung (Zeitversatz
     * „erst beim Anhalten“), ist die alte dann schon zu – Konten mit nur einer Verbindung lehnten sonst ab.
     */
    private val startDelayMs: Long = 0,
    /** Wann eine stille Verbindung als hängend gilt. */
    private val silence: LiveSilence = LiveSilence(reconnectMs = lastReconnectMs),
    /** So lange darf der Aufbau einer Verbindung und danach die Antwort des Anbieters dauern (siehe [LiveStart]). */
    connectMs: Long = LiveStart.CONNECT_MS,
    answerMs: Long = LiveStart.ANSWER_MS,
    private val pollMs: Long = WATCH_POLL_MS,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    /** Freier Platz auf dem Speicher des Geräts. */
    private val freeBytes: () -> Long = { dir.usableSpace },
    /**
     * Noch bevor etwas ankam, steht fest, dass es so nichts wird ([StreamStop], [LiveStart]), mit dem Grund. Was nun, entscheidet der Player. Bis
     * dahin versucht es die Aufzeichnung nur noch selten: Er braucht die Verbindung vielleicht für die Suche nach einem anderen Weg.
     */
    private val onStopped: (reason: String) -> Unit = {},
) : Closeable {
    // Bis zur Antwort gilt eine feste Zeit. Danach erkennt [watch] hängende Verbindungen – eine feste Zeit genügt dafür nicht
    // (siehe [LiveSilence]) –, und [READ_MS] ist nur noch das letzte Netz darunter.
    internal val start = LiveStart(upstream, connectMs, answerMs, READ_MS)
    private val file = File(dir, "dna-timeshift-${System.nanoTime()}.ts")
    private val writer = RandomAccessFile(file, "rw")
    private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    /** Verschlüsselt mit einem Schlüssel nur im Arbeitsspeicher: Der Mitschnitt auf dem Speicher ist für niemanden lesbar. */
    private val seal = de.ayutv.data.security.StreamSeal()
    /** Zufällig in jeder Adresse: Den Anschluss auf 127.0.0.1 erreicht jede App auf dem Gerät, das Bild bekommt nur diese. */
    private val token = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    private val lock = Object()
    /** Bisher insgesamt aufgezeichnete Bytes (Stelle im Strom, nicht in der Datei). */
    @Volatile private var written = 0L
    /** Erst ab dieser Stelle lohnt es sich, wartende Leser zu wecken (siehe [handle]). Nur unter [lock]. */
    private var wakeAt = Long.MAX_VALUE
    @Volatile private var closed = false
    /** Laufender Abruf beim Anbieter: beim Schließen sofort abbrechen (viele Konten erlauben nur eine Verbindung). */
    @Volatile private var call: Call? = null
    /** Antwort ist da, es wird gelesen. */
    @Volatile private var receiving = false
    /** Diesen Abruf hat [watch] wegen Stille abgebrochen. */
    @Volatile private var silentCall: Call? = null
    /** Vorrat der Engine (ms), abgefragt von einem eigenen Thread: Reicht er, darf eine Pause länger dauern. */
    @Volatile var reserveMs: (() -> Long)? = null
    /** Bis hierhin hat die Engine die Aufzeichnung gelesen. */
    @Volatile private var readUpTo = 0L
    /** Marken: Empfangszeit (elapsedRealtime) und Stelle im Strom. */
    private val marks = ArrayDeque<LongArray>()
    /** Nur der Faden, der aufzeichnet. */
    private val pictures = KeyPictures()
    /** Der letzte Einstieg, der schon aufgezeichnet ist: wann er kam, wo er beginnt, wo sein Schlüsselbild steht. Nur unter [lock]. */
    private var entry: LongArray? = null
    @Volatile var lastError: String? = null; private set
    /** Verbindung zum Anbieter abgerissen (die Aufzeichnung verbindet selbst neu). */
    @Volatile var onDrop: ((reason: String) -> Unit)? = null

    private val watcher: Thread

    init {
        thread(name = "dna-ts-rec", isDaemon = true, priority = NetworkPrefetch.SUPPLY_PRIORITY) { record() }
        thread(name = "dna-ts-srv", isDaemon = true) { serve() }
        watcher = thread(name = "dna-ts-watch", isDaemon = true) { watch() }
    }

    /** Adresse für die Engine ab Stelle [offset] im Strom. */
    fun urlAt(offset: Long): String = "http://127.0.0.1:${server.localPort}/$token/live.ts?from=$offset"

    /** Adresse für die Engine ab dem Neuesten (Stelle wird erst beim Abruf bestimmt: auch für Neuverbinden). */
    val liveUrl: String get() = "http://127.0.0.1:${server.localPort}/$token/live.ts"

    /** Älteste noch gespeicherte Stelle. */
    private val oldest: Long get() = (written - capacity + KEEP_FREE).coerceAtLeast(0L)

    /** Neueste Stelle (Live), auf ein TS-Paket ausgerichtet. */
    fun liveOffset(): Long = align((written - LIVE_LEAD_BYTES).coerceAtLeast(oldest))

    /**
     * Wo ein Abruf ohne Stelle beginnt. Der erste (der Sender geht gerade auf) bekommt alles, was schon da ist: Anbieter schicken zu Beginn
     * einige Sekunden auf einmal, und das ist der ganze Vorrat für den ersten Abriss der Leitung. Bis 0.80.5 begann auch er kurz vor dem
     * Neuesten. Auf einem langsamen Gerät lag der Startschub dann schon in der Aufzeichnung und wurde übersprungen – 1,7 MB in einer Messung
     * vom 31.12., danach lief der Vorrat beim ersten Abriss leer.
     */
    private fun startOffset(): Long = if (readUpTo == 0L) offsetAt(clock() - FIRST_BACK_MS).first else entryFor(liveOffset())?.first ?: liveOffset()

    /**
     * Wo es nach einem Sprung zu [atRealtime] (elapsedRealtime) weitergeht, und wann das empfangen wurde. Bis zum 01.01. war das immer genau diese Stelle. Kam danach noch
     * kein Schlüsselbild, wartete der Player auf das nächste: Bei einem alle 4 s blieb es nach „Live“ bis zu 2,6 s schwarz, obwohl ein Einstieg schon in der Aufzeichnung lag.
     */
    fun startAt(atRealtime: Long): Pair<Long, Long> = offsetAt(atRealtime).let { near -> entryFor(near.first) ?: near }

    /** Kommt ab [offset] bisher kein Schlüsselbild, dann der letzte Einstieg davor. null = dort geht es ohne Warten los, oder er liegt zu weit zurück. */
    private fun entryFor(offset: Long): Pair<Long, Long>? = synchronized(lock) {
        entry?.takeIf { (at, from, picture) -> picture < offset && from >= oldest && clock() - at <= ENTRY_BACK_MS }?.let { (at, from) -> align(from) to at }
    }

    /** Wie weit sich zurückspulen lässt (ms). */
    val rewindableMs: Long
        get() = synchronized(lock) {
            val first = marks.firstOrNull { it[1] >= oldest } ?: return 0L
            (clock() - first[0]).coerceIn(0L, maxBackMs)
        }

    /** Hat schon etwas aufgezeichnet. */
    val hasData: Boolean get() = written > 0

    /** Stelle im Strom, die um [atRealtime] (elapsedRealtime) empfangen wurde, und deren genaue Empfangszeit. */
    private fun offsetAt(atRealtime: Long): Pair<Long, Long> = synchronized(lock) {
        val usable = marks.filter { it[1] >= oldest }
        if (usable.isEmpty()) return liveOffset() to clock()
        val mark = usable.lastOrNull { it[0] <= atRealtime } ?: usable.first()
        align(mark[1]) to mark[0]
    }

    private fun align(offset: Long) = offset - offset % TS_PACKET

    // Laufende Verbindung zum Anbieter (nur auf dem Aufzeichnungs-Thread): Beginn, gelieferte Bytes, letzte Daten.
    private var connectedAt = 0L
    private var connectionBytes = 0L
    private var lastDataAt = 0L

    /** Bricht hängende Verbindungen ab; [record] verbindet dann neu. */
    private fun watch() {
        while (!closed) {
            val current = call
            val now = clock()
            var waitMs = pollMs
            if (current != null && current !== silentCall && receiving) {
                // Dazwischen kann [record] weitergekommen sein: nur abbrechen, was eben noch still war.
                if (silence.hanging(now, reserve()) && call === current) {
                    silentCall = current
                    silence.cut(now)
                    current.cancel()
                }
                // Es kommen Daten: Vorher kann nichts hängen (auch eine neue Verbindung nicht) – so lange schlafen.
                waitMs = maxOf(pollMs, silence.earliestMs(now))
            }
            runCatching { Thread.sleep(waitMs) }
        }
    }

    /** Vorrat bis zum Stillstand des Bildes; liegt noch Ungelesenes in der Aufzeichnung, ist der Puffer der Engine voll. */
    private fun reserve(): Long =
        if (written - readUpTo > UNREAD_BYTES && readUpTo > 0) Long.MAX_VALUE else runCatching { reserveMs?.invoke() }.getOrNull() ?: 0L

    private fun record() {
        if (startDelayMs > 0) runCatching { Thread.sleep(startDelayMs) }
        var failures = 0
        val buffer = ByteArray(64 * 1024)
        /** Zeitpunkt des letzten Abrisses (für die Dauer bis wieder Daten kommen), 0 = verbunden. */
        var droppedAt = 0L
        var reconnects = 0
        /** Ablehnungen des Anbieters in Folge (siehe ProviderRefusal); 0 = zuletzt keine. */
        var refusals = 0
        var refusalCode = 0
        var pauseNoted = false
        /** So oft in Folge nahm der Anbieter an und beendete die Verbindung gleich wieder, oder er schickte einen Ersatzfilm (siehe [ProviderRefusal.waitAfterShortMs]). */
        var shortOnes = 0
        while (!closed) {
            try {
                val current = start.client().newCall(Request.Builder().url(source).apply { userAgent?.let { header("User-Agent", it) } }.build())
                receiving = false
                call = current
                if (closed) break
                connectedAt = clock()
                connectionBytes = 0L
                lastDataAt = connectedAt
                current.execute().use { response ->
                    if (!response.isSuccessful) throw java.io.IOException("HTTP ${response.code}")
                    response.body.source().timeout().timeout(READ_MS.toLong(), TimeUnit.MILLISECONDS)
                    silence.connected(clock())
                    receiving = true
                    // Erst wenn feststeht, dass es der Sender ist, kommt etwas davon in die Aufzeichnung.
                    val input = SenderCheck.admit(source, response.body.byteStream()) { lastDataAt = clock(); silence.data(lastDataAt) }
                    while (!closed) {
                        val n = input.read(buffer)
                        if (n < 0) {
                            val lasted = clock() - connectedAt
                            SenderCheck.ended(source, lasted)
                            if (connectionBytes == 0L) start.failed(null)
                            if (!closed) runCatching { onDrop?.invoke(if (lasted < SHORT_CONNECTION_MS) ENDED_AT_ONCE else "Anbieter hat die Verbindung beendet") }
                            if (droppedAt == 0L) droppedAt = clock()
                            // Kurz nach dem Verbinden wieder beendet: zählt als Fehlversuch, damit die Wartezeit wächst. Vorher
                            // ging es sofort wieder los – Kurzbericht 29.11.: 9× „Anbieter hat die Verbindung beendet“ in zwei
                            // Minuten, teils im Sekundentakt (Anbieter mit nur einer Verbindung).
                            if (lasted < STABLE_CONNECTION_MS) failures++
                            // Nur ganz kurze: Hielt sie einige Sekunden, kam wohl der Sender selbst – dann fehlte ihm sonst mehr.
                            shortOnes = if (lasted < SHORT_CONNECTION_MS) shortOnes + 1 else 0
                            break
                        }
                        if (n == 0) continue
                        refusals = 0
                        if (connectionBytes == 0L) {
                            pictures.connected()
                            VpnRefusal.delivered(source)
                            start.received()
                        }
                        if (droppedAt != 0L) {
                            reconnects++
                            DnaLog.i(TAG, "Anbieter: wieder Daten nach ${clock() - droppedAt} ms ($reconnects. Neuverbindung, ${failures} Fehlversuche)")
                            lastReconnectMs = silence.reconnected(clock() - droppedAt)
                            droppedAt = 0L
                        }
                        write(buffer, n)
                        NetRate.add(n)
                        connectionBytes += n
                        lastDataAt = clock()
                        val pause = silence.data(lastDataAt)
                        if (pause >= LONG_PAUSE_MS && !pauseNoted) {
                            pauseNoted = true
                            DnaLog.i(TAG, "Anbieter: liefert in Abschnitten – nach ${pause / 1000.0} s Pause ging es von selbst weiter")
                        }
                        // Erst eine Weile stabile Verbindung setzt die Fehlversuche zurück (sonst begann die Wartezeit nach jedem
                        // ersten Datenstück wieder bei 0).
                        if (failures > 0 && clock() - connectedAt > STABLE_CONNECTION_MS) failures = 0
                    }
                }
            } catch (e: Throwable) {
                // Auch Errors: Der Wächter und der VPN-Notschalter trennen die Verbindung mitten im Lesen, Okio wirft dabei auf Android
                // AssertionError – ungefangen beendete das die ganze App (siehe NetworkPrefetch).
                if (closed) break
                if (e is SenderCheck.Substitute) {
                    // Keine Störung: Nur diese Verbindung taugt nichts. Gleich zu, damit der Anbieter sie nicht auch noch mitzählt.
                    receiving = false
                    call?.cancel()
                    if (droppedAt == 0L) droppedAt = clock()
                    shortOnes++
                    val waitMs = SenderCheck.rejected(source, upstream, userAgent) { !closed }
                    // Läuft das Bild noch aus dem Vorrat, eilt es nicht.
                    if (!closed) Thread.sleep(maxOf(waitMs, ProviderRefusal.waitAfterShortMs(shortOnes, reserve())))
                    continue
                }
                shortOnes = 0
                val silent = e is java.net.SocketTimeoutException || (call != null && silentCall === call)
                lastError = if (silent) "Zeitüberschreitung" else e.message ?: e.javaClass.simpleName
                if (droppedAt == 0L) droppedAt = clock()
                failures++
                refusalCode = if (silent) 0 else ProviderRefusal.codeOf(e.message) ?: 0
                if (refusalCode != 0) refusals++ else refusals = 0
                if (connectionBytes == 0L) start.failed(e, silent)
                // Für den Kurzbericht: Lief die Verbindung (wie lange, wie viel), bevor sie verstummte? Regelmäßig wenige
                // Sekunden Daten und dann Stille deutet auf Proxy oder Anbieter, nicht auf das WLAN.
                if (connectionBytes > 0) {
                    val now = clock()
                    DnaLog.i(TAG, "Anbieter: Verbindung lieferte ${connectionBytes / 1024} KB in ${(lastDataAt - connectedAt) / 1000.0} s, " +
                        "dann ${(now - lastDataAt) / 1000} s nichts ($lastError)")
                }
                connectionBytes = 0L
                runCatching { onDrop?.invoke(if (silent) "Zeitüberschreitung (keine Daten)" else "Verbindung unterbrochen: $lastError") }
                Log.w(TAG, "Aufzeichnung unterbrochen ($failures): $lastError")
            }
            // Diese Verbindung ist zu Ende: Bis zur nächsten gibt es nichts zu überwachen.
            receiving = false
            // Erster neuer Versuch sofort, danach kurz steigend: Anbieter mit nur einer Verbindung geben die alte oft
            // erst nach 1–2 s frei (bis dahin HTTP 509/403) – lange Pausen kosten hier nur Vorrat.
            // Lehnt der Anbieter ab (Verbindungslimit, HTTP 460/407/509 …), länger warten: Die vorige Verbindung muss bei ihm
            // erst zugehen – jeder Versuch davor hält das Limit nur weiter belegt.
            val known = written == 0L && failures > 0 && (if (refusals == 0) StreamStop.known(lastError, source) else VpnRefusal.certain(lastError, source, refusals))
            // Ein belegter Zugang wird wieder frei: beim Anbieter nachfragen statt blind zu warten.
            val askedAt = clock()
            val wasBusy = !known && (refusals >= 2 && !ProviderRefusal.byAddress(refusalCode) || refusals == 0 && start.mayBeBusy) &&
                SenderCheck.awaitFree(source, upstream, userAgent) { !closed }.also(start::account) == true
            val stop = known || written == 0L && start.inVain
            if (stop && !closed) runCatching { onStopped((if (known) lastError else start.trouble?.text ?: lastError).orEmpty()) }
            val waitMs = when {
                stop -> STOPPED_MS
                wasBusy -> 0L
                refusals > 0 -> (ProviderRefusal.waitMs(refusals) - (clock() - askedAt)).coerceAtLeast(0L)
                shortOnes > 0 -> maxOf(ProviderRefusal.waitAfterShortMs(shortOnes, reserve()), minOf(300L * failures, 2_000L))
                else -> minOf(300L * failures, 2_000L)
            }
            if (refusals > 0 && !stop && !wasBusy) DnaLog.w(TAG, ProviderRefusal.describe(refusalCode, waitMs) + " ($refusals. Ablehnung in Folge)")
            if (!closed) Thread.sleep(waitMs)
        }
    }

    private var spaceCheckedAt = 0L

    /**
     * Den Ring auf das bisher Geschriebene verkleinern (ab jetzt wird überschrieben statt weitergewachsen). Nur solange er
     * noch nicht herum ist: Dann liegt jede Stelle weiter dort, wo sie geschrieben wurde. false = nicht möglich.
     */
    private fun shrink(): Boolean {
        val now = written
        if (now < MIN_RING || now >= capacity) return false
        capacity = now
        DnaLog.i(TAG, "Speicher des Geräts wird knapp: Zeitversatz bleibt bei ${now / (1024 * 1024)} MB")
        return true
    }

    private fun write(data: ByteArray, length: Int) {
        // Beim Start war genug Platz, aber eine Aufnahme oder ein Download kann ihn inzwischen brauchen: rechtzeitig aufhören
        // zu wachsen. Sonst scheiterte jedes Schreiben, das Bild blieb stehen, und es wurde endlos neu verbunden.
        if (written < capacity && written - spaceCheckedAt >= SPACE_CHECK_BYTES) {
            spaceCheckedAt = written
            if (freeBytes() < KEEP_DISK) shrink()
        }
        // Vor dem Verschlüsseln, danach ist nichts mehr zu erkennen.
        val found = pictures.feed(data, length, written)
        seal.apply(data, 0, length, written)
        var off = 0
        while (off < length) {
            val at = written % capacity
            val n = minOf((length - off).toLong(), capacity - at).toInt()
            try {
                writer.seek(at)
                writer.write(data, off, n)
            } catch (e: java.io.IOException) {
                if (closed || !shrink()) throw e
                continue
            }
            off += n
            synchronized(lock) {
                written += n
                val now = clock()
                if (marks.isEmpty() || now - marks.last()[0] >= 500) marks.addLast(longArrayOf(now, written - n))
                // Alte Marken: aus dem Speicher gefallen oder älter als erlaubt.
                while (marks.size > 2 && (marks[1][1] < oldest || now - marks[1][0] > maxBackMs)) marks.removeFirst()
                if (written >= wakeAt) {
                    wakeAt = Long.MAX_VALUE
                    lock.notifyAll()
                }
            }
        }
        if (found) synchronized(lock) { entry = longArrayOf(clock(), pictures.entry, pictures.picture) }
    }

    private fun serve() {
        while (!closed) {
            val socket = runCatching { server.accept() }.getOrNull() ?: break
            thread(name = "dna-ts-client", isDaemon = true, priority = NetworkPrefetch.SUPPLY_PRIORITY) { runCatching { handle(socket) } ; runCatching { socket.close() } }
        }
    }

    private fun handle(socket: Socket) {
        socket.soTimeout = 15_000
        val input = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
        val requestLine = input.readLine() ?: return
        while (true) {
            val line = input.readLine() ?: break
            if (line.isEmpty()) break
        }
        if (!requestLine.substringAfter(' ').startsWith("/$token/")) {
            socket.getOutputStream().write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            return
        }
        val from = Regex("""[?&]from=(\d+)""").find(requestLine)?.groupValues?.get(1)?.toLongOrNull()
        val out = BufferedOutputStream(socket.getOutputStream(), 64 * 1024)
        out.write("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nCache-Control: no-cache\r\nConnection: close\r\n\r\n".toByteArray())
        out.flush()
        if (requestLine.startsWith("HEAD")) return
        RandomAccessFile(file, "r").use { reader ->
            var position = align(from ?: startOffset())
            val chunk = ByteArray(64 * 1024)
            while (!closed) {
                // Zu weit zurück (überschrieben): beim Ältesten weiter.
                if (position < oldest) position = align(oldest + TS_PACKET * 64)
                // Am Neuesten: kurz sammeln. Vom Anbieter kommen Stücke von oft nur 1 bis 8 KB, und jedes weckte bisher drei weitere Fäden
                // (weitergeben, Netz-Puffer, zerlegen). Auf einem ausgelasteten Stick wartet jeder davon erst auf einen Prozessorkern:
                // Es kam weniger durch, als der Sender braucht, und der Vorrat lief leer (Messung vom 31.12.).
                if (written - position < HAND_OVER_BYTES) synchronized(lock) {
                    if (written - position < HAND_OVER_BYTES && !closed) {
                        wakeAt = minOf(wakeAt, position + HAND_OVER_BYTES)
                        lock.wait(HAND_OVER_MS)
                        // Der Anbieter schickt gerade nichts: bis zum nächsten Stück schlafen.
                        if (written == position && !closed) {
                            wakeAt = minOf(wakeAt, position + 1)
                            lock.wait(1_000)
                        }
                    }
                }
                var available = written - position
                if (available <= 0) continue
                val ring = capacity
                val at = position % ring
                available = minOf(available, ring - at, chunk.size.toLong())
                reader.seek(at)
                val n = reader.read(chunk, 0, available.toInt())
                if (n <= 0) continue
                seal.apply(chunk, 0, n, position)
                out.write(chunk, 0, n)
                out.flush()
                position += n
                readUpTo = position
                SupplyTrace.served(n)
            }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        call?.cancel()
        watcher.interrupt()
        synchronized(lock) { lock.notifyAll() }
        // Aufräumen abseits des Aufrufers (meist der Haupt-Thread beim Schließen des Players): Die Aufnahme kann mehrere
        // GB groß sein, ihr Löschen dauerte auf dem Fire TV bis zu einer Sekunde – so lange stand die Oberfläche.
        kotlin.concurrent.thread(name = "dna-ts-close", isDaemon = true) {
            runCatching { server.close() }
            runCatching { writer.close() }
            runCatching { file.delete() }
        }
    }

    companion object {
        private const val TAG = "AyuDnaTs"
        /** So lange dauerte das Neuverbinden zuletzt: Wie schnell der Anbieter die alte Verbindung freigibt, gilt für alle Sender. */
        @Volatile private var lastReconnectMs = 0L
        private const val WATCH_POLL_MS = 500L
        private const val STOPPED_MS = 10_000L
        /** Letztes Netz, falls der Abbruch durch [watch] nicht greift. */
        private const val READ_MS = 20_000
        /** Pausen ab dieser Länge kommen einmal ins Protokoll: Früher hätte die App hier getrennt. */
        private const val LONG_PAUSE_MS = 6_000L
        /** So viel Ungelesenes in der Aufzeichnung heißt: Die Engine hat ihren Puffer voll. */
        private const val UNREAD_BYTES = 1024L * 1024
        /** So lange muss eine Verbindung Daten liefern, bis sie als stabil gilt (Fehlversuche zurück auf 0). */
        private const val STABLE_CONNECTION_MS = 10_000L
        /** Meldung an [onDrop], wenn der Anbieter annimmt und gleich wieder beendet (siehe ConnectionDrops.endedByProvider). */
        const val ENDED_AT_ONCE = "Anbieter hat die Verbindung gleich wieder beendet"
        /** So schnell beendet der Anbieter eine Verbindung, über die er den Sender gar nicht liefern will. */
        private const val SHORT_CONNECTION_MS = 3_000L
        private const val TS_PACKET = 188L
        /** So viel gibt die Aufzeichnung am Stück an die Engine weiter, oder was nach dieser Zeit (ms) da ist. */
        private const val HAND_OVER_BYTES = 32L * 1024
        private const val HAND_OVER_MS = 20L
        /** Abstand zum Schreibkopf, damit die Engine nicht im gerade überschriebenen Bereich liest. */
        private const val KEEP_FREE = 8L * 1024 * 1024
        /** So oft nach dem freien Platz sehen, solange der Ring wächst, und so viel davon bleibt für den Rest der App. */
        private const val SPACE_CHECK_BYTES = 16L * 1024 * 1024
        private const val KEEP_DISK = 150L * 1024 * 1024
        /** Kleiner darf der Ring nicht werden (Abstand zum Schreibkopf plus einige Sekunden Bild). */
        private const val MIN_RING = 32L * 1024 * 1024
        /** Beim Sprung zu Live etwas vor dem Neuesten beginnen (die Engine braucht ein Schlüsselbild). */
        private const val LIVE_LEAD_BYTES = 512L * 1024
        /** So weit darf der letzte Einstieg zurückliegen. Sonst ist Warten besser, als so weit hinter Live zu sein. */
        private const val ENTRY_BACK_MS = 10_000L
        /** Öffnet der Player die Aufzeichnung erst spät: höchstens so weit zurück beginnen, sonst liefe der Sender weit hinter Live. */
        private const val FIRST_BACK_MS = 5_000L

        /** Speicher für den Zeitversatz: höchstens gut die Hälfte des freien Platzes, 200 MB bis 4 GB. */
        fun capacityFor(dir: File): Long {
            val usable = dir.usableSpace
            val bytes = minOf(4L * 1024 * 1024 * 1024, (usable - 200L * 1024 * 1024) * 6 / 10)
            return if (bytes < 200L * 1024 * 1024) 0L else bytes
        }
    }
}
