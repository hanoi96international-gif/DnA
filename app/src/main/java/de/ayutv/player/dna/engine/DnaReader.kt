package de.ayutv.player.dna.engine

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import kotlin.concurrent.thread

/**
 * Lesen für die DNA Engine – gleich auf Android und Windows: Live-TV als MPEG-TS (Neuverbinden, Zeit lückenlos), TS-Dateien,
 * MKV/WebM, MP4 und AVI (HTTP-Range, Spulen über das Verzeichnis), HLS (Live und Filme, AES-128, TS- und fMP4-Abschnitte).
 * Alle Zeiten werden auf eine Medienzeit ab 0 gebracht. Die Proben gehen an den [Sink] (die Wiedergabe der Plattform).
 */
class DnaReader(private val http: OkHttpClient, private val config: Config, private val sink: Sink) {
    class Config(
        val liveBufferUs: Long = 8_000_000,
        val vodBufferUs: Long = 30_000_000,
        val maxVideoHeight: Int = 2160,
        val maxBandwidth: Long = 0,
        /** Live: Netz-Puffer vor dem TS-Leser (Bytes), siehe [NetworkPrefetch]. */
        val prefetchBytes: Int = 16 * 1024 * 1024,
        /** Film: So viel darf zwischen zusammengehörigem Bild und Ton in der Datei liegen, ohne dass gesprungen wird ([Mp4Demuxer]). */
        val filmReachBytes: Long = 32L * 1024 * 1024,
        /** HLS mit Ton in eigenen Listen: die Sprache, die geladen wird. */
        val audioLanguage: () -> String? = { java.util.Locale.getDefault().language },
        /** Sender: So lange darf der erste Aufbau einer Verbindung dauern ([LiveStart]). */
        val connectMs: Long = 4_000,
        /**
         * Nur dieser Sender läuft: Ist der Zugang noch belegt, wird er gleich frei, also darauf warten. false für Vorschau, kleines Bild und Multiview: Daneben
         * läuft schon einer, und es hieße für immer warten.
         */
        val alone: Boolean = true,
    )

    interface Sink {
        fun alive(gen: Int): Boolean
        fun onPrepared(durationUs: Long, seekable: Boolean, live: Boolean)
        fun onTracks(tracks: List<Track>)
        /** Film: Einblendungen seiner Untertitelspuren laut Verzeichnis der Datei, gleich beim Öffnen. */
        fun onTextIndex(texts: List<TextIndex>) {}
        /** Probe in Medienzeit. */
        fun onSample(sample: Sample, gen: Int)
        fun onEnded(gen: Int)
        /** Lesen mitten im Film endgültig gescheitert (Verbindung weg): Der Vorrat läuft noch aus, das Ende ist es nicht. */
        fun onBroken(message: String, gen: Int) = onEnded(gen)
        fun onError(message: String, fatal: Boolean)
        fun onInfo(text: String)
        /** Live neu verbunden: Decoder frisch ab dem nächsten Schlüsselbild. */
        fun onReconnect()
        /** Blockiert, solange der Vorrat voll ist. */
        fun awaitRoom(gen: Int, limitUs: Long)
        /** Ende der bisher gelesenen Medienzeit. */
        val lastMediaUs: Long
        /** Name des Programms laut Strom (DVB-SDT). */
        fun onStreamService(service: StreamService) {}
        /** Laufende oder nächste Sendung laut Strom (DVB-EIT). */
        fun onStreamEvent(event: StreamEvent) {}
    }

    private enum class SourceKind { LIVE_TS, TS_FILE, CONTAINER, HLS }

    @Volatile private var url: String? = null
    @Volatile private var reconnectUrl: String? = null
    @Volatile private var userAgent: String? = null
    @Volatile private var liveHint = true
    /**
     * Zustand einer geöffneten Quelle. Jede [open] legt einen neuen an: Der Lese-Thread der vorigen Quelle arbeitet auf seinem
     * eigenen weiter, bis er endet. Früher teilten sich alle eine Sperre – wer einen Film verließ, während er noch verband,
     * wartete im Hauptthread, bis die Verbindung stand oder ablief (die App reagierte so lange nicht).
     */
    private class Session {
        /** Nur Lese-Threads: Nach dem Spulen wartet der neue, bis der alte die Quelle losgelassen hat. */
        val lock = Object()
        @Volatile var closed = false
        @Volatile var call: okhttp3.Call? = null
        @Volatile var byteSource: ByteSource? = null
        @Volatile var hls: HlsLoader? = null
        @Volatile var kind: SourceKind? = null
        var container: ContainerDemuxer? = null
        @Volatile var tsFileBaseUs = Long.MIN_VALUE
        /** Zeitbasis der Quelle (Film als HLS): Medienzeit = PTS − Basis. */
        @Volatile var timeBaseUs = Long.MIN_VALUE
        @Volatile var rebaseToUs = Long.MIN_VALUE
        @Volatile var durationUs = -1L
        @Volatile var seekable = false
        @Volatile var live = true

