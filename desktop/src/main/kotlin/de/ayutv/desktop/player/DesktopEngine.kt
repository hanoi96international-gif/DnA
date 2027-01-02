package de.ayutv.desktop.player

import de.ayutv.player.dna.engine.AudioDrift
import de.ayutv.player.dna.engine.Codec
import de.ayutv.player.dna.engine.ContestResults
import de.ayutv.player.dna.engine.DecoderContest
import de.ayutv.player.dna.engine.DnaReader
import de.ayutv.player.dna.engine.DolbyVision
import de.ayutv.player.dna.engine.DvColor
import de.ayutv.player.dna.engine.DvColorReader
import de.ayutv.player.dna.engine.FieldPairs
import de.ayutv.player.dna.engine.FieldTimes
import de.ayutv.player.dna.engine.H264Sps
import de.ayutv.player.dna.engine.LateSkip
import de.ayutv.player.dna.engine.PcmStretch
import de.ayutv.player.dna.engine.SoundAhead
import de.ayutv.player.dna.engine.Splice
import de.ayutv.player.dna.engine.SteadyClock
import de.ayutv.player.dna.engine.StreamEvent
import de.ayutv.player.dna.engine.StreamService
import de.ayutv.player.dna.engine.HandoverTime
import de.ayutv.player.dna.engine.KeyTarget
import de.ayutv.player.dna.engine.Kind
import de.ayutv.player.dna.engine.Sample
import de.ayutv.player.dna.engine.SpareAudio
import de.ayutv.player.dna.engine.SubtitleImage
import de.ayutv.player.dna.engine.TextIndex
import de.ayutv.player.dna.engine.TimelineJump
import de.ayutv.player.dna.engine.Track
import de.ayutv.player.dna.engine.VideoConfig
import de.ayutv.player.dna.engine.trackStarved
import de.ayutv.player.dna.engine.UsualCosts
import org.bytedeco.ffmpeg.avcodec.AVCodecContext
import org.bytedeco.ffmpeg.avcodec.AVPacket
import org.bytedeco.ffmpeg.avfilter.AVFilterContext
import org.bytedeco.ffmpeg.avfilter.AVFilterGraph
import org.bytedeco.ffmpeg.avutil.AVBufferRef
import org.bytedeco.ffmpeg.avutil.AVFrame
import org.bytedeco.ffmpeg.global.avcodec.*
import org.bytedeco.ffmpeg.global.avfilter.*
import org.bytedeco.ffmpeg.global.avutil.*
import org.bytedeco.ffmpeg.global.swresample.*
import org.bytedeco.ffmpeg.global.swscale.*
import org.bytedeco.ffmpeg.swresample.SwrContext
import org.bytedeco.ffmpeg.swscale.SwsContext
import org.bytedeco.javacpp.BytePointer
import okhttp3.OkHttpClient
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.roundToInt

/**
 * DNA Engine für Windows: dieselben eigenen Leser wie auf Android ([DnaReader]: Live-TS mit Neuverbinden, MKV, MP4, HLS,
 * TS-Dateien), dekodiert mit FFmpeg – Bild auf der Grafikkarte (D3D11VA, sonst auf dem Prozessor mit mehreren Kernen),
 * Halbbilder (1080i/576i) mit voller Bildrate entflochten, Ton über [SoundLine]. Der Ton ist der Taktgeber, jedes Bild
 * kommt zu seiner Zeit. Dekodiert wird auf Vorrat, gezeigt auf einem eigenen Thread ([Pictures]): Ein aufwendiges Bild hält so
 * nicht das nächste auf. Reicht der Rechner nicht, fallen Bilder weg, auf die sich kein anderes bezieht ([LateSkip]).
 *
 * Bilder gehen als YUV-Ebenen an [Output.onFrame] (die Oberfläche rechnet die Farben per Shader um, auch HDR).
 */
