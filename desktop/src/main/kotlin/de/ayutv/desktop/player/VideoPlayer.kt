package de.ayutv.desktop.player

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import de.ayutv.data.Languages
import de.ayutv.desktop.translate.LiveTranslation
import de.ayutv.desktop.translate.SourceCue
import de.ayutv.player.SpeechActivity
import de.ayutv.player.dna.engine.StreamEvent
import de.ayutv.player.dna.engine.StreamService
import de.ayutv.player.dna.engine.SubtitleImage
import de.ayutv.player.dna.engine.Track
import java.io.File
import javax.swing.SwingUtilities

/**
 * DNA Player für Windows auf der eigenen DNA Engine ([DesktopEngine]). Das Bild wird Bild für Bild an die Oberfläche
 * übergeben ([currentFrame], YUV-Ebenen + Shader); so liegen Senderinfo, Untertitel und Steuerleiste über dem Video.
 * Untertitel (aus dem Stream oder als Datei) zeichnet die Oberfläche selbst ([subtitleText], [subtitleImages]).
 */
class VideoPlayer(
    initialOptions: List<String> = emptyList(),
    /** Nur nebenbei (Vorschau): Wer richtig schaut, bekommt die Verbindung ([de.ayutv.data.net.ProviderTls.aside]). */
    aside: Boolean = false,
    /** Der einzige laufende Sender ([de.ayutv.player.dna.engine.DnaReader.Config.alone]); Vorschau und Multiview sind es nicht. */
    alone: Boolean = !aside,
) {
    /** RGB-Bild (nur wenn die Grafik den Shader nicht kann; die DNA Engine liefert sonst YUV). */
    var frame by mutableStateOf<ImageBitmap?>(null); private set
    var playing by mutableStateOf(false); private set
    var buffering by mutableStateOf(false); private set
    var error by mutableStateOf<String?>(null); private set
    /** Der Leser hat es selbst schon mehrmals versucht, und so wird es nichts. Der Grund steht in [error]. */
    var gaveUp = false; private set
    /** Sender: ob schon etwas von ihm kam und was ihm sonst im Weg steht. */
    internal val liveStart: de.ayutv.player.dna.engine.LiveStart? get() = engine?.liveStart
    var positionMs by mutableLongStateOf(0L); private set
    var durationMs by mutableLongStateOf(0L); private set
    var volume by mutableStateOf(100); private set
    /** Untertitel- und Tonspuren (Kennung, Name). */
    var audioTracks by mutableStateOf<List<Pair<Int, String>>>(emptyList()); private set
    var subtitleTracks by mutableStateOf<List<Pair<Int, String>>>(emptyList()); private set
    /** Gewählte Spuren (−1 = keine). */
    var audioTrack by mutableStateOf(-1); private set
    var subtitleTrack by mutableStateOf(-1); private set
    /** Gerade fällige Untertitel (Text) bzw. Bild-Untertitel (PGS, DVB). */
    var subtitleText by mutableStateOf<String?>(null); private set
    var subtitleImages by mutableStateOf<List<SubtitleImage>>(emptyList()); private set

    /** Was der laufende Sender im Strom über sich sagt (SAT-Sender): Name, laufende und nächste Sendung. */
    var streamService by mutableStateOf<StreamService?>(null); private set
    var streamNow by mutableStateOf<StreamEvent?>(null); private set
    var streamNext by mutableStateOf<StreamEvent?>(null); private set

    /** Früher: VLC kannte eine Einstellung nicht. Die DNA Engine kennt alle – immer null. */
    var optionsProblem by mutableStateOf<String?>(null); private set

    /** Früher Direktausgabe über VLC; die DNA Engine zeichnet immer über die Oberfläche (GPU-Shader). */
    @Volatile var directMode = "AUTO"
    @Volatile var expectUhd = false
    val isDirect: Boolean get() = false
    fun coverDirect(@Suppress("UNUSED_PARAMETER") covered: Boolean) = Unit
    fun osd(@Suppress("UNUSED_PARAMETER") text: String) = Unit

    /** Sprechpausen aus dem Ton (nur, solange [tapAudio] an ist). */
    val speech = SpeechActivity(detector = de.ayutv.player.SpeechNet::create)
    /** Ton für die Auswertung mitlesen (gilt ab dem nächsten [play]; der Ton läuft dabei unverändert). */
    var tapAudio = false

    /** Version der Engine (für Starttest und Fehlerbericht). */
    val engineVersion: String = runCatching { org.bytedeco.ffmpeg.global.avcodec.avcodec_version().let { "DNA Engine (FFmpeg ${it shr 16}.${(it shr 8) and 0xFF}.${it and 0xFF})" } }.getOrNull() ?: "DNA Engine"
    /** Gezeigte Bilder (für den Selbsttest). */
    val framesRendered = java.util.concurrent.atomic.AtomicLong()
    /** Zeitpunkt des letzten gezeigten Bildes (Watchdog: steht das Bild?). */
    @Volatile var lastFrameAt = 0L; private set
    @Volatile private var startedAt = 0L
    var startupMs by mutableLongStateOf(0L); private set
    /** Der Stream hat ein Bild (Radiosender nicht). */
    var hasVideo by mutableStateOf(true); private set
    /** Pausiert vom Nutzer (nicht: puffert). */
    var paused by mutableStateOf(false); private set
    /** Puffer für Netz-Streams in ms (Einstellungen: Schnell, Ausgewogen, Stabil). */
    var networkCacheMs = NETWORK_CACHE_MS

    /** Wird am Ende eines Films aufgerufen. */
    var onFinished: (() -> Unit)? = null

    private var engineTracks: List<Track> = emptyList()
    private var textTracksNow: List<Track> = emptyList()
    @Volatile private var externalCues: List<Triple<Long, Long, String>> = emptyList()
    private var lastUrl: String? = null
    @Volatile private var subtitleDelayUs = 0L
    @Volatile private var speechRestart = true
    /**
     * Zählt jeden Start und jedes Anhalten. Meldungen der Engine gehen erst über die Warteschlange der Oberfläche: Eine
     * noch wartende des vorigen Streams („Ende“, „Fehler“, seine Tonspuren) gilt dem neuen nicht.
     */
    @Volatile private var session = 0

    private val engine: DesktopEngine? = runCatching { DesktopEngine(de.ayutv.desktop.data.Network.http.let { if (aside) de.ayutv.data.net.ProviderTls.aside(it) else it }, Output(), alone = alone) }
        .onFailure { error = "DNA Engine startet nicht: ${it.message}" }.getOrNull()
    internal val delay = PictureDelay().also { d ->
        engine?.pictureDelayUs = { d.leadUs(it) }
        engine?.meanDelayUs = { d.us }
        engine?.reportsPicture = { gpuVideo && windowOpen() }
        engine?.shownArea = { shownArea }
    }

    /** Ist ein Fenster da, das gezeichnet wird? */
    private fun windowOpen() = java.awt.Window.getWindows().any { it.isShowing && ((it as? java.awt.Frame)?.extendedState ?: 0) and java.awt.Frame.ICONIFIED == 0 }

    val available: Boolean get() = engine != null
    /** Nur für Messungen, siehe [DesktopEngine.steps]. */
    internal var steps: ((what: String, timeUs: Long) -> Unit)?
        get() = engine?.steps
        set(value) { engine?.steps = value }

    private var ticks = 0
    /** Läuft bis [release]: Sonst hielte er jeden Player fest, auch die der Vorschau und der Multiview-Felder. */
    private val ticker = javax.swing.Timer(100) { tick() }.apply { isRepeats = true }

    init {
        reconfigure(initialOptions)
        // Position, Untertitel und Ende 10× je Sekunde in die Oberfläche.
        ticker.start()
    }

    private fun tick() {
        val e = engine ?: return
        if (playing && ticks++ % 20 == 0) askScreen()
        if (playing || paused) {
            positionMs = e.positionUs / 1000
            durationMs = if (e.durationUs > 0) e.durationUs / 1000 else durationMs
        }
        updateSubtitle(e.positionUs)
    }

    /** Wie schnell und wann wechselt der Bildschirm das Bild? Windows danach zu fragen dauert manchmal länger, als ein Bild steht: nicht auf dem Thread, der zeichnet. */
    private fun askScreen() {
        kotlin.concurrent.thread(name = "bildrate", isDaemon = true) {
            delay.rate = DisplayRate.current()
            val short = way
            short?.rate = delay.rate
            // Nennt Windows den Bildwechsel dieses Bildschirms, zielt jedes Bild auf den passenden.
            delay.beat = if (short?.onMainScreen == true) ScreenClock::beat else ({ null })
        }
    }

    private fun updateSubtitle(positionUs: Long) {
        val e = engine ?: return
        val at = positionUs - subtitleDelayUs
        when {
            subtitleTrack == EXTERNAL -> {
                val ms = at / 1000
                val cue = externalCues.lastOrNull { it.first <= ms }?.takeIf { ms < it.second }
                present(cue?.third, emptyList(), cue?.third, cue?.first ?: 0, ms)
            }
            subtitleTrack >= 0 -> {
                val entry = e.subtitles.at(subtitleTrack, at)
                present(entry?.text, entry?.images.orEmpty(), if (translation == null) null else entry?.key, (entry?.startUs ?: 0) / 1000, at / 1000)
            }
            else -> present(null, emptyList(), null, 0, 0)
        }
    }

    /** Einblendung zeigen; läuft eine Übersetzung, deren Text statt der Vorlage ([key]: ihr Inhalt). */
    private fun present(original: String?, originalImages: List<de.ayutv.player.dna.engine.SubtitleImage>, key: String?, startMs: Long, atMs: Long) {
        var text = original
        var images = originalImages
        if (key != null) when (val shown = translation?.shown(key, startMs, atMs)) {
            is LiveTranslation.Shown.Text -> { text = shown.text; images = emptyList() }
            LiveTranslation.Shown.Wait -> { text = null; images = emptyList() }
            LiveTranslation.Shown.Original, null -> {}
        }
        if (subtitleText != text) subtitleText = text
        if (images.isEmpty()) { if (subtitleImages.isNotEmpty()) subtitleImages = emptyList() } else if (subtitleImages !== images) subtitleImages = images
    }

    /** Übersetzung der gewählten Untertitel (null = Vorlage zeigen). */
    var translation: LiveTranslation? = null
        set(value) {
            field = value
            updateSubtitle(engine?.positionUs ?: 0)
        }

    /** Stelle in den Untertiteln (mit ihrer Verschiebung), ms. */
    val subtitlePositionMs: Long get() = ((engine?.positionUs ?: 0) - subtitleDelayUs) / 1000

    /** Vorlage zum Übersetzen aus der Spur [trackId] ([EXTERNAL] = geladene Datei): was ab [fromMs] noch zu sehen ist. */
    fun cues(trackId: Int, fromMs: Long, max: Int): List<SourceCue> {
        if (trackId == EXTERNAL) {
            val all = externalCues
            val first = all.binarySearchBy(fromMs) { it.first }.let { if (it >= 0) it else (-it - 2).coerceAtLeast(0) }
            return all.subList(first.coerceAtMost(all.size), minOf(all.size, first + max)).map { (start, end, text) -> SourceCue(start, end, text, text) }
        }
        return engine?.subtitles?.from(trackId, fromMs * 1000, max).orEmpty().map { e ->
            SourceCue(e.startUs / 1000, e.endUs.takeIf { it != Long.MAX_VALUE }?.div(1000), e.key, e.text, e.images)
        }
    }

    /**
     * Welche Spur sich am besten nach [language] übersetzen lässt: vollständige vor denen, die nur einzelne Stellen zeigen, Englisch
     * zuerst, Text vor Bildern, ohne Beschreibungen für Hörgeschädigte. null = keine (oder nur welche in [language]).
     */
    fun translationSource(language: String): Track? = bestSource(textTracksNow, language)

    private inner class Output : DesktopEngine.Output {
        override fun onPrepared(durationMs: Long, seekable: Boolean, live: Boolean) = event { this@VideoPlayer.durationMs = durationMs }

        override fun onTracks(video: Track?, audio: List<Track>, text: List<Track>, selectedAudio: Track?) = event {
            engineTracks = audio
            textTracksNow = text
            hasVideo = video != null
            audioTracks = audio.map { it.id to trackName(it) }
            audioTrack = selectedAudio?.id ?: -1
            subtitleTracks = text.map { it.id to trackName(it) } + (if (externalCues.isNotEmpty()) listOf(EXTERNAL to "Datei") else emptyList())
        }

        override fun onStreamService(service: StreamService) = event {
            if (!PLACEHOLDER_SERVICE.matches(service.name.trim())) streamService = service
        }

        override fun onStreamEvent(event: StreamEvent) = event { if (event.present) streamNow = event else streamNext = event }

        override fun onFrame(frame: DesktopEngine.Frame) {
            delay.handed(frame.yuv)
            val old = yuv.getAndSet(frame.yuv)
            val short = way
            if (volume > 0 && !muted) short?.coming()
            framesRendered.incrementAndGet()
            val now = System.currentTimeMillis()
            lastFrameAt = now
            val of = session
            ui {
                steps?.invoke("Oberfläche", frame.timeUs)
                if (old != null) retire(old)
                short?.arrived()
                if (of != session) return@ui
                frameTick++
                if (!hasFrame) hasFrame = true
                if (short != null && short === way && delay.wanted()) delay.handedAt(frame.yuv)?.let { from ->
                    short.now()
                    delay.given(from, frames = ScreenClock.composed())
                }
                if (startupMs == 0L && startedAt > 0) startupMs = (now - startedAt).coerceAtLeast(1)
                if (!playing && !paused) playing = true
                buffering = false
            }
        }

        override fun onBuffering(buffering: Boolean) = event {
            this@VideoPlayer.buffering = buffering
            if (!buffering) {
                playing = !paused
                error = null
            }
        }

        override fun onEnded() = event {
            playing = false
            onFinished?.invoke()
        }

        override fun onError(message: String) = event {
            // Sperrt „Nur verschlüsselt“ die Verbindung, sagt der Grund allein genug.
            val reason = de.ayutv.player.dna.engine.LiveStart.reasonOf(message)
            gaveUp = reason != null
            error = de.ayutv.data.net.ProviderTls.blocked(message) ?: reason ?: "Der Stream lässt sich nicht abspielen ($message)"
            playing = false
            de.ayutv.desktop.Log.warn("DNA Engine: $message")
        }

        override fun onInfo(text: String) = de.ayutv.desktop.Log.info("DNA Engine: $text")

        override fun onPcm(data: ByteArray, frames: Int, rate: Int, timeUs: Long) {
            if (!tapAudio) return
            pcmRate = rate
            pcmPositionMs = timeUs / 1000
            if (speechRestart) {
                speechRestart = false
                tap.restart()
            }
            tap.consume(data, frames)
        }
    }

    @Volatile private var pcmRate = AudioTap.RATE
    @Volatile private var pcmPositionMs = 0L
    private val tap = AudioTap(speech, { pcmPositionMs }, { pcmRate })

    private fun trackName(t: Track): String {
        val language = t.language?.let { de.ayutv.desktop.data.languageName(it) } ?: ""
        val label = t.label?.takeIf { it.isNotBlank() }
        val codec = t.codec.name.replace('_', ' ')
        return listOfNotNull(language.ifBlank { null }, label, codec.takeIf { t.codec.kind != de.ayutv.player.dna.engine.Kind.TEXT || label == null })
            .joinToString(" · ").ifBlank { "Spur ${t.id}" }
    }

    /**
     * Startet [url]. [live] sagt, ob es ein Sender ist; ohne Angabe entscheidet die Adresse. Das genügt nicht immer: Eine
     * Sendung aus dem Archiv endet auch auf „.ts“ – als Sender geöffnet ließ sie sich nicht spulen und fing am Ende von vorn an.
     */
    fun play(url: String, userAgent: String? = null, startMs: Long = 0, live: Boolean? = null) {
        val e = engine ?: return
        // Schon für das erste Bild: Danach richtet sich, wie es gemessen wird.
        askScreen()
        // Erst den vorigen Stream beenden: Danach kommt von ihm nichts Neues mehr.
        e.stop()
        session++
        clearFrames()
        if (tapAudio) {
            speech.clear()
            speechRestart = true
        }
        error = null
        gaveUp = false
        buffering = true
        paused = false
        playing = false
        hasVideo = true
        positionMs = startMs
        durationMs = 0
        startupMs = 0
        startedAt = System.currentTimeMillis()
        lastFrameAt = startedAt
        audioTracks = emptyList()
        subtitleTracks = emptyList()
        textTracksNow = emptyList()
        audioTrack = -1
        streamService = null
        streamNow = null
        streamNext = null
        // Derselbe Film/Sender noch einmal (neu verbunden nach einem Abbruch): Untertitel bleiben, wie sie waren.
        if (url != lastUrl) {
            subtitleTrack = -1
            externalCues = emptyList()
        }
        lastUrl = url
        subtitleText = null
        subtitleImages = emptyList()
        val asLive = !File(url).isFile && (live ?: isLiveUrl(url))
        e.config = DesktopEngine.Config(
            liveBufferUs = (networkCacheMs * 3_000L).coerceIn(4_000_000, 20_000_000),
            vodBufferUs = (networkCacheMs * 12_000L).coerceIn(20_000_000, 90_000_000),
            startBufferUs = (networkCacheMs * 500L).coerceIn(600_000, 3_000_000),
            layout = videoLayout,
        )
        e.hdrMode = hdrMode
        e.setPaused(false)
        val path = if (File(url).isFile) File(url).absolutePath else url
        e.open(path, userAgent, asLive, startMs * 1000)
    }

    /** Live-Sender (kein Film): Xtream „/live/“, „.m3u8“/„.ts“ ohne Filmordner, Adressen ohne Dateiendung. */
    private fun isLiveUrl(url: String): Boolean {
        val path = url.substringBefore('?').lowercase()
        if ("/movie/" in path || "/series/" in path) return false
        val ext = path.substringAfterLast('/').substringAfterLast('.', "")
        return ext !in setOf("mkv", "mp4", "m4v", "mov", "avi", "webm", "wmv", "flv", "mpg", "mpeg")
    }

    /** Technische Angaben zum laufenden Stream (für die Stream-Info, Taste ▶ bzw. Info). */
    fun streamInfo(): StreamInfo? {
        val e = engine ?: return null
        val frame = yuv.get()
        val v = e.videoTrack
        val a = e.audioTrack
        return StreamInfo(
            width = frame?.width ?: v?.width ?: 0,
            height = frame?.height ?: v?.height ?: 0,
            fps = e.frameRate,
            videoCodec = listOfNotNull(v?.codec?.name, e.decoderName.ifBlank { null }).joinToString(" · "),
            audioCodec = listOfNotNull(a?.codec?.name, e.audioDecoderName.ifBlank { null }).joinToString(" · "),
            audioChannels = a?.channels ?: 0,
            inputKbps = e.inputKbps,
            demuxKbps = e.inputKbps,
            displayed = e.renderedFrames.toInt(),
            lost = e.droppedFrames.toInt(),
            corrupted = 0,
            startupMs = startupMs,
            cacheMs = networkCacheMs,
            output = "DNA Engine · " + (if (e.hardwareDecoding) "Hardware-Dekodierung (D3D11VA)" else "Dekodierung auf dem Prozessor") +
                (if (e.deinterlacing) " · Halbbilder entflochten" else "") + " · Grafikkarte (" + when (e.layout) {
                    YuvVideo.Layout.I420 -> "I420"
                    YuvVideo.Layout.NV12 -> "NV12"
                    YuvVideo.Layout.P010 -> "P010, 10 Bit"
                    YuvVideo.Layout.I010 -> "I010, 10 Bit"
                } + ")" + if (e.dolbyVision) ", Dolby Vision Profil 5 umgerechnet" else when (e.transfer) {
                    YuvVideo.Transfer.PQ -> ", HDR10 angepasst"
                    YuvVideo.Transfer.HLG -> ", HLG angepasst"
                    YuvVideo.Transfer.SDR -> ""
                },
        )
    }

    fun togglePause() = if (paused) resume() else pause()

    fun pause() {
        val e = engine ?: return
        e.setPaused(true)
        paused = true
        playing = false
    }

    fun resume() {
        val e = engine ?: return
        e.setPaused(false)
        paused = false
        playing = true
        // Sonst hält der Watchdog die Pause für ein stehendes Bild und verbindet neu.
        lastFrameAt = System.currentTimeMillis()
    }

    fun seekBy(deltaMs: Long) {
        val e = engine ?: return
        // Länge unbekannt: früher sprang der Film dann an den Anfang.
        val end = if (durationMs > 0) maxOf(0, durationMs - 1_000) else Long.MAX_VALUE
        seekTo((e.positionUs / 1000 + deltaMs).coerceIn(0, end))
    }

    /** Lässt sich der laufende Film spulen? */
    val seekable: Boolean get() = engine?.seekable == true

    fun seekTo(ms: Long) {
        val e = engine ?: return
        if (!e.seekable) return
        speechRestart = true
        positionMs = ms
        lastFrameAt = System.currentTimeMillis()
        e.seekTo(ms.coerceAtLeast(0) * 1000)
    }

    fun changeVolume(delta: Int) {
        volume = (volume + delta).coerceIn(0, 150)
        engine?.volume = volume / 100f
    }

    fun toggleMute() {
        muted = !muted
    }

    /** Stumm (Multiview: nur ein Feld hat Ton; Mini-Vorschau). Gilt sofort und für jeden weiteren Start. */
    @Volatile var muted = false
        set(value) {
            field = value
            engine?.muted = value
        }

    fun selectAudio(id: Int) {
        val e = engine ?: return
        val track = engineTracks.firstOrNull { it.id == id } ?: return
        speechRestart = true
        e.selectAudio(track)
        audioTrack = id
    }

    /** Kennung der Untertitelspur in [language] (de, en …), sonst null. */
    fun subtitleIn(language: String): Int? = pickSubtitle(textTracksNow, language)?.id

    fun selectSubtitle(id: Int) {
        subtitleTrack = id
        updateSubtitle(engine?.positionUs ?: 0)
    }

    /**
     * Klang-Einstellungen ([PlayerOptions.engine]): gelten sofort, ein Neustart ist nie nötig (anders als früher mit VLC).
     */
    fun reconfigure(extra: List<String>): Boolean {
        engine?.compressor = "compressor" in extra
        engine?.normalize = "normvol" in extra
        engine?.smoothHalfFrames = "halfframes" !in extra
        return false
    }

    /** Ton-Versatz in ms (positiv = Ton später); gilt sofort. */
    var audioDelayMs = 0L
        set(value) {
            field = value
            engine?.audioDelayMs = value
        }

    /** Klangregelung (dB je Band, 10 Bänder 60 Hz … 16 kHz); null = aus. Gilt sofort. */
    var equalizerBands: List<Float>? = null
        set(value) {
            field = value
            engine?.equalizer = value?.toFloatArray()
        }

    /** Einblendungen der Untertitelspuren des laufenden Films, siehe [DesktopEngine.textIndexes]. */
    val textIndexes: List<de.ayutv.player.dna.engine.TextIndex> get() = engine?.textIndexes.orEmpty()

    /** Externe Untertitel-Datei (SRT) einblenden. */
    fun addSubtitles(text: String) {
        val cues = runCatching { de.ayutv.data.parse.Srt.parse(text) }.getOrDefault(emptyList())
        externalCues = cues.mapNotNull { c ->
            val start = srtMs(c.start) ?: return@mapNotNull null
            val end = srtMs(c.end) ?: return@mapNotNull null
            Triple(start, end, de.ayutv.data.parse.Srt.plainText(c.text))
        }.sortedBy { it.first }
        if (subtitleTracks.none { it.first == EXTERNAL }) subtitleTracks = subtitleTracks + (EXTERNAL to "Datei")
        subtitleTrack = EXTERNAL
    }

    private fun srtMs(t: String): Long? {
        val m = Regex("""(\d+):(\d+):(\d+)[,.](\d+)""").find(t) ?: return null
        val (h, min, s, ms) = m.destructured
        return h.toLong() * 3_600_000 + min.toLong() * 60_000 + s.toLong() * 1_000 + ms.padEnd(3, '0').take(3).toLong()
    }

    /** Untertitel verschieben (ms, positiv = später). */
    fun subtitleDelay(ms: Long) {
        subtitleDelayUs = ms * 1000
    }

    /** Aufgeben (Watchdog): anhalten und [message] zeigen. */
    fun stopWithError(message: String) {
        engine?.stop()
        session++
        playing = false
        buffering = false
        error = message
    }

    fun stop() {
        engine?.stop()
        session++
        lastUrl = null
        clearFrames()
        playing = false
    }

    fun release() {
        ticker.stop()
        engine?.release()
        session++
        clearFrames()
    }

    // ---------------------------------------------------------------- Bilder

    /** Schneller Weg (YUV + Shader auf der Grafikkarte). */
    val gpuVideo: Boolean = YuvVideo.available
    private val yuv = java.util.concurrent.atomic.AtomicReference<YuvFrame?>(null)
    fun currentFrame(): YuvFrame? = yuv.get()
    /** Zeichnet der Prozessor: so groß ist das Bild zu sehen, und so groß macht es die Engine schon fertig. null = das macht die Grafikkarte. */
    @Volatile private var shownArea: ShownArea? = null
    /** Nur Oberflächen-Thread; null = noch nicht bekannt. */
    private var drawnByProcessor: Boolean? = null
    private var asked = 0

    /** Die Oberfläche zeichnet das Bild jetzt in [window], in [width] × [height]. */
    fun shownIn(window: java.awt.Window?, width: Int, height: Int, fit: Int) {
        if (drawnByProcessor == null && window != null) drawnByProcessor = DrawnByProcessor.at(window)?.also {
            if (it) de.ayutv.desktop.Log.info("Ohne Grafikkarte: Die App rechnet die Bilder selbst fertig")
        }
        // Ein ganz neues Fenster hat noch nichts gezeichnet, dann weiß es auch nicht, womit. Gleich noch einmal fragen, damit es vor dem ersten Bild feststeht.
        if (drawnByProcessor == null && window != null && asked++ < MOST_ASKED) ui { frameTick++ }
        if (drawnByProcessor == true) shownArea.let { if (it?.width != width || it.height != height || it.fit != fit) shownArea = ShownArea(width, height, fit) }
    }
    /** Das Bild zieht in ein anderes Fenster um. */
    fun moved() {
        drawnByProcessor = null
        asked = 0
        shownArea = null
    }
    /** Die Oberfläche hat [frame] gezeichnet. */
    fun drawn(frame: YuvFrame) {
        delay.drawn(frame)
        val e = engine ?: return
        if (!e.awaitsPicture || frame !== currentFrame()) return
        if (drawnOnce !== frame) {
            // Bei Windows ist es damit noch nicht: Beim ersten übersetzt es erst das Programm für die Grafikkarte. Noch einmal gezeichnet wird aber erst,
            // wenn es angekommen ist.
            drawnOnce = frame
            ui { frameTick++ }
        } else if (!measuring) {
            measuring = true
            ui { measureWay { measuring = false; drawnOnce = null; e.pictureSeen() } }
        }
    }

    // Nur Oberflächen-Thread.
    private var drawnOnce: YuvFrame? = null
    private var measuring = false

    /**
     * Wie lange braucht ein Bild bis zu Windows? Gemessen am stehenden ersten, bevor der Ton läuft: Sonst kämen die nächsten nach ihrem Ton.
     */
    private fun measureWay(done: () -> Unit) {
        val short = way
        if (short == null || delay.measured) return done()
        val still = delay.Still()
        val timer = javax.swing.Timer(still.gapMs, null).apply { isRepeats = false }
        timer.addActionListener {
            if (short === way && engine?.awaitsPicture == true) {
                val from = System.nanoTime()
                short.now()
                if (!still.add((System.nanoTime() - from) / 1000)) {
                    // Der Abstand zählt ab hier, nicht ab dem Anfang dieses Zeichnens.
                    timer.initialDelay = still.gapMs
                    timer.start()
                    return@addActionListener
                }
            }
            done()
        }
        timer.start()
    }
    /** Der kurze Weg ins Fenster, solange es dieses Video zeigt. */
    @Volatile internal var way: ShortWay? = null
    /** So viel früher gibt die Engine die Bilder ab, damit sie zu ihrem Ton auf dem Bildschirm sind (µs). */
    val pictureDelayUs: Long get() = delay.us
    /** Zählt jedes neue Bild (die Oberfläche zeichnet dann neu, ohne alles neu aufzubauen). */
    var frameTick by mutableLongStateOf(0L); private set
    /** Es gibt ein Bild. */
    var hasFrame by mutableStateOf(false); private set

    /** Videoweg: AUTO = wie dekodiert (NV12 bei Hardware, P010 bei 10 Bit), I420/NV12/P010 fest. Gilt ab dem nächsten [play]. */
    @Volatile var videoLayout = "AUTO"
    val layout: YuvVideo.Layout get() = engine?.layout ?: YuvVideo.Layout.I420
    val transfer: YuvVideo.Transfer get() = engine?.transfer ?: YuvVideo.Transfer.SDR
    /** Einstellung: AUTO (aus dem Stream), PQ, HLG, OFF. */
    @Volatile var hdrMode = "AUTO"
        set(value) {
            field = value
            engine?.hdrMode = value
        }

    /** Zuletzt ersetzte Bilder (nur auf dem Oberflächen-Thread angefasst). */
    private val retired = ArrayDeque<YuvFrame>()

    private fun retire(frame: YuvFrame) {
        retired.addLast(frame)
        while (retired.size > RETIRED_FRAMES) retired.removeFirst().close()
    }

    /** Bilder des vorigen Streams verwerfen (kein altes Standbild beim nächsten). */
    private fun clearFrames() {
        val old = yuv.getAndSet(null)
        ui {
            if (old != null) retire(old)
            while (retired.isNotEmpty()) retired.removeFirst().close()
        }
        frame = null
        hasFrame = false
    }

    private inline fun ui(crossinline block: () -> Unit) = SwingUtilities.invokeLater { block() }

    /** Meldung der Engine: nur, solange noch derselbe Stream läuft. */
    private inline fun event(crossinline block: () -> Unit) {
        val of = session
        ui { if (of == session) block() }
    }

    companion object {
        const val NETWORK_CACHE_MS = 2_500
        /** Ab dieser Bildhöhe gilt ein Stream als 4K. */
        const val UHD_HEIGHT = 1_600
        /** Kennung der geladenen Untertitel-Datei in [subtitleTracks]. */
        const val EXTERNAL = 1_000_000
        private const val RETIRED_FRAMES = 3
        private const val MOST_ASKED = 50

        /** Platzhalter mancher Umverpacker („Service01“, „FFmpeg“): sagt nichts über den Sender. */
        private val PLACEHOLDER_SERVICE = Regex("""(?i)(service\s*0*\d+|ffmpeg|mpeg ?ts|unknown|no ?name|-+)""")

        /** Siehe [translationSource]. */
        fun bestSource(tracks: List<Track>, language: String): Track? = tracks
            .filter { it.codec in DesktopSubtitles.READABLE && Languages.normalize(it.language) != Languages.normalize(language) }
            .minWithOrNull(
                compareBy<Track> { it.forced }
                    .thenBy { Languages.normalize(it.language) != "en" }
                    .thenBy { it.codec in DesktopSubtitles.IMAGES }
                    .thenBy { it.label?.contains("SDH", ignoreCase = true) == true },
            )

        /** Vollständige Untertitel in [language], die ohne Beschreibungen für Hörgeschädigte zuerst. */
        fun pickSubtitle(tracks: List<Track>, language: String): Track? {
            val codes = de.ayutv.desktop.data.languageCodes(language).split(',')
            return tracks.filter { !it.forced && it.language?.lowercase()?.substringBefore('-') in codes }
                .minByOrNull { if (it.label?.contains("SDH", ignoreCase = true) == true) 1 else 0 }
        }
    }
}