        /** Laufenden Abruf abbrechen, ohne zu warten. */
        fun abort() {
            call?.cancel()
            call = null
            (byteSource as? HttpByteSource)?.abort()
            hls?.abort()
        }
    }

    @Volatile private var session = Session()
    private var thread: Thread? = null
    /** Sender direkt vom Anbieter: ob er schon läuft und was ihm sonst im Weg steht. null: Film, HLS oder die eigene Aufzeichnung. */
    @Volatile internal var liveStart: LiveStart? = null; private set

    val durationUs: Long get() = session.durationUs
    val seekable: Boolean get() = session.seekable
    val live: Boolean get() = session.live

    /** Neue Quelle (alles Vorherige wird geschlossen). */
    fun open(url: String, userAgent: String?, reconnectUrl: String?, live: Boolean) {
        stop()
        close()
        this.url = url
        this.reconnectUrl = reconnectUrl
        this.userAgent = userAgent
        this.liveHint = live
        liveStart = null
        session = Session().also { it.live = live }
    }

    val hasUrl: Boolean get() = url != null

    /** Lesen ab [startUs] auf einem eigenen Thread (für Generation [gen] des Aufrufers). */
    fun start(gen: Int, startUs: Long, first: Boolean, guard: (String, () -> Unit) -> Unit) {
        val target = session
        val priority = if (target.live) NetworkPrefetch.SUPPLY_PRIORITY else Thread.NORM_PRIORITY
        thread = thread(name = "dna-net", isDaemon = true, priority = priority) { guard("Lesen") { target.readerLoop(gen, startUs, first) } }
    }

    /** Laufenden Abruf abbrechen (Spulen, Stopp); die Quelle eines Films bleibt für das nächste [start]. Wartet nie. */
    fun stop() {
        session.abort()
        thread?.interrupt()
        thread = null
    }

    /** Quelle schließen. Wartet nie (läuft im Hauptthread). */
    fun close() {
        val old = session
        old.closed = true
        old.abort()
        old.byteSource?.let { runCatching { it.close() } }
        session = Session().also { it.live = old.live }
    }

    private fun Session.readerLoop(gen: Int, startUs: Long, first: Boolean) {
        when (kind ?: detect(gen) ?: return) {
            SourceKind.LIVE_TS -> readLiveTs(gen)
            SourceKind.TS_FILE -> synchronized(lock) { readTsFile(gen, startUs) }
            SourceKind.CONTAINER -> synchronized(lock) { readContainer(gen, startUs, first) }
            SourceKind.HLS -> synchronized(lock) { while (!readHls(gen, startUs)) Unit }
        }
    }

    /** Art der Quelle: an der Adresse, sonst an den ersten Bytes. */
    private fun Session.detect(gen: Int): SourceKind? {
        val target = url ?: return null
        val path = target.substringBefore('?').lowercase()
        val ext = path.substringAfterLast('/').substringAfterLast('.', "")
        return when {
            ext == "m3u8" || ext == "m3u" -> SourceKind.HLS
            ext in setOf("mkv", "webm", "mk3d", "mka", "mp4", "m4v", "mov", "m4a", "3gp", "avi", "divx") -> SourceKind.CONTAINER
            ext in setOf("ts", "mts", "m2ts", "trp") -> if (liveHint) SourceKind.LIVE_TS else SourceKind.TS_FILE
            liveHint && target.startsWith("http://127.0.0.1") -> SourceKind.LIVE_TS
            else -> sniff(gen, target, liveHint)
        }.also { kind = it }
    }