class DesktopEngine(
    private val http: OkHttpClient,
    private val output: Output,
    /** Siehe [DnaReader.Config.alone]. */
    alone: Boolean = true,
    /** Tonausgang für eine Abtastrate (null = der des Systems; Tests geben einen eigenen). */
    private val audioOutput: ((rate: Int) -> SoundLine?)? = null,
) {
    interface Output {
        fun onPrepared(durationMs: Long, seekable: Boolean, live: Boolean)
        fun onTracks(video: Track?, audio: List<Track>, text: List<Track>, selectedAudio: Track?)
        fun onFrame(frame: Frame)
        fun onBuffering(buffering: Boolean)
        fun onEnded()
        fun onError(message: String)
        fun onInfo(text: String)
        /** Was der Sender im Strom mitschickt: seinen Namen, die laufende und die nächste Sendung. */
        fun onStreamService(service: StreamService) = Unit
        fun onStreamEvent(event: StreamEvent) = Unit
        /** Dekodierter Ton (Stereo, 16 Bit), Medienzeit des ersten Samples – für die Auswertung der Sprache. */
        fun onPcm(data: ByteArray, frames: Int, rate: Int, timeUs: Long) = Unit
    }

    /** Ein Bild (Ebenen schon als Bilder für den Shader) und seine Medienzeit. */
    class Frame(val yuv: YuvFrame, val timeUs: Long)

    class Config(
        val liveBufferUs: Long = 8_000_000,
        val vodBufferUs: Long = 30_000_000,
        val maxBufferBytes: Long = 256L * 1024 * 1024,
        val startBufferUs: Long = 1_200_000,
        /** AUTO = wie dekodiert, sonst eine feste Ablage (I420, NV12, P010). */
        val layout: String = "AUTO",
        val hardware: Boolean = true,
    )

    @Volatile var config = Config()
    /** HDR: AUTO (aus dem Stream), PQ, HLG, OFF. */
    @Volatile var hdrMode = "AUTO"
    /** HDR-Art des zuletzt gezeigten Bildes. */
    @Volatile var transfer = YuvVideo.Transfer.SDR; private set
    /** Der Film ist in Dolby Vision Profil 5, seine Farben rechnet die App um. */
    @Volatile var dolbyVision = false; private set
    @Volatile var layout = YuvVideo.Layout.I420; private set
    private val running = AtomicBoolean(false)
    @Volatile private var generation = 0
    @Volatile private var paused = false
    @Volatile var volume = 1f
    @Volatile var muted = false
    /** Läuft vor jedem Bild auf dem Thread des Bild-Decoders: So lässt sich im Test ein zu langsamer nachstellen. */
    @Volatile internal var beforeDecode: () -> Unit = {}
    /** Nur für Messungen: an welcher Station das Bild zur Zeit (µs) gerade ist und was dort länger dauerte als gedacht. */
    @Volatile internal var steps: ((what: String, timeUs: Long) -> Unit)? = null
    /** Nur für Tests ohne Windows: Der erste Decoder gilt als der der Grafikkarte. */
    @Volatile internal var pretendsCard = false
    /** Soll gerade die Grafikkarte dekodieren? */
    internal val decodesOnCard: Boolean get() = asksCard && !onProcessor
    /** Die Grafikkarte kommt nicht nach: Schafft der Prozessor mehr? */
    private val contest = DecoderContest()
    /** Art Bild, für die der Vergleich gilt, und ob er noch nicht entschieden ist. */
    @Volatile private var contestKind: String? = null
    @Volatile private var contestOpen = false
    /** Der Prozessor gewann einmal, jetzt fängt noch einmal die Grafikkarte an: Kommt sie nach, war es Zufall. */
    @Volatile private var contestInDoubt = false
    /** Der Prozessor dekodiert anstelle der Grafikkarte, weil er mehr schafft oder es gerade zeigen darf. */
    @Volatile private var onProcessor = false
    /** So oft war der Tonausgang leergelaufen. */
    @Volatile private var soundGaps = 0
    /** So oft ging es nach einem Sprung nahtlos weiter ([Splice]). */
    internal val splices = java.util.concurrent.atomic.AtomicInteger()
    /** Ton später (positiv) bzw. früher, ms. */
    @Volatile var audioDelayMs = 0L
    /** So lange (µs) braucht ein Bild nach [Output.onFrame] noch bis auf den Bildschirm, siehe [PictureDelay]. */
    @Volatile var pictureDelayUs: (untilUs: Long) -> Long = { 0 }
    /** So groß ist das Bild zu sehen, wenn es der Prozessor zeichnet: Dann wird es schon hier fertig ([ReadyPicture]). null = es zeichnet die Grafikkarte. */
    @Volatile internal var shownArea: () -> ShownArea? = { null }

    /** Dasselbe im Mittel: Ein Bild, das knapper fertig ist, kommt nach seinem Ton auf den Bildschirm. */
    @Volatile var meanDelayUs: () -> Long = { 0 }
    private val toScreenUs: Long get() = if (clock.audio != null) meanDelayUs() else 0
    /** Sagt die Oberfläche gerade Bescheid ([pictureSeen]), wenn das erste Bild zu sehen ist? */
    @Volatile var reportsPicture: () -> Boolean = { false }
    /** Das erste Bild ist abgegeben, aber noch nicht zu sehen. */
    @Volatile var awaitsPicture = false; private set

    /** Das erste Bild ist auf dem Bildschirm (jeder Thread). */
    fun pictureSeen() {
        awaitsPicture = false
    }

    /** Klangregelung je Band (dB, 10 Bänder 31 Hz … 16 kHz), null = aus. */
    @Volatile var equalizer: FloatArray? = null
    /** Nachtmodus/Dialoge: Dynamik zusammendrücken. */
    @Volatile var compressor = false
    /** Halbbilder in volle Bildrate umrechnen (aus: 25 Bilder mit Kämmen, so wie sie kommen). */
    @Volatile var smoothHalfFrames = true
    /** Lautstärke angleichen (langsame Regelung). */
    @Volatile var normalize = false

    private val lock = Object()
    private val videoQueue = ArrayDeque<Sample>()
    private val audioQueue = ArrayDeque<Sample>()
    private var queuedBytes = 0L
    @Volatile private var inputEnded = false
    @Volatile private var lastMediaUs = 0L
    @Volatile private var seekTargetUs = 0L
    @Volatile private var endedSent = false
    @Volatile var durationUs = -1L; private set
    @Volatile var seekable = false; private set
    @Volatile var live = true; private set

    @Volatile var videoTrack: Track? = null; private set
    @Volatile var audioTracks: List<Track> = emptyList(); private set
    @Volatile var textTracks: List<Track> = emptyList(); private set
    @Volatile var audioTrack: Track? = null; private set
    @Volatile private var preferredAudioLanguage: String? = null

    /** Fertige Bilder dieses Laufs, die auf ihre Zeit warten. */
    @Volatile private var pictures: Pictures? = null
    /** Zeit des neuesten empfangenen Bildes. */
    @Volatile private var newestVideoUs = Long.MIN_VALUE

    private var videoThread: Thread? = null
    private var pictureThread: Thread? = null
    private var audioThread: Thread? = null

    /** Einblendungen der Untertitelspuren im ganzen Film laut Verzeichnis der Datei, gleich beim Öffnen. */
    @Volatile var textIndexes: List<TextIndex> = emptyList(); private set

    /** Untertitel aller Spuren (beim Lesen, also mit Vorlauf). */
    val subtitles = DesktopSubtitles()

    // Zahlen für die Stream-Info.
    @Volatile var renderedFrames = 0L; private set
    private val dropped = java.util.concurrent.atomic.AtomicLong()
    val droppedFrames: Long get() = dropped.get()
    @Volatile var decoderName = ""; private set
    @Volatile var audioDecoderName = ""; private set
    @Volatile var hardwareDecoding = false; private set
    @Volatile var deinterlacing = false; private set
    @Volatile var frameRate = 0.0; private set
    private val bytesWindow = ArrayDeque<Pair<Long, Int>>()
    val inputKbps: Int
        get() = synchronized(bytesWindow) {
            forgetOldBytes(System.currentTimeMillis())
            (bytesWindow.sumOf { it.second.toLong() } * 8 / 3_000).toInt()
        }

    /** Gelesene Bytes merken. Aufgeräumt wird hier: die Anzeige fragt nur, solange die Stream-Info offen ist. */
    private fun countBytes(size: Int) = synchronized(bytesWindow) {
        val now = System.currentTimeMillis()
        bytesWindow.addLast(now to size)
        forgetOldBytes(now)
    }

    private fun forgetOldBytes(now: Long) {
        while (bytesWindow.isNotEmpty() && now - bytesWindow.first().first > 3_000) bytesWindow.removeFirst()
    }

    private val clock = Clock()
    val positionUs: Long get() = if (!clock.started) seekTargetUs else clock.nowUs().coerceAtLeast(0)
    val bufferedUs: Long get() = synchronized(lock) { bufferedAheadLocked() }

    /** Siehe [DnaReader.liveStart]. */
    internal val liveStart: de.ayutv.player.dna.engine.LiveStart? get() = reader.liveStart

    private val reader = DnaReader(http, DnaReader.Config(alone = alone), object : DnaReader.Sink {
        override fun alive(gen: Int) = this@DesktopEngine.alive(gen)
        override fun onPrepared(durationUs: Long, seekable: Boolean, live: Boolean) {
            this@DesktopEngine.durationUs = durationUs
            this@DesktopEngine.seekable = seekable
            this@DesktopEngine.live = live
            output.onPrepared(if (durationUs > 0) durationUs / 1000 else 0, seekable, live)
        }
        override fun onTracks(tracks: List<Track>) = handleTracks(tracks)
        override fun onTextIndex(texts: List<TextIndex>) {
            textIndexes = texts
        }
        override fun onSample(sample: Sample, gen: Int) = handleSample(sample, gen)
        override fun onEnded(gen: Int) = synchronized(lock) {
            // Unter der Sperre prüfen: Wurde inzwischen gespult, ist nicht der neue Abruf am Ende.
            if (gen == generation) {
                inputEnded = true
                (lock as Object).notifyAll()
            }
        }
        /** Verbindung mitten im Film weg: den Vorrat noch zeigen, dann als Fehler melden – nicht als Filmende (gesehen, nächste Folge). */
        override fun onBroken(message: String, gen: Int) = synchronized(lock) {
            if (gen == generation) brokenReason = message
            onEnded(gen)
        }
        override fun onError(message: String, fatal: Boolean) = if (fatal) output.onError(message) else output.onInfo(message)
        override fun onInfo(text: String) = output.onInfo(text)
        override fun onStreamService(service: StreamService) = output.onStreamService(service)
        override fun onStreamEvent(event: StreamEvent) = output.onStreamEvent(event)
        override fun onReconnect() {
            resetVideo = true
        }
        override fun awaitRoom(gen: Int, limitUs: Long) {
            val limit = if (live) config.liveBufferUs else config.vodBufferUs
            synchronized(lock) {
                while (alive(gen) && (queuedBytes > config.maxBufferBytes || bufferedAheadLocked() > limit && !starvedLocked())) (lock as Object).wait(50)
            }
        }
        override val lastMediaUs: Long get() = this@DesktopEngine.lastMediaUs
    })

    @Volatile private var resetVideo = false
    /** Beschädigte Untertitel wurden für diesen Stream schon gemeldet. */
    @Volatile private var badSubtitles = false
    /** Grund, wenn das Lesen abbrach statt am Ende der Datei anzukommen. */
    @Volatile private var brokenReason: String? = null

    private fun alive(gen: Int) = running.get() && gen == generation

    // ================================================================ Steuerung

    fun open(url: String, userAgent: String?, live: Boolean, startUs: Long) {
        stop()
        reader.open(url, userAgent, null, live)
        this.live = live
        durationUs = -1
        seekable = false
        videoTrack = null
        audioTracks = emptyList()
        textTracks = emptyList()
        textIndexes = emptyList()
        subtitles.clear()
        badSubtitles = false
        renderedFrames = 0
        dropped.set(0)
        frameRate = 0.0
        hardwareDecoding = false
        contestKind = null
        contestOpen = false
        onProcessor = false
        contest.reset()
        start(startUs.coerceAtLeast(0), first = true)
    }

    fun seekTo(us: Long) {
        if (!reader.hasUrl) return
        stop()
        start(us.coerceIn(0, if (durationUs > 0) durationUs else Long.MAX_VALUE), first = false)
    }

    private fun start(startUs: Long, first: Boolean) {
        if (!running.getAndSet(true)) Precedence.begin()
        val gen = ++generation
        seekTargetUs = startUs
        inputEnded = false
        endedSent = false
        brokenReason = null
        contest.interrupt()
        lastMediaUs = startUs
        clock.reset()
        resetVideo = false
        newestVideoUs = Long.MIN_VALUE
        val waiting = Pictures(gen)
        pictures = waiting
        output.onBuffering(true)
        reader.start(gen, startUs, first) { what, block -> guard(what, block) }
        videoThread = thread(name = "dna-video", isDaemon = true) { guard("Bild") { videoLoop(gen, waiting) } }
        pictureThread = thread(name = "dna-picture", isDaemon = true, priority = Thread.MAX_PRIORITY) { guard("Anzeige") { waiting.show() } }
        audioThread = thread(name = "dna-audio", isDaemon = true) { guard("Ton") { audioLoop(gen) } }
    }

    private fun guard(what: String, block: () -> Unit) {
        try {
            block()
        } catch (e: InterruptedException) {
            // beendet
        } catch (e: Throwable) {
            de.ayutv.desktop.Log.warn("DNA Engine, $what: $e")
            if (running.get()) output.onInfo("$what gestört: ${e.javaClass.simpleName}")
        }
    }

    fun setPaused(paused: Boolean) {
        this.paused = paused
        clock.setPaused(paused)
        synchronized(lock) { (lock as Object).notifyAll() }
    }

    fun selectAudio(track: Track) {
        audioTrack = track
        preferredAudioLanguage = track.language
        if (!live && seekable) seekTo(positionUs) else synchronized(lock) {
            // Live: Der Ton der neuen Spur liegt schon bereit. Früher fehlte er, bis der Vorrat (bis 8 s) durch war.
            val now = if (clock.started) clock.nowUs() else seekTargetUs
            val before = audioQueue.toList()
            before.forEach { queuedBytes -= it.data.size }
            audioQueue.clear()
            before.forEach { spareAudio.add(it, now) }
            spareAudio.take(track, now).forEach {
                audioQueue.addLast(it)
                queuedBytes += it.data.size
            }
            (lock as Object).notifyAll()
        }
        output.onTracks(videoTrack, audioTracks, textTracks, track)
    }

    /** Live: die letzten Sekunden Ton der anderen Spuren, für den Wechsel (nur unter [lock]). */
    private val spareAudio = SpareAudio()

    fun setPreferredAudioLanguage(language: String?) {
        preferredAudioLanguage = language
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        synchronized(lock) {
            generation++
            videoQueue.clear()
            audioQueue.clear()
            spareAudio.clear()
            queuedBytes = 0
            (lock as Object).notifyAll()
        }
        reader.stop()
        videoThread?.interrupt()
        pictureThread?.interrupt()
        audioThread?.interrupt()
        runCatching { videoThread?.join(1_000) }
        runCatching { pictureThread?.join(1_000) }
        runCatching { audioThread?.join(1_000) }
        videoThread = null
        pictureThread = null
        audioThread = null
        Precedence.end()
    }

    fun release() {
        stop()
        reader.close()
    }

    // ================================================================ Proben

    private fun handleTracks(tracks: List<Track>) {
        // Mehrere Bildspuren (Vorschau, zweite Fassung): die als Standard markierte, sonst die größte (wie auf dem Fire TV).
        val v = tracks.filter { it.codec.kind == Kind.VIDEO }.let { videos ->
            videos.filter { it.isDefault }.ifEmpty { videos }.maxByOrNull { it.width.toLong() * it.height }
        }
        val audios = tracks.filter { it.codec.kind == Kind.AUDIO && audioCodecId(it.codec) != AV_CODEC_ID_NONE }
        val texts = tracks.filter { it.codec.kind == Kind.TEXT }
        videoTrack = v
        audioTracks = audios
        textTracks = texts
        val current = audioTrack
        if (current == null || current !in audios) {
            val language = preferredAudioLanguage
            audioTrack = audios.firstOrNull { language != null && sameLanguage(it.language, language) }
                ?: audios.firstOrNull { it.isDefault } ?: audios.firstOrNull()
        }
        output.onTracks(v, audios, texts, audioTrack)
    }

    private fun handleSample(sample: Sample, gen: Int) {
        if (gen != generation) return
        countBytes(sample.data.size)
        val track = sample.track
        when (track.codec.kind) {
            Kind.TEXT -> {
                // Beschädigte Untertitel dürfen das Lesen nicht abbrechen (Bild und Ton kommen aus demselben Leser).
                runCatching { subtitles.add(sample) }.onFailure {
                    if (!badSubtitles) output.onInfo("Untertitel beschädigt (${track.codec}): $it")
                    badSubtitles = true
                }
                return
            }
            Kind.VIDEO -> if (track != videoTrack) return
            Kind.AUDIO -> if (track != audioTrack && !live) return
        }
        synchronized(lock) {
            // Erst hier entscheidet sich, ob die Probe noch gilt (gerade gespult): sonst läge ein altes Tonstück im neuen Vorrat.
            if (gen != generation) return
            if (track.codec.kind == Kind.AUDIO && track != audioTrack) {
                spareAudio.add(sample, if (clock.started) clock.nowUs() else seekTargetUs)
                return
            }
            if (track.codec.kind == Kind.VIDEO) {
                videoQueue.addLast(sample)
                newestVideoUs = sample.timeUs
            } else audioQueue.addLast(sample)
            queuedBytes += sample.data.size
            val end = sample.timeUs + sample.durationUs
            if (end > lastMediaUs) lastMediaUs = end
            (lock as Object).notifyAll()
        }
    }

    private fun bufferedAheadLocked(): Long {
        val now = if (clock.started) clock.nowUs() else seekTargetUs
        fun ahead(q: ArrayDeque<Sample>) = q.lastOrNull()?.let { (it.timeUs - now).coerceAtLeast(0) } ?: 0L
        return maxOf(ahead(videoQueue), ahead(audioQueue))
    }

    /**
     * Film: Eine Spur hat reichlich Vorrat, von der anderen (Bild oder Ton) liegt fast nichts vor – sie folgt in der Datei
     * erst weiter hinten. Dann weiterlesen, bis [Config.maxBufferBytes] erreicht ist (wie auf dem Fire TV).
     */
    private fun starvedLocked(): Boolean {
        if (live || inputEnded) return false
        val now = if (clock.started) clock.nowUs() else seekTargetUs
        return videoTrack != null && trackStarved(videoQueue.lastOrNull()?.timeUs, now) ||
            audioTrack != null && trackStarved(audioQueue.lastOrNull()?.timeUs, now)
    }

    /** Bild liegt weit voraus bereit, während Ton fehlt: Er setzt wirklich aus und kommt nicht nur etwas später. */
    private fun videoFarAheadLocked() = (videoQueue.lastOrNull()?.timeUs ?: Long.MIN_VALUE) > clock.nowUs() + AUDIO_GONE_US

    /**
     * Liegen noch Bilder im Vorrat? Sonst kommen sie vom Netz zu spät, nicht vom Decoder, und Auslassen brächte nichts. Am Ende des Films ist der Vorrat auch
     * fast leer, aber da kommt nichts mehr: Dort waren bis 0.80.5 die letzten Bilder zu spät zu sehen.
     */
    private fun stocked(): Boolean = inputEnded || synchronized(lock) { videoQueue.size } >= MIN_QUEUE

    private fun startBufferReachedLocked(): Boolean {
        if (clock.started || inputEnded) return true
        val first = minOf(videoQueue.firstOrNull()?.timeUs ?: Long.MAX_VALUE, audioQueue.firstOrNull()?.timeUs ?: Long.MAX_VALUE)
        val last = maxOf(videoQueue.lastOrNull()?.timeUs ?: Long.MIN_VALUE, audioQueue.lastOrNull()?.timeUs ?: Long.MIN_VALUE)
        return (last != Long.MIN_VALUE && last - maxOf(first, seekTargetUs) >= config.startBufferUs) || videoQueue.size > 120 || audioQueue.size > 500
    }

    /** Nächste Probe; [waiting] läuft (unter der Sperre), solange keine da ist, [taken], sobald eine entnommen ist. */
    private fun take(gen: Int, queue: ArrayDeque<Sample>, taken: (Sample) -> Unit = {}, waiting: () -> Unit = {}): Sample? = synchronized(lock) {
        while (alive(gen) && (queue.isEmpty() || !startBufferReachedLocked())) {
            if (inputEnded && queue.isEmpty()) return null
            waiting()
            (lock as Object).wait(50)
        }
        // Inzwischen gespult: Der Vorrat gehört schon dem nächsten Strom.
        if (!alive(gen)) return null
        queue.removeFirstOrNull()?.also { queuedBytes -= it.data.size; taken(it); (lock as Object).notifyAll() }
    }

    /** Ende erreicht: alles gelesen, gespielt und gezeigt. */
    private fun checkEnded() {
        // In der Pause endet nichts, auch nicht kurz vor Schluss.
        if (!inputEnded || endedSent || live || paused) return
        val empty = synchronized(lock) { videoQueue.isEmpty() && audioQueue.isEmpty() && pictures?.done != false }
        if (empty && (!clock.started || positionUs >= lastMediaUs - 200_000)) {
            endedSent = true
            brokenReason?.let { output.onError(it) } ?: output.onEnded()
        }
    }

    // ================================================================ Bild

    private fun videoLoop(gen: Int, pictures: Pictures) {
        var decoder: VideoDecoder? = null
        /** Am Ende des Films schon alles aus dem Decoder geholt? */
        var drained = false
        try {
            while (alive(gen)) {
                if (pictures.farBehind) {
                    pictures.farBehind = false
                    val target = skipToClock(gen)
                    if (target != Long.MIN_VALUE) {
                        decoder?.flush()
                        pictures.landed(target)
                        decoder?.let { compare(it, pictures, jumped = true) }
                    }
                }
                val sample = take(gen, videoQueue, taken = { pictures.decoded = false })
                if (sample == null) {
                    if (!alive(gen)) break
                    val d = decoder
                    if (drained || d == null) {
                        pictures.decoded = true
                        checkEnded()
                        Thread.sleep(50)
                        continue
                    }
                    // Der Decoder hält einige Bilder zurück (je Prozessorkern eins): Ohne sie fehlte das Ende des Films.
                    drained = true
                    d.drain(pictures)
                    continue
                }
                drained = false
                if (resetVideo) {
                    resetVideo = false
                    decoder?.flush()
                    pictures.restart()
                }
                if (decoder == null || decoder.track != sample.track) {
                    if (!sample.keyframe) continue
                    decoder?.release()
                    openContest(sample)
                    decoder = VideoDecoder(sample.track, sample.data)
                    decoderName = decoder.name
                    pictures.start(sample.track, decoder.card)
                } else if (sample.keyframe && decoder.card == onProcessor && asksCard) {
                    // Grafikkarte und Prozessor lösen sich am Schlüsselbild ab. Was im alten Decoder noch steckt, gehört vorher gezeigt.
                    decoder.drain(pictures)
                    decoder.release()
                    decoder = VideoDecoder(sample.track, sample.data)
                    decoderName = decoder.name
                    pictures.start(sample.track, decoder.card)
                }
                val jumping = pictures.jumping
                if (pictures.skip(sample)) {
                    if (!jumping && pictures.jumping) decoder.leave(pictures)
                } else {
                    beforeDecode()
                    decoder.decode(sample, pictures)
                    if (pictures.recheck()) decoder.leave(pictures)
                }
                compare(decoder, pictures, jumped = !jumping && pictures.jumping)
            }
        } finally {
            decoder?.release()
            pictures.release()
        }
    }

    /** Darf die Grafikkarte dekodieren? */
    private val asksCard: Boolean get() = config.hardware && (isWindows || pretendsCard)

    /** Neue Art Bild: Zeigte der Prozessor davon schon einmal mehr als die Grafikkarte, fängt gleich er an. */
    private fun openContest(key: Sample) {
        contest.reset()
        contestKind = null
        contestOpen = false
        contestInDoubt = false
        onProcessor = false
        if (!asksCard) return
        val cfg = runCatching { VideoConfig.forTrack(key.track, key.data) }.getOrNull() ?: return
        val kind = ContestResults.kind(cfg, synchronized(lock) { listOf(key.timeUs) + videoQueue.take(CONTEST_PICTURES).map { it.timeUs } })
        val known = contests[kind]
        contestKind = kind
        contestOpen = known == null
        contestInDoubt = contests.inDoubt(kind)
        if (known == null || known <= 0) return
        contest.reset(known)
        onProcessor = true
        de.ayutv.desktop.Log.info("Bild: Die Grafikkarte zeigte hiervon nur ${known.toInt()} Bilder je Sekunde, der Prozessor mehr – gleich der Prozessor")
    }

    /**
     * Nach jeder Probe, auf dem Thread des Decoders: Kommt die Grafikkarte dauernd nicht nach, darf der Prozessor zeigen, ob er mehr schafft ([DecoderContest]). [jumped]: Gerade ging
     * es nur mit einem Sprung zum nächsten Schlüsselbild weiter.
     */
    private fun compare(decoder: VideoDecoder, pictures: Pictures, jumped: Boolean) {
        val lost = droppedFrames
        val fell = jumped || lost != pictures.lostBefore
        pictures.lostBefore = lost
        if (paused || !clock.started || decoder.card == onProcessor) return
        if (!stocked()) return contest.interrupt()
        val shown = renderedFrames.toInt()
        if (decoder.card) {
            if (contestInDoubt && contestOpen && contest.keepsUp(clock.nowUs())) {
                contestInDoubt = false
                contestKind?.let { contests.forget(it) }
            }
            if (!contestOpen || !decoder.hardware || !fell || !contest.skipped(clock.nowUs(), shown, soundGaps, pictures.intervalUs, jumped)) return
            onProcessor = true
            de.ayutv.desktop.Log.info("Bild: Die Grafikkarte zeigt nur ${contest.deviceRate.toInt()} Bilder je Sekunde – schafft der Prozessor mehr?")
            return
        }
        if (contest.deviceRate <= 0) return
        val better = contest.own(clock.nowUs(), shown, soundGaps, pictures.intervalUs, showing = true) ?: return
        val rates = "${contest.ownRate.toInt()} statt ${contest.deviceRate.toInt()} Bilder je Sekunde"
        if (contestOpen) {
            contestOpen = false
            contestKind?.let { contests.note(it, if (better) contest.deviceRate else 0.0, contest.nearlyAll) }
            de.ayutv.desktop.Log.info("Bild: Der Prozessor zeigt $rates – " + if (better) "er bleibt" else "zurück zur Grafikkarte")
        } else if (!better) contestKind?.let { contests.forget(it) }
        if (better) return
        contest.reset()
        onProcessor = false
    }

    /**
     * Die Bilder eines Laufs auf dem Weg vom Decoder zur Anzeige. Bis 0.80.5 dekodierte und zeigte ein und derselbe Thread: Er wartete auf die Zeit
     * eines Bildes und begann erst danach mit dem nächsten. Dauerte dieses länger als ein Bild steht (Schlüsselbild, 4K), kam es zu spät,
     * obwohl der Rechner im Mittel schnell genug war. Jetzt liegen einige fertige Bilder bereit.
     */
    private inner class Pictures(private val gen: Int) {
        private val monitor = Object()
        /** Fertige Bilder in ihrer Reihenfolge (nur unter [monitor], wie die drei folgenden). */
        private val ready = ArrayDeque<Frame>()
        private var showing = false
        private var closed = false
        private var most = READY
        /** Aus dem Decoder ist alles heraus (oder es war nie etwas darin). */
        @Volatile var decoded = true
        /** Alle Bilder sind gezeigt. */
        val done: Boolean get() = decoded && synchronized(monitor) { ready.isEmpty() && !showing }

        /** Weit hinter der Uhr: beim Schlüsselbild weiter, das zu ihr passt. */
        @Volatile var farBehind = false
        /** Dort ging es zuletzt weiter; ältere Bilder lösen keinen weiteren Sprung aus. */
        @Volatile private var landedUs = Long.MIN_VALUE
        @Volatile private var firstShown = false
        @Volatile private var shownNs = 0L

        // Nur der Thread des Decoders.
        private val decodedJump = TimelineJump()
        private val rate = RateMeter()
        private var keptNs = 0L
        private var takenNs = 0L
        /** Vom Decoder holen und umkopieren. */
        private val handover = HandoverTime()
        /** So lange vor seiner Zeit muss ein Bild aus dem Decoder kommen, damit es pünktlich zu sehen ist. Der Entflechter gibt es erst mit dem nächsten heraus. */
        private val aheadUs: Long get() = toScreenUs + handover.us + if (deinterlacing) skip.keeper.costUs else 0
        /** Gesetzt vom Thread des Decoders; der der Anzeige fragt nur [LateSkip.replaced]. */
        @Volatile private var skip = LateSkip("")
        private val fields = FieldPairs()
        private var sps: H264Sps.Info? = null
        private var track: Track? = null
        /** Unter diesem Namen merkt sich [UsualCosts] das Tempo: Grafikkarte und Prozessor haben jeder ihr eigenes. */
        private var costsOf = ""
        /** So viele Bilder waren nach der vorigen Probe ausgefallen (für [compare]). */
        var lostBefore = droppedFrames
        /** Abstand der Bilder, die zu sehen sind: Der Entflechter macht aus einem zwei. */
        val intervalUs: Long get() = if (deinterlacing) skip.keeper.intervalUs / 2 else skip.keeper.intervalUs

        /** Alles fällt weg bis zum nächsten Schlüsselbild, das zu schaffen ist ([LateSkip]). */
        val jumping: Boolean get() = skip.jumping

        /** Neuer Decoder für [track]. */
        fun start(track: Track, card: Boolean) {
            this.track = track
            costsOf = if (card) "Grafikkarte" else "Prozessor"
            skip = LateSkip(track.codec.mime)
            sps = null
        }

        /** Neu verbunden: Der Strom geht vielleicht woanders weiter. */
        fun restart() = skip.reset()

        /**
         * Käme diese Probe zu spät heraus, und bezieht sich kein anderes Bild auf sie: auslassen, bevor sie Arbeit macht. Bis 0.80.5 fiel
         * unter Windows erst weg, was schon 80 ms zu spät fertig war – die Arbeit war getan, und das nächste kam ebenso spät.
         */
        fun skip(sample: Sample): Boolean {
            val t = track ?: return false
            if (sample.keyframe && t.codec == Codec.H264) sps = runCatching { VideoConfig.forTrack(t, sample.data)?.h264Info }.getOrNull() ?: sps
            val parity = sps?.let { info -> runCatching { H264Sps.fieldParity(sample.data, info) }.getOrNull() }
            val possible = !sample.keyframe && maySkip()
            if (paused) skip.keeper.interrupt()
            if (!skip.skip(sample.timeUs, sample.data, sample.keyframe, fields.next(parity), possible, if (possible) clock.nowUs() + aheadUs else 0L,
                    System.nanoTime() / 1000, 1f, ::keyframeFrom)) return false
            dropped.incrementAndGet()
            return true
        }

        private fun maySkip() = firstShown && clock.started && !paused && stocked()

        /** Nach dem Dekodieren, siehe [LateSkip.recheck]. */
        fun recheck(): Boolean = maySkip() && skip.recheck(clock.nowUs() + aheadUs, System.nanoTime() / 1000, 1f, ::keyframeFrom)

        /** Nach einem Sprung: Kommt ab jetzt zu spät, was noch im Decoder steckt? Siehe [LateSkip.restLate]. */
        fun restLate(): Boolean = maySkip() && skip.restLate(clock.nowUs() + aheadUs, System.nanoTime() / 1000, 1f)

        /** Nach einem Sprung: Was noch im Decoder steckt, käme alles zu spät und hielte nur das Schlüsselbild auf. Dann ist er zu leeren ([emptied]). */
        fun discards(): Boolean = skip.discards()

        /** Nach einem Sprung: Liegt das Schlüsselbild schon bereit, und nimmt der Decoder es als neuen Anfang, ohne vorher leerzulaufen? */
        fun goesOn(mime: String): Boolean {
            val key = synchronized(lock) { videoQueue.firstOrNull { it.keyframe && it.timeUs >= skip.resumeUs } } ?: return false
            return Splice.start(mime, key.data) != null
        }

        fun emptied(tookUs: Long) {
            dropped.addAndGet(skip.emptied(tookUs).toLong())
        }

        /** Ein Bild kam aus dem Decoder (vor dem Entflechten), der an [parallel] Bildern zugleich arbeitet. */
        fun out(timeUs: Long, parallel: Int) {
            skip.keeper.parallel = parallel
            if (paused) skip.keeper.interrupt()
            skip.keeper.out(timeUs, System.nanoTime() / 1000, waiting = synchronized(monitor) { ready.size >= most - 1 }, screenUs = aheadUs, room = most)
            track?.let { UsualCosts.after("$costsOf/${it.codec.mime}/${sps?.width ?: it.width}x${sps?.height ?: it.height}", skip.keeper) }
            // Bevor die Uhr läuft, kommt er erst in Gang. Zählte das als sein Tempo, fiel gleich danach ein Bild weg, das er längst schaffte.
            if (!clock.started) skip.keeper.interrupt(starting = true)
        }

        /** Wird das Bild noch gebraucht? Sonst spart sich der Decoder, es von der Grafikkarte zu holen und umzurechnen. */
        fun wanted(timeUs: Long): Boolean {
            takenNs = System.nanoTime()
            if (!alive(gen) || timeUs < seekTargetUs - 1_000) return false
            rate.add(timeUs)?.let { frameRate = it }
            if (!firstShown || !clock.started || paused) return true
            val early = timeUs - clock.nowUs()
            // Zeitsprung oder Aussetzer im Netz: Die Anzeige stellt die Uhr neu.
            if (live && decodedJump.check(timeUs, early, newestVideoUs, followsSound = clock.audio != null)) {
                landedUs = Long.MIN_VALUE
                return true
            }
            if (stalled(-early)) return true
            // Es käme nach seinem Ton auf den Schirm, und das nächste pünktliche ist schon unterwegs.
            val lateUs = toScreenUs + handover.us - early
            skip.out(timeUs, lateUs)
            if (!skip.show(timeUs, lateUs, (System.nanoTime() - shownNs) / 1000, System.nanoTime() / 1000, fed = stocked())) {
                dropped.incrementAndGet()
                return false
            }
            if (early >= -LATE_US) return true
            if (early < -CATCH_UP_US && timeUs >= landedUs) farBehind = true
            // Lieber ab und zu ein spätes Bild als ein stehendes.
            val now = System.nanoTime()
            if (now - keptNs >= LATE_SHOW_NS) {
                keptNs = now
                return true
            }
            dropped.incrementAndGet()
            return false
        }

        private val readyPicture = ReadyPicture()
        /** Dieses Bild auf Vorrat wird gerade neu fertig gemacht: So lange zeigt und schließt es niemand (nur unter [monitor]). */
        private var fitting: Frame? = null

        /** Zeichnet der Prozessor: das Bild so fertig rechnen, wie es zu sehen sein wird. null = geht nicht. */
        private fun make(frame: Frame, area: ShownArea): org.jetbrains.skia.Image? = try {
            readyPicture.make(frame.yuv, area)
        } catch (e: Exception) {
            de.ayutv.desktop.Log.warn("Fertiges Bild: $e")
            null
        }

        /**
         * Passen die Bilder auf Vorrat noch in das Fenster? Ist es jetzt größer oder kleiner oder steht erst jetzt fest, wer zeichnet, werden sie neu fertig gemacht.
         * Sonst kämen sie so spät, wie das Zeichnen länger dauert: das zweite Bild eines Films bis 8 ms (Windows-Prüfrechner 01.01.). Das letzte zuerst: Bis es
         * dran ist, bleibt am meisten Zeit. Liefert, ob es etwas zu tun gab.
         */
        private fun refit(): Boolean {
            var any = false
            while (true) {
                val area = shownArea() ?: return any
                val frame = synchronized(monitor) { ready.lastOrNull { it.yuv.readyFor != area }.also { fitting = it } } ?: return any
                any = true
                val image = make(frame, area)
                synchronized(monitor) {
                    fitting = null
                    if (frame in ready) frame.yuv.prepare(area, image)
                    else {
                        image?.close()
                        frame.yuv.close()
                    }
                    monitor.notifyAll()
                }
            }
        }

        private fun fits(): Boolean {
            val area = shownArea() ?: return true
            return synchronized(monitor) { ready.all { it.yuv.readyFor == area } }
        }

        /** Nur unter [monitor]. */
        private fun clear() {
            ready.forEach { if (it !== fitting) it.yuv.close() }
            ready.clear()
        }

        /** Der Thread des Decoders ist zu Ende. */
        fun release() = readyPicture.close()

        /** Ein fertiges Bild; wartet, solange genug bereitliegen (der Decoder ist voraus – genau richtig). */
        fun add(frame: Frame) {
            shownArea()?.let { frame.yuv.prepare(it, make(frame, it)) }
            handover.add((System.nanoTime() - takenNs) / 1000)
            // Ein Bild zu holen und umzurechnen ist Arbeit, die dem Decoder erspart bleibt, wenn es zu spät ist.
            skip.keeper.given()
            synchronized(monitor) {
                val pixels = frame.yuv.width.toLong() * frame.yuv.height
                most = skip.room(if (pixels > 1920L * 1088) READY_4K else READY, (AHEAD_BYTES / (pixels * (if (frame.yuv.layout == YuvVideo.Layout.P010) 3 else 2) + (frame.yuv.ready?.let { it.width * 4L * it.height } ?: 0))).toInt(), 1f)
            }
            val from = System.nanoTime()
            // Warten und Nachholen sind keine Arbeit des Decoders.
            var idle = false
            try {
                while (true) {
                    if (refit()) idle = true
                    val full = synchronized(monitor) {
                        (alive(gen) && !closed && ready.size >= most).also { if (it) monitor.wait(20) }
                    }
                    if (!full) break
                    idle = true
                }
            } catch (e: InterruptedException) {
                frame.yuv.close()
                throw e
            }
            if (idle) {
                val now = System.nanoTime()
                skip.keeper.held((now - from) / 1000, now / 1000)
            }
            synchronized(monitor) {
                if (alive(gen) && !closed) {
                    ready.addLast(frame)
                    steps?.invoke("fertig", frame.timeUs)
                    monitor.notifyAll()
                    return
                }
            }
            frame.yuv.close()
        }

        /** Es geht beim Schlüsselbild [timeUs] weiter: Was davor schon fertig war, ist zu alt. */
        fun landed(timeUs: Long) {
            landedUs = timeUs
            skip.keeper.reset(sameDecoder = true)
            synchronized(monitor) {
                dropped.addAndGet(ready.size.toLong())
                clear()
                monitor.notifyAll()
            }
        }

        /**
         * Netz-Aussetzer ohne Ton als Taktgeber: Die Wanduhr lief weiter, jedes folgende Bild käme [lateUs] zu spät und das Bild bliebe
         * stehen. Dann die Uhr auf dieses Bild zurückstellen.
         */
        private fun stalled(lateUs: Long) = lateUs > STALL_US && clock.audio == null &&
            synchronized(lock) { videoQueue.size } + synchronized(monitor) { ready.size } < STALL_PICTURES

        /** Der Thread der Anzeige: jedes Bild zu seiner Zeit. */
        fun show() {
            val jump = TimelineJump()
            try {
                while (alive(gen)) {
                    val frame = synchronized(monitor) {
                        showing = false
                        while (alive(gen) && (ready.isEmpty() || ready.first() === fitting)) monitor.wait(50)
                        ready.firstOrNull()?.takeIf { it !== fitting }?.also {
                            ready.removeFirst()
                            steps?.invoke("dran, danach ${ready.size} bereit", it.timeUs)
                            showing = true
                            monitor.notifyAll()
                        }
                    } ?: continue
                    var given = false
                    try {
                        given = show(frame, jump)
                    } finally {
                        if (!given) frame.yuv.close()
                    }
                }
            } finally {
                synchronized(monitor) {
                    closed = true
                    showing = false
                    clear()
                    monitor.notifyAll()
                }
            }
        }

        /** Wartet auf die Zeit des Bildes und zeigt es. false = nicht gezeigt (zu spät, oder es wurde gespult). */
        private fun show(frame: Frame, jump: TimelineJump): Boolean {
            if (!clock.started) return begin(frame)
            // Zeitsprung (Live): Uhr neu ab diesem Bild.
            if (live && jump.check(frame.timeUs, frame.timeUs - clock.nowUs(), newestVideoUs, followsSound = clock.audio != null)) {
                clock.reset()
                clock.startFromVideo(frame.timeUs, hasAudio = audioTrack != null)
            }
            // Bis zum Zeitpunkt des Bildes warten (angehalten: Bild zurückhalten).
            while (true) {
                if (!alive(gen)) return false
                if (paused && firstShown) {
                    Thread.sleep(20)
                    continue
                }
                // Zu seinem Ton soll es auf dem Bildschirm sein, nicht erst auf dem Weg dorthin.
                val askedNs = System.nanoTime()
                var early = frame.timeUs - clock.nowUs()
                if (clock.audio != null) early -= pictureDelayUs(early)
                steps?.let { note -> (System.nanoTime() - askedNs).let { if (it > SLOW_STEP_NS) note("Uhr fragen ${it / 1_000_000} ms", frame.timeUs) } }
                if (early <= SHOW_EARLY_US) break
                // Nie genau 10 oder 20 ms: Dann schläft Java unter Windows in groben Schritten von 15 ms, sonst auf die Millisekunde genau.
                // Und solange der Ton noch nicht läuft, nur kurz: Setzt er ein, gilt ab da seine Uhr, und das erste Bild kam sonst bis zu 16 ms danach.
                val longestMs = if (clock.audio == null && audioTrack != null) 3L else 19L
                val sleepMs = ((early - SHOW_EARLY_US) / 1000).coerceIn(1, longestMs).let { if (it == 10L) 9 else it }
                val sleptNs = System.nanoTime()
                Thread.sleep(sleepMs)
                steps?.let { note -> ((System.nanoTime() - sleptNs) / 1_000_000).let { if (it > sleepMs + SLOW_STEP_NS / 1_000_000) note("geschlafen $it statt $sleepMs ms", frame.timeUs) } }
            }
            val late = clock.nowUs() - frame.timeUs
            if (firstShown && stalled(late)) clock.setWall(frame.timeUs)
            // Beim Umrechnen verspätet, und nach einem Sprung ist schon ein pünktliches unterwegs.
            else if (firstShown && late + toScreenUs > LateSkip.LATEST_US + SHOW_EARLY_US && skip.replaced(frame.timeUs) && System.nanoTime() - shownNs < KeyTarget.MAX_WAIT_US * 1000) {
                dropped.incrementAndGet()
                return false
            }
            else if (firstShown && late > LATE_US) {
                if (late > CATCH_UP_US && frame.timeUs >= landedUs) farBehind = true
                // Lieber ab und zu ein spätes Bild als ein stehendes.
                if (System.nanoTime() - shownNs < LATE_SHOW_NS) {
                    dropped.incrementAndGet()
                    return false
                }
            }
            give(frame)
            return true
        }

        private fun give(frame: Frame) {
            steps?.invoke("ab", frame.timeUs)
            output.onFrame(frame)
            shownNs = System.nanoTime()
            renderedFrames++
            if (!firstShown) {
                firstShown = true
                output.onBuffering(false)
            }
        }

        /**
         * Das erste Bild geht sofort hinaus, aber Uhr und Ton laufen erst los, wenn es zu sehen ist und der Decoder vorgearbeitet hat. Gerade geöffnet
         * braucht er für ein Bild ein Vielfaches seiner Zeit (Threads und Speicher anlegen): Bis 0.80.5 lief der Ton gleich los, und die nächsten Bilder
         * kamen bis 78 ms zu spät. Ebenso das Zeichnen: Für das allererste Bild übersetzt Windows erst das Programm für die Grafikkarte. Gemessen waren
         * das 230 bis 950 ms, in denen der Ton schon lief und alle weiteren Bilder ausfielen.
         */
        private fun begin(frame: Frame): Boolean {
            awaitsPicture = reportsPicture()
            give(frame)
            val from = System.nanoTime()
            while (alive(gen) && !clock.started) {
                val waitedUs = (System.nanoTime() - from) / 1000
                val seen = !awaitsPicture || waitedUs >= SEEN_WAIT_US
                val ahead = waitedUs >= LateSkip.START_WAIT_US || synchronized(lock) { videoQueue.isEmpty() } || synchronized(monitor) { ready.size >= most }
                if (seen && ahead && (fits() || waitedUs >= SEEN_WAIT_US + LateSkip.START_WAIT_US)) break
                synchronized(monitor) { monitor.wait(5) }
            }
            awaitsPicture = false
            if (alive(gen)) clock.startFromVideo(frame.timeUs, hasAudio = audioTrack != null)
            return true
        }
    }

    /**
     * Das Bild liegt weit zurück (Rechner überlastet): im Vorrat auslassen bis zu dem Schlüsselbild, das zur Uhr passt. Alles zu dekodieren,
     * nur um es zu verwerfen, holt auf einem langsamen Rechner nie auf. Liefert dessen Zeit, [Long.MIN_VALUE] = nichts übersprungen.
     */
    private fun skipToClock(gen: Int): Long = synchronized(lock) {
        if (!alive(gen)) return Long.MIN_VALUE
        val now = clock.nowUs()
        val target = KeyTarget.pick(videoQueue.asSequence().filter { it.keyframe }.map { it.timeUs }, now, 0, CATCH_UP_US)
        if (target == Long.MIN_VALUE || target - now > KeyTarget.MAX_WAIT_US) return Long.MIN_VALUE
        var skipped = 0
        while (videoQueue.isNotEmpty() && !(videoQueue.first().keyframe && videoQueue.first().timeUs >= target)) {
            queuedBytes -= videoQueue.removeFirst().data.size
            skipped++
        }
        dropped.addAndGet(skipped.toLong())
        (lock as Object).notifyAll()
        if (skipped > 0) target else Long.MIN_VALUE
    }

    /** Das früheste Schlüsselbild im Vorrat ab [fromUs], [Long.MIN_VALUE] = keins (für [LateSkip]). */
    private fun keyframeFrom(fromUs: Long): Long = synchronized(lock) { videoQueue.firstOrNull { it.keyframe && it.timeUs >= fromUs }?.timeUs ?: Long.MIN_VALUE }

    /** FFmpeg-Bilddecoder für eine Spur: Hardware (D3D11VA) wenn möglich, Halbbilder entflochten, Ausgabe als Ebenen. */
    private inner class VideoDecoder(val track: Track, firstKeyframe: ByteArray) {
        private val ctx: AVCodecContext
        private val packet: AVPacket = av_packet_alloc()
        private val frame: AVFrame = av_frame_alloc()
        private val swFrame: AVFrame = av_frame_alloc()
        private val converted: AVFrame = av_frame_alloc()
        private val filtered: AVFrame = av_frame_alloc()
        private var hwDevice: AVBufferRef? = null
        private var sws: SwsContext? = null
        private var swsKey = ""
        private var graph: AVFilterGraph? = null
        private var src: AVFilterContext? = null
        private var sink: AVFilterContext? = null
        private var graphKey = ""
        private val fields = FieldTimes()
        /** Für diese Größe und Ablage ließ sich kein Entflechter bauen: nicht bei jedem Bild neu versuchen. */
        private var noGraphFor = ""
        val name: String
        /** Die Grafikkarte soll dekodieren. Ob sie das Format kann, zeigt erst das erste Bild ([hardware]). */
        val card = decodesOnCard
        var hardware = false; private set
        /** An so vielen Bildern arbeitet er zugleich ([LeadKeeper.parallel]); MPEG-2 teilt sich nur die Arbeit an einem. */
        private var threads = 1
        /** Dolby Vision Profil 5: Farbangaben je Bild (Zeit → Farben), sonst null. */
        private val dvReader: DvColorReader? =
            if (track.codec == Codec.HEVC && DolbyVision.profileOf(firstKeyframe)?.let(DolbyVision::needsDvDecoder) == true) DvColorReader() else null
        private val dvColors = HashMap<Long, DvColor>()
        private var dvLast = DvColor.DEFAULT

        init {
            dolbyVision = dvReader != null
            if (dvReader != null) output.onInfo("Dolby Vision Profil 5 – Farben werden umgerechnet")
            val id = videoCodecId(track.codec)
            val codec = avcodec_find_decoder(id) ?: error("kein Decoder für ${track.codec}")
            ctx = avcodec_alloc_context3(codec)
            ctx.pkt_timebase(av_make_q(1, 1_000_000))
            val extra = extradata(track, firstKeyframe)
            if (extra != null) {
                val p = BytePointer(av_malloc((extra.size + AV_INPUT_BUFFER_PADDING_SIZE).toLong()))
                p.position(0).put(*extra)
                for (i in extra.size until extra.size + AV_INPUT_BUFFER_PADDING_SIZE) p.put(i.toLong(), 0)
                ctx.extradata(p)
                ctx.extradata_size(extra.size)
            }
            if (track.width > 0) {
                ctx.width(track.width)
                ctx.height(track.height)
            }
            if (card && isWindows) {
                val device = AVBufferRef()
                if (av_hwdevice_ctx_create(device, AV_HWDEVICE_TYPE_D3D11VA, null as String?, null, 0) >= 0) {
                    hwDevice = device
                    ctx.hw_device_ctx(av_buffer_ref(device))
                }
            }
            // Software: alle Kerne (4K HEVC auf dem Prozessor).
            ctx.thread_count(0)
            ctx.thread_type(3) // FF_THREAD_FRAME | FF_THREAD_SLICE
            val r = avcodec_open2(ctx, codec, null as org.bytedeco.ffmpeg.avutil.AVDictionary?)
            if (r < 0) error("Decoder startet nicht (${errorText(r)})")
            if (ctx.active_thread_type() and 1 != 0) threads = maxOf(1, ctx.thread_count()) // FF_THREAD_FRAME
            name = "FFmpeg ${codec.name().string}" + if (hwDevice != null) " (D3D11VA)" else ""
        }

        /** Das nächste Schlüsselbild ist ein neuer Anfang ([Splice]). */
        private var splicing = false

        fun flush() {
            avcodec_flush_buffers(ctx)
            // Der Entflechter hält noch das Bild davor und mischte es in das nächste.
            dropGraph()
        }

        private fun dropGraph() {
            graph?.let { avfilter_graph_free(it) }
            graph = null
            fields.emptied()
        }

        fun decode(sample: Sample, out: Pictures) {
            dvReader?.read(sample.data)?.let {
                if (dvColors.size > 256) dvColors.clear() // Bilder, die nie herauskamen (gespult)
                dvColors[sample.timeUs] = it
            }
            val data = if (splicing && sample.keyframe) Splice.start(track.codec.mime, sample.data) ?: sample.data else sample.data
            if (sample.keyframe) splicing = false
            if (av_new_packet(packet, data.size) < 0) return
            packet.data().put(*data)
            packet.pts(sample.timeUs)
            packet.dts(AV_NOPTS_VALUE)
            if (sample.keyframe) packet.flags(packet.flags() or AV_PKT_FLAG_KEY)
            avcodec_send_packet(ctx, packet)
            av_packet_unref(packet)
            receive(out)
        }

        /** Ende des Films: die zurückgehaltenen Bilder. Danach wieder bereit (es kann noch gespult werden). */
        fun drain(out: Pictures) {
            avcodec_send_packet(ctx, null)
            receive(out)
            finish(out)
            flush()
        }

        /**
         * Es geht erst beim nächsten Schlüsselbild weiter. Liegt es schon bereit, arbeitet er nahtlos weiter ([Splice]). Sonst kommt gleich heraus, was noch in
         * ihm steckt, nicht erst dort: Bei Sendern ist das Schlüsselbild oft noch nicht da, und bis dahin wäre es zu spät. Kommt es ohnehin zu spät, hält es
         * nur auf und wird weggeworfen. Danach beginnt er frisch.
         */
        fun leave(out: Pictures) {
            if (!out.discards()) {
                // Der Entflechter mischte über die Lücke hinweg.
                splicing = graph == null && out.goesOn(track.codec.mime)
                if (splicing) {
                    splices.incrementAndGet()
                    return
                }
                avcodec_send_packet(ctx, null)
                receive(out) { out.restLate() }
                finish(out)
                if (!out.discards()) return flush()
            } else finish(out)
            val from = System.nanoTime()
            flush()
            out.emptied((System.nanoTime() - from) / 1000)
        }

        /** Auch der Entflechter hält ein fertiges Bild zurück. */
        private fun finish(out: Pictures) {
            if (graph != null && av_buffersrc_add_frame_flags(src, null, 0) >= 0) filtered(out)
        }

        /** Nimmt ab, was fertig ist, bis [enough]. */
        private fun receive(out: Pictures, enough: () -> Boolean = { false }) {
            while (avcodec_receive_frame(ctx, frame) == 0) {
                try {
                    // Die Grafikkarte rechnet ein Bild nach dem anderen, auch wenn FFmpeg Threads dafür hat.
                    val card = frame.format() == AV_PIX_FMT_D3D11 || frame.format() == AV_PIX_FMT_DXVA2_VLD
                    out.out(timeOf(frame), if (card) 1 else threads)
                    emit(frame, out)
                } catch (e: InterruptedException) {
                    throw e
                } catch (e: Exception) {
                    de.ayutv.desktop.Log.warn("Bild: $e")
                } finally {
                    av_frame_unref(frame)
                }
                if (enough()) return
            }
        }

        private fun timeOf(f: AVFrame): Long = f.best_effort_timestamp().takeIf { it != AV_NOPTS_VALUE } ?: f.pts()

        /** Was der Entflechter fertig hat: aus jedem Bild zwei, das zweite einen halben Bildabstand später. */
        private fun filtered(out: Pictures) {
            while (av_buffersink_get_frame(sink, filtered) >= 0) {
                try {
                    // Nur [AVFrame.pts] gilt dem einzelnen Halbbild, und zwar im Takt des Entflechters. best_effort_timestamp hat er vom ganzen Bild
                    // übernommen: Bis 0.80.5 galten darum beide für denselben Augenblick, und aus 50 Bildern/s wurden doch nur 25.
                    val base = av_buffersink_get_time_base(sink)
                    val pts = filtered.pts()
                    val timeUs = fields.timeUs(if (pts == AV_NOPTS_VALUE) FieldTimes.NONE else pts * 1_000_000L * base.num() / base.den())
                    filtered.pts(timeUs)
                    filtered.best_effort_timestamp(timeUs)
                    if (out.wanted(timeOf(filtered))) out.add(toFrame(filtered))
                } finally {
                    av_frame_unref(filtered)
                }
            }
        }

        private fun emit(decoded: AVFrame, out: Pictures) {
            var f = decoded
            hardware = f.format() == AV_PIX_FMT_D3D11 || f.format() == AV_PIX_FMT_DXVA2_VLD || card && pretendsCard
            hardwareDecoding = hardware
            val interlaced = (f.flags() and 8) != 0 // AV_FRAME_FLAG_INTERLACED
            // Kommt zwischen Halbbildern ein ganzes, geht es denselben Weg: Der Entflechter hält immer ein Bild zurück, und das käme sonst erst nach ihm.
            val split = smoothHalfFrames && (interlaced || graph != null)
            // Der Entflechter braucht jedes Bild (er rechnet aus dem davor und dem danach), die übrigen nur, wer sie noch zeigen kann.
            if (!split && !out.wanted(timeOf(f))) return
            if (f.format() == AV_PIX_FMT_D3D11 || f.format() == AV_PIX_FMT_DXVA2_VLD) {
                av_frame_unref(swFrame)
                if (av_hwframe_transfer_data(swFrame, f, 0) < 0) return
                av_frame_copy_props(swFrame, f)
                f = swFrame
            }
            // Halbbilder: yadif mit voller Bildrate (50 statt 25 Bilder bei 1080i). Geht das nicht, lieber mit Kämmen als gar kein Bild.
            deinterlacing = split && deinterlace(f)
            if (deinterlacing) filtered(out) else if (!split || out.wanted(timeOf(f))) out.add(toFrame(f))
        }

        private fun deinterlace(f: AVFrame): Boolean {
            val key = "${f.width()}x${f.height()}:${f.format()}"
            if (key == noGraphFor) return false
            if (graph == null || key != graphKey) {
                dropGraph()
                val g = avfilter_graph_alloc()
                val srcCtx = AVFilterContext()
                val sinkCtx = AVFilterContext()
                val sar = f.sample_aspect_ratio()
                val args = "video_size=${f.width()}x${f.height()}:pix_fmt=${f.format()}:time_base=1/1000000:pixel_aspect=${maxOf(sar.num(), 1)}/${maxOf(sar.den(), 1)}"
                val yadif = AVFilterContext()
                val built = avfilter_graph_create_filter(srcCtx, avfilter_get_by_name("buffer"), "in", args, null, g) >= 0 &&
                    avfilter_graph_create_filter(sinkCtx, avfilter_get_by_name("buffersink"), "out", null as String?, null, g) >= 0 &&
                    avfilter_graph_create_filter(yadif, avfilter_get_by_name("yadif"), "deint", "mode=send_field:parity=auto:deint=interlaced", null, g) >= 0 &&
                    avfilter_link(srcCtx, 0, yadif, 0) >= 0 && avfilter_link(yadif, 0, sinkCtx, 0) >= 0 &&
                    avfilter_graph_config(g, null) >= 0
                if (!built) {
                    avfilter_graph_free(g)
                    noGraphFor = key
                    output.onInfo("Halbbilder lassen sich nicht entflechten ($key)")
                    return false
                }
                graph = g
                src = srcCtx
                sink = sinkCtx
                graphKey = key
            }
            val timeUs = timeOf(f)
            f.pts(timeUs)
            fields.picture(timeUs)
            return av_buffersrc_add_frame_flags(src, f, AV_BUFFERSRC_FLAG_KEEP_REF) >= 0
        }

        /** Bild in eine Ablage bringen, die der Shader kann (I420, NV12, P010), und die Ebenen kopieren. */
        private fun toFrame(f: AVFrame): Frame {
            val format = f.format()
            val tenBit = format == AV_PIX_FMT_P010LE || format == AV_PIX_FMT_YUV420P10LE
            val wanted = when (config.layout) {
                "I420" -> YuvVideo.Layout.I420
                "NV12" -> YuvVideo.Layout.NV12
                "P010" -> YuvVideo.Layout.P010
                "I010" -> YuvVideo.Layout.I010
                else -> when (format) {
                    AV_PIX_FMT_YUV420P, AV_PIX_FMT_YUVJ420P -> YuvVideo.Layout.I420
                    AV_PIX_FMT_NV12 -> YuvVideo.Layout.NV12
                    // 10 Bit aus dem Software-Decoder: so lassen (der Shader liest es direkt, keine Umwandlung).
                    AV_PIX_FMT_YUV420P10LE -> YuvVideo.Layout.I010
                    else -> if (tenBit) YuvVideo.Layout.P010 else YuvVideo.Layout.NV12
                }
            }
            val native = when (wanted) {
                YuvVideo.Layout.I420 -> format == AV_PIX_FMT_YUV420P || format == AV_PIX_FMT_YUVJ420P
                YuvVideo.Layout.NV12 -> format == AV_PIX_FMT_NV12
                YuvVideo.Layout.P010 -> format == AV_PIX_FMT_P010LE
                YuvVideo.Layout.I010 -> format == AV_PIX_FMT_YUV420P10LE
            }
            var source = f
            if (!native) {
                val target = when (wanted) {
                    YuvVideo.Layout.I420 -> AV_PIX_FMT_YUV420P
                    YuvVideo.Layout.NV12 -> AV_PIX_FMT_NV12
                    YuvVideo.Layout.P010 -> AV_PIX_FMT_P010LE
                    YuvVideo.Layout.I010 -> AV_PIX_FMT_YUV420P10LE
                }
                val key = "${f.width()}x${f.height()}:$format>$target"
                if (sws == null || key != swsKey) {
                    sws?.let { sws_freeContext(it) }
                    sws = sws_getContext(f.width(), f.height(), format, f.width(), f.height(), target, SWS_BILINEAR, null, null, null as org.bytedeco.javacpp.DoublePointer?)
                    swsKey = key
                }
                av_frame_unref(converted)
                converted.format(target)
                converted.width(f.width())
                converted.height(f.height())
                if (av_frame_get_buffer(converted, 32) < 0) error("kein Speicher")
                sws_scale_frame(sws, converted, f)
                converted.pts(f.pts())
                converted.best_effort_timestamp(f.best_effort_timestamp())
                source = converted
            }
            val w = source.width()
            val h = source.height()
            val ch = (h + 1) / 2
            fun plane(i: Int): org.jetbrains.skia.Image {
                val rows = if (i == 0) h else ch
                val pitch = source.linesize(i)
                val buffer = source.data(i).capacity(pitch.toLong() * rows).asByteBuffer()
                return YuvVideo.copyPlane(buffer, pitch, YuvVideo.byteWidth(wanted, i, w), rows)
            }
            val sar = source.sample_aspect_ratio()
            // Was im Container steht (MKV, MP4), geht vor – wie bei anderen Playern.
            val pixel = track.pixelAspect.takeIf { it in 0.4f..2.5f } ?: if (sar.num() > 0 && sar.den() > 0) sar.num().toFloat() / sar.den() else 1f
            val aspect = if (h > 0) w.toFloat() / h * pixel else 16f / 9f
            val pts = timeOf(source)
            val trc = f.color_trc()
            val hdr = when (hdrMode) {
                "PQ" -> YuvVideo.Transfer.PQ
                "HLG" -> YuvVideo.Transfer.HLG
                "OFF" -> YuvVideo.Transfer.SDR
                else -> when (trc) {
                    AVCOL_TRC_SMPTE2084 -> YuvVideo.Transfer.PQ
                    AVCOL_TRC_ARIB_STD_B67 -> YuvVideo.Transfer.HLG
                    else -> YuvVideo.Transfer.SDR
                }
            }
            transfer = hdr
            layout = wanted
            val full = f.color_range() == AVCOL_RANGE_JPEG || format == AV_PIX_FMT_YUVJ420P
            val dolby = if (dvReader == null) null else (dvColors.remove(pts) ?: dvLast).also { dvLast = it }
            // Eine Kopie je Ebene in den Speicher des Bildes (der Puffer gehört FFmpeg und wird gleich wiederverwendet).
            val yuv = YuvFrame(plane(0), plane(1), if (wanted == YuvVideo.Layout.I420 || wanted == YuvVideo.Layout.I010) plane(2) else null, w, h, aspect, hdr, fullRange = full, layout = wanted,
                dolbyVision = dolby)
            return Frame(yuv, pts)
        }

        fun release() {
            dropGraph()
            sws?.let { sws_freeContext(it) }
            av_frame_free(frame)
            av_frame_free(swFrame)
            av_frame_free(converted)
            av_frame_free(filtered)
            av_packet_free(packet)
            avcodec_free_context(ctx)
            hwDevice?.let { av_buffer_unref(it) }
        }
    }

    // ================================================================ Ton

    private fun audioLoop(gen: Int) {
        var decoder: AudioDecoder? = null
        var line: SoundLine? = null
        var lineRate = 0
        /** Der Ton hat angesetzt (auf diesem Tonausgang). */
        var begun = false
        var framesWritten = 0L
        /** Kein Tonausgang da: ab dann noch einmal versuchen (Kopfhörer wieder eingesteckt, Receiver wieder an). */
        var retryLineAt = 0L
        /** Uhr nach diesem Ton. Steht sie nicht (mehr) in [clock], läuft das Bild gerade nach der Wanduhr. */
        var audioClock: AudioClock? = null
        fun attached() = audioClock != null && clock.audio === audioClock
        var drainPosition = -1L
        var drainSince = 0L
        /**
         * Der Ton ist aus (Tonspur kürzer als das Bild, Aussetzer beim Sender): Das Bild läuft nach der Wanduhr weiter. Sonst
         * stünde die Uhr am Ende des Tons – der Film blieb kurz vor Schluss stehen und kam nie zum Ende (nächste Folge).
         */
        fun letVideoRunOn() {
            val l = line ?: return
            if (!attached()) return
            // Angehalten steht der Ausgang still, zu Ende ist der Ton deshalb nicht.
            if (paused) {
                drainPosition = -1L
                return
            }
            val position = l.position
            if (position != drainPosition) {
                drainPosition = position
                drainSince = System.nanoTime()
            }
            // Zählt der Tonausgang die letzten Samples nicht mehr, reicht Stillstand.
            if (position >= framesWritten || System.nanoTime() - drainSince > 500_000_000L) clock.continueOnWall()
        }
        /**
         * Pause und Weiter, auch wenn gerade nichts zu schreiben ist (Ton zu Ende, Aussetzer): Der Ausgang spielte sonst noch bis zu
         * 200 ms aus seinem Puffer weiter.
         */
        fun followPause() {
            val l = line ?: return
            if (paused) { if (l.running) l.stop() } else if (begun && !l.running) l.start()
        }
        val eq = Equalizer()
        val dynamics = Dynamics()
        fun closeLine() {
            if (attached()) clock.continueOnWall()
            runCatching { line?.stop(); line?.close() }
            line = null
            lineRate = 0
            audioClock = null
            begun = false
            framesWritten = 0
        }
        // Lücken, doppelter und weglaufender Ton: dieselben Regeln wie auf dem Fire TV. Bis 0.80.5 galt hier erst eine Abweichung von 60 ms
        // als Lücke, alles darunter blieb und summierte sich.
        val drift = AudioDrift()
        val ahead = SoundAhead()
        val stretcher = PcmStretch()
        var stretching = false
        /** Stille schreiben (Lücke im Ton), damit Ton und Bild danach wieder zusammenpassen. */
        fun writeSilence(l: SoundLine, us: Long) {
            var frames = us * lineRate / 1_000_000
            val zeros = ByteArray(lineRate / 20 * 4)
            while (frames > 0 && alive(gen)) {
                while (paused && alive(gen)) {
                    if (l.running) l.stop()
                    Thread.sleep(20)
                }
                if (!l.running) l.start()
                val n = minOf(frames, zeros.size / 4L).toInt()
                l.write(zeros, 0, n * 4)
                frames -= n
                framesWritten += n
                drift.wrote(n)
            }
        }
        try {
            while (alive(gen)) {
                val sample = take(gen, audioQueue, taken = { ahead.take(it, audioQueue) }) {
                    followPause()
                    if (videoFarAheadLocked()) letVideoRunOn()
                }
                if (sample == null) {
                    followPause()
                    if (videoTrack != null) letVideoRunOn()
                    checkEnded()
                    if (!alive(gen)) break
                    // Pause weckt ihn gleich.
                    synchronized(lock) { (lock as Object).wait(50) }
                    continue
                }
                if (decoder == null || decoder.track != sample.track) {
                    decoder?.release()
                    decoder = runCatching { AudioDecoder(sample) }.onFailure {
                        output.onInfo("Ton nicht abspielbar (${sample.track.codec}): ${it.message}")
                    }.getOrNull()
                    audioDecoderName = decoder?.name.orEmpty()
                    if (decoder == null) {
                        synchronized(lock) { audioQueue.forEach { queuedBytes -= it.data.size }; audioQueue.clear() }
                        audioTrack = null
                        continue
                    }
                }
                val d = decoder ?: continue
                if (sample.timeUs + 50_000 < seekTargetUs) {
                    d.decode(sample) // Decoder warmhalten, Ausgabe verwerfen
                    continue
                }
                // Mit Bild: Ton erst ab dem ersten gezeigten Bild (lippensynchron, keine Uhr, die zurückspringt).
                if (!begun && videoTrack != null) {
                    val until = System.currentTimeMillis() + 4_000
                    while (!clock.started && alive(gen) && System.currentTimeMillis() < until) Thread.sleep(10)
                    if (clock.started && sample.timeUs + 30_000 < clock.firstUs) continue
                }
                val sounds = d.decode(sample)
                ahead.earlyUs = d.earlyUs
                for (pcm in sounds) {
                    if (!alive(gen)) break
                    if (lineRate != pcm.rate || line == null && System.nanoTime() > retryLineAt) {
                        val again = lineRate == pcm.rate
                        closeLine()
                        line = openLine(pcm.rate, quiet = again)
                        lineRate = pcm.rate
                        retryLineAt = System.nanoTime() + RETRY_LINE_NS
                    }
                    val l = line
                    /** So viele Proben vom Anfang des Blocks waren schon zu hören. */
                    var played = 0
                    if (l != null && attached()) {
                        val gap = pcm.timeUs - (audioClock?.mediaUs(framesWritten) ?: pcm.timeUs)
                        when {
                            // Zeitsprung (Live): neu ansetzen; nur Ton (Radio) sofort mit neuer Zeit.
                            live && kotlin.math.abs(gap) > JUMP_US -> if (videoTrack == null) clock.reset() else clock.continueOnWall()
                            // Film: So lange fehlt der Ton wirklich.
                            gap > AudioDrift.MAX_US -> writeSilence(l, gap)
                            gap < -AudioDrift.MAX_US -> continue
                            else -> {
                                val off = drift.check(pcm.timeUs, System.nanoTime() / 1_000_000, ahead)
                                if (off > 0) writeSilence(l, off)
                                if (off < 0) played = (-off * pcm.rate / 1_000_000).coerceAtMost(pcm.frames.toLong()).toInt()
                                if (played >= pcm.frames) continue
                            }
                        }
                    }
                    if (l != null && !attached()) {
                        // Ton setzt an oder nach einer Pause wieder ein: genau zu seiner Zeit. Früher sprang die Uhr auf den Ton.
                        if (clock.started) {
                            fun early() = pcm.timeUs + audioDelayMs * 1000 - clock.nowUs()
                            val limit = if (!begun && pcm.timeUs < clock.firstUs + 100_000) EARLY_US else 5_000L
                            if (live && early() > MAX_WAIT_US) continue
                            while (alive(gen) && clock.started && early() > limit) Thread.sleep(5)
                            if (begun && early() < -pcm.frames * 1_000_000L / pcm.rate) continue
                        }
                        val startUs = drift.start(pcm.timeUs, pcm.rate, ahead)
                        audioClock = AudioClock(l, pcm.rate, framesWritten, startUs) { audioDelayMs * 1000 }.also { clock.audio = it }
                        stretcher.reset()
                    }
                    begun = true
                    clock.startFromAudio(pcm.timeUs)
                    if (played == 0) output.onPcm(pcm.data, pcm.frames, pcm.rate, pcm.timeUs)
                    else output.onPcm(pcm.data.copyOfRange(played * 4, pcm.data.size), pcm.frames - played, pcm.rate, pcm.timeUs + played * 1_000_000L / pcm.rate)
                    if (l == null) {
                        // Kein Tonausgang (kein Lautsprecher, Gerät belegt): Bild läuft nach der Wanduhr weiter, der
                        // Ton wird im Takt verworfen (die Auswertung für die Untertitel bekommt ihn trotzdem).
                        while (alive(gen) && (paused || pcm.timeUs - clock.nowUs() > 200_000)) Thread.sleep(10)
                        continue
                    }
                    eq.apply(pcm.data, pcm.frames, pcm.rate, equalizer)
                    if (compressor || normalize) dynamics.apply(pcm.data, pcm.frames, compressor, normalize)
                    applyGain(pcm.data, if (muted) 0f else volume)
                    while (paused && alive(gen)) {
                        if (l.running) l.stop()
                        Thread.sleep(20)
                    }
                    if (!l.running) l.start() else if (framesWritten > 0 && l.position >= framesWritten) soundGaps++
                    var sound = ByteBuffer.wrap(pcm.data, played * 4, (pcm.frames - played) * 4)
                    // Läuft der Ton langsam weg, wird er unhörbar ein paar Tausendstel länger oder kürzer.
                    val factor = if (attached()) drift.stretch() else 1.0
                    if (factor != 1.0) sound = stretcher.apply(sound, 2, factor) else if (stretching) stretcher.reset()
                    stretching = factor != 1.0
                    val count = sound.remaining() / 4
                    if (!write(l, sound, gen)) {
                        output.onInfo("Tonausgang nimmt nichts mehr an, er wird neu geöffnet")
                        closeLine()
                        retryLineAt = 0
                        continue
                    }
                    framesWritten += count
                    drift.wrote(count)
                }
            }
        } finally {
            closeLine()
            decoder?.release()
        }
    }

    /**
     * Schreibt [data] in den Tonausgang. False: Er nimmt seit einer halben Sekunde nichts mehr an (Gerät abgezogen oder
     * abgeschaltet). Java Sound meldet das nur mit „0 geschrieben“, und zwar sofort – ohne Grenze drehte sich der Ton im Kreis.
     */
    private fun write(l: SoundLine, data: ByteBuffer, gen: Int): Boolean {
        var off = data.arrayOffset() + data.position()
        val end = off + data.remaining()
        var progress = System.nanoTime()
        while (off < end && alive(gen)) {
            val n = l.write(data.array(), off, end - off)
            if (n > 0) {
                off += n
                progress = System.nanoTime()
            } else {
                if (l.gone || System.nanoTime() - progress > DEAD_LINE_NS) return false
                Thread.sleep(5)
            }
        }
        return true
    }

    private fun openLine(rate: Int, quiet: Boolean): SoundLine? = if (audioOutput != null) audioOutput.invoke(rate) else runCatching { SoundLine.open(rate) }
        .onFailure { if (!quiet) output.onInfo("Kein Tonausgang: ${it.message}") }.getOrNull()

    private fun applyGain(data: ByteArray, gain: Float) {
        if (gain == 1f) return
        var i = 0
        while (i + 1 < data.size) {
            val v = ((data[i].toInt() and 0xFF) or (data[i + 1].toInt() shl 8))
            val s = (v * gain).toInt().coerceIn(-32768, 32767)
            data[i] = s.toByte()
            data[i + 1] = (s shr 8).toByte()
            i += 2
        }
    }

    private class Pcm(val data: ByteArray, val frames: Int, val rate: Int, val timeUs: Long)

    /** FFmpeg-Tondecoder → Stereo 16 Bit (Raumklang wird heruntergemischt, Dialoge bleiben verständlich). */
    private inner class AudioDecoder(first: Sample) {
        val track = first.track
        private val ctx: AVCodecContext
        private val packet = av_packet_alloc()
        private val frame = av_frame_alloc()
        private val out = av_frame_alloc()
        private var swr: SwrContext? = null
        private var swrKey = ""
        val name: String
        /** So viel (µs) früher als sein Paket beginnt der Ton, in den Zeiten von [decode] schon abgezogen. */
        var earlyUs = 0L
            private set

        /**
         * HE-AAC baut die Höhen aus den Tiefen nach und liefert deshalb 962 Werte später, als das Paket sagt. Nach der Norm rechnet das der Decoder heraus,
         * FFmpeg nicht (wie dnaaudio.c): Bis 0.80.5 lag der Ton solcher Sender fest 20 ms hinter dem Bild, bei 32 kHz 30 ms.
         */
        private fun early(frame: AVFrame): Long = when {
            ctx.codec_id() != AV_CODEC_ID_AAC || frame.sample_rate() <= 0 -> 0
            frame.nb_samples() > 1024 -> 962_000_000L / frame.sample_rate()
            ctx.profile() == AVCodecContext.FF_PROFILE_AAC_HE || ctx.profile() == AVCodecContext.FF_PROFILE_AAC_HE_V2 -> 481_000_000L / frame.sample_rate()
            else -> 0
        }

        init {
            // MPEG-Audio: Layer aus dem ersten Rahmen (Layer II ist bei Radio und SD-Sendern üblich).
            val id = if (track.codec == Codec.MPEG_AUDIO && first.data.size > 1 && (first.data[1].toInt() shr 1 and 3) == 2) AV_CODEC_ID_MP2 else audioCodecId(track.codec)
            val codec = avcodec_find_decoder(id) ?: error("kein Decoder")
            ctx = avcodec_alloc_context3(codec)
            ctx.pkt_timebase(av_make_q(1, 1_000_000))
            val info = first.audio
            val rate = info?.sampleRate?.takeIf { it > 0 } ?: track.sampleRate
            val channels = info?.channels?.takeIf { it > 0 } ?: track.channels
            if (rate > 0) ctx.sample_rate(rate)
            if (channels > 0) av_channel_layout_default(ctx.ch_layout(), channels)
            val extra = if (track.codec == Codec.AAC_ADTS || track.codec == Codec.AAC_LATM) info?.config else track.csd.firstOrNull() ?: info?.config
            if (extra != null) {
                val p = BytePointer(av_malloc((extra.size + AV_INPUT_BUFFER_PADDING_SIZE).toLong()))
                p.position(0).put(*extra)
                for (i in extra.size until extra.size + AV_INPUT_BUFFER_PADDING_SIZE) p.put(i.toLong(), 0)
                ctx.extradata(p)
                ctx.extradata_size(extra.size)
            }
            // Opus: Der Anlauf am Anfang gehört dazu, die Zeiten rechnen mit ihm (wie dnaaudio.c).
            ctx.flags2(ctx.flags2() or AV_CODEC_FLAG2_SKIP_MANUAL)
            val r = avcodec_open2(ctx, codec, null as org.bytedeco.ffmpeg.avutil.AVDictionary?)
            if (r < 0) error(errorText(r))
            name = "FFmpeg ${codec.name().string}"
        }

        fun decode(sample: Sample): List<Pcm> {
            val result = ArrayList<Pcm>()
            if (av_new_packet(packet, sample.data.size) < 0) return result
            packet.data().put(*sample.data)
            packet.pts(sample.timeUs)
            avcodec_send_packet(ctx, packet)
            av_packet_unref(packet)
            var t = sample.timeUs
            while (avcodec_receive_frame(ctx, frame) == 0) {
                val pts = frame.best_effort_timestamp().takeIf { it != AV_NOPTS_VALUE } ?: t
                val rate = frame.sample_rate()
                earlyUs = early(frame)
                val key = "${frame.format()}:$rate:${frame.ch_layout().nb_channels()}"
                if (swr == null || key != swrKey) {
                    swr?.let { swr_free(it) }
                    swr = swr_alloc()
                    swrKey = key
                }
                av_frame_unref(out)
                av_channel_layout_default(out.ch_layout(), 2)
                out.format(AV_SAMPLE_FMT_S16)
                out.sample_rate(rate)
                if (swr_convert_frame(swr, out, frame) >= 0 && out.nb_samples() > 0) {
                    val n = out.nb_samples()
                    val bytes = ByteArray(n * 4)
                    out.data(0).get(bytes)
                    result += Pcm(bytes, n, rate, pts - earlyUs)
                    t = pts + n * 1_000_000L / rate.coerceAtLeast(1)
                }
                av_frame_unref(frame)
            }
            return result
        }

        fun release() {
            swr?.let { swr_free(it) }
            av_frame_free(frame)
            av_frame_free(out)
            av_packet_free(packet)
            avcodec_free_context(ctx)
        }
    }

    // ================================================================ Uhr

    /** Zeit nach dem Tonausgang: Der Ton ab [firstFrame] (gezählt seit dem Öffnen) gehört zur Medienzeit [firstPtsUs]. */
    private class AudioClock(
        private val line: SoundLine,
        private val rate: Int,
        private val firstFrame: Long,
        private val firstPtsUs: Long,
        private val delayUs: () -> Long,
    ) {
        /** Medienzeit des [frame]-ten geschriebenen Samples. */
        fun mediaUs(frame: Long): Long = firstPtsUs + (frame - firstFrame) * 1_000_000L / rate

        // Ton später: Bei gleichem Ton ist das Bild schon weiter (wie avSyncUs auf dem Fire TV; hier war es bis 0.72 verkehrt herum).
        /** Wie der Ausgang es meldet, in seinen Schritten (geglättet: [Clock]). */
        fun reportedUs(): Long = mediaUs(line.position) + delayUs()
    }

    private class Clock {
        @Volatile var audio: AudioClock? = null
        @Volatile var started = false
        @Volatile var firstUs = Long.MIN_VALUE
        private var anchorUs = 0L
        private var anchorNs = 0L
        private var pausedAt = 0L
        /**
         * Angehalten: Diese Stelle gilt, auch wenn der Ausgang noch einige Millisekunden weiterspielt, bis der Ton-Thread ihn anhält.
         * [RUNNING] = läuft.
         */
        @Volatile private var heldUs = RUNNING

        // Die Stelle des Tons, ohne die Schritte seines Ausgangs (nur unter [soundLock]).
        private val soundLock = Any()
        private var followed: AudioClock? = null
        private val position = SoundPosition()
        private val steady = SteadyClock()
        private var soundUs = RUNNING

        fun reset() {
            heldUs = RUNNING
            started = false
            firstUs = Long.MIN_VALUE
            audio = null
        }

        @Synchronized fun startFromVideo(ptsUs: Long, hasAudio: Boolean) {
            if (started) return
            anchorUs = ptsUs - if (hasAudio) 150_000 else 0
            anchorNs = System.nanoTime()
            if (pausedAt > 0) pausedAt = anchorNs
            firstUs = ptsUs
            started = true
        }

        @Synchronized fun startFromAudio(ptsUs: Long) {
            if (started) return
            anchorUs = ptsUs
            anchorNs = System.nanoTime()
            if (pausedAt > 0) pausedAt = anchorNs
            firstUs = ptsUs
            started = true
        }

        /** Ab der jetzigen Zeit nach der Wanduhr weiter, ohne Sprung (der Ton ist zu Ende oder setzt aus). */
        fun continueOnWall() = setWall(nowUs())

        /** Nach der Wanduhr, die jetzt [us] zeigt. */
        @Synchronized fun setWall(us: Long) {
            anchorUs = us
            anchorNs = if (pausedAt > 0) pausedAt else System.nanoTime()
            audio = null
        }

        @Synchronized fun setPaused(paused: Boolean) {
            val now = System.nanoTime()
            if (paused) {
                if (pausedAt == 0L) {
                    if (started) heldUs = nowUs()
                    pausedAt = now
                }
            } else if (pausedAt > 0) {
                anchorNs += now - pausedAt
                pausedAt = 0
                // Weiter genau dort, wo es stand, nicht davor.
                synchronized(soundLock) {
                    position.reset()
                    steady.reset()
                    if (heldUs != RUNNING && followed != null) soundUs = heldUs
                }
                heldUs = RUNNING
            }
        }

        fun nowUs(): Long {
            heldUs.let { if (it != RUNNING) return it }
            audio?.let { return sound(it) ?: wall() }
            return wall()
        }

        /**
         * Wo der Ton ist, gleichmäßig weiterlaufend: Die Bilder richten sich danach. Zurück geht es nur bei einem Sprung oder mit einem anderen
         * Ausgang. null = der Ausgang antwortet nicht.
         */
        private fun sound(source: AudioClock): Long? = synchronized(soundLock) {
            val reported = runCatching { source.reportedUs() }.getOrNull() ?: return null
            // Gerade abgelöst: Der neue Ausgang hat eine andere Zählung.
            if (source !== audio) return reported
            if (source !== followed) {
                followed = source
                position.reset()
                steady.reset()
                soundUs = RUNNING
            }
            val now = System.nanoTime() / 1000
            val at = position.at(reported, now)
            val us = if (position.standing) {
                steady.reset()
                at
            } else steady.next(at, now)
            if (soundUs == RUNNING || us > soundUs || soundUs - us > BACK_US) soundUs = us
            soundUs
        }

        private fun wall(): Long {
            val now = if (pausedAt > 0) pausedAt else System.nanoTime()
            return anchorUs + (now - anchorNs) / 1000
        }

        private companion object {
            const val RUNNING = Long.MIN_VALUE
            /** Weniger zurück ist nur Ungenauigkeit: Dann wartet die Uhr, statt zurückzugehen. */
            const val BACK_US = 250_000L
        }
    }

    companion object {
        /** Was Vergleiche zwischen Grafikkarte und Prozessor ergaben, gemerkt in [contestFile]. */
        private val contests = ContestResults({ contestFile?.takeIf { it.isFile }?.readLines() }, { contestFile?.writeText(it.sorted().joinToString("\n")) })
        /** null = nur bis zum Ende des Programms. */
        @Volatile var contestFile: java.io.File? = null

        /** Nur für Tests. */
        internal fun forgetContests() = contests.clear()

        /** Aus so vielen Bildern am Anfang ergibt sich, wie viele es je Sekunde sind. */
        private const val CONTEST_PICTURES = 16
        private const val LATE_US = 80_000L
        /** So viele fertige Bilder liegen bereit (rund 0,1 bis 0,25 s); 4K braucht je Bild bis zu 24 MB. */
        private const val READY = 6
        private const val READY_4K = 4
        /** So viel dürfen fertige Bilder belegen, wenn der Decoder zu langsam ist und vorarbeiten soll: 48 in Full HD, 8 in 4K HDR. */
        private const val AHEAD_BYTES = 200L * 1024 * 1024
        /** So kurz vor seiner Zeit geht ein Bild an die Oberfläche: Sie zeichnet es erst zum nächsten Bildwechsel. */
        /** Dauert ein Schritt so viel länger, steht er in [steps]. */
        private const val SLOW_STEP_NS = 2_000_000L
        private const val SHOW_EARLY_US = 2_000L
        /** Meldet die Oberfläche das erste Bild nicht (Fenster gerade verdeckt oder umgebaut), geht es so lange nach ihm trotzdem los. */
        private const val SEEN_WAIT_US = 1_500_000L
        /** Mit weniger Bildern im Vorrat ist nicht der Decoder schuld, wenn eins zu spät kommt, sondern das Netz. */
        private const val MIN_QUEUE = 3
        private const val STALL_PICTURES = 5
        private const val JUMP_US = TimelineJump.JUMP_US
        /** So weit zurück: gleich beim passenden Schlüsselbild weiter. */
        private const val CATCH_UP_US = 600_000L
        /** Kommt das Bild nicht nach, wird mindestens so oft trotzdem eins gezeigt. */
        private const val LATE_SHOW_NS = 250_000_000L
        /** Bild ohne Ton so spät, obwohl kaum Vorrat da ist: Das Netz hatte ausgesetzt. */
        private const val STALL_US = 300_000L
        /** Ton darf so viel vor seiner Zeit in den Ausgang (der puffert ~200 ms). */
        private const val EARLY_US = 200_000L
        /** Live: So weit voraus liegender Ton gehört zu einer alten Zeitrechnung (Sprung zurück). */
        private const val MAX_WAIT_US = 10_000_000L
        /** So weit muss das Bild voraus sein, damit fehlender Ton als Aussetzer gilt. */
        private const val AUDIO_GONE_US = 3_000_000L
        /** Nimmt der Tonausgang so lange nichts an, ist das Gerät weg. */
        private const val DEAD_LINE_NS = 500_000_000L
        /** Kein Tonausgang: so oft neu versuchen. */
        private const val RETRY_LINE_NS = 5_000_000_000L
        val isWindows = System.getProperty("os.name").orEmpty().lowercase().contains("win")

        fun videoCodecId(codec: Codec): Int = when (codec) {
            Codec.H264 -> AV_CODEC_ID_H264
            Codec.HEVC -> AV_CODEC_ID_HEVC
            Codec.MPEG2_VIDEO -> AV_CODEC_ID_MPEG2VIDEO
            Codec.MPEG4_VIDEO -> AV_CODEC_ID_MPEG4
            Codec.VP8 -> AV_CODEC_ID_VP8
            Codec.VP9 -> AV_CODEC_ID_VP9
            Codec.AV1 -> AV_CODEC_ID_AV1
            // Alte Formate aus AVI.
            Codec.MPEG1_VIDEO -> AV_CODEC_ID_MPEG1VIDEO
            Codec.MSMPEG4V1 -> AV_CODEC_ID_MSMPEG4V1
            Codec.MSMPEG4V2 -> AV_CODEC_ID_MSMPEG4V2
            Codec.MSMPEG4V3 -> AV_CODEC_ID_MSMPEG4V3
            Codec.WMV1 -> AV_CODEC_ID_WMV1
            Codec.WMV2 -> AV_CODEC_ID_WMV2
            Codec.WMV3 -> AV_CODEC_ID_WMV3
            Codec.VC1 -> AV_CODEC_ID_VC1
            Codec.MJPEG -> AV_CODEC_ID_MJPEG
            Codec.H263 -> AV_CODEC_ID_H263
            Codec.FLV1 -> AV_CODEC_ID_FLV1
            else -> AV_CODEC_ID_NONE
        }

        fun audioCodecId(codec: Codec): Int = when (codec) {
            Codec.AAC, Codec.AAC_ADTS, Codec.AAC_LATM -> AV_CODEC_ID_AAC
            Codec.AC3 -> AV_CODEC_ID_AC3
            Codec.EAC3 -> AV_CODEC_ID_EAC3
            Codec.MPEG_AUDIO -> AV_CODEC_ID_MP3
            Codec.OPUS -> AV_CODEC_ID_OPUS
            Codec.VORBIS -> AV_CODEC_ID_VORBIS
            Codec.FLAC -> AV_CODEC_ID_FLAC
            Codec.DTS -> AV_CODEC_ID_DTS
            Codec.TRUEHD -> AV_CODEC_ID_TRUEHD
            Codec.PCM -> AV_CODEC_ID_PCM_S16LE
            else -> AV_CODEC_ID_NONE
        }

        /** Decoder-Daten: aus dem Container (Annex B) bzw. für H.264/HEVC im Strom selbst (nichts nötig). */
        private fun extradata(track: Track, keyframe: ByteArray): ByteArray? = when {
            track.csd.isNotEmpty() -> track.csd.fold(ByteArray(0)) { a, b -> a + b }
            else -> null
        }

        fun errorText(code: Int): String {
            val buf = ByteArray(128)
            av_strerror(code, buf, buf.size.toLong())
            return String(buf).trimEnd('\u0000')
        }

        fun sameLanguage(a: String?, b: String?): Boolean {
            if (a == null || b == null) return false
            fun norm(s: String) = when (val l = s.lowercase().take(3)) { "deu", "ger" -> "de"; "eng" -> "en"; "tur" -> "tr"; "fra", "fre" -> "fr"; else -> l.take(2) }
            return norm(a) == norm(b)
        }
    }
}

