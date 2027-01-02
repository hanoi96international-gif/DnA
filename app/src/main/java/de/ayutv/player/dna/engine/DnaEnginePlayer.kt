@file:OptIn(UnstableApi::class)

package de.ayutv.player.dna.engine

import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.TextureView
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import okhttp3.OkHttpClient
import java.util.TreeMap

/**
 * Der DNA Player auf der eigenen DNA Engine, hinter der gemeinsamen Player-Schnittstelle der App (Bildfläche,
 * Steuerung, Spuren, Untertitel-Anzeige bleiben, wie sie sind). Spielt Live-TV (TS, HLS) und Filme (MKV, MP4, TS, HLS)
 * mit Spulen, Tempo, Ton- und Untertitelspuren.
 */
class DnaEnginePlayer(
    http: OkHttpClient,
    private val userAgent: () -> String?,
    /**
     * Adresse, von der die Engine liest, und die fürs Neuverbinden bzw. „wieder Live“ (Zeitversatz: der Ringspeicher
     * auf dem Gerät; ohne: direkt der Anbieter, dann beides gleich).
     */
    private val resolve: (MediaItem) -> Pair<String, String>? = { item -> item.localConfiguration?.uri?.toString()?.let { it to it } },
    /** Die Engine liest nicht mehr (gestoppt, freigegeben): Zeitversatz-Speicher und Verbindung freigeben. */
    private val onStopped: () -> Unit = {},
    /** Live-Sender? (sonst Film/Folge: spulbar, mit Ende). */
    private val isLive: (MediaItem) -> Boolean = { true },
    config: DnaEngineCore.Config = DnaEngineCore.Config(),
    /** Ton-Bearbeitung (Sprach-Auswertung, Nachtmodus) im PCM-Weg. */
    processors: List<DnaEngineCore.PcmProcessor> = emptyList(),
    /** Ohne erstes Bild nach so langer Zeit gilt der Start als gescheitert (die App reagiert darauf). */
    private val firstFrameTimeoutMs: Long = 25_000,
) : SimpleBasePlayer(Looper.getMainLooper()) {
    private val main = Handler(Looper.getMainLooper())
    private var currentUrl: String? = null
    private var liveUrl: String? = null
    private var playWhenReady = false
    private var playbackState = Player.STATE_IDLE
    private var error: PlaybackException? = null
    private var item: MediaItem? = null
    /** Zählt die Einträge: Senderangaben aus dem Strom des vorigen Senders (noch unterwegs) fallen damit weg. */
    @Volatile private var itemUid = 0
    private var startPositionMs = 0L
    private var live = true
    private var durationUs = -1L
    private var seekable = false
    /** Länge und Spulbarkeit des Films stehen fest (seit dem letzten Öffnen). */
    private var prepared = false
    private var videoSize = VideoSize.UNKNOWN
    private var firstFrame = false
    private var shownFirstFrame = false
    private var volume = 1f
    private var speed = 1f
    private var trackParameters = TrackSelectionParameters.DEFAULT
    private var tracks = Tracks.EMPTY
    private var videoTrackNow: Track? = null
    private var audioTracks: List<Track> = emptyList()
    private var textTracks: List<Track> = emptyList()
    private var selectedAudio: Track? = null
    private var selectedText: Track? = null
    private var videoOutput: Any? = null
    private var holder: SurfaceHolder? = null
    private var texture: TextureView? = null
    private var textureSurface: Surface? = null
    private var released = false
    private var cues = CueGroup.EMPTY_TIME_ZERO

    /** Untertitel je Spur (Medienzeit µs → Einblendung), gefüllt beim Lesen. */
    private val textEntries = HashMap<Int, TreeMap<Long, SubtitleCues.Entry>>()
    private val textDecoders = HashMap<Int, SubtitleCues>()

    /** Was die Engine zuletzt meldete (Decoder, Neuverbinden …) – für Anzeige und Fehlerbericht. */
    var lastInfo: String = ""
        private set

    /** Ton-Proben der gewählten Spur beim Lesen (Format mit Decoder-Daten, Medienzeit, Bytes) – Ton-Auswertung nebenbei. */
    var audioSink: ((format: Format, timeUs: Long, data: ByteArray) -> Unit)? = null
        set(value) {
            field = value
            core.audioTap = if (value == null) null else { sample -> value(audioFormat(sample), sample.timeUs, sample.data) }
        }

    private var lastAudioKey: Any? = null
    private var lastAudioFormat: Format? = null

    /** Format einer Ton-Probe (für Decoder nebenbei): Spur plus Rahmen-Format (AAC: AudioSpecificConfig). */
    private fun audioFormat(sample: Sample): Format {
        val key = sample.track to sample.audio
        lastAudioFormat?.let { if (lastAudioKey == key) return it }
        val format = buildAudioFormat(sample)
        lastAudioKey = key
        lastAudioFormat = format
        return format
    }

    /** Der schon geladene Ton, im selben Format wie über [audioSink]. Der Zwischenspeicher von [audioFormat] gehört dem Lade-Thread. */
    fun bufferedAudio(): List<de.ayutv.player.AudioAhead.Loaded> {
        val formats = HashMap<Any, Format>()
        return core.bufferedAudio().map { s -> de.ayutv.player.AudioAhead.Loaded(formats.getOrPut(s.track to s.audio) { buildAudioFormat(s) }, s.timeUs, s.data) }
    }

    private fun buildAudioFormat(sample: Sample): Format {
        val a = sample.track
        val info = sample.audio
        val csd = if (a.codec == Codec.AAC_ADTS || a.codec == Codec.AAC_LATM) listOfNotNull(info?.config) else a.csd.ifEmpty { listOfNotNull(info?.config) }
        return Format.Builder().setId("$AUDIO_PREFIX${a.id}").setSampleMimeType(DnaEngineCore.mimeFor(a.codec, DnaEngineCore.mpegLayer(a.codec, sample.data)))
            .setSampleRate(info?.sampleRate?.takeIf { it > 0 } ?: a.sampleRate.takeIf { it > 0 } ?: 48_000)
            .setChannelCount(info?.channels?.takeIf { it > 0 } ?: a.channels.takeIf { it > 0 } ?: 2)
            .setInitializationData(csd).setLanguage(a.language).build()
    }

    /** Name des laufenden Ton-Decoders. */
    val audioDecoderName: String? get() = core.audioDecoderName
    /** Kanäle des laufenden Tons (0 = unbekannt). */
    val audioChannels: Int get() = core.audioChannels

    /** Vorrat ab der Wiedergabestelle – anders als der Player-Zustand von jedem Thread abfragbar. */
    val reserveMs: Long get() = core.reserveUs() / 1000

    /** Verbindung zum Anbieter abgerissen (die Engine verbindet selbst neu) – für Stream-Info und Fehlerbericht. */
    var onDrop: ((reason: String) -> Unit)? = null
    /** Hinweis der Engine für den Zuschauer (Text beginnt mit „⚠ “), etwa Dolby Vision, das dieses Gerät nicht zeigen kann. */
    var onNotice: ((text: String) -> Unit)? = null
    /** Der Anbieter schickte nach dem Neuverbinden lange nur schon Gesendetes (Quelle steht beim Anbieter). */
    var onReplay: ((text: String) -> Unit)? = null
    /** Senderangaben im Strom (DVB-SDT): Programmname, wie der Anbieter ihn mitschickt. */
    var onStreamService: ((service: StreamService) -> Unit)? = null
    /** Sendung laut Strom (DVB-EIT jetzt/danach) – zum Abgleich mit dem TV-Guide. */
    var onStreamEvent: ((event: StreamEvent) -> Unit)? = null

    /** Eingebettete Untertitel für die App (Übersetzung mit Vorlauf): Format der Spur, Zeit, Dauer, Einblendungen. */
    var textSink: ((format: Format, timeUs: Long, durationUs: Long, cues: List<Cue>) -> Unit)? = null
    /** Einblendungen einer eingebetteten Spur im ganzen Film, gleich beim Öffnen (siehe [TextIndex]). */
    var textIndexSink: ((format: Format, text: TextIndex) -> Unit)? = null

    private val core: DnaEngineCore = DnaEngineCore(http, object : DnaEngineCore.Listener {
        override fun onPrepared(durationUs: Long, seekable: Boolean, live: Boolean) = onMain {
            prepared = true
            this@DnaEnginePlayer.durationUs = durationUs
            this@DnaEnginePlayer.seekable = seekable
            this@DnaEnginePlayer.live = live
        }

        override fun onBuffering(buffering: Boolean) = onMain {
            if (playbackState != Player.STATE_IDLE && playbackState != Player.STATE_ENDED) {
                playbackState = if (buffering) Player.STATE_BUFFERING else Player.STATE_READY
            }
        }

        override fun onTracks(video: Track?, audio: List<Track>, text: List<Track>, selectedAudio: Track?) = onMain {
            videoTrackNow = video
            audioTracks = audio
            textTracks = text
            this@DnaEnginePlayer.selectedAudio = selectedAudio
            selectedText = chooseText()
            tracks = buildTracks()
        }

        override fun onVideoSize(width: Int, height: Int, pixelAspect: Float) = onMain {
            if (width > 0 && height > 0) {
                videoSize = VideoSize(width, height, pixelAspect)
                tracks = buildTracks()
            }
        }

        override fun onFirstFrame() = onMain {
            firstFrame = true
            shownFirstFrame = true
            main.removeCallbacks(firstFrameTimeout)
        }

        override fun onText(sample: Sample) = handleText(sample)

        override fun onTextIndex(texts: List<TextIndex>) {
            val token = streamToken
            main.post {
                if (released || token != streamToken) return@post
                for (text in texts) {
                    DnaLog.i("DnaEngine", "Untertitelspur ${text.track.id} (${text.track.language ?: "?"}): ${text.startsUs.size} Einblendungen laut Verzeichnis${if (text.sure) "" else " (erschlossen)"}")
                    textIndexSink?.invoke(textFormat(text.track), text)
                }
            }
        }

        override fun onEnded() = onMain {
            if (!live) playbackState = Player.STATE_ENDED
        }

        override fun onError(message: String, fatal: Boolean) = onMain {
            DnaLog.w("DnaEnginePlayer", (if (fatal) "Abbruch: " else "Fehler: ") + message)
            lastInfo = message
            if (fatal) fail(message)
        }

        override fun onInfo(text: String) = onMain {
            DnaLog.i("DnaEnginePlayer", text)
            lastInfo = text
            if (text.startsWith("Anbieter hat") || text.startsWith("Verbindung unterbrochen")) runCatching { onDrop?.invoke(text.substringBefore(" – verbinde neu")) }
            if (text.startsWith("⚠ ")) runCatching { onNotice?.invoke(text.removePrefix("⚠ ")) }
            if (text.startsWith("Anbieter wiederholte")) runCatching { onReplay?.invoke(text) }
        }

        override fun onStreamService(service: StreamService) {
            val uid = itemUid
            onMain { if (uid == itemUid) runCatching { onStreamService?.invoke(service) } }
        }

        override fun onStreamEvent(event: StreamEvent) {
            val uid = itemUid
            onMain { if (uid == itemUid) runCatching { onStreamEvent?.invoke(event) } }
        }
    }, config).also { it.pcmProcessors.addAll(processors) }

    init {
        DnaLog.sink = { tag, text -> de.ayutv.Log.i(tag, text) }
        SupplyTrace.cpuMs = android.os.Process::getElapsedCpuTime
        // Jeder Player hier gehört zu einem Bild auf dem Schirm, und das Öffnen beginnt, bevor die Seite steht.
        core.surfaceDue = true
    }

    private var audioOnlyNoted = false
    private val firstFrameTimeout = object : Runnable {
        override fun run() {
            if (shownFirstFrame || item == null || playbackState == Player.STATE_IDLE || videoTrackNow == null) return
            // Film, der mit Ton beginnt (das Bild setzt erst später ein): läuft, also weiter zusehen statt abbrechen.
            if (!live && core.waitingForVideoData) {
                if (!audioOnlyNoted) {
                    audioOnlyNoted = true
                    DnaLog.i("DnaEnginePlayer", "Film liefert bisher nur Ton: ${core.noPictureReason()}")
                    onNotice?.invoke("Dieser Film liefert bisher nur Ton – das Bild folgt, sobald es in der Datei kommt")
                }
                main.postDelayed(this, FIRST_FRAME_RECHECK_MS)
                return
            }
            // Der Grund zuerst: Die App kürzt den Text im Bericht. Bisher stand dort nur „kein Bild nach 25 s“.
            fail("DNA Engine: kein Bild nach ${firstFrameTimeoutMs / 1000} s: ${core.noPictureReason()}" +
                lastInfo.takeIf { it.isNotEmpty() }?.let { " ($it)" }.orEmpty())
        }
    }

    /** Untertitel und Ende: alle 100 ms nachsehen. */
    private val ticker = object : Runnable {
        override fun run() {
            if (released) return
            if (item != null && playbackState != Player.STATE_IDLE) {
                core.checkEnded()
                val newCues = currentCuesAt(core.positionUs)
                if (newCues.cues != cues.cues) {
                    cues = newCues
                    invalidateState()
                }
            }
            main.postDelayed(this, 100)
        }
    }

    private val surfaceCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(h: SurfaceHolder) = core.setSurface(h.surface)
        override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
        override fun surfaceDestroyed(h: SurfaceHolder) = core.detachSurface()
    }

    /** Engine-Name für Anzeige und Fehlerbericht. */
    val engineName: String get() = "DNA Engine"

    val droppedFrames: Int get() = core.droppedFrames
    val renderedFrames: Int get() = core.renderedFrames
    val decodedFrames: Int get() = core.decodedFrames
    /** Medienzeit (ms) des zuletzt gezeigten Bildes, -1 = seit dem Start oder Spulen noch keins. */
    val shownMs: Long get() = core.shownUs.let { if (it == Long.MIN_VALUE) -1L else it / 1_000 }
    val decoderSpeedPercent: Int get() = core.decoderSpeedPercent
    val displaySpeedPercent: Int get() = core.displaySpeedPercent
    /** Bildrate des Stroms aus den Zeitstempeln (0 = noch unbekannt). */
    val streamFrameRate: Float get() = core.streamFrameRate
    /** Film mit 24 Bildern/s an 50 Hz: Tempo, mit dem er läuft (1 = unverändert), siehe [FilmPace]. */
    val displayPace: Float get() = core.displayPace
    /** Zustand der Engine für Protokoll und Tests (Vorrat, Uhr, Ton). */
    fun engineState(): String = core.stateLine()
    /** Warum Bilder verworfen wurden (seit dem Start des Stroms), für das Wiedergabe-Protokoll; leer = keine. */
    fun dropDetail(): String = core.dropDetail()
    /** Messwerte des Tonwegs (Rundgang): spielt die Tonausgabe in Echtzeit, liefert die Engine genug Ton? */
    fun audioStats(): AudioStats? = core.audioStats()
    /** Laufender Bild-Decoder (Anzeige, Fehlerbericht). */
    val videoDecoderName: String? get() = core.videoDecoderName
    /** Bildfläche, in die das Bild geht (für die Bild-Probe des Players); null bei TextureView oder fremder Fläche. */
    val videoSurfaceView: SurfaceView? get() = videoOutput as? SurfaceView
    /** Bild-Decoder im laufenden Strom frisch anlegen (ab dem nächsten Schlüsselbild). */
    fun restartVideo(reason: String) = core.restartVideo(reason)
    /** Siehe [DnaEngineCore.checkDecoderStuck]. */
    fun checkDecoderStuck(): Boolean = core.checkDecoderStuck()
    /** Neue Bildfläche anlegen: Ein hängender Decoder gibt die alte nicht mehr her, und in eine Fläche kann nur einer schreiben. */
    fun renewSurface() {
        val view = videoSurfaceView ?: return
        view.visibility = android.view.View.GONE
        view.post { view.visibility = android.view.View.VISIBLE }
    }
    /** Für diesen Strom selbst dekodieren, weil der Decoder des Geräts nichts Brauchbares liefert; false = geht hier nicht (4K). */
    fun switchToSoftwareVideo(reason: String): Boolean = core.switchToSoftwareVideo(reason)
    /** Ton geht an Receiver/Soundbar (nicht im Gerät dekodiert). */
    val audioPassthrough: Boolean get() = core.passthrough

    /** Filme: vorübergehend weiter vorausladen (µs, 0 = normal), etwa für die Untertitel-Ausrichtung am Ton. */
    var extraReadAheadUs: Long
        get() = core.extraReadAheadUs
        set(value) { core.extraReadAheadUs = value }

    /**
     * Zählt mit jedem neuen Strom und jedem Halt weiter. Rückrufe der Engine kommen über den Hauptthread und damit verspätet:
     * Ein Fehler, „erstes Bild“ oder „Ende“ des vorigen Senders traf nach schnellem Umschalten sonst den neuen.
     */
    @Volatile private var streamToken = 0

    private fun onMain(block: () -> Unit) {
        val token = streamToken
        main.post {
            if (released || token != streamToken) return@post
            block()
            invalidateState()
        }
    }

    /** Siehe [DnaReader.liveStart]. */
    internal val liveStart: LiveStart? get() = core.liveStart

    /** Der Zeitversatz bekommt vom Anbieter nichts ([StreamStop], [LiveStart]). Die Engine merkt das nicht: Sie liest ihn, und dort wartet sie nur auf Daten. */
    fun sourceStopped(reason: String) {
        if (released || playbackState != Player.STATE_BUFFERING) return
        DnaLog.w("DnaEnginePlayer", "Abbruch: $reason")
        fail(LiveStart.report(reason))
    }

    private fun fail(message: String) {
        // Fehlerart wie bei Media3, damit die App die passenden Ausweichwege nimmt (andere Fassung, neuer Versuch …).
        val http = Regex("HTTP (\\d{3})").find(message)?.groupValues?.get(1)?.toIntOrNull()
        val code = when {
            http != null -> PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
            message.contains("nicht erreichbar") || message.contains("Verbindung") -> PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
            message.contains("Kein Bild-Decoder") || message.contains("scheitern an") -> PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED
            message.contains("lässt sich nicht lesen") || message.contains("HLS nicht abspielbar") -> PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED
            message.contains("kein Bild nach") -> PlaybackException.ERROR_CODE_IO_UNSPECIFIED
            else -> PlaybackException.ERROR_CODE_DECODING_FAILED
        }
        error = PlaybackException(message, null, code)
        rememberPosition()
        playbackState = Player.STATE_IDLE
        streamToken++
        core.stop()
        invalidateState()
    }

    // ---------------------------------------------------------------- Untertitel

    private fun handleText(sample: Sample) {
        val track = sample.track
        val decoder = synchronized(textDecoders) { textDecoders.getOrPut(track.id) { SubtitleCues(track) } }
        val entry = runCatching { decoder.decode(sample) }.getOrNull() ?: return
        val token = streamToken
        main.post {
            if (released || token != streamToken) return@post
            val map = textEntries.getOrPut(track.id) { TreeMap() }
            // Bild-Untertitel ohne Dauer: die vorige endet hier.
            map.floorEntry(entry.startUs - 1)?.value?.let { previous -> if (previous.endUs == Long.MAX_VALUE) previous.endUs = entry.startUs }
            if (entry.cues.isEmpty()) {
                map.floorEntry(entry.startUs)?.value?.let { if (it.endUs > entry.startUs) it.endUs = entry.startUs }
            } else {
                map[entry.startUs] = entry
                // Kam die Probe außer der Reihe (nach dem Spulen liest der Player Stellen erneut, deren spätere Einblendungen
                // schon da sind): Ohne eigenes Ende endet sie an der nächsten. Sonst stand sie bis zu 30 s weiter und die
                // folgenden Bild-Untertitel lagen übereinander (Kurzbericht 22.11., Harry Potter: zwei Zeilen ineinander).
                if (entry.endUs == Long.MAX_VALUE) map.higherKey(entry.startUs)?.let { entry.endUs = it }
            }
            // Begrenzt halten (lange Filme).
            while (map.size > 4000) map.pollFirstEntry()
            val format = textFormat(track)
            textSink?.let { sink ->
                val duration = if (entry.endUs == Long.MAX_VALUE) 0 else entry.endUs - entry.startUs
                runCatching { sink(format, entry.startUs, duration, entry.cues) }
            }
        }
    }

    private fun currentCuesAt(positionUs: Long): CueGroup {
        val track = selectedText ?: return CueGroup.EMPTY_TIME_ZERO
        val map = textEntries[track.id] ?: return CueGroup.EMPTY_TIME_ZERO
        val active = ArrayList<Cue>()
        // Überlappende Einblendungen (zwei Zeilen gleichzeitig) mitnehmen.
        for (e in map.headMap(positionUs, true).descendingMap().values) {
            if (e.startUs < positionUs - 30_000_000) break
            if (positionUs < e.endUs) active.addAll(0, e.cues)
        }
        return when {
            active.isEmpty() -> CueGroup.EMPTY_TIME_ZERO
            // Dieselben Zeilen wie beim letzten Nachsehen (fast immer): nichts neu anlegen, das läuft zehnmal je Sekunde.
            active == cues.cues -> cues
            else -> CueGroup(active, positionUs)
        }
    }

    /** Untertitelspur: ausdrücklich gewählt, sonst bevorzugte Sprache, sonst eine erzwungene (Fremdsprachen-Teile). */
    private fun chooseText(): Track? {
        if (trackParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)) return null
        trackParameters.overrides.keys.firstOrNull { it.id.startsWith(TEXT_PREFIX) }?.let { group ->
            val id = group.id.removePrefix(TEXT_PREFIX).toIntOrNull()
            return textTracks.firstOrNull { it.id == id }
        }
        val wanted = trackParameters.preferredTextLanguages
        for (language in wanted) textTracks.firstOrNull { DnaEngineCore.sameLanguage(it.language, language) && !it.forced }?.let { return it }
        return textTracks.firstOrNull { it.forced && (selectedAudio == null || DnaEngineCore.sameLanguage(it.language, selectedAudio?.language)) }
    }

    // ---------------------------------------------------------------- Zustand

    /** Stelle im zuletzt gemeldeten Zustand (siehe [ReportedPosition]). */
    private var position = ReportedPosition { core.positionUs / 1000 }

    override fun getState(): State {
        val builder = State.Builder()
            .setAvailableCommands(COMMANDS)
            .setPlayWhenReady(playWhenReady, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackState(if (item == null) Player.STATE_IDLE else playbackState)
            .setPlayerError(error)
            .setVolume(volume)
            .setPlaybackParameters(PlaybackParameters(speed))
            .setTrackSelectionParameters(trackParameters)
            .setVideoSize(videoSize)
            .setCurrentCues(cues)
            .setNewlyRenderedFirstFrame(firstFrame.also { firstFrame = false })
        val current = item
        val at = position
        if (current != null) {
            builder.setPlaylist(
                listOf(
                    MediaItemData.Builder(itemUid).setMediaItem(current).setTracks(tracks)
                        .setIsDynamic(live).setIsSeekable(seekable && !live)
                        .setLiveConfiguration(if (live) MediaItem.LiveConfiguration.UNSET else null)
                        .setDurationUs(if (!live && durationUs > 0) durationUs else C.TIME_UNSET)
                        .build(),
                ),
            )
                .setCurrentMediaItemIndex(0)
                .setContentPositionMs { at.get() }
                .setContentBufferedPositionMs { (core.positionUs + core.bufferedUs) / 1000 }
                .setTotalBufferedDurationMs { core.bufferedUs / 1000 }
        }
        return builder.build()
    }

    override fun handleSetMediaItems(mediaItems: MutableList<MediaItem>, startIndex: Int, startPositionMs: Long): ListenableFuture<*> {
        streamToken++
        core.release()
        videoTrackNow = null
        lastInfo = ""
        currentUrl = null
        liveUrl = null
        item = mediaItems.getOrNull(if (startIndex == C.INDEX_UNSET) 0 else startIndex)
        this.startPositionMs = if (startPositionMs == C.TIME_UNSET) 0 else startPositionMs
        itemUid++
        error = null
        tracks = Tracks.EMPTY
        textEntries.clear()
        synchronized(textDecoders) { textDecoders.clear() }
        cues = CueGroup.EMPTY_TIME_ZERO
        videoSize = VideoSize.UNKNOWN
        shownFirstFrame = false
        durationUs = -1
        seekable = false
        live = item?.let(isLive) ?: true
        if (playbackState != Player.STATE_IDLE) playbackState = Player.STATE_BUFFERING
        return Futures.immediateVoidFuture()
    }

    override fun handlePrepare(): ListenableFuture<*> {
        val current = item ?: return Futures.immediateVoidFuture()
        // Neu geladen, während der Film noch offen ist (zurück vom Chromecast): dort weiter, nicht am Anfang.
        if (prepared && (playbackState == Player.STATE_READY || playbackState == Player.STATE_BUFFERING)) rememberPosition()
        core.stop()
        val (url, liveAddress) = resolve(current) ?: return Futures.immediateVoidFuture()
        liveUrl = liveAddress
        live = isLive(current)
        start(url, if (live) 0 else startPositionMs * 1000)
        main.removeCallbacks(ticker)
        main.post(ticker)
        return Futures.immediateVoidFuture()
    }

    private fun start(url: String, startUs: Long) {
        currentUrl = url
        error = null
        core.stop()
        streamToken++
        shownFirstFrame = false
        prepared = false
        audioOnlyNoted = false
        playbackState = Player.STATE_BUFFERING
        core.setPaused(!playWhenReady)
        core.setSpeed(speed)
        core.open(url, userAgent(), liveUrl, live, startUs)
        main.removeCallbacks(firstFrameTimeout)
        main.postDelayed(firstFrameTimeout, firstFrameTimeoutMs)
    }

    /**
     * Zeitversatz: ab einer anderen Stelle des Ringspeichers lesen (gleicher Sender, gleiche Spuren). [liveAddress]: neue
     * Adresse fürs Neuverbinden und für Live (Aufzeichnung beginnt oder endet), sonst bleibt die bisherige.
     */
    fun openUrl(url: String, liveAddress: String? = null) {
        if (item == null || released) return
        if (liveAddress != null) liveUrl = liveAddress
        start(url, 0)
        invalidateState()
    }

    /** Wieder ab Live lesen (ohne neue Verbindung zum Anbieter). */
    fun goLive() {
        val target = liveUrl ?: currentUrl ?: return
        openUrl(target)
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        this.playWhenReady = playWhenReady
        core.setPaused(!playWhenReady)
        return Futures.immediateVoidFuture()
    }

    /**
     * Film: die jetzige Stelle als Startstelle merken, bevor der Kern anhält. Nach einem Abbruch (Anbieter trennt,
     * Fehler) setzt die App mit stop() → seekTo() → prepare() neu an; ohne das begann der Film wieder von vorn.
     */
    private fun rememberPosition() {
        if (live || currentUrl == null) return
        val ms = core.positionUs / 1000
        if (ms > 0) startPositionMs = ms
    }

    override fun handleStop(): ListenableFuture<*> {
        rememberPosition()
        streamToken++
        core.release()
        main.removeCallbacks(firstFrameTimeout)
        playbackState = Player.STATE_IDLE
        onStopped()
        return Futures.immediateVoidFuture()
    }

    override fun handleRelease(): ListenableFuture<*> {
        released = true
        main.removeCallbacks(firstFrameTimeout)
        main.removeCallbacks(ticker)
        detach()
        core.release()
        onStopped()
        return Futures.immediateVoidFuture()
    }

    /** Film: an die Stelle springen. Live: „an den Rand“ = ab dem Neuesten lesen (Zeitversatz-Speicher bzw. Anbieter neu). */
    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        if (item == null) return Futures.immediateVoidFuture()
        position.leave()
        position = ReportedPosition { core.positionUs / 1000 }
        if (playbackState == Player.STATE_IDLE) {
            // Angehalten (nach stop() oder Fehler): Die Stelle gilt für das nächste prepare().
            if (!live && positionMs != C.TIME_UNSET) startPositionMs = positionMs.coerceAtLeast(0)
            return Futures.immediateVoidFuture()
        }
        if (live) {
            goLive()
        } else if (!prepared) {
            // Film öffnet noch: gleich an der gewünschten Stelle beginnen. Bisher ging er zurück auf den Anfang.
            startPositionMs = if (positionMs == C.TIME_UNSET) 0 else positionMs.coerceAtLeast(0)
            currentUrl?.let { start(it, startPositionMs * 1000) }
        } else if (!seekable) {
            // Der Server liefert die Datei nur am Stück: weiterlaufen lassen. Bisher begann der Film von vorn.
            DnaLog.i("DnaEnginePlayer", "Spulen geht bei diesem Film nicht")
        } else {
            val target = if (positionMs == C.TIME_UNSET) 0 else positionMs.coerceAtLeast(0)
            if (playbackState == Player.STATE_ENDED) playbackState = Player.STATE_BUFFERING
            cues = CueGroup.EMPTY_TIME_ZERO
            core.seekTo(target * 1000)
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleSetPlaybackParameters(playbackParameters: PlaybackParameters): ListenableFuture<*> {
        speed = playbackParameters.speed
        core.setSpeed(speed)
        return Futures.immediateVoidFuture()
    }

    override fun handleSetVolume(volume: Float, volumeOperationType: Int): ListenableFuture<*> {
        this.volume = volume
        core.setVolume(volume)
        return Futures.immediateVoidFuture()
    }

    override fun handleSetRepeatMode(repeatMode: Int): ListenableFuture<*> = Futures.immediateVoidFuture()

    override fun handleSetTrackSelectionParameters(trackSelectionParameters: TrackSelectionParameters): ListenableFuture<*> {
        trackParameters = trackSelectionParameters
        core.videoEnabled = !trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_VIDEO)
        core.setPreferredAudioLanguage(trackSelectionParameters.preferredAudioLanguages.firstOrNull())
        trackSelectionParameters.overrides.keys.firstOrNull { it.id.startsWith(AUDIO_PREFIX) }?.let { group ->
            val id = group.id.removePrefix(AUDIO_PREFIX).toIntOrNull()
            audioTracks.firstOrNull { it.id == id }?.takeIf { it != selectedAudio }?.let(core::selectAudio)
        }
        selectedText = chooseText()
        cues = currentCuesAt(core.positionUs)
        tracks = buildTracks()
        return Futures.immediateVoidFuture()
    }

    override fun handleSetVideoOutput(videoOutput: Any): ListenableFuture<*> {
        if (videoOutput === this.videoOutput) return Futures.immediateVoidFuture()
        // Gibt es die Fläche noch nicht, kommt sie gleich.
        detach(next = true)
        this.videoOutput = videoOutput
        when (videoOutput) {
            is SurfaceView -> attachHolder(videoOutput.holder)
            is SurfaceHolder -> attachHolder(videoOutput)
            is TextureView -> attachTexture(videoOutput)
            is Surface -> core.setSurface(videoOutput)
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleClearVideoOutput(videoOutput: Any?): ListenableFuture<*> {
        if (videoOutput == null || videoOutput === this.videoOutput) detach()
        return Futures.immediateVoidFuture()
    }

    private fun attachHolder(h: SurfaceHolder) {
        holder = h
        h.addCallback(surfaceCallback)
        h.surface?.takeIf { it.isValid }?.let { core.setSurface(it) }
    }

    private val textureListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(st: android.graphics.SurfaceTexture, width: Int, height: Int) {
            dropTextureSurface(next = true)
            textureSurface = Surface(st).also { core.setSurface(it) }
        }
        override fun onSurfaceTextureSizeChanged(st: android.graphics.SurfaceTexture, width: Int, height: Int) = Unit
        override fun onSurfaceTextureDestroyed(st: android.graphics.SurfaceTexture): Boolean {
            dropTextureSurface()
            return true
        }
        override fun onSurfaceTextureUpdated(st: android.graphics.SurfaceTexture) = Unit
    }

    private fun attachTexture(view: TextureView) {
        texture = view
        view.surfaceTextureListener = textureListener
        view.surfaceTexture?.let { textureListener.onSurfaceTextureAvailable(it, view.width, view.height) }
    }

    private fun detach(next: Boolean = false) {
        texture?.let { if (it.surfaceTextureListener === textureListener) it.surfaceTextureListener = null }
        texture = null
        holder?.removeCallback(surfaceCallback)
        holder = null
        videoOutput = null
        if (textureSurface != null) dropTextureSurface(next) else core.detachSurface(next)
    }

    /** Der Player ist ausgeblendet und schließt gleich, siehe [DnaEngineCore.letGoOfPicture]. */
    fun letGoOfPicture() {
        if (textureSurface == null) core.letGoOfPicture()
    }

    /** Eigene Bildfläche erst freigeben, wenn der Decoder nicht mehr hineinschreibt (das geschieht auf dem Bild-Thread). */
    private fun dropTextureSurface(next: Boolean = false) {
        val old = textureSurface ?: return
        textureSurface = null
        core.setSurface(null, due = next) { old.release() }
    }

    // ---------------------------------------------------------------- Spuren


    private fun buildTracks(): Tracks {
        val groups = ArrayList<Tracks.Group>()
        videoTrackNow?.let { v ->
            val format = Format.Builder().setId("dna-video-${v.id}").setSampleMimeType(v.codec.mime)
                .apply {
                    val w = videoSize.width.takeIf { it > 0 } ?: v.width
                    val h = videoSize.height.takeIf { it > 0 } ?: v.height
                    if (w > 0) setWidth(w).setHeight(h)
                    if (v.hdr) setColorInfo(androidx.media3.common.ColorInfo.Builder().setColorTransfer(C.COLOR_TRANSFER_ST2084).build())
                }.build()
            groups += Tracks.Group(TrackGroup("dna-video-${v.id}", format), false, intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(true))
        }
        audioTracks.forEach { a ->
            val format = Format.Builder().setId("$AUDIO_PREFIX${a.id}").setSampleMimeType(a.codec.mime).setLanguage(a.language)
                .setLabel(a.label ?: a.codec.name.replace('_', ' '))
                .apply { if (a.channels > 0) setChannelCount(a.channels); if (a.sampleRate > 0) setSampleRate(a.sampleRate) }
                .build()
            val supported = if (DnaEngineCore.playable(a.codec)) C.FORMAT_HANDLED else C.FORMAT_UNSUPPORTED_SUBTYPE
            groups += Tracks.Group(TrackGroup("$AUDIO_PREFIX${a.id}", format), false, intArrayOf(supported), booleanArrayOf(a == selectedAudio))
        }
        textTracks.forEach { t ->
            val supported = if (t.codec in TEXT_SUPPORTED) C.FORMAT_HANDLED else C.FORMAT_UNSUPPORTED_SUBTYPE
            groups += Tracks.Group(TrackGroup("$TEXT_PREFIX${t.id}", textFormat(t)), false, intArrayOf(supported), booleanArrayOf(t == selectedText))
        }
        return Tracks(groups)
    }

    companion object {
        /** Film spielt schon Ton, aber noch ohne Bilddaten: so oft wieder nachsehen. */
        private const val FIRST_FRAME_RECHECK_MS = 5_000L
        private const val AUDIO_PREFIX = "dna-audio-"
        private const val TEXT_PREFIX = "dna-text-"
        private val TEXT_SUPPORTED = setOf(Codec.SRT, Codec.ASS, Codec.WEBVTT, Codec.TX3G, Codec.PGS, Codec.DVBSUB, Codec.TELETEXT)

        private val COMMANDS = Player.Commands.Builder().addAll(
            Player.COMMAND_PLAY_PAUSE,
            Player.COMMAND_PREPARE,
            Player.COMMAND_STOP,
            Player.COMMAND_RELEASE,
            Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
            Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
            Player.COMMAND_SEEK_BACK,
            Player.COMMAND_SEEK_FORWARD,
            Player.COMMAND_SET_SPEED_AND_PITCH,
            Player.COMMAND_SET_REPEAT_MODE,
            Player.COMMAND_SET_MEDIA_ITEM,
            Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
            Player.COMMAND_GET_TIMELINE,
            Player.COMMAND_GET_TRACKS,
            Player.COMMAND_SET_TRACK_SELECTION_PARAMETERS,
            Player.COMMAND_GET_TEXT,
            Player.COMMAND_GET_VOLUME,
            Player.COMMAND_SET_VOLUME,
            Player.COMMAND_SET_VIDEO_SURFACE,
        ).build()

        /** Format einer Untertitelspur – gleiche Kennung im Player und beim nächtlichen Lesen (gespeicherte Übersetzungen). */
        fun textFormat(t: Track): Format = Format.Builder().setId("$TEXT_PREFIX${t.id}").setSampleMimeType(t.codec.mime).setCodecs(t.codec.mime)
            .setLanguage(t.language).setLabel(t.label)
            .setSelectionFlags((if (t.isDefault) C.SELECTION_FLAG_DEFAULT else 0) or (if (t.forced) C.SELECTION_FLAG_FORCED else 0))
            .build()

        /**
         * Lädt und richtet ein, was der erste Player braucht (Klassen von Media3 und der Engine samt ihren festen Tabellen). Neben dem Hauptthread
         * aufrufen: Es entsteht kein Player, und es geht nichts ins Netz.
         */
        fun warmUp() {
            State.Builder()
                .setAvailableCommands(COMMANDS)
                .setTrackSelectionParameters(TrackSelectionParameters.DEFAULT)
                .setPlaylist(listOf(MediaItemData.Builder("vorbereiten").setMediaItem(MediaItem.EMPTY).setTracks(Tracks.EMPTY).build()))
                .setPlaybackState(Player.STATE_BUFFERING)
                .setVideoSize(VideoSize.UNKNOWN)
                .setCurrentCues(CueGroup.EMPTY_TIME_ZERO)
                .build()
            val loader = DnaEnginePlayer::class.java.classLoader
            for (c in listOf(DnaEnginePlayer::class.java, DnaEngineCore::class.java, DnaReader::class.java, LiveTimeshift::class.java, LiveStart::class.java, TsDemuxer::class.java,
                SenderCheck::class.java, NetworkPrefetch::class.java)) Class.forName(c.name, true, loader)
        }

        /** Stumme Vorschau (Senderliste, kleines Bild): kleiner Vorrat, höchstens 720p bei HLS. */
        fun preview(http: OkHttpClient, userAgent: () -> String?): DnaEnginePlayer =
            DnaEnginePlayer(
                http, userAgent,
                config = DnaEngineCore.Config(liveBufferUs = 3_000_000, startBufferUs = 600_000, maxVideoHeight = 720, maxBufferBytes = 24L * 1024 * 1024, alone = false),
            ).apply { volume = 0f }

        /** Kann die DNA Engine diesen Stream? Alles außer DASH (.mpd). */
        fun canPlay(url: String, live: Boolean): Boolean {
            val path = url.substringBefore('?').lowercase()
            return !path.endsWith(".mpd")
        }
    }
}