    private fun Session.sniff(gen: Int, target: String, liveHint: Boolean): SourceKind? {
        return try {
            val request = Request.Builder().url(target).header("Range", "bytes=0-1023").apply { userAgent?.let { header("User-Agent", it) } }.build()
            val c = http.newCall(request)
            call = c
            c.execute().use { r ->
                if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
                val head = ByteArray(1024)
                val input = r.body.byteStream()
                var n = 0
                while (n < head.size) {
                    val k = input.read(head, n, head.size - n)
                    if (k < 0) break
                    n += k
                }
                val text = String(head, 0, n.coerceAtMost(16), Charsets.ISO_8859_1)
                foreignFormat(text)?.takeIf { !liveHint }?.let { format ->
                    // Früher wie MPEG-TS gelesen: Die App lud 25 s lang den Film herunter, ohne etwas zu finden, und das zweimal.
                    if (sink.alive(gen)) sink.onError("Dateiformat $format nicht unterstützt", fatal = true)
                    return null
                }
                when {
                    text.startsWith("#EXTM3U") -> SourceKind.HLS
                    MkvDemuxer.sniff(head) || AviDemuxer.sniff(head) || Mp4Demuxer.sniff(head) -> SourceKind.CONTAINER
                    else -> if (liveHint) SourceKind.LIVE_TS else SourceKind.TS_FILE
                }
            }
        } catch (e: Exception) {
            if (!sink.alive(gen)) return null
            // Unbekannt: Live wie bisher als TS versuchen.
            if (liveHint) SourceKind.LIVE_TS else {
                sink.onError("Stream nicht erreichbar (${e.message})", fatal = true)
                null
            }
        }
    }

    /** Medienzeit aus einer Quellzeit (Film als HLS). */
    private fun Session.rebase(sample: Sample): Sample {
        if (timeBaseUs == Long.MIN_VALUE || rebaseToUs != Long.MIN_VALUE) {
            val to = if (rebaseToUs != Long.MIN_VALUE) rebaseToUs else 0L
            timeBaseUs = sample.timeUs - to
            rebaseToUs = Long.MIN_VALUE
        }
        return Sample(sample.track, sample.data, sample.timeUs - timeBaseUs, sample.keyframe, sample.audio, sample.durationUs)
    }

    /** Gleicht Sprünge der Senderuhr aus (Neuverbinden, Neustart beim Anbieter), siehe [LiveTimeline]. */
    private fun liveTimeline(gen: Int) = LiveTimeline(
        lastMediaUs = { sink.lastMediaUs },
        note = { text, forApp -> if (forApp) sink.onInfo(text) else DnaLog.i(TAG, text) },
        output = { sink.onSample(it, gen) },
    )