/** Untertitel aller Spuren (Text und Bild), nach Zeit; die Oberfläche fragt die gerade fällige ab. */
class DesktopSubtitles {
    class Entry(val startUs: Long, var endUs: Long, val text: String?, val images: List<SubtitleImage>) {
        /** Steht für den Inhalt: der Text, bei Bildern ihre Prüfsumme (für die Übersetzung). */
        val key: String by lazy {
            text ?: images.joinToString("|", prefix = "#") { "${it.width}x${it.height}:${it.pixels.contentHashCode()}" }
        }
    }

    private val tracks = HashMap<Int, java.util.TreeMap<Long, Entry>>()
    private val pgs = HashMap<Int, de.ayutv.player.dna.engine.PgsDecoder>()
    private val dvb = HashMap<Int, de.ayutv.player.dna.engine.DvbSubtitleDecoder>()
    private val teletext = HashMap<Int, de.ayutv.player.dna.engine.TeletextDecoder>()

    @Synchronized fun clear() {
        tracks.clear()
        pgs.clear()
        dvb.clear()
        teletext.clear()
    }

    @Synchronized fun add(sample: Sample) {
        val track = sample.track
        val start = sample.timeUs
        val end = if (sample.durationUs > 0) start + sample.durationUs else Long.MAX_VALUE
        val entry: Entry = when (track.codec) {
            Codec.SRT, Codec.WEBVTT, Codec.TX3G -> Entry(start, end, clean(String(sample.data, Charsets.UTF_8)), emptyList())
            Codec.ASS -> Entry(start, end, clean(ass(String(sample.data, Charsets.UTF_8))), emptyList())
            Codec.PGS -> pgs.getOrPut(track.id) { de.ayutv.player.dna.engine.PgsDecoder() }.decodeImages(sample.data)?.let { Entry(start, end, null, it) } ?: return
            Codec.DVBSUB -> {
                val pages = track.extra?.takeIf { it.size >= 4 } ?: ByteArray(4)
                dvb.getOrPut(track.id) {
                    de.ayutv.player.dna.engine.DvbSubtitleDecoder(
                        ((pages[0].toInt() and 0xFF) shl 8) or (pages[1].toInt() and 0xFF),
                        ((pages[2].toInt() and 0xFF) shl 8) or (pages[3].toInt() and 0xFF),
                    )
                }.decodeImages(sample.data)?.let { Entry(start, end, null, it) } ?: return
            }
            // Videotext-Untertitel (Tafel 150/777): bleibt stehen, bis die nächste Tafel kommt („" blendet aus).
            Codec.TELETEXT -> {
                val page = track.extra?.takeIf { it.size >= 2 }?.let { ((it[0].toInt() and 0xFF) shl 8) or (it[1].toInt() and 0xFF) } ?: 0
                val text = teletext.getOrPut(track.id) { de.ayutv.player.dna.engine.TeletextDecoder(page, track.language) }
                    .decode(sample.data) ?: return
                Entry(start, Long.MAX_VALUE, text, emptyList())
            }
            else -> return
        }
        val map = tracks.getOrPut(track.id) { java.util.TreeMap() }
        map.floorEntry(start - 1)?.value?.let { if (it.endUs == Long.MAX_VALUE) it.endUs = start }
        if (entry.text.isNullOrBlank() && entry.images.isEmpty()) {
            map.floorEntry(start)?.value?.let { if (it.endUs > start) it.endUs = start }
            return
        }
        map[start] = entry
        while (map.size > 4000) map.pollFirstEntry()
        // Bilder brauchen viel Speicher (eine Blu-ray hat über tausend je Sprache): nur die der letzten Minuten. Gelesen wird
        // höchstens anderthalb Minuten voraus, nach einem Sprung zurück ohnehin neu.
        if (entry.images.isNotEmpty()) while (map.firstKey() < start - KEEP_IMAGES_US) map.pollFirstEntry()
    }