/** Stream-Info: was gerade läuft und wie gut. */
data class StreamInfo(
    val width: Int,
    val height: Int,
    val fps: Double,
    val videoCodec: String,
    val audioCodec: String,
    val audioChannels: Int,
    /** Gelesene Daten (Leitung) und Video-/Ton-Daten in kbit/s. */
    val inputKbps: Int,
    val demuxKbps: Int,
    val displayed: Int,
    val lost: Int,
    val corrupted: Int,
    val startupMs: Long,
    val cacheMs: Int,
    /** Videoweg und HDR („Grafikkarte, HDR10 angepasst“). */
    val output: String = "–",
) {
    val resolution: String get() = when {
        height >= 2000 -> "4K (${width}×$height)"
        height >= 1000 -> "Full HD (${width}×$height)"
        height >= 700 -> "HD (${width}×$height)"
        height > 0 -> "SD (${width}×$height)"
        else -> "–"
    }

    /** Zeilen für die Anzeige. */
    fun lines(): List<Pair<String, String>> = listOf(
        "Auflösung" to resolution,
        "Ausgabe" to output,
        "Bildrate" to if (fps > 0) "%.3f fps".format(java.util.Locale.GERMAN, fps).replace(",000", "") else "–",
        "Video" to videoCodec.ifBlank { "–" },
        "Ton" to (audioCodec.ifBlank { "–" } + if (audioChannels > 0) ", ${channelsLabel(audioChannels)}" else ""),
        "Empfangen" to if (inputKbps > 0) mbit(inputKbps) else "–",
        "Datenrate" to if (demuxKbps > 0) mbit(demuxKbps) else "–",
        "Bilder" to "$displayed gezeigt, $lost verworfen" + if (corrupted > 0) ", $corrupted beschädigt" else "",
        "Startzeit" to if (startupMs > 0) "%.2f s".format(java.util.Locale.GERMAN, startupMs / 1000.0) else "–",
        "Puffer" to "%.1f s".format(java.util.Locale.GERMAN, cacheMs / 1000.0),
    )

    private fun mbit(kbps: Int) = "%.1f Mbit/s".format(java.util.Locale.GERMAN, kbps / 1000.0)
    private fun channelsLabel(n: Int) = when (n) { 1 -> "Mono"; 2 -> "Stereo"; 6 -> "5.1"; 8 -> "7.1"; else -> "$n Kanäle" }
}

/** Pufferprofile wie auf dem Fire TV. */
enum class BufferProfile(val label: String, val cacheMs: Int, val hint: String) {
    FAST("Schnell", 1_200, "kurze Umschaltzeit, für gute Leitungen"),
    BALANCED("Ausgewogen", VideoPlayer.NETWORK_CACHE_MS, "Standard"),
    STABLE("Stabil (4K)", 6_000, "großer Puffer gegen Ruckeln bei 4K und schwankender Leitung"),
    ;

    companion object {
        fun of(name: String) = entries.firstOrNull { it.name == name } ?: BALANCED
    }
}