    private fun Session.readLiveTs(gen: Int) {
        var attempt = 0
        val timeline = liveTimeline(gen)
        val demuxer = TsDemuxer(object : TsDemuxer.Output {
            override fun onTracks(tracks: List<Track>) = sink.onTracks(tracks)
            override fun onSample(sample: Sample) = timeline.accept(sample)
            override fun onService(service: StreamService) = sink.onStreamService(service)
            override fun onEvent(event: StreamEvent) = sink.onStreamEvent(event)
        })
        val buffer = ByteArray(64 * 1024)
        var first = true
        var received = false
        // Anbieter beendet kurz nach dem Verbinden: Wartezeit wächst (sonst Neuverbinden im Sekundentakt, siehe LiveTimeshift).
        var quickCloses = 0
        var connectedAt = 0L
        /** Ablehnungen des Anbieters in Folge (siehe ProviderRefusal). */
        var refusals = 0
        var refusalCode = 0
        val start = LiveStart(http, config.connectMs)
        live = true
        sink.onPrepared(-1, false, true)
        while (sink.alive(gen)) {
            val target = (if (first) url else reconnectUrl ?: url) ?: return
            first = false
            /** Von dieser Verbindung kam schon etwas. */
            var delivered = false
            /** Vielleicht ist nur der Zugang noch belegt. */
            var ask = false
            var failure: String? = null
            var note = "Anbieter hat die Verbindung beendet – verbinde neu …"
            // Die eigene Aufzeichnung antwortet immer sofort.
            val direct = NetRate.isNetwork(de.ayutv.data.net.AppProxy.hostOf(target).orEmpty())
            liveStart = start.takeIf { direct }
            try {
                val request = Request.Builder().url(target).apply { userAgent?.let { header("User-Agent", it) } }.build()
                val current = (if (direct) start.client() else http).newCall(request)
                call = current
                if (closed || !sink.alive(gen)) return
                val response = current.execute()
                if (!response.isSuccessful) {
                    val code = response.code
                    response.close()
                    // 5xx: kurzer Backoff, dann neu versuchen (temporäre Fehler). Ablehnungen (Limit) warten unten länger.
                    if (code in 500..599 && !ProviderRefusal.isRefusal(code)) {
                        DnaLog.w(TAG, "HTTP $code – warte kurz und verbinde neu")
                        Thread.sleep(if (code == 509) 1500L else if (code == 429) 2500L else 1200L)
                    }
                    throw IOException("HTTP $code")
                }
                val network = NetRate.isNetwork(response.request.url.host)
                if (direct) response.body.source().timeout().timeout(http.readTimeoutMillis.toLong(), java.util.concurrent.TimeUnit.MILLISECONDS)
                val stream = response.body.byteStream()
                val sender = try {
                    // Aus der eigenen Aufzeichnung kommt nur noch Geprüftes.
                    if (network) SenderCheck.admit(target, stream) else stream
                } catch (e: Throwable) {
                    current.cancel()
                    response.close()
                    throw e
                }
                // Eigener Netz-Thread liest die Verbindung ständig leer (4K: kein Stau beim Anbieter, keine Trennung). Nur er schließt sie auch.
                val input = NetworkPrefetch(sender, config.prefetchBytes, current::cancel, countRate = network)
                if (!direct) attempt = 0
                refusals = 0
                connectedAt = (System.nanoTime() / 1_000_000)
                // Immer schließen, auch wenn das Warten auf Platz unterbrochen wird (angehaltenen Sender verlassen): Sein Thread
                // wartete sonst für immer auf einen freien Ring und hielt ihn fest – bis zu 48 MB.
                input.use {
                    while (sink.alive(gen)) {
                        sink.awaitRoom(gen, if (live) config.liveBufferUs else config.vodBufferUs)
                        val n = input.read(buffer)
                        if (n < 0) break
                        if (!received) VpnRefusal.delivered(target)
                        received = true
                        if (!delivered) {
                            delivered = true
                            attempt = 0
                            start.received()
                        }
                        demuxer.feed(buffer, 0, n)
                        SupplyTrace.parsed(n)
                    }
                }
                demuxer.flush()
                if (!sink.alive(gen)) return
                val lasted = (System.nanoTime() / 1_000_000) - connectedAt
                if (network) SenderCheck.ended(target, lasted)
                quickCloses = if (lasted < 10_000) quickCloses + 1 else 0
                if (direct && !delivered) {
                    start.failed(null)
                    ask = start.mayBeBusy
                }
            } catch (e: InterruptedException) {
                return
            } catch (e: SenderCheck.Substitute) {
                // Nur diese Verbindung taugt nichts, der Sender ist in Ordnung: ohne Meldung neu holen, bis er selbst kommt.
                if (!sink.alive(gen)) return
                try { Thread.sleep(SenderCheck.rejected(target, http, userAgent) { sink.alive(gen) }) } catch (_: InterruptedException) { return }
                if (full(target)) return
                continue
            } catch (e: Exception) {
                if (!sink.alive(gen)) return
                attempt++
                failure = e.message
                refusalCode = ProviderRefusal.codeOf(e.message) ?: 0
                if (refusalCode != 0) refusals++ else refusals = 0
                if (direct && !delivered) start.failed(e)
                DnaLog.i(TAG, "Netz: ${e.message}")
                val known = !received && (StreamStop.known(e.message, target) || VpnRefusal.certain(e.message, target, refusals))
                if (known) {
                    sink.onError(LiveStart.report(e.message), fatal = true)
                    return
                }
                ask = direct && refusals >= 2 && !ProviderRefusal.byAddress(refusalCode)
                note = "Verbindung unterbrochen: ${start.trouble?.text ?: e.message ?: e.javaClass.simpleName} – verbinde neu ($attempt/$MAX_ATTEMPTS) …"
            }
            // Ein belegter Zugang wird wieder frei: beim Anbieter nachfragen statt blind zu warten.
            var busy: Boolean? = null
            if (ask) {
                busy = try { SenderCheck.awaitFree(target, http, userAgent) { sink.alive(gen) } } catch (_: InterruptedException) { return }
                if (!sink.alive(gen)) return
                start.account(busy)
            }
            if (busy == true) {
                if (full(target)) return
                attempt = 0
            } else if (attempt >= MAX_ATTEMPTS || direct && start.inVain) {
                sink.onError(LiveStart.report(start.trouble?.text ?: failure), fatal = true)
                return
            } else sink.onInfo(note)
            // Neu verbinden: Läuft die Uhr des Senders weiter, nahtlos anschließen (doppelt Geliefertes fällt weg),
            // sonst lückenlos ab dem nächsten Schlüsselbild. Der Bild-Decoder bleibt in beiden Fällen.
            demuxer.reset()
            timeline.interrupted()
            if (busy == true) continue
            val waitMs = if (refusals > 0) ProviderRefusal.waitMs(refusals) else maxOf(minOf(500L * attempt, 3_000L), minOf(300L * quickCloses, 2_000L))
            if (refusals > 0) {
                DnaLog.w(TAG, ProviderRefusal.describe(refusalCode, waitMs))
                sink.onInfo(ProviderRefusal.describe(refusalCode, waitMs))
            }
            runCatching { Thread.sleep(waitMs) }
        }
    }