    /** Einblendung der Spur [trackId] bei [positionUs]. */
    @Synchronized fun at(trackId: Int, positionUs: Long): Entry? {
        val map = tracks[trackId] ?: return null
        val e = map.floorEntry(positionUs)?.value ?: return null
        return e.takeIf { positionUs < it.endUs && positionUs - it.startUs < 30_000_000 }
    }

    /** Höchstens [max] Einblendungen der Spur, die ab [fromUs] noch zu sehen sind (so weit schon gelesen). */
    @Synchronized fun from(trackId: Int, fromUs: Long, max: Int): List<Entry> {
        val map = tracks[trackId] ?: return emptyList()
        val first = map.floorEntry(fromUs)?.takeIf { it.value.endUs > fromUs }?.key ?: fromUs
        return map.tailMap(first).values.take(max)
    }

    companion object {
        private const val KEEP_IMAGES_US = 150_000_000L

        /** Untertitel-Formate, die hier ankommen. */
        val READABLE = setOf(Codec.SRT, Codec.WEBVTT, Codec.TX3G, Codec.ASS, Codec.PGS, Codec.DVBSUB, Codec.TELETEXT)
        val IMAGES = setOf(Codec.PGS, Codec.DVBSUB)

        fun ass(line: String): String {
            var commas = 0
            var i = 0
            val fields = if (line.startsWith("Dialogue:")) 9 else 8
            while (i < line.length && commas < fields) {
                if (line[i] == ',') commas++
                i++
            }
            return if (commas == fields) line.substring(i) else line
        }

        fun clean(text: String): String = text
            .replace(Regex("""\{[^}]*\}"""), "")
            .replace("\\N", "\n").replace("\\n", "\n").replace("\\h", " ")
            .replace(Regex("<[^>]+>"), "")
            .trim()
    }
}