    /** Neben diesem läuft schon ein Sender ([Config.alone]), und der Zugang bleibt belegt: Dann gibt es hier nichts zu sehen. */
    private fun full(target: String): Boolean {
        if (config.alone || SenderCheck.busyMs(target) == 0L) return false
        sink.onError(LiveStart.report(LiveStart.FULL), fatal = true)
        return true
    }

    private fun Session.openByteSource(): ByteSource {
        byteSource?.let { return it }
        val target = url ?: throw IOException("keine Adresse")
        // Datei: „file:…“, „/…“ oder unter Windows „C:\…“.
        return if (target.startsWith("file:") || target.startsWith("/") || WINDOWS_PATH.matches(target.take(3))) {
            FileByteSource(java.io.File(if (target.startsWith("file:")) java.net.URI(target).path else target)).also { byteSource = it }
        } else HttpByteSource(http, target, userAgent).also {
            // Vor dem Verbinden bekannt machen: Nur so bricht [stop] auch die erste Anfrage ab.
            byteSource = it
            if (closed) it.close()
            try {
                it.connect()
            } catch (e: IOException) {
                byteSource = null
                throw e
            }
        }
    }

    private fun Session.readContainer(gen: Int, startUs: Long, first: Boolean) {
        var announced = container != null
        try {
            var demuxer = container
            if (demuxer == null) {
                val reader = SourceReader(openByteSource())
                val head = ByteArray(16)
                reader.readFully(head)
                reader.seek(0)
                demuxer = when {
                    MkvDemuxer.sniff(head) -> MkvDemuxer(reader)
                    AviDemuxer.sniff(head) -> AviDemuxer(reader)
                    // Etwas unter dem Vorrat bleiben: Sonst gälte er als voll, bevor die spätere Spur an der Reihe ist.
                    else -> Mp4Demuxer(reader, config.filmReachBytes, config.vodBufferUs - REACH_MARGIN_US)
                }
                // Kopf und Verzeichnis: nur springen, wenn der Server das kann – sonst lüde die App die halbe Datei, bevor sie anfängt.
                val remote = byteSource as? HttpByteSource
                remote?.skipLimit = HEADER_SKIP_LIMIT
                val info = try { demuxer.init() } finally { remote?.skipLimit = Long.MAX_VALUE }
                var canJump = info.seekable && remote?.rangeSupported != false
                if (!sink.alive(gen)) return
                container = demuxer
                durationUs = info.durationUs
                live = false
                sink.onTracks(info.tracks)
                if (info.texts.isNotEmpty()) sink.onTextIndex(info.texts)
                var resumed: Sample? = null
                if (startUs > 0 && canJump) {
                    demuxer.seek(startUs)
                    // Stand das Verzeichnis vorn, zeigt erst dieser Sprung, ob der Server ihn kann. Sonst lüde die App den Film bis
                    // zur gemerkten Stelle ganz herunter, bevor sie anfängt.
                    if (remote != null && !remote.rangeConfirmed) {
                        remote.skipLimit = HEADER_SKIP_LIMIT
                        try {
                            resumed = demuxer.read()
                        } catch (_: HttpByteSource.NoRangeException) {
                            canJump = false
                            demuxer.seek(0)
                        } finally {
                            remote.skipLimit = Long.MAX_VALUE
                        }
                        if (!sink.alive(gen)) return
                    }
                }
                seekable = canJump
                sink.onPrepared(info.durationUs, canJump, false)
                announced = true
                if (startUs > 0 && !canJump) sink.onInfo(STARTS_OVER)
                resumed?.let { sink.onSample(it, gen) }
            } else {
                demuxer.seek(startUs)
            }
            while (sink.alive(gen)) {
                sink.awaitRoom(gen, if (live) config.liveBufferUs else config.vodBufferUs)
                if (!sink.alive(gen)) return
                val sample = demuxer.read() ?: break
                sink.onSample(sample, gen)
            }
            if (sink.alive(gen)) sink.onEnded(gen)
        } catch (e: InterruptedException) {
            return
        } catch (e: Exception) {
            if (!sink.alive(gen)) return
            DnaLog.i(TAG, "Datei: ${e.javaClass.simpleName} ${e.message}")
            when {
                container == null && e is AviDemuxer.Unsupported -> sink.onError("Dateiformat ${e.message} nicht unterstützt", fatal = true)
                container == null -> sink.onError("Datei lässt sich nicht lesen (${e.message})", fatal = true)
                // Datei hört mitten in einer Probe auf (unvollständig hochgeladen): Mehr gibt es nicht.
                e is java.io.EOFException -> sink.onEnded(gen)
                // Früher galt das als Ende des Films: Er schloss sich mittendrin bzw. die nächste Folge begann.
                else -> sink.onBroken("Verbindung zum Film abgebrochen (${e.message})", gen)
            }
        } finally {
            // Unterbrochen, bevor der Film gemeldet war (gespult, neu gestartet): Der nächste Anlauf meldet ihn.
            if (!announced) container = null
        }
    }

    private fun Session.readTsFile(gen: Int, startUs: Long) {
        try {
            val source = openByteSource()
            val reader = SourceReader(source)
            if (tsFileBaseUs == Long.MIN_VALUE) {
                // Die Dauer steht nur am Dateiende. Kann der Server nicht springen, lüde die App dafür den ganzen Film, bevor er
                // anfängt: dann lieber ohne Dauer und ohne Spulen sofort loslegen.
                val remote = source as? HttpByteSource
                remote?.skipLimit = TS_END_SKIP_LIMIT
                val (firstUs, lastUs) = try { tsTimes(reader) } finally { remote?.skipLimit = Long.MAX_VALUE }
                if (!sink.alive(gen)) return
                tsFileBaseUs = firstUs
                durationUs = if (lastUs > firstUs) lastUs - firstUs else -1
                seekable = source.length > 0 && durationUs > 0 && remote?.rangeSupported != false
                live = false
                sink.onPrepared(durationUs, seekable, false)
                if (startUs > 0 && !seekable) sink.onInfo(STARTS_OVER)
            }
            val length = source.length
            val startByte = if (startUs > 0 && seekable && length > 0) {
                ((length * (startUs.toDouble() / durationUs)).toLong() / 188) * 188
            } else 0L
            reader.seek(startByte)
            val demuxer = TsDemuxer(object : TsDemuxer.Output {
                override fun onTracks(tracks: List<Track>) = sink.onTracks(tracks)
                override fun onSample(sample: Sample) =
                    sink.onSample(Sample(sample.track, sample.data, sample.timeUs - tsFileBaseUs, sample.keyframe, sample.audio, sample.durationUs), gen)
            })
            val buffer = ByteArray(188 * 256)
            while (sink.alive(gen)) {
                sink.awaitRoom(gen, if (live) config.liveBufferUs else config.vodBufferUs)
                if (!sink.alive(gen)) return
                var n = 0
                while (n < buffer.size) {
                    val b = reader.readByte()
                    if (b < 0) break
                    buffer[n++] = b.toByte()
                }
                if (n == 0) break
                demuxer.feed(buffer, 0, n)
                if (n < buffer.size) break
            }
            demuxer.flush()
            if (sink.alive(gen)) sink.onEnded(gen)
        } catch (e: InterruptedException) {
            return
        } catch (e: Exception) {
            if (!sink.alive(gen)) return
            if (tsFileBaseUs == Long.MIN_VALUE) sink.onError("Datei lässt sich nicht lesen (${e.message})", fatal = true)
            else sink.onBroken("Verbindung zum Film abgebrochen (${e.message})", gen)
        }
    }