/** Klangregelung: 10 Glockenfilter (31 Hz … 16 kHz) auf Stereo 16 Bit. */
private class Equalizer {
    private val freqs = floatArrayOf(31f, 62f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f)
    private var coeffs: Array<FloatArray>? = null
    private var key = ""
    private val state = Array(10) { FloatArray(8) }

    fun apply(data: ByteArray, frames: Int, rate: Int, gains: FloatArray?) {
        if (gains == null || gains.all { it == 0f }) return
        val k = "$rate:${gains.joinToString()}"
        if (k != key) {
            key = k
            coeffs = Array(10) { b -> peaking(freqs[b].coerceAtMost(rate / 2.2f), gains.getOrElse(b) { 0f }, 1.1f, rate.toFloat()) }
        }
        val c = coeffs ?: return
        for (i in 0 until frames) {
            for (ch in 0..1) {
                val o = (i * 2 + ch) * 2
                var x = ((data[o].toInt() and 0xFF) or (data[o + 1].toInt() shl 8)) / 32768f
                for (b in 0 until 10) {
                    val q = c[b]
                    if (q[5] == 0f) continue
                    val s = state[b]
                    val base = ch * 4
                    val y = q[0] * x + q[1] * s[base] + q[2] * s[base + 1] - q[3] * s[base + 2] - q[4] * s[base + 3]
                    s[base + 1] = s[base]; s[base] = x
                    s[base + 3] = s[base + 2]; s[base + 2] = y
                    x = y
                }
                val v = (x * 32767f).toInt().coerceIn(-32768, 32767)
                data[o] = v.toByte()
                data[o + 1] = (v shr 8).toByte()
            }
        }
    }