    /** Erste und letzte Zeit einer TS-Datei (Anfang und Ende lesen). */
    private fun tsTimes(reader: SourceReader): Pair<Long, Long> {
        var firstUs = Long.MIN_VALUE
        var lastUs = Long.MIN_VALUE
        fun scan(from: Long, bytes: Int, keepFirst: Boolean) {
            reader.seek(from)
            val data = ByteArray(bytes)
            var n = 0
            while (n < bytes) {
                val b = reader.readByte()
                if (b < 0) break
                data[n++] = b.toByte()
            }
            TsDemuxer(object : TsDemuxer.Output {
                override fun onTracks(tracks: List<Track>) = Unit
                override fun onSample(sample: Sample) {
                    if (keepFirst && firstUs == Long.MIN_VALUE) firstUs = sample.timeUs
                    if (sample.timeUs > lastUs) lastUs = sample.timeUs
                }
            }).apply { feed(data, 0, n); flush() }
        }
        scan(0, 2 * 1024 * 1024, keepFirst = true)
        val length = reader.length
        if (length > 4 * 1024 * 1024) {
            lastUs = Long.MIN_VALUE
            try {
                scan(((length - 3 * 1024 * 1024) / 188) * 188, 3 * 1024 * 1024, keepFirst = false)
            } catch (_: HttpByteSource.NoRangeException) {
                // Dauer unbekannt.
            } catch (e: HttpByteSource.FinalHttpException) {
                // Nur das Ende gibt es dort nicht (Datei unvollständig): Der Anfang läuft trotzdem.
                DnaLog.i(TAG, "TS-Datei: Ende nicht lesbar (${e.message}) – Dauer unbekannt")
            }
        }
        return (if (firstUs == Long.MIN_VALUE) 0 else firstUs) to lastUs
    }

    /** false = gleich noch einmal: Statt des Senders kam ein Ersatzfilm. */
    private fun Session.readHls(gen: Int, startUs: Long): Boolean {
        try {
            val loader = hls?.takeIf { it.media != null } ?: HlsLoader(http, userAgent, { sink.alive(gen) }, config.maxVideoHeight, config.maxBandwidth, config.audioLanguage).also {
                // Vor dem Laden bekannt machen: Nur so bricht [stop] auch die erste Anfrage ab.
                hls = it
                it.open(url ?: return true)
            }
            loader.running = { !closed && sink.alive(gen) }
            if (!sink.alive(gen)) return true
            live = loader.live
            durationUs = if (loader.live) -1 else loader.media?.durationUs ?: -1
            seekable = !loader.live && durationUs > 0
            sink.onPrepared(durationUs, seekable, loader.live)
            var segment = loader.firstSegment(startUs) ?: run { sink.onEnded(gen); return true }
            // Live: lückenlos, auch wenn die Uhr ohne Ankündigung springt. Filme: Stelle des Abschnitts in der Liste.
            val timeline = if (loader.live) liveTimeline(gen) else null
            fun deliver(sample: Sample) = if (timeline != null) timeline.accept(sample) else sink.onSample(rebase(sample), gen)
            // Ton in eigener Liste: Der Abschnitt wird gesammelt und mit dem Ton zusammen weitergegeben.
            var sound = loader.audio?.let { list ->
                HlsSound(list, loader.audioRendition ?: return@let null, segment, loader.media ?: return@let null) { !closed && sink.alive(gen) }
            }
            val collected = ArrayList<Sample>()
            var pictureTracks: List<Track> = emptyList()
            var announced: List<Track>? = null
            fun gotTracks(tracks: List<Track>) = if (sound == null) sink.onTracks(tracks) else pictureTracks = tracks
            fun gotSample(sample: Sample) { if (sound == null) deliver(sample) else collected += sample }
            /** Gesammeltes weitergeben, dazwischen der Ton, der zu diesen Bildern gehört. */
            fun passOn(durationUs: Long) {
                val own = sound ?: return
                val doubled = pictureTracks.any { it.codec.kind == Kind.AUDIO }
                if (!doubled) own.load(collected, durationUs)
                val all = if (doubled) pictureTracks else pictureTracks + own.tracks
                if (all.isNotEmpty() && all != announced) {
                    announced = all
                    sink.onTracks(all)
                }
                own.merge(collected, ::deliver)
                collected.clear()
                // Der Ton steckt doch schon im Bild-Strom: Die eigene Liste braucht es nicht.
                if (doubled) sound = null
            }
            val tsDemuxer = TsDemuxer(object : TsDemuxer.Output {
                override fun onTracks(tracks: List<Track>) = gotTracks(tracks)
                override fun onSample(sample: Sample) = gotSample(sample)
                override fun onService(service: StreamService) = sink.onStreamService(service)
                override fun onEvent(event: StreamEvent) = sink.onStreamEvent(event)
            })
            rebaseToUs = segment.startUs
            var failures = 0
            var fmp4Tracks = false
            while (sink.alive(gen)) {
                sink.awaitRoom(gen, if (live) config.liveBufferUs else config.vodBufferUs)
                if (!sink.alive(gen)) return true
                val data = try {
                    loader.load(segment)
                } catch (e: SenderCheck.Substitute) {
                    throw e
                } catch (e: IOException) {
                    if (!sink.alive(gen)) return true
                    failures++
                    // Live: Diesen Abschnitt gibt es nicht (mehr) – der nächste zählt. Früher hing der Sender 10 s daran und startete dann neu.
                    if (live && failures == 2 && GONE.any { it in e.message.orEmpty() }) {
                        DnaLog.i(TAG, "Abschnitt fehlt beim Anbieter (${e.message}) – überspringe ihn")
                        // Das letzte Bild davor ist vollständig: ausgeben, sonst ginge es mit der Lücke verloren.
                        tsDemuxer.flush()
                        segment = loader.nextSegment() ?: break
                        failures = 0
                        continue
                    }
                    if (failures > 6) throw e
                    sink.onInfo("Abschnitt nicht geladen (${e.message}) – neuer Versuch")
                    Thread.sleep(minOf(500L * failures, 3_000L))
                    continue
                }
                failures = 0
                if (segment.discontinuity) {
                    sound?.rest(::deliver)
                    sound?.newClock()
                    tsDemuxer.reset()
                    if (timeline != null) timeline.newClock() else rebaseToUs = segment.startUs
                }
                val init = loader.init(segment)
                if (init != null || Mp4Demuxer.sniff(data)) {
                    // fMP4-Abschnitt: Kopf + Abschnitt zusammen lesen.
                    val demuxer = Mp4Demuxer(SourceReader(ArrayByteSource((init ?: ByteArray(0)) + data)))
                    val info = demuxer.init()
                    if (!fmp4Tracks) { gotTracks(info.tracks); fmp4Tracks = true }
                    while (sink.alive(gen)) {
                        val s = demuxer.read() ?: break
                        gotSample(s)
                    }
                } else {
                    tsDemuxer.feed(data, 0, data.size)
                    SupplyTrace.parsed(data.size)
                }
                passOn(segment.durationUs)
                segment = loader.nextSegment() ?: break
            }
            tsDemuxer.flush()
            if (sink.alive(gen)) {
                passOn(0)
                sound?.rest(::deliver)
                sink.onEnded(gen)
            }
        } catch (e: InterruptedException) {
            return true
        } catch (e: SenderCheck.Substitute) {
            val target = url
            if (!sink.alive(gen) || target == null) return true
            // Diese Liste gehört zum Ersatzfilm: Die nächste ist vielleicht die des Senders.
            hls = null
            try { Thread.sleep(SenderCheck.rejected(target, http, userAgent) { sink.alive(gen) }) } catch (_: InterruptedException) { return true }
            return !sink.alive(gen)
        } catch (e: Exception) {
            if (!sink.alive(gen)) return true
            DnaLog.i(TAG, "HLS: ${e.message}")
            sink.onError("HLS nicht abspielbar (${e.message})", fatal = true)
        }
        return true
    }