    /** RBJ-Glockenfilter; [5] = 1, wenn aktiv. */
    private fun peaking(f: Float, db: Float, q: Float, rate: Float): FloatArray {
        if (db == 0f) return FloatArray(6)
        val a = Math.pow(10.0, db / 40.0).toFloat()
        val w = (2 * Math.PI * f / rate).toFloat()
        val alpha = kotlin.math.sin(w) / (2 * q)
        val cos = kotlin.math.cos(w)
        val a0 = 1 + alpha / a
        return floatArrayOf((1 + alpha * a) / a0, (-2 * cos) / a0, (1 - alpha * a) / a0, (-2 * cos) / a0, (1 - alpha / a) / a0, 1f)
    }
}

/** Nachtmodus (laute Stellen leiser, leise lauter) und Lautstärke angleichen. */
private class Dynamics {
    private var envelope = 0f
    private var level = 0.1f

    fun apply(data: ByteArray, frames: Int, compress: Boolean, normalize: Boolean) {
        for (i in 0 until frames * 2) {
            val o = i * 2
            var x = ((data[o].toInt() and 0xFF) or (data[o + 1].toInt() shl 8)) / 32768f
            val a = kotlin.math.abs(x)
            envelope = if (a > envelope) envelope + (a - envelope) * 0.01f else envelope + (a - envelope) * 0.0005f
            if (compress && envelope > 0.1f) x *= (0.1f / envelope).toDouble().pow(0.6).toFloat()
            if (normalize) {
                level += (envelope - level) * 0.00002f
                x *= (0.15f / level.coerceAtLeast(0.02f)).coerceIn(0.5f, 3f)
            }
            val v = (x * 32767f).toInt().coerceIn(-32768, 32767)
            data[o] = v.toByte()
            data[o + 1] = (v shr 8).toByte()
        }
    }

    private fun Double.pow(e: Double) = Math.pow(this, e)
}

/**
 * Bildrate aus den Bildzeiten: Mittel über viele Bilder statt von Bild zu Bild. MKV rundet auf ganze Millisekunden
 * (59,94 Bilder/s: mal 16, mal 17 ms) – aus einzelnen Abständen kam eine Rate heraus, zu der kein Bildschirm-Modus passte.
 */
internal class RateMeter {
    private var firstUs = Long.MIN_VALUE
    private var lastUs = Long.MIN_VALUE
    private var steps = 0

    /** Nächstes Bild; liefert die Rate, sobald sie feststeht (ab [MIN_STEPS] Abständen). */
    fun add(timeUs: Long): Double? {
        val delta = timeUs - lastUs
        // Neuer Anfang, Lücke oder Sprung; ab und zu neu beginnen, damit sich eine geänderte Rate zeigt.
        if (lastUs == Long.MIN_VALUE || delta !in 5_000L..200_000L || steps >= MAX_STEPS) {
            firstUs = timeUs
            steps = 0
        } else steps++
        lastUs = timeUs
        return if (steps < MIN_STEPS) null else steps * 1e6 / (timeUs - firstUs)
    }

    private companion object {
        const val MIN_STEPS = 10
        const val MAX_STEPS = 500
    }
}