    companion object {
        /** Film in einem Format, das die Engine nicht liest – erkannt am Dateianfang; null = lesbar oder unbekannt. */
        internal fun foreignFormat(head: String): String? = when {
            head.startsWith("FLV") -> "FLV"
            head.startsWith("0&\u00B2u\u008Ef\u00CF\u0011") -> "WMV"
            head.startsWith(".RMF") -> "RealMedia"
            else -> null
        }

        private const val TAG = "DnaReader"
        private const val MAX_ATTEMPTS = 8
        /** Antworten für einen HLS-Abschnitt, den es nicht (mehr) gibt. */
        private val GONE = listOf("HTTP 404", "HTTP 410")
        /** Kopf einer Datei lesen: kann der Server nicht springen, höchstens so weit überlesen (Anfang größer Kopfdaten). */
        private const val HEADER_SKIP_LIMIT = 32L * 1024 * 1024
        /** Nur für die Dauer einer TS-Datei: kleine Dateien ruhig überlesen, sonst ohne Dauer anfangen. */
        private const val TS_END_SKIP_LIMIT = 4L * 1024 * 1024
        private const val STARTS_OVER = "Server kann nicht springen – Film beginnt von vorn"
        private const val REACH_MARGIN_US = 8_000_000L
        private val WINDOWS_PATH = Regex("""[A-Za-z]:[\\/]""")
    }
}

/** Film: weniger Vorrat als das von Bild oder Ton gilt als „fast nichts“. */
private const val STARVED_US = 2_000_000L

/** Vorrat einer Spur (letzte Probe [lastUs], null = leer) reicht bei [nowUs] keine [STARVED_US] weit. */
internal fun trackStarved(lastUs: Long?, nowUs: Long): Boolean = lastUs == null || lastUs < nowUs + STARVED_US
