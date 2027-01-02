package de.ayutv.player.dna.engine

import de.ayutv.data.security.securePrefs
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.PlaybackParams
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import de.ayutv.Log
import android.view.Surface
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * DNA Engine: eigener Wiedergabe-Kern direkt auf den Bausteinen von Android – ohne ExoPlayer, ohne VLC.
 *
 * - **Quellen**: Live-TV als MPEG-TS (mit Neuverbinden), TS-Dateien, MKV/WebM und MP4 (HTTP-Range, Spulen über das
 *   Verzeichnis der Datei), HLS (Live und Filme, AES-128, TS- und fMP4-Abschnitte). Alle Zeiten werden auf eine Medienzeit
 *   ab 0 gebracht (Live: lückenlos über Neuverbindungen hinweg).
 * - **Bild**: MediaCodec asynchron, vor dem ersten Bild mit echter Größe und Parametersätzen eingerichtet (4K HDR).
 *   Nie flush: Bei Sprüngen wird der Decoder frisch angelegt (MediaTek). Scheitert ein Decoder, kommt der nächste dran
 *   (Hardware zuerst, Software nur bis Full HD). Jedes Bild geht mit seinem Darstellungszeitpunkt an die Bildfläche.
 * - **Ton**: MediaCodec → PCM → [PcmProcessor] (Auswertung der Sprache, Nachtmodus) → AudioTrack; Dolby/DTS ohne
 *   eigenen Decoder werden an Receiver/Soundbar durchgereicht. Der Ton ist der Taktgeber, das Bild folgt.
 * - **Untertitel**: alle Text- und Bildspuren gehen schon beim Lesen an [Listener.onText] (Vorlauf für Übersetzung).
 *
 * Kein Fehler in Decoder, Netz oder Tonausgabe lässt die App abstürzen: Er wird gemeldet ([Listener.onError]).
 */
class DnaEngineCore(
    private val http: OkHttpClient,
    private val listener: Listener,
    private val config: Config = Config(),
) {
    class Config(
        /** Live: so viel wird höchstens vorgeladen (µs). */
        val liveBufferUs: Long = 8_000_000,
        /** Filme: so viel wird höchstens vorgeladen (µs) … */
        val vodBufferUs: Long = 30_000_000,
        /** … und höchstens so viele Bytes (4K). */
        val maxBufferBytes: Long = 96L * 1024 * 1024,
        /** So viel muss vorliegen, bevor es losgeht (µs). */
        val startBufferUs: Long = 1_200_000,
        /** Nach einem leeren Vorrat geht es weiter, sobald so viel vorliegt (µs). */
        val rebufferUs: Long = 2_500_000,
        /** HLS: höchste Bildhöhe, die gewählt wird. */
        val maxVideoHeight: Int = 2160,
        /** HLS: höchste Datenrate (bit/s, 0 = beliebig). */
        val maxBandwidth: Long = 0,
        /** Siehe [DnaReader.Config.alone]. */
        val alone: Boolean = true,
        /** Dolby/DTS durchreichen statt dekodieren (Einstellung „Ton an Receiver“). */
        val preferPassthrough: Boolean = false,
        /** Halbbilder (1080i) auf 50 Bilder/s umrechnen. */
        val deinterlace: Boolean = true,
        /** Ton minimal an die Bildwechsel des Displays angleichen (nur dekodierter Ton). */
        val displaySync: Boolean = true,
        /** Live: bei knappem Vorrat kurz langsamer statt anzuhalten; Puffer lernt je Sender mit. */
        val liveCatchUp: Boolean = true,
        /** Filme mit 24 Bildern/s an einem Display mit 50 Hz mit 25 abspielen (siehe [FilmPace]). */
        val filmPace: Boolean = false,
        /** Tunneling: Bild und Ton gleicht das Gerät selbst ab (experimentell). */
        val tunneling: Boolean = false,
    )

    /** Bearbeitet dekodierten Ton (PCM 16 Bit, verschachtelt), bevor er zur Tonausgabe geht. */
    interface PcmProcessor {
        fun configure(sampleRate: Int, channels: Int)
        /** Neuer Abschnitt ab Medienzeit [positionUs] (Start, Spulen). */
        fun flush(positionUs: Long)
        /** Gibt den bearbeiteten Ton zurück (darf derselbe Puffer sein). */
        fun process(input: ByteBuffer): ByteBuffer
        fun reset()
    }

    interface Listener {
        fun onPrepared(durationUs: Long, seekable: Boolean, live: Boolean)
        fun onBuffering(buffering: Boolean)
        fun onTracks(video: Track?, audio: List<Track>, text: List<Track>, selectedAudio: Track?)
        /** [pixelAspect]: Breite eines Bildpunkts geteilt durch seine Höhe. */
        fun onVideoSize(width: Int, height: Int, pixelAspect: Float)
        fun onFirstFrame()
        /** Untertitel-Probe (alle Spuren), Medienzeit; kommt beim Lesen, also vor der Einblendung. */
        fun onText(sample: Sample)
        /** Einblendungen der Untertitelspuren im ganzen Film (Verzeichnis der Datei), gleich beim Öffnen. */
        fun onTextIndex(texts: List<TextIndex>) {}
        fun onEnded()
        fun onError(message: String, fatal: Boolean)
        fun onInfo(text: String)
        /** Name des Programms laut Strom (DVB-SDT, nur MPEG-TS). */
        fun onStreamService(service: StreamService) {}
        /** Laufende oder nächste Sendung laut Strom (DVB-EIT jetzt/danach). */
        fun onStreamEvent(event: StreamEvent) {}
    }

    @Volatile private var surface: Surface? = null
    /**
     * Die Bildfläche kommt noch: Die Seite mit dem Bild geht gerade erst auf, auf einem langsamen Gerät dauert das über eine Sekunde. So lange galt „ohne Bild“,
     * und der Ton lief allein los. Das erste Bild kam dann bis 1,1 s zu spät, und es stand bis zum übernächsten Schlüsselbild (Gerätetest 01.01.).
     */
    @Volatile var surfaceDue = false
    /** Seit wann es die Bildfläche gibt (ms): Von da an braucht der Decoder noch etwas bis zum ersten Bild. */
    @Volatile private var surfaceSinceMs = 0L
    /** Zu sehen ist etwas, oder gleich: Uhr und Ton warten auf das erste Bild, erst mit dem Vorrat und dann noch einmal je höchstens [VIDEO_START_WAIT_MS]. */
    private val showsPicture: Boolean get() = videoTrack != null && videoEnabled && (surface != null || surfaceDue)
    private val running = AtomicBoolean(false)
    @Volatile private var paused = false
    @Volatile private var buffering = false
    @Volatile private var volume = 1f
    @Volatile private var speed = 1f
    @Volatile private var generation = 0

    /** Lesen (gemeinsam mit Windows); für Filme bleiben Leser und Datenquelle über Spulvorgänge erhalten. */
    private val source = DnaReader(
        http,
        DnaReader.Config(
            config.liveBufferUs, config.vodBufferUs, config.maxVideoHeight, config.maxBandwidth,
            // Netz-Puffer: bei 4K / STABLE mehr vorausladen (bis 48 MB), sonst ein Viertel des Vorrats.
            prefetchBytes = (config.maxBufferBytes / 3).coerceIn(6L * 1024 * 1024, 48L * 1024 * 1024).toInt(),
            // Deutlich unter der Grenze des Vorrats (bei knappem Speicher gelten zwei Drittel): Sonst käme die spätere Spur nie.
            filmReachBytes = (config.maxBufferBytes / 3).coerceAtMost(32L * 1024 * 1024),
            audioLanguage = { preferredAudioLanguage ?: java.util.Locale.getDefault().language },
            alone = config.alone,
        ),
        object : DnaReader.Sink {
            override fun alive(gen: Int) = this@DnaEngineCore.alive(gen)
            override fun onPrepared(durationUs: Long, seekable: Boolean, live: Boolean) {
                this@DnaEngineCore.durationUs = durationUs
                this@DnaEngineCore.seekable = seekable
                this@DnaEngineCore.live = live
                // Weiterschauen, aber der Server liefert nur von vorn: dort zeigen, statt bis zur Stelle alles zu verwerfen.
                if (!live && !seekable) seekTargetUs = 0
                listener.onPrepared(durationUs, seekable, live)
            }
            override fun onTracks(tracks: List<Track>) = handleTracks(tracks)
            override fun onTextIndex(texts: List<TextIndex>) = listener.onTextIndex(texts)
            override fun onSample(sample: Sample, gen: Int) = handleSample(sample, gen)
            override fun onEnded(gen: Int) = markEnded(gen)
            override fun onBroken(message: String, gen: Int) = markEnded(gen, message)
            override fun onError(message: String, fatal: Boolean) = listener.onError(message, fatal)
            override fun onInfo(text: String) = listener.onInfo(text)
            override fun onStreamService(service: StreamService) = listener.onStreamService(service)
            override fun onStreamEvent(event: StreamEvent) = listener.onStreamEvent(event)
            override fun onReconnect() = restartVideoDecoder()
            override fun awaitRoom(gen: Int, limitUs: Long) = waitForRoom(gen, limitUs)
            override val lastMediaUs: Long get() = this@DnaEngineCore.lastMediaUs
        },
    )

    /** Siehe [DnaReader.liveStart]. */
    internal val liveStart: LiveStart? get() = source.liveStart

    private val lock = Object()
    private val videoQueue = ArrayDeque<Sample>()
    /** Nur unter [lock]. */
    private val takenPictures = TakenPictures()
    private val audioQueue = ArrayDeque<Sample>()
    private var queuedBytes = 0L
    @Volatile private var inputEnded = false
    @Volatile private var lastMediaUs = 0L
    @Volatile private var endedSent = false
    /** Lesen endgültig gescheitert: Ist der Vorrat zu Ende, kommt dieser Fehler statt des Film-Endes (die App setzt neu an). */
    @Volatile private var brokenReason: String? = null
    /** Bildproben der gewählten Spur seit dem Start (0 = die Datei lieferte bisher nur Ton), davon Schlüsselbilder. */
    @Volatile private var videoSamples = 0
    @Volatile private var videoKeyframes = 0
    private var otherVideoSamples = 0

    @Volatile private var videoTrack: Track? = null
    @Volatile private var audioTracks: List<Track> = emptyList()
    @Volatile private var textTracks: List<Track> = emptyList()
    @Volatile private var audioTrack: Track? = null
    @Volatile private var preferredAudioLanguage: String? = null

    /** Ab hier zeigen (nach dem Spulen); davor wird dekodiert, aber nicht gezeigt bzw. gespielt. */
    @Volatile private var seekTargetUs = 0L
    /** Zeit des ersten gezeigten Bildes: Der Ton beginnt genau dort (lippensynchron, keine Uhr, die zurückspringt). */
    @Volatile private var videoStartUs = Long.MIN_VALUE
        set(value) {
            videoStartMs = SystemClock.elapsedRealtime()
            field = value
        }
    @Volatile private var videoStartMs = 0L
    /** Neuestes Bild, das fertig aus dem Decoder kam (auch wenn es noch auf seine Zeit wartet). */
    @Volatile private var newestOutUs = Long.MIN_VALUE
        set(value) {
            newestOutMs = SystemClock.elapsedRealtime()
            field = value
        }
    @Volatile private var newestOutMs = 0L
    /** So viel Stille braucht die Anzeige vor dem ersten Ton (µs), wo die App selbst zeichnet ([DisplayPace.runUpUs]). null = das macht das Gerät, negativ = steht noch nicht fest. */
    @Volatile private var displayRunUpUs: (() -> Long)? = null
    /** Der Ton dieses Stroms begann mit Stille, damit der Bild-Decoder vorarbeitet ([PictureLead]). */
    @Volatile private var runsUp = false
    /** Und sie dauert noch an. */
    @Volatile private var stillSilent = false
    /** Ohne Ton wartet die Uhr selbst auf den Vorlauf ([startClock]), und so lange (µs) schon. */
    @Volatile private var soundlessLead: PictureLead? = null
    private var soundlessUs = 0L
    /** Die Anzeige hat darin schon so viel Zeit bekommen, wie sie braucht ([displayRunUpUs]). */
    private var soundlessDisplay = false
    @Volatile var durationUs: Long = -1
        private set
    @Volatile var seekable = false
        private set
    @Volatile var live = true
        private set

    private var audioThread: Thread? = null
    /**
     * Der Bild-Thread des Stroms [gen]. Ihm gehören seine Decoder, bis er sie freigegeben hat, auch wenn längst der nächste Strom läuft (gespult,
     * umgeschaltet). Bis zum 01.01. lagen sie an einer Stelle für alle: Der neue Strom hielt den alten Decoder für seinen, solange der noch
     * freigegeben wurde. War der Vorrat bis dahin voll, legte niemand mehr einen neuen an, und das Bild blieb weg (Rundgang: 11 s).
     */
    private inner class PictureThread(val gen: Int) : HandlerThread("dna-video", android.os.Process.THREAD_PRIORITY_AUDIO) {
        val handler by lazy { Handler(looper) }
        val core: DnaEngineCore get() = this@DnaEngineCore
        @Volatile var video: VideoDecoder? = null
        @Volatile var softVideo: SoftVideo? = null
    }

    /** Der des laufenden Stroms, null = angehalten. */
    @Volatile private var videoThread: PictureThread? = null
    /** Auf einem Bild-Thread dieser selbst, sonst der des laufenden Stroms. */
    private val pictureThread: PictureThread? get() = ownPictureThread() ?: videoThread
    private fun ownPictureThread(): PictureThread? = (Thread.currentThread() as? PictureThread)?.takeIf { it.core === this }
    private val videoHandler: Handler? get() = pictureThread?.handler
    private var video: VideoDecoder?
        get() = pictureThread?.video
        set(value) { pictureThread?.video = value }

    /** Auf dem Video-Thread: Decoder-Kandidaten und wie oft sie ohne ein Bild scheiterten. */
    private var videoCandidates: List<String> = emptyList()
    private var videoCandidateIndex = 0
    /** Anlegen des Gerätedecoders schon einmal nach kurzer Pause wiederholt (je Bild-Konfiguration). */
    private var createRetried = false
    /** Frühester Zeitpunkt für den zweiten Versuch (elapsedRealtime). */
    private var createRetryAt = 0L
    private var videoFailures = 0
    @Volatile private var videoConfig: VideoConfig? = null


    val pcmProcessors = java.util.concurrent.CopyOnWriteArrayList<PcmProcessor>()

    /** Jede Probe der gewählten Tonspur, beim Lesen (Auswertung des Tons nebenbei, wenn er durchgereicht wird). */
    @Volatile var audioTap: ((Sample) -> Unit)? = null

    /** Ton der gewählten Spur, der schon geladen, aber noch nicht gespielt ist (Filmreihenfolge). */
    fun bufferedAudio(): List<Sample> = synchronized(lock) { audioQueue.toList() }

    /** Kanäle des laufenden Tons laut Ton-Rahmen (0 = noch unbekannt): Die Spurliste eines TS nennt sie nicht. */
    @Volatile var audioChannels = 0
        private set
    /** Name des laufenden Ton-Decoders (Anzeige, Fehlerbericht). */
    @Volatile var audioDecoderName: String? = null
        private set

    /** Zeit des neuesten empfangenen Bildes, siehe [TimelineJump]. */
    @Volatile private var newestVideoUs = Long.MIN_VALUE

    /** Bild aus (nur Ton und Untertitel, z. B. Mitlesen beim Übertragen): Bildproben werden verworfen. */
    @Volatile var videoEnabled = true

    private val clock = Clock().apply {
        soundWork = { "Ton-Faden bisher ${soundDecoderTime.ms} ms beim Decoder des Geräts, $audioSinkFullMs ms an der vollen Tonausgabe, $audioThreadMs ms selbst gerechnet" }
    }

    /** Medienzeit (µs) der Wiedergabe. */
    val positionUs: Long
        get() = when {
            !clock.started -> seekTargetUs
            // Hauptthread (Player-Takt, Fortschrittsanzeigen): den zuletzt von Bild/Ton berechneten Wert weiterrechnen.
            // Die Uhr fragt sonst die Tonausgabe ab (Systemaufruf, auf dem Fire TV teils 75 ms) und sperrte die Bedienung.
            // Steht die Uhr (angehalten, puffert), gilt der letzte Wert unverändert weiter: Gerade beim Puffern fragte der
            // Player-Takt sonst alle 100 ms die Tonausgabe ab und wartete dabei auf Bild- und Ton-Thread (Kurzbericht
            // 15.11.: Hauptthread 16× im Mittel 82 ms durch den Player-Takt belegt).
            // Auch ein älterer Wert (bis 2 s) wird weitergerechnet statt die Tonausgabe abzufragen: Waren Bild- und Ton-Thread
            // kurz beschäftigt (über 250 ms ohne neuen Wert), fiel der Takt auf den Systemaufruf samt Sperre zurück – im
            // CI-Rundgang 29.11. belegte der Player-Takt den Hauptthread 64× mit Ø 41 ms. Nur ohne jeden Wert wird gefragt.
            // Ganz ohne Wert (gerade gestartet, Ton fängt an, Zeitsprung): aus dem Anker der Uhr, ebenfalls ohne die Tonausgabe.
            // Bisher fragte der Player-Takt dann selbst die Tonausgabe ab und wartete dabei auf den Ton-Thread – Kurzbericht
            // 12.12.: Hauptthread 6× im Mittel 84 ms durch den Player-Takt belegt („DnaEngineCore.read“).
            android.os.Looper.myLooper() == android.os.Looper.getMainLooper() -> quietPositionUs()
            else -> notBeforeStart(clock.nowUs())
        }

    /** Bis der erste Ton zu hören ist, läuft die Uhr auf die Stelle des ersten Bildes zu. Zu sehen ist schon das, und es geht auch dort weiter. */
    private fun notBeforeStart(us: Long): Long = us.coerceAtLeast(maxOf(0L, clock.firstUs))

    /** Wiedergabestelle, ohne die Tonausgabe zu fragen (für alle Threads, siehe [positionUs]). */
    private fun quietPositionUs(): Long =
        notBeforeStart(clock.recentUs() ?: clock.lastKnownUs() ?: clock.withoutAudioUs())

    /** Wie [bufferedUs], aber von jedem Thread ohne Abfrage der Tonausgabe (Aufzeichnung: lohnt sich das Warten auf den Sender?). */
    fun reserveUs(): Long {
        val now = if (clock.started) quietPositionUs() else seekTargetUs
        return synchronized(lock) { bufferedAheadLocked(now) }
    }

    /** Vorrat in µs ab der Wiedergabestelle. */
    val bufferedUs: Long
        get() {
            // Hauptthread (Puffer-Anzeige und Wiedergabe-Protokoll jede Sekunde, Player-Zustand): die Uhr wie bei [positionUs]
            // ohne Abfrage der Tonausgabe, und zwar vor der Sperre. Bisher fragte jede Abfrage des Vorrats unter der Sperre die
            // Tonausgabe ab (Systemaufruf, auf dem Fire TV teils 75 ms) – Lese-, Bild- und Ton-Thread warteten so lange auf die
            // Sperre, der Hauptthread umgekehrt auf sie (Kurzbericht 04.12.: Player-Takt einmal 207 ms im Hauptthread).
            val now = if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) positionUs else null
            return synchronized(lock) { bufferedAheadLocked(now) }
        }

    @Volatile var droppedFrames = 0
        private set

    // Warum Bilder verworfen wurden, seit dem Start des Stroms (Kurzbericht je Sender, siehe [dropDetail]). Kurzbericht 04.12.:
    // „SKY SPORTS F1 UHD · verworfen 1768“ in unter einer Minute – ob zu spät, beim Sprung zum Schlüsselbild oder nach Ton-Halten,
    // stand nirgends (das Engine-Protokoll hat nur die letzte Wiedergabe).
    @Volatile private var dropLate = 0
    @Volatile private var dropToKey = 0
    @Volatile private var keyJumps = 0
    @Volatile private var dropNonRef = 0
    /** Nicht gezeigt, weil die Anzeige nicht nachkommt (nur eigener Decoder). */
    @Volatile private var dropDisplay = 0
    /** Pünktlich fertig, aber ungezeigt: Die Bildfläche war voll, und der Decoder hätte sonst stillgestanden ([EarlyHandover.passes]). */
    @Volatile private var dropPassed = 0
    @Volatile private var holdCount = 0
    /** Zu späte Bilder kamen in so vielen Schüben (mehr als [LATE_BURST_GAP_NS] auseinander) … */
    @Volatile private var lateBursts = 0
    /** … und lagen höchstens so weit hinter der Uhr (ms). */
    @Volatile private var worstLateMs = 0L
    private var lastLateDropNs = 0L
    /**
     * So oft stand der Bild-Thread während der Wiedergabe mindestens [VIDEO_STALL_MS] (siehe [watchVideoThread]), und
     * höchstens so lange (ms). Unterscheidet im Kurzbericht ein angehaltenes Gerät (Speicherbereinigung, Thread bekam
     * keine Rechenzeit, Decoder-Aufruf hing) von einem Decoder, der Bilder zu spät liefert.
     */
    @Volatile private var videoStalls = 0
    @Volatile private var worstVideoStallMs = 0L
    /**
     * Während ruhiger Wiedergabe kam so oft [OUTPUT_GAP_MS] oder länger kein Bild aus dem Decoder, höchstens so lange (ms) –
     * und so oft sprang die Uhr gegen die echte Zeit um [CLOCK_JUMP_US] oder mehr vor, höchstens so weit (ms; siehe
     * VideoDecoder.noteClockJump). Beides kostet Bilder „zu spät“, im Kurzbericht sah es gleich aus (10.12.: ~5 Bilder alle
     * ~11 s, also ~200 ms Rückstand je Schub): Stockt der Decoder an einzelnen Bildern, oder springt die Uhr?
     */
    @Volatile private var outputGaps = 0
    @Volatile private var worstOutputGapMs = 0L
    @Volatile private var clockJumps = 0
    @Volatile private var worstClockJumpMs = 0L
    /** Medienzeit des zuletzt gezeigten Bildes (Rundgang: passt sie nach dem Spulen zur Wiedergabestelle?). */
    @Volatile var shownUs = Long.MIN_VALUE; private set
    @Volatile var renderedFrames = 0
    /** So viele Bilder gab der Decoder heraus, gezeigt oder nicht (für den Rundgang: Was hätte er zeigen können?). */
    @Volatile var decodedFrames = 0; private set
    /** Zuletzt gemessene Geschwindigkeit des Bild-Decoders in % der Echtzeit (100 = schafft den Strom). */
    @Volatile var decoderSpeedPercent = 100
        private set
    /** Nur beim eigenen Decoder gemessen: So viel der Bilder schafft die Anzeige (%). */
    @Volatile var displaySpeedPercent = 100
        private set
    /** Name des laufenden Bild-Decoders (Anzeige). */
    @Volatile var videoDecoderName: String? = null
        private set
    /**
     * Wie der laufende Bild-Decoder eingerichtet ist („mit Arbeitstakt 60“, „schlicht“ …) – für den Kurzbericht: Ob ein
     * Decoder ohne Echtzeit-Vorrang und Arbeitstakt lief, stand bisher nur im gekürzten Engine-Protokoll.
     */
    @Volatile var videoSetup: String = ""
        private set
    /** Ton wird durchgereicht (Receiver dekodiert). */
    @Volatile var passthrough = false
        private set

    // Messwerte des Tonwegs (Rundgang, Fehlersuche), fortlaufend gezählt – ausgewertet werden Differenzen ([audioStats]).
    /** In die PCM-Tonausgabe geschriebene Proben (Frames). */
    @Volatile private var audioWrittenFrames = 0L
    /** So lange wartete der Ton-Thread, weil die laufende Tonausgabe voll war (ms). */
    @Volatile private var audioSinkFullMs = 0L
    /** So lange war der Ton-Thread mit dem Ton-Decoder des Geräts beschäftigt, Warten eingeschlossen. */
    private val soundDecoderTime = TimeSpent()
    /** So viel rechnete der Ton-Thread für diesen Strom selbst (ms). */
    @Volatile private var audioThreadMs = 0L
    /** Abtastrate der PCM-Tonausgabe (0 = keine). */
    @Volatile private var audioOutRate = 0
    /** So weit (µs) ist der Ton seiner Zeit im Strom gerade voraus (−: hinterher), siehe [AudioDrift.meanUs]. */
    @Volatile private var audioOffUs = 0L
    /** Uhr und verbrauchter Ton gegen die echte Zeit, seit dem Start des Stroms. */
    private val clockPace = RealTimePace()
    private val outputPace = RealTimePace()

    /** Beide nachmessen, fürs Protokoll. */
    private fun paceText(): String {
        val real = clock.runningUs()
        val sound = clock.audio
        clockPace.note(clock.epoch.takeIf { clock.started }, clock.nowUs(), real)
        outputPace.note(sound, sound?.playedUs(), real)
        fun ms(us: Long) = "%+d ms".format(us / 1000)
        return "gegen die echte Zeit: Uhr ${ms(clockPace.aheadUs)}" + (if (sound?.playedUs() != null) ", Ton ${ms(outputPace.aheadUs)}" else "")
    }
    private val heldLock = Any()
    private var heldTotalMs = 0L
    private var heldSinceMs = 0L

    /** Uhr von der Engine selbst angehalten (Puffern, Halt zum Aufholen – nicht Anhalten durch den Nutzer), in ms. */
    private fun heldMs(): Long = synchronized(heldLock) {
        heldTotalMs + if (heldSinceMs > 0L) SystemClock.elapsedRealtime() - heldSinceMs else 0L
    }

    private fun noteHeld() {
        val held = buffering || catchUpHold
        val now = SystemClock.elapsedRealtime()
        synchronized(heldLock) {
            if (held && heldSinceMs == 0L) {
                heldSinceMs = now
            } else if (!held && heldSinceMs > 0L) {
                heldTotalMs += now - heldSinceMs
                heldSinceMs = 0L
            }
        }
    }

    /** Messwerte des Tonwegs (siehe [AudioStats]); null ohne PCM-Tonausgabe (kein Ton, Durchreichen). */
    fun audioStats(): AudioStats? {
        val t = currentAudioTrack ?: return null
        val rate = audioOutRate
        if (rate <= 0 || passthrough) return null
        val stamp = AudioTimestamp()
        val hasStamp = runCatching { t.getTimestamp(stamp) }.getOrDefault(false)
        val underruns = if (android.os.Build.VERSION.SDK_INT >= 24) runCatching { t.underrunCount }.getOrDefault(-1) else -1
        return AudioStats(
            rate, audioWrittenFrames, if (hasStamp) stamp.framePosition else -1L, if (hasStamp) stamp.nanoTime else 0L,
            underruns, audioSinkFullMs, soundDecoderTime.ms, heldMs(), clock.followsAudio, playSpeed,
            synchronized(lock) { audioAheadLocked() } / 1000,
            runCatching { t.playbackParams.speed.toDouble() * t.playbackRate / t.sampleRate }.getOrDefault(1.0),
        )
    }

    // ================================================================ Steuerung

    /**
     * [reconnectUrl]: Adresse fürs Neuverbinden, wenn sie sich von [url] unterscheidet (Zeitversatz: wieder ab Live).
     * [live]: Hinweis, ob es ein Live-Sender ist (sonst entscheidet die Quelle). [startUs]: Startstelle bei Filmen.
     */
    fun open(url: String, userAgent: String?, reconnectUrl: String? = null, live: Boolean = true, startUs: Long = 0) {
        // Ohne Pfad (Xtream-Adressen tragen Benutzer und Passwort im Pfad): nur Rechner und Dateiendung.
        val host = runCatching { java.net.URI(url).host }.getOrNull() ?: "Datei"
        val ext = url.substringBefore('?').substringAfterLast('/').substringAfterLast('.', "")
        DnaLog.i(TAG, "— Neuer Stream: $host${ext.takeIf { it.isNotEmpty() && it.length <= 5 }?.let { " (.$it)" }.orEmpty()}, ${if (live) "live" else "Film"}" +
            (if (startUs > 0) ", ab ${startUs / 1_000_000} s" else "") + " · Android ${android.os.Build.VERSION.SDK_INT}, ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}")
        stop()
        streamKey = url
        emergencySoftware = false
        stalls = if (live) synchronized(stallMemory) { stallMemory[url] ?: 0 } else 0
        highBitrate = false
        resetStreamFps()
        openedAtMs = SystemClock.elapsedRealtime()
        startMarks.clear()
        rateBytes = 0
        rateFirstUs = Long.MIN_VALUE
        rateMeasured = false
        lastStallMs = SystemClock.elapsedRealtime()
        catchUp = 1f
        filmPace = 1f
        earlyFrameRate = 0f
        clock.setSpeed(playSpeed)
        clockPace.reset()
        outputPace.reset()
        source.open(url, userAgent, reconnectUrl, live)
        this.live = live
        if (live) SupplyTrace.begin()
        durationUs = -1
        seekable = false
        videoTrack = null
        audioTracks = emptyList()
        textTracks = emptyList()
        droppedFrames = 0
        renderedFrames = 0
        decodedFrames = 0
        dropLate = 0
        dropToKey = 0
        keyJumps = 0
        dropNonRef = 0
        dropDisplay = 0
        dropPassed = 0
        holdCount = 0
        lateBursts = 0
        worstLateMs = 0L
        lastLateDropNs = 0L
        videoStalls = 0
        worstVideoStallMs = 0L
        outputGaps = 0
        worstOutputGapMs = 0L
        clockJumps = 0
        worstClockJumpMs = 0L
        clock.distrusts = 0
        runaway.reset()
        jumpLoop.reset()
        start(startUs.coerceAtLeast(0), first = true)
    }

    /** Filme: an [us] springen (Schlüsselbild davor, dann genau ab [us] zeigen). */
    fun seekTo(us: Long) {
        if (!source.hasUrl) return
        DnaLog.i(TAG, "Spulen auf ${us / 1000} ms")
        stop()
        start(us.coerceIn(0, if (durationUs > 0) durationUs else Long.MAX_VALUE), first = false)
    }

    private fun start(startUs: Long, first: Boolean) {
        running.set(true)
        val gen = ++generation
        seekTargetUs = startUs
        videoStartUs = Long.MIN_VALUE
        newestOutUs = Long.MIN_VALUE
        runsUp = false
        stillSilent = false
        soundlessLead = null
        displayRunUpUs = null
        shownUs = Long.MIN_VALUE
        audioStarted = false
        audioLate = false
        audioAway = false
        audioCollecting = false
        parameterSets = null
        parameterSetsTrack = null
        // Anzeige: nicht den Decoder des vorigen Senders zeigen, solange für diesen noch keiner läuft.
        videoDecoderName = null
        audioChannels = 0
        audioDecoderName = null
        displaySpeedPercent = 100
        videoSetup = ""
        videoNoConfigLogged = 0
        videoSamples = 0
        videoKeyframes = 0
        otherVideoSamples = 0
        brokenReason = null
        inputEnded = false
        endedSent = false
        lastMediaUs = startUs
        newestVideoUs = Long.MIN_VALUE
        clock.reset()
        videoFailures = 0
        videoCandidateIndex = 0
        buffering = false
        setBuffering(true)
        VsyncSampler.add()
        // Hohe Priorität wie der Wiedergabe-Thread von Media3 (THREAD_PRIORITY_AUDIO): Hier werden die Bilder zu ihrer Zeit
        // freigegeben. Bisher normale Priorität – gleichrangig mit allem, was die App nebenbei rechnet (Untertitel am Ton
        // ausrichten, Listen, Übersetzung). Kurzbericht 05.12.: 3493 Bilder „zu spät“ verworfen, fast alle bei Serien,
        // deren Untertitel alle 20 s am Ton nachgeprüft wurden (Decoder 100 % Echtzeit). Die Arbeit hier ist klein (Proben
        // übergeben, Bilder zur Zeit freigeben) und nimmt anderen kaum etwas weg.
        videoThread = PictureThread(gen).apply { start() }
        source.start(gen, startUs, first) { what, block -> safely(what, block) }
        audioPhase = "startet"
        watchStuck(gen)
        val previous = previousAudioThread
        audioThread = thread(name = "dna-audio", isDaemon = true) {
            // Ton ebenso hoch (wie Media3): Läuft die Tonausgabe leer, steht die Uhr, und Bilder kommen danach zu spät.
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO) }
            safely("Ton") { SoundThread(gen, previous).run() }
        }
        watchVideoThread(gen)
        processorNextUs = Long.MIN_VALUE
    }

    private fun safely(what: String, block: () -> Unit) {
        try {
            block()
        } catch (e: InterruptedException) {
            // beendet
        } catch (e: Throwable) {
            DnaLog.w(TAG, "$what: ${e.javaClass.simpleName} ${e.message}")
            if (running.get()) listener.onError("$what gestört: ${e.javaClass.simpleName}${e.message?.let { " ($it)" } ?: ""}", fatal = false)
        }
    }

    /** [after]: läuft, wenn kein Decoder mehr in die vorige Bildfläche schreibt (dann darf sie freigegeben werden). [due] = gleich kommt eine andere ([surfaceDue]). */
    fun setSurface(surface: Surface?, due: Boolean = false, after: (() -> Unit)? = null) {
        surfaceSinceMs = SystemClock.elapsedRealtime()
        // Erst ankündigen: Fragt der Ton genau dazwischen, liefe er allein los.
        surfaceDue = surface != null || due
        this.surface = surface
        surfaceDue = due
        val posted = videoHandler?.post {
            // Neue Bildfläche: Decoder neu (ein Wechsel per setOutputSurface ist auf manchen Geräten unzuverlässig).
            releaseForNext()
            if (after != null) {
                softDrawing.await(DETACH_WAIT_MS)
                after()
            }
            feedVideo()
        }
        if (posted != true && after != null) {
            // Schon angehalten: Die Freigabe läuft auf dem alten Bild-Thread, darauf warten.
            awaitPictureFree(SystemClock.elapsedRealtime())
            after()
        }
    }

    /**
     * Der Player ist schon ausgeblendet und schließt gleich: den Decoder jetzt loslassen, auf dem Bild-Thread und ohne zu warten. Sonst
     * wartete [detachSurface] im Hauptthread darauf, während die Menüs ihre ersten Bilder zeichnen (Kurzbericht 25.12.: dreimal, im
     * Mittel 258 ms).
     */
    fun letGoOfPicture() {
        surface = null
        surfaceDue = false
        videoHandler?.post { releaseVideo() }
    }

    /**
     * Die Bildfläche verschwindet gleich (Player verlassen, Gerät schläft ein). Android verlangt, dass danach niemand mehr
     * hineinschreibt – deshalb hier warten, bis der Decoder sie losgelassen hat (wie Media3), auch auf den eines eben beendeten
     * Stroms. Bisher ging es sofort weiter: Der Decoder schrieb in eine Fläche, die es nicht mehr gab; auf dem Fire TV kann er
     * dabei hängen bleiben (Kurzbericht 23.12. 23:20). Höchstens [DETACH_WAIT_MS], und nie auf einen, der schon hängt.
     *
     * [due] = Die Seite bringt gleich eine andere. Zuerst galt auch dann „ohne Bild“, und jede Seite meldet ihre Fläche an, kurz bevor es sie gibt: Reichte der Vorrat
     * genau dazwischen, lief der Ton allein los, und in der ersten Sekunde waren 3 statt 11 Bilder zu sehen (Gerätetest 01.01., drei von 36 Anläufen).
     */
    fun detachSurface(due: Boolean = false) {
        surfaceDue = due
        surface = null
        val start = SystemClock.elapsedRealtime()
        val released = java.util.concurrent.CountDownLatch(1)
        val posted = videoHandler?.post {
            try {
                releaseVideo()
            } finally {
                released.countDown()
            }
        }
        if (posted == true && !decoderReleases.hung) {
            try {
                released.await(DETACH_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        awaitPictureFree(start)
        val waited = SystemClock.elapsedRealtime() - start
        if (waited >= DETACH_WAIT_MS) DnaLog.w(TAG, "Bild: Decoder gab die Bildfläche in $waited ms nicht frei")
        else if (waited >= 200) DnaLog.i(TAG, "Bild: Bildfläche nach $waited ms frei")
    }

    /** Bis kein Decoder mehr in die Bildfläche schreibt, höchstens [DETACH_WAIT_MS] ab [start]. */
    private fun awaitPictureFree(start: Long) {
        decoderReleases.await((DETACH_WAIT_MS - (SystemClock.elapsedRealtime() - start)).coerceAtLeast(0))
        // Der eigene Decoder zeichnet in seinem Thread, das Freigeben davor sagt ihm nur Bescheid.
        softDrawing.await((DETACH_WAIT_MS - (SystemClock.elapsedRealtime() - start)).coerceAtLeast(0))
    }

    fun setPaused(paused: Boolean) {
        this.paused = paused
        applyClockPause()
        currentAudioTrack?.let { steer(it) { this.paused || buffering || catchUpHold } }
        synchronized(lock) { lock.notifyAll() }
    }

    private val outputLock = Any()

    /**
     * Tonausgabe anhalten oder spielen lassen – die einzige Stelle dafür, unter einer Sperre: [held] wird erst darin gefragt. Der
     * Ton-Thread prüfte „angehalten?“ sonst kurz bevor der Hauptthread anhielt und startete danach. Der Ton lief dann in der Pause
     * weiter, bis sein Puffer leer war, und die Uhr mit ihm bis zum Ende der Pause: Weiter ging es nicht dort, wo angehalten wurde
     * (gebremster Rundgang 26.12.).
     */
    private inline fun steer(track: AudioTrack, held: () -> Boolean) {
        synchronized(outputLock) { runCatching { if (held()) track.pause() else track.play() } }
    }

    private fun setBuffering(value: Boolean) {
        if (buffering == value) return
        buffering = value
        bufferingSinceMs = if (value) SystemClock.elapsedRealtime() else 0L
        applyClockPause()
        // Puffern beginnt: ein laufender Halt zum Aufholen endet (das Puffern hält Uhr und Ton ohnehin an).
        if (value) catchUpHold = false else if (live && stalls > 0) SupplyTrace.refilled()
        currentAudioTrack?.let { steer(it) { paused || buffering || catchUpHold } }
        listener.onBuffering(value)
    }

    private fun applyClockPause() {
        clock.setPaused(paused || buffering || catchUpHold)
        noteHeld()
    }

    /**
     * Bild hängt hinter dem Ton (Decoder kam kurz nicht mit, etwa beim Start oder wenn das Gerät nebenbei beschäftigt
     * war): Uhr und Ton kurz anhalten, bis das Bild aufgeholt hat – das Bild läuft dabei normal weiter. Vorher sprang
     * die Engine zum nächsten Schlüsselbild: Bei Sendern mit Schlüsselbildern nur alle paar Sekunden stand das Bild so
     * lange, und weil der Decoder gerade eben in Echtzeit dekodiert, lag es danach sofort wieder hinten (Rundgang:
     * 267 von 316 Bildern verworfen, 14 gezeigt). Kostet einmal eine kurze Tonpause, der Vorrat reicht dafür.
     */
    @Volatile private var catchUpHold = false
    private var catchUpHoldSinceMs = 0L
    /** Seit wann das Bild während des Halts wieder vorn liegt (0 = noch nicht). */
    private var catchUpAheadNs = 0L
    private var catchUpHolds = ArrayDeque<Long>()

    /** Auf dem Video-Thread: Halt beginnen (true) oder nicht möglich (zu oft, zu wenig Vorrat). */
    private fun startCatchUpHold(behindUs: Long, decodeSpeed: Double): Boolean {
        // Nur, wenn der Decoder an sich Echtzeit schafft (nur kurz zurückgefallen): Schafft er dauerhaft weniger,
        // liefe das Bild sonst in Zeitlupe (Rundgang: 31 von 50 Bildern/s, Uhr in 5 s nur 2,9 s weiter).
        // Kleiner Rückstand (bis SHORT_HOLD_MAX_US): immer – eine kurze Tonpause bringt Bild und Ton sofort zusammen, auch
        // wenn der Decoder knapp unter Echtzeit liefert (Rundgang 18.11. und Fire TV 15.11.: Decoder 93–96 %, Bild
        // dauerhaft ~150 ms hinter dem Ton, laufend verworfene Bilder). Bei H.264 kommt es dazu meist nicht mehr: Bei gemessen
        // langsamem Decoder werden gleich Bilder ohne Bezug ausgelassen (siehe render) – der Halt bleibt für Ströme ohne solche
        // Bilder und andere Formate.
        // Nur bei einem Decoder, der fast Echtzeit schafft (gemessen): Liefert er dauerhaft deutlich weniger, käme das Bild
        // nach jedem Halt sofort wieder zurück – der Ton setzte laufend aus, die Uhr stand (Rundgang 22.11.: Decoder 65 %,
        // Uhr in 5 s nur 3,0 s weiter). Dort helfen nur das Auslassen von Bildern ohne Bezug und der Sprung zum Schlüsselbild.
        val shortHold = behindUs <= SHORT_HOLD_MAX_US && decodeSpeed >= SHORT_HOLD_MIN_SPEED
        if (catchUpHold || paused || buffering || !audioStarted || behindUs > CATCH_UP_HOLD_MAX_US ||
            (!shortHold && decodeSpeed < CATCH_UP_MIN_SPEED)) return false
        if (!catchUpHoldsLeft()) return false
        val ahead = synchronized(lock) { videoQueue.lastOrNull()?.timeUs?.let { it - clock.nowUs() } ?: 0L }
        if (ahead < behindUs + 1_000_000) return false
        val now = SystemClock.elapsedRealtime()
        catchUpHolds.addLast(now)
        holdCount++
        catchUpHold = true
        catchUpAheadNs = 0L
        catchUpHoldSinceMs = now
        applyClockPause()
        currentAudioTrack?.let { steer(it) { paused || buffering || catchUpHold } }
        DnaLog.w(TAG, "Bild ${behindUs / 1000} ms hinter dem Ton – Ton kurz angehalten, bis das Bild aufgeholt hat")
        return true
    }

    /** Auf dem Video-Thread: Ist in dieser Minute noch ein Halt erlaubt ([CATCH_UP_HOLDS_PER_MINUTE])? */
    private fun catchUpHoldsLeft(): Boolean {
        val now = SystemClock.elapsedRealtime()
        while (catchUpHolds.isNotEmpty() && now - catchUpHolds.first() > 60_000) catchUpHolds.removeFirst()
        return catchUpHolds.size < CATCH_UP_HOLDS_PER_MINUTE
    }

    /** Halt beenden: Bild hat aufgeholt oder es dauert zu lange. */
    private fun endCatchUpHold(reason: String) {
        if (!catchUpHold) return
        catchUpHold = false
        applyClockPause()
        currentAudioTrack?.let { steer(it) { paused || buffering || catchUpHold } }
        DnaLog.i(TAG, "Bild hat aufgeholt nach ${SystemClock.elapsedRealtime() - catchUpHoldSinceMs} ms ($reason)")
    }

    /** Ein Bild wurde als „zu spät“ verworfen, [behindUs] hinter der Uhr (für [dropDetail]). */
    private fun noteLateDrop(behindUs: Long) {
        val now = System.nanoTime()
        if (lastLateDropNs == 0L || now - lastLateDropNs > LATE_BURST_GAP_NS) lateBursts++
        lastLateDropNs = now
        val ms = behindUs / 1000
        if (ms > worstLateMs) worstLateMs = ms
    }

    /**
     * Steht der Bild-Thread? Alle [VIDEO_BEAT_MS] ein kurzer Takt auf ihm; kommt er [VIDEO_STALL_MS] oder später dran, war der
     * Thread so lange blockiert oder ohne Rechenzeit (Speicherbereinigung, Aufruf an den Decoder hing, Gerät ausgelastet).
     * Nur während der Wiedergabe (nicht beim Puffern: Da richtet der Thread den Decoder ein).
     */
    private fun watchVideoThread(gen: Int) {
        val beat = object : Runnable {
            var expectedMs = SystemClock.uptimeMillis() + VIDEO_BEAT_MS
            override fun run() {
                if (gen != generation || !running.get()) return
                val now = SystemClock.uptimeMillis()
                val lateMs = now - expectedMs
                if (lateMs >= VIDEO_STALL_MS && !paused && !buffering && renderedFrames > 0) {
                    videoStalls++
                    if (lateMs > worstVideoStallMs) worstVideoStallMs = lateMs
                }
                expectedMs = now + VIDEO_BEAT_MS
                videoHandler?.postDelayed(this, VIDEO_BEAT_MS)
            }
        }
        videoHandler?.postDelayed(beat, VIDEO_BEAT_MS)
    }

    /** Seit wann ununterbrochen gepuffert wird (0 = nicht). */
    @Volatile private var bufferingSinceMs = 0L

    /**
     * Hängt die Wiedergabe länger als [STUCK_LOG_MS] im Puffern (ohne Anhalten), einmal den Zustand ins Protokoll:
     * Vorrat, Zeiten, wo der Ton steht. So lässt sich ein Hänger aus einem Kurzbericht genau zuordnen.
     */
    private fun watchStuck(gen: Int) {
        var logged = false
        val check = object : Runnable {
            override fun run() {
                if (gen != generation || !running.get()) return
                val since = bufferingSinceMs
                if (!logged && buffering && !paused && since > 0 && SystemClock.elapsedRealtime() - since > STUCK_LOG_MS) {
                    logged = true
                    DnaLog.w(TAG, "Hängt seit ${SystemClock.elapsedRealtime() - since} ms im Puffern: ${stateLine()}")
                }
                if (clockRanAway(gen)) return
                videoHandler?.postDelayed(this, 1_000)
            }
        }
        videoHandler?.postDelayed(check, 1_000)
    }

    private val runaway = ClockRunaway()

    /** Läuft die Uhr ohne Ton allen Daten davon (siehe [ClockRunaway]), an der letzten geladenen Stelle neu ansetzen. */
    private fun clockRanAway(gen: Int): Boolean {
        val at = synchronized(lock) {
            if (gen != generation) return false
            val clockUs = if (clock.started) clock.nowUs() else return false
            val alone = !paused && !buffering && !inputEnded && clock.audio != null && !clock.followsAudio && !tunnelActive &&
                videoTrack != null && videoEnabled && surface != null && videoQueue.isEmpty()
            if (!runaway.check(alone, clockUs, lastMediaUs, SystemClock.elapsedRealtime())) return false
            DnaLog.w(TAG, "Uhr ohne Ton lief den Daten ${(clockUs - lastMediaUs) / 1000} ms davon – neu angesetzt: ${stateLineLocked(clockUs)}")
            lastMediaUs
        }
        main.post {
            if (gen != generation || !running.get()) return@post
            stop()
            start(if (live) 0 else at, first = false)
        }
        return true
    }

    /**
     * Warum Bilder verworfen wurden, seit dem Start des Stroms – für das Wiedergabe-Protokoll je Sender, z. B. „zu spät 1200,
     * bis Schlüsselbild 568 (12 Sprünge), Ton-Halte 3, Ton durchgereicht, Decoder 99 %“. Leer, wenn nichts verworfen wurde.
     */
    fun dropDetail(): String {
        if (droppedFrames == 0) return ""
        val parts = ArrayList<String>()
        if (dropLate > 0) parts += "zu spät $dropLate" + if (lateBursts > 0) " in $lateBursts Schüben, bis $worstLateMs ms zurück" else ""
        if (dropToKey > 0) parts += "bis Schlüsselbild $dropToKey" + if (keyJumps > 0) " ($keyJumps Sprünge)" else ""
        if (dropNonRef > 0) parts += "ohne Bezug $dropNonRef"
        if (dropDisplay > 0) parts += "Anzeige zu langsam $dropDisplay"
        if (dropPassed > 0) parts += "Bildfläche voll $dropPassed"
        if (holdCount > 0) parts += "Ton-Halte $holdCount"
        // Uhr ohne Ton: Die Tonausgabe meldete ihre Stelle unglaubwürdig (siehe Clock.verify) – Bild und Ton laufen dann
        // getrennt, und was die Uhr überholt, wird verworfen.
        val distrusts = clock.distrusts
        if (distrusts > 0) parts += "Uhr ohne Ton" + if (distrusts > 1) " ${distrusts}×" else ""
        if (passthrough) parts += "Ton durchgereicht"
        if (videoStalls > 0) parts += "Bild-Thread stand ${videoStalls}× bis $worstVideoStallMs ms"
        if (outputGaps > 0) parts += "Decoder stockte ${outputGaps}× bis $worstOutputGapMs ms"
        if (clockJumps > 0) parts += "Uhr sprang ${clockJumps}× bis $worstClockJumpMs ms vor"
        parts += "Decoder $decoderSpeedPercent %"
        if (displaySpeedPercent < 100) parts += "Anzeige $displaySpeedPercent %"
        videoSetup.takeIf { it.isNotEmpty() }?.let { parts += "eingerichtet $it" }
        return parts.joinToString(", ")
    }

    /** Zustand für das Protokoll (Hänger, Tests). */
    fun stateLine(): String {
        // Uhr vor der Sperre: im Hauptthread (Lebenszeichen, Protokoll) ohne Abfrage der Tonausgabe, siehe [positionUs].
        val clockUs = if (clock.started) positionUs else null
        return stateLineLocked(clockUs)
    }

    private fun stateLineLocked(clockUs: Long?): String = synchronized(lock) {
        fun ms(us: Long?) = us?.takeIf { it != Long.MIN_VALUE && it != Long.MAX_VALUE }?.let { "${it / 1000}" } ?: "–"
        "Bild ${videoQueue.size} (${ms(videoQueue.firstOrNull()?.timeUs)}–${ms(videoQueue.lastOrNull()?.timeUs)} ms), " +
            "Ton ${audioQueue.size} (${ms(audioQueue.firstOrNull()?.timeUs)}–${ms(audioQueue.lastOrNull()?.timeUs)} ms), " +
            "${queuedBytes / 1024} KB, Ziel ${ms(seekTargetUs)} ms, erstes Bild ${ms(videoStartUs)} ms, " +
            "Uhr ${if (clockUs != null) ms(clockUs) + " ms" else "steht"}, Ton: ${if (audioAway) "setzt aus" else if (audioStarted) "läuft" else audioPhase}, " +
            "Bild-Decoder ${videoDecoderName ?: if (softVideo != null) "eigener" else "keiner"}, Ende ${inputEnded}, Start ok ${startBufferReachedLocked(forAudio = true)}" +
            (if (paused) ", angehalten" else "") + (if (buffering) ", puffert" else "")
    }

    fun setVolume(volume: Float) {
        this.volume = volume.coerceIn(0f, 1f)
        currentAudioTrack?.let { runCatching { it.setVolume(this.volume) } }
    }

    fun setSpeed(speed: Float) {
        val s = speed.coerceIn(0.25f, 4f)
        if (s == this.speed) return
        this.speed = s
        applyPlaySpeed()
    }

    /** Live: kurz langsamer, um den Vorrat aufzufüllen (1 = normal). Wirkt zusätzlich zum gewählten Tempo. */
    @Volatile private var catchUp = 1f
    /** Film an 50 Hz mit 25 statt 24 Bildern/s (1 = nein), siehe [FilmPace]. */
    @Volatile private var filmPace = 1f
    /** Diese Tonausgabe macht das Tempo nicht mit: für die Sitzung ohne. */
    private val pace: Float get() = if (speed == 1f && !paceRefused) filmPace else 1f
    /** Tempo, mit dem der Film gerade läuft, damit er zum Display passt (1 = unverändert). */
    val displayPace: Float get() = pace
    /** Tatsächliches Tempo: gewählt × Live-Ausgleich × Anpassung ans Display. */
    private val playSpeed: Float get() = speed * catchUp * pace

    private fun applyPlaySpeed() {
        val s = playSpeed
        clock.setSpeed(s)
        currentAudioTrack?.let { setTrackSpeed(it, s) }
    }

    private fun setTrackSpeed(t: AudioTrack, s: Float) {
        val taken = runCatching {
            t.playbackParams = PlaybackParams().setSpeed(s).setPitch(1f)
            kotlin.math.abs(t.playbackParams.speed - s) < 0.001f
        }.getOrDefault(false)
        // Beim Durchreichen geht es nie: Dort legt der Ton-Thread gleich eine andere Tonausgabe an.
        if (taken || pace == 1f || passthrough || t.channelCount > 2) return
        paceRefused = true
        clock.setSpeed(playSpeed)
        DnaLog.w(TAG, "Film: Tonausgabe nimmt kein anderes Tempo an – weiter mit der Bildrate des Films")
    }

    private var lastPaceCheckMs = 0L

    /** Passt das Tempo des Films noch zum Display? [now]: sofort nachsehen (neue Bildrate), sonst höchstens zweimal je Sekunde. */
    private fun updateFilmPace(now: Boolean = false) {
        if (!config.filmPace || live) return
        val ms = SystemClock.elapsedRealtime()
        if (!now && ms - lastPaceCheckMs < 500) return
        lastPaceCheckMs = ms
        val fps = streamFrameRate.takeIf { it > 0f } ?: earlyFrameRate.takeIf { it > 0f } ?: videoTrack?.frameRate ?: 0f
        val hz = FilmPace.testDisplayHz.takeIf { it > 0f } ?: VsyncSampler.displayHz()
        val wanted = if (tunnelActive) 1f else FilmPace.factor(fps, hz)
        if (wanted == filmPace) return
        filmPace = wanted
        applyPlaySpeed()
        DnaLog.i(TAG, if (wanted == 1f) "Film: läuft wieder im eigenen Tempo (Display ${"%.1f".format(java.util.Locale.GERMANY, hz)} Hz)"
            else "Film: ${"%.3f".format(java.util.Locale.GERMANY, fps)} Bilder/s passen nicht auf ${"%.0f".format(java.util.Locale.GERMANY, hz)} Hz – " +
                "Tempo ${"%.1f".format(java.util.Locale.GERMANY, wanted * 100)} %, jedes Bild gleich lang")
    }

    // ---------------------------------------------------------------- Live: Tempo statt Anhalten, Puffer lernt mit

    /** Hänger beim jetzigen Sender (aus früheren Sitzungen gemerkt), bestimmt Start- und Nachlade-Vorrat. */
    @Volatile private var stalls = 0
    private var streamKey: String? = null
    private var lastStallMs = 0L
    private var lastCatchUpCheckMs = 0L

    /** Vorrat leer gelaufen (Live): beim Sender merken, nächstes Mal mehr puffern. */
    private fun noteStall() {
        if (!live || !config.liveCatchUp) return
        stalls = (stalls + 1).coerceAtMost(MAX_STALL_LEVEL)
        lastStallMs = SystemClock.elapsedRealtime()
        streamKey?.let { key -> synchronized(stallMemory) { stallMemory[key] = stalls } }
        DnaLog.i(TAG, "Live: Vorrat leer – Stufe $stalls (Start ${startBufferUs() / 1000} ms, weiter ab ${resumeBufferUs() / 1000} ms), ${paceText()}")
        SupplyTrace.ranDry { DnaLog.routine(TAG, it) }
    }

    /**
     * Live mit dekodiertem Ton: Wird der Vorrat knapp, mit [CATCH_UP_SLOW] weiter (Ton in gleicher Tonhöhe), bis wieder
     * doppelt so viel da ist – wie ExoPlayer/Streaming-App live. So füllt sich der Vorrat, ohne dass das Bild steht. Läuft ein
     * Sender 10 Minuten ohne Hänger, wird eine Stufe zurückgenommen.
     */
    private fun updateCatchUp() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastCatchUpCheckMs < 500) return
        lastCatchUpCheckMs = now
        if (stalls > 0 && now - lastStallMs > STALL_DECAY_MS) {
            stalls--
            lastStallMs = now
            streamKey?.let { key -> synchronized(stallMemory) { stallMemory[key] = stalls } }
        }
        // Nur Stereo-PCM (Mehrkanal läuft auf manchen Geräten über einen direkten HDMI-Weg ohne Tempo-Änderung).
        val allowed = live && config.liveCatchUp && !passthrough && speed == 1f && audioStarted &&
            (currentAudioTrack?.channelCount ?: 0) in 1..2
        if (!allowed) {
            if (catchUp != 1f) setCatchUp(1f)
            return
        }
        if (buffering) return
        val ahead = synchronized(lock) { bufferedAheadLocked() }
        val low = catchUpLowUs()
        if (catchUp == 1f && ahead < low) setCatchUp(CATCH_UP_SLOW)
        else if (catchUp != 1f && ahead >= low * 2) setCatchUp(1f)
    }

    private fun setCatchUp(factor: Float) {
        catchUp = factor
        applyPlaySpeed()
        DnaLog.i(TAG, if (factor == 1f) "Live: Vorrat wieder voll – normales Tempo" else "Live: Vorrat knapp – Tempo ${(factor * 100).toInt()} %")
    }

    private fun startBufferUs(): Long {
        val base = when {
            !live || !config.liveCatchUp -> config.startBufferUs
            stalls == 0 -> minOf(config.startBufferUs, LIVE_FAST_START_US)
            // Sender mit Hängern (meist trennt der Anbieter die Verbindung): trotzdem schnell starten – höchstens
            // [LIVE_START_MAX_US]. Den größeren Vorrat baut das Tempo (leicht langsamer) während der Wiedergabe auf;
            // früher wartete jedes Umschalten auf solche Sender bis zu 5 s.
            else -> minOf(config.startBufferUs * (2 + stalls) / 2, LIVE_START_MAX_US)
        }
        // 4K (hohe Datenrate): mehr Vorlauf – jede Schwankung der Leitung kostet dort viel mehr Sekunden Bild.
        return if (highBitrate) maxOf(base, UHD_START_US) else base
    }

    // ---------------------------------------------------------------- Datenrate (4K erkennen)

    /** Hohe Datenrate (4K): größere Puffer-Ziele. Aus den ersten Sekunden Bild gemessen, je Strom. */
    @Volatile private var highBitrate = false
    private var rateBytes = 0L
    private var rateFirstUs = Long.MIN_VALUE
    @Volatile private var rateMeasured = false

    // ---------------------------------------------------------------- Startzeit in Abschnitten (für den Kurzbericht)

    @Volatile private var openedAtMs = 0L
    private val startMarks = java.util.Collections.synchronizedSet(HashSet<String>())

    /** Einmal je Stream: wie lange seit open() bis [what] (Verbindung, erste Daten, erstes Bild, Ton läuft). */
    private fun startMark(what: String) {
        val opened = openedAtMs
        if (opened == 0L || !startMarks.add(what)) return
        DnaLog.i(TAG, "Start: $what nach ${SystemClock.elapsedRealtime() - opened} ms")
    }

    /**
     * Bildrate des Stroms aus den Zeitstempeln der Bilder (0 = noch unbekannt). Genauer als gezeigte Bilder zu zählen:
     * Verworfene oder vor dem ersten Schlüsselbild übersprungene Bilder ließen 25 fps wie 24 aussehen – der Fernseher
     * schaltete dann auf den falschen Modus oder blieb bei 60 Hz.
     */
    @Volatile var streamFrameRate = 0f
        private set
    private var fpsCount = 0
    private var fpsMinUs = Long.MAX_VALUE
    private var fpsMaxUs = Long.MIN_VALUE
    /**
     * Schon gezählte Zeitstempel: Jeder zählt nur einmal. Kurzbericht 12.12.: „2 Fast 2 Furious“ (4K, 24 Bilder/s) wurde
     * als 48 fps gemessen – Bilder kamen doppelt (Neuverbinden mit Wiederholung, zweite Ebene) –, der Fernseher blieb auf
     * 50 Hz statt 24 Hz, das Bild ruckelte im 2:3-Takt.
     */
    private val fpsTimes = HashSet<Long>()

    /** Vorläufige Bildrate eines Films aus den ersten Bildern: für das Tempo, bevor der Ton beginnt. */
    @Volatile private var earlyFrameRate = 0f

    private fun resetStreamFps() {
        streamFrameRate = 0f
        fpsCount = 0
        fpsTimes.clear()
        fpsMinUs = Long.MAX_VALUE
        fpsMaxUs = Long.MIN_VALUE
    }

    private fun noteStreamFps(timeUs: Long) {
        if (streamFrameRate > 0f) return
        // Sprung (Neuverbindung, Spulen): neu zählen.
        if (fpsCount > 0 && (timeUs < fpsMinUs - 2_000_000 || timeUs > fpsMaxUs + 2_000_000)) resetStreamFps()
        if (!fpsTimes.add(timeUs) || fpsTimes.size > 4_000) return
        fpsCount++
        fpsMinUs = minOf(fpsMinUs, timeUs)
        fpsMaxUs = maxOf(fpsMaxUs, timeUs)
        val span = fpsMaxUs - fpsMinUs
        if (!live && config.filmPace && earlyFrameRate == 0f && fpsCount >= FilmPace.EARLY_FRAMES + 8) {
            earlyFrameRate = FilmPace.nearest(FilmPace.rateOf(fpsTimes, FilmPace.EARLY_FRAMES), live = false)
            if (earlyFrameRate > 0f) updateFilmPace(now = true)
        }
        // Über mindestens 3 s.
        if (fpsCount < 68 || span < 3_300_000) return
        val fps = FilmPace.rateOf(fpsTimes, 60)
        val rounded = FilmPace.nearest(fps, live)
        if (rounded > 0f) {
            streamFrameRate = rounded
            fpsTimes.clear()
            DnaLog.i(TAG, "Bildrate des Stroms: ${"%.2f".format(fps)} → $rounded fps")
            updateFilmPace(now = true)
        } else resetStreamFps()
    }

    private fun noteVideoRate(sample: Sample) {
        if (rateMeasured) return
        if (rateFirstUs == Long.MIN_VALUE) rateFirstUs = sample.timeUs
        rateBytes += sample.data.size
        val span = sample.timeUs - rateFirstUs
        if (span >= 500_000) {
            rateMeasured = true
            val mbit = rateBytes * 8.0 / span // Bit je µs = Mbit/s
            highBitrate = mbit >= UHD_MBIT || (videoTrack?.height ?: 0) >= 2000
            DnaLog.i(TAG, "Datenrate Bild: ${"%.1f".format(mbit)} Mbit/s" + if (highBitrate) " – 4K-Puffer" else "")
        } else if (span < 0) {
            rateFirstUs = sample.timeUs
            rateBytes = 0
        }
    }

    private fun catchUpLowUs(): Long = LIVE_CATCH_UP_LOW_US * (2 + stalls) / 2 * (if (highBitrate) 2 else 1)

    // ---------------------------------------------------------------- Ton an die Bildwechsel angleichen

    /**
     * Wie mpv „display-resample“ und Kodi „Wiedergabe mit Anzeige synchronisieren“: Uhr (Ton) und Display laufen nie
     * exakt gleich schnell; alle paar Minuten muss dann ein Bild doppelt gezeigt oder ausgelassen werden (Hüpfer). Hier
     * wird gemessen, wo die Bilder relativ zum Bildwechsel liegen, und der Ton um höchstens [SoundPace.MAX_RATE] schneller oder
     * langsamer abgespielt (Abtastrate der Tonausgabe), sodass jedes Bild dauerhaft mittig auf einem Bildwechsel liegt.
     * Nur mit dekodiertem Ton (nicht beim Durchreichen) und normalem Tempo, und nur, solange die Uhr dabei wirklich mitläuft
     * (siehe [SoundPace]). Läuft auf dem Video-Thread.
     */
    private inner class DisplaySync {
        private val pace = SoundPace()
        private var appliedTrack: AudioTrack? = null
        /** Tonausgabe, die eine geänderte Abtastrate abgelehnt hat oder sie nur scheinbar annimmt. */
        private var refusedTrack: AudioTrack? = null
        /** Wie stark der Ton gerade angeglichen ist (%, + = schneller). */
        val appliedPercent: Double get() = pace.rate * 100

        /** Das Bild mit der Zeit [ptsUs] ist laut Uhr um [wantedNs] dran und soll um [targetNs] gezeigt werden. */
        fun onFrame(ptsUs: Long, wantedNs: Long, targetNs: Long) {
            val track = currentAudioTrack
            // Nur Stereo-PCM: Mehrkanal geht auf manchen Geräten (Fire TV, HDMI) über einen direkten Weg, der eine
            // geänderte Abtastrate nicht verträgt – dort blieb der Ton (DD+ dekodiert) stumm.
            // Läuft die Uhr ohne den Ton, änderte ein anderes Tempo nur den Ton: Er liefe dem Bild davon.
            if (!config.displaySync || passthrough || speed * catchUp != 1f || paused || buffering || track == null ||
                track.channelCount > 2 || track === refusedTrack || !clock.followsAudio || paceIgnored >= PACE_IGNORED_MAX
            ) {
                reset(track)
                return
            }
            if (track !== appliedTrack) {
                pace.reset()
                appliedTrack = track
            }
            pace.frame(VsyncSampler.phase(targetNs) ?: return, ptsUs - wantedNs / 1000)
            val wanted = pace.next(SystemClock.elapsedRealtime(), VsyncSampler.periodNs / 1e9) ?: return
            val base = track.sampleRate
            // Android meldet Ablehnung nur über den Rückgabewert: dann für diese Tonausgabe nicht mehr versuchen.
            val result = if (base > 0) runCatching { track.setPlaybackRate(kotlin.math.round(base * (1 + wanted)).toInt()) }.getOrDefault(-1) else -1
            if (result != AudioTrack.SUCCESS) {
                refuse(track)
                DnaLog.w(TAG, "Ton an Bildwechsel angleichen: Tonausgabe lehnt ab ($result) – aus")
            } else if (pace.ignored) {
                refuse(track)
                paceIgnored++
                DnaLog.w(TAG, "Ton an Bildwechsel angleichen: Tonausgabe nimmt das Tempo an, ihre Uhr läuft aber nicht mit – aus, der Ton bleibt im normalen Tempo")
            } else pace.applied(wanted)
        }

        private fun refuse(track: AudioTrack) {
            refusedTrack = track
            runCatching { track.setPlaybackRate(track.sampleRate) }
            pace.reset()
        }

        private fun reset(track: AudioTrack?) {
            if (pace.rate != 0.0 && track != null && track === appliedTrack) runCatching { track.setPlaybackRate(track.sampleRate) }
            pace.reset()
            appliedTrack = null
        }
    }

    private val displaySync = DisplaySync()

    fun selectAudio(track: Track) {
        preferredAudioLanguage = track.language
        // Diese Spur ist schon gewählt, liefert aber nichts: Es bleibt bei der eingesprungenen, bis sie wieder da ist.
        if (synchronized(lock) { track == audioInsteadOf }) return
        if (!live && seekable) {
            audioTrack = track
            // Film: Der Vorrat hat nur Ton der alten Spur – an derselben Stelle neu lesen.
            seekTo(positionUs)
        } else synchronized(lock) {
            // Live: Den Ton der anderen Spuren gibt es schon ([spareAudio]) – ab der jetzigen Stelle weiter.
            audioInsteadOf = null
            changeAudioLocked(track, if (clock.started) clock.nowUs() else seekTargetUs)
        }
        listener.onTracks(videoTrack, audioTracks, textTracks, track)
    }

    // ---------------------------------------------------------------- andere Tonspuren (Live)

    /** Live: Ton der nicht gewählten Spuren (nur unter [lock]). */
    private val spareAudio = SpareAudio()
    /** Die gewählte Spur, solange eine andere für sie einspringt (nur unter [lock]). */
    private var audioInsteadOf: Track? = null
    /** Bis hierhin lieferte die laufende Tonspur (Zeit im Strom; MIN = noch nichts). */
    private var audioHeardUs = Long.MIN_VALUE

    /** Ab [fromUs] spielt [track]; was von der bisherigen Spur danach schon da ist, wandert in die Ablage. Nur unter [lock]. */
    private fun changeAudioLocked(track: Track, fromUs: Long) {
        val before = ArrayList<Sample>()
        while (audioQueue.isNotEmpty() && audioQueue.last().timeUs >= fromUs) before += audioQueue.removeLast().also { queuedBytes -= it.data.size }
        before.asReversed().forEach { spareAudio.add(it, fromUs) }
        audioTrack = track
        audioHeardUs = Long.MIN_VALUE
        spareAudio.take(track, fromUs).forEach { sample ->
            audioQueue.addLast(sample)
            queuedBytes += sample.data.size
            audioHeardUs = sample.timeUs + sample.durationUs
        }
        lock.notifyAll()
    }

    /**
     * Live: Ton einer nicht gewählten Spur aufheben. Liefert die gewählte seit 3 s nichts mehr, springt diese ein; kommt die
     * gewählte wieder, geht es mit ihr weiter.
     */
    private fun keepOtherAudio(sample: Sample, gen: Int) {
        val track = sample.track
        var note = ""
        val mine = owned(gen) {
            val chosen = audioTrack ?: return@owned
            spareAudio.add(sample, (if (clock.started) clock.nowUs() else seekTargetUs) - 500_000)
            // Noch gar kein Ton der gewählten Spur, oder ein Zeitsprung: ab hier zählen.
            if (audioHeardUs == Long.MIN_VALUE || audioHeardUs - sample.timeUs > JUMP_US) audioHeardUs = sample.timeUs
            if (track == audioInsteadOf) {
                if (spareAudio.backDue(track)) {
                    audioInsteadOf = null
                    changeAudioLocked(track, spareAudio.firstUs(track) ?: sample.timeUs)
                    note = "Ton: Spur ${track.id} liefert wieder"
                }
            } else if (audioInsteadOf == null && spareAudio.takeOverDue(track, audioHeardUs) && canPlayAudio(track.codec)) {
                audioInsteadOf = chosen
                changeAudioLocked(track, audioHeardUs)
                note = "Ton: Spur ${chosen.id} liefert nichts mehr – weiter mit Spur ${track.id} (${track.codec})"
            }
        }
        if (!mine || note.isEmpty()) return
        DnaLog.w(TAG, note)
        listener.onTracks(videoTrack, audioTracks, textTracks, track)
    }

    fun setPreferredAudioLanguage(language: String?) {
        preferredAudioLanguage = language
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        VsyncSampler.remove()
        synchronized(lock) {
            // Unter der Sperre: Was die alten Threads danach noch abgeben wollen, weist [owned] ab.
            generation++
            videoQueue.clear()
            takenPictures.forget()
            audioQueue.clear()
            spareAudio.clear()
            // Springt gerade eine andere Tonspur ein, gilt nach dem Neuverbinden wieder die gewählte: Sonst bliebe es für immer bei
            // der Aushilfe, womöglich in einer anderen Sprache.
            audioInsteadOf?.let { audioTrack = it }
            audioInsteadOf = null
            audioHeardUs = Long.MIN_VALUE
            queuedBytes = 0
            lock.notifyAll()
        }
        source.stop()
        audioThread?.interrupt()
        previousAudioThread = audioThread
        audioThread = null
        // Freigabe läuft auf dem alten Video-Thread weiter: zählen, damit der nächste Decoder darauf warten kann.
        videoThread?.let { old ->
            val ticket = decoderReleases.begin()
            val posted = old.handler.post {
                try {
                    releaseVideo()
                } finally {
                    decoderReleases.done(ticket)
                    old.quitSafely()
                }
            }
            if (!posted) decoderReleases.done(ticket)
        }
        videoThread = null
    }

    /** Alles freigeben (auch die Datenquelle eines Films). */
    fun release() {
        stop()
        closeSource()
    }

    private fun closeSource() = source.close()

    private fun alive(gen: Int) = running.get() && gen == generation

    /**
     * [block] nur ausführen, wenn der Strom [gen] noch der laufende ist – zusammen mit [stop] unteilbar. Lese-, Bild- und
     * Ton-Thread laufen nach dem Spulen oder Umschalten noch einen Moment weiter. Früher prüften sie vorher und gaben danach
     * ab: Lag das Spulen dazwischen, kam ein altes Tonstück in den neuen Vorrat, oder ein altes Bild stellte die neue Uhr auf
     * die alte Stelle. Bild und Ton liefen dann bis zum Filmende auseinander (Rundgang 23.12.: 40 s und 108 s).
     */
    private inline fun owned(gen: Int, block: () -> Unit): Boolean = synchronized(lock) {
        if (gen != generation) return false
        block()
        true
    }

    /** Ende des Films erreicht (vom Player regelmäßig abgefragt). */
    fun checkEnded(): Boolean {
        if (!inputEnded || endedSent) return endedSent
        val empty = synchronized(lock) { videoQueue.isEmpty() && audioQueue.isEmpty() }
        if (empty && (!clock.started || positionUs >= lastMediaUs - 150_000)) {
            endedSent = true
            brokenReason?.let { listener.onError(it, fatal = true) } ?: listener.onEnded()
        }
        return endedSent
    }

    private fun markEnded(gen: Int, broken: String? = null) {
        val mine = owned(gen) {
            if (broken != null) brokenReason = broken
            inputEnded = true
            lock.notifyAll()
        }
        if (mine) videoHandler?.post { feedVideo() }
    }

    /**
     * Filme: vorübergehend weiter vorausladen (µs, 0 = wie eingestellt), z. B. solange Untertitel am Ton ausgerichtet
     * werden – der vorausgeladene Ton wird nebenbei ausgewertet. Die Grenze in Bytes ([Config.maxBufferBytes]) gilt weiter.
     */
    @Volatile var extraReadAheadUs = 0L
        set(value) {
            field = value
            synchronized(lock) { lock.notifyAll() }
        }

    /** Eine Prüfung für die ganze Wiedergabe (fragt das System höchstens alle 2 s – nicht bei jeder Probe). */
    private val memoryHeadroom by lazy { appContext?.let { de.ayutv.player.MemoryHeadroom(it) } }

    /** Vorrat voll: warten statt weiterlesen (begrenzter Speicher, auch bei 4K). */
    private fun waitForRoom(gen: Int, limitUs: Long) {
        val headroomOk = memoryHeadroom?.ok() ?: true
        val effectiveMaxBytes = if (headroomOk) config.maxBufferBytes else (config.maxBufferBytes * 2 / 3)
        var waitingSince = 0L
        synchronized(lock) {
            while (alive(gen) && (queuedBytes > effectiveMaxBytes ||
                    bufferedAheadLocked() > (if (live) limitUs else maxOf(limitUs, extraReadAheadUs)) && !starvedLocked())) {
                if (waitingSince == 0L) waitingSince = SystemClock.elapsedRealtime()
                lock.wait(50)
            }
        }
        if (live && waitingSince != 0L) SupplyTrace.waitedForRoom(SystemClock.elapsedRealtime() - waitingSince)
    }

    /**
     * Film: Eine Spur hat reichlich Vorrat, von der anderen (Bild oder Ton) liegt fast nichts vor – sie folgt in der Datei erst
     * weiter hinten. Dann weiterlesen (die Grenze in Bytes gilt weiter). Früher galt der Vorrat als voll, gelesen wurde nur
     * noch im Takt der Wiedergabe: Der Ton lief, das Bild kam nicht, nach 25 s brach der Film ab (Kurzbericht 22.12.).
     */
    private fun starvedLocked(): Boolean {
        if (live || inputEnded) return false
        val now = if (clock.started) clock.nowUs() else seekTargetUs
        return videoTrack != null && videoEnabled && trackStarved(videoQueue.lastOrNull()?.timeUs, now) ||
            audioTrack != null && trackStarved(audioQueue.lastOrNull()?.timeUs, now)
    }

    private fun handleTracks(tracks: List<Track>) {
        // Mehrere Bildspuren (Vorschau, zweite Fassung): die als Standard markierte, sonst die größte.
        val v = tracks.filter { it.codec.kind == Kind.VIDEO }.let { videos ->
            videos.filter { it.isDefault }.ifEmpty { videos }.maxByOrNull { it.width.toLong() * it.height }
        }
        val audios = tracks.filter { it.codec.kind == Kind.AUDIO }
        val texts = tracks.filter { it.codec.kind == Kind.TEXT }
        // Meldet der Strom seine Spuren erneut, bleibt es bei der Bildspur, die Bilder liefert (siehe switchToFilledVideo).
        val shown = videoTrack
        videoTrack = if (shown != null && videoSamples > 0) tracks.firstOrNull { it.id == shown.id && it.codec == shown.codec } ?: v else v
        audioTracks = audios
        textTracks = texts
        val current = audioTrack
        if (current == null || current !in audios) synchronized(lock) {
            audioTrack = chooseAudio(audios)
            audioInsteadOf = null
            audioHeardUs = Long.MIN_VALUE
        }
        decideTunneling(videoTrack)
        updateFilmPace(now = true)
        listener.onTracks(videoTrack, audios, texts, audioTrack)
    }

    // ---------------------------------------------------------------- Tunneling (Option)

    /**
     * Tunneling in diesem Strom: Der Bild-Decoder zeigt die Bilder selbst, im Takt der Tonausgabe (gemeinsame
     * Hardware-Uhr) – wie Kodi/ExoPlayer „Tunneling“. Weniger Rechenlast bei 4K, sehr gleichmäßig. Nur, wenn eingeschaltet,
     * ein Decoder des Geräts es kann und es in dieser Sitzung nicht schon gescheitert ist.
     */
    @Volatile private var tunnelActive = false
    private var audioSessionId = 0

    private fun decideTunneling(video: Track?) {
        tunnelActive = false
        if (!config.tunneling || tunnelBroken || android.os.Build.VERSION.SDK_INT < 23 || video == null) return
        if (!supportsTunneling(video.codec.mime)) return

        // MediaTek + 4K HEVC: Tunneling ist oft instabil und führt zu Decoder-Crashes
        val isMtk = android.os.Build.HARDWARE.contains("mt", true) ||
                android.os.Build.BOARD.contains("mt", true)
        val isProblematic = isMtk && video.codec == Codec.HEVC &&
                (video.width >= 3000 || video.height >= 2000)
        if (isProblematic) {
            DnaLog.i(TAG, "Tunneling für MediaTek 4K HEVC deaktiviert")
            return
        }

        if (audioSessionId == 0) {
            audioSessionId = runCatching {
                (appContext?.getSystemService(android.content.Context.AUDIO_SERVICE) as? android.media.AudioManager)?.generateAudioSessionId() ?: 0
            }.getOrDefault(0)
        }
        tunnelActive = audioSessionId > 0
        if (tunnelActive) DnaLog.i(TAG, "Tunneling an (Sitzung $audioSessionId)")
    }

    /** Tunneling gescheitert: für die Sitzung aus und ohne neu starten. */
    private fun tunnelFailed(reason: String) {
        if (tunnelBroken) return
        tunnelBroken = true
        tunnelActive = false
        DnaLog.w(TAG, "Tunneling gescheitert ($reason) – weiter ohne")
        listener.onInfo("Tunneling klappt hier nicht ($reason) – weiter ohne")
        main.post {
            if (!running.get()) return@post
            val at = positionUs
            stop()
            start(at, first = false)
        }
    }

    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    private fun audioAttributes(): AudioAttributes = if (tunnelActive) {
        AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
            .setFlags(AudioAttributes.FLAG_HW_AV_SYNC).build()
    } else ATTRIBUTES

    private fun AudioTrack.Builder.withSession(): AudioTrack.Builder = apply { if (tunnelActive) setSessionId(audioSessionId) }

    /** Ton: bevorzugte Sprache, dann ein Format, das dieses Gerät spielt (dekodiert oder durchreicht). */
    private fun chooseAudio(audios: List<Track>): Track? {
        val playable = audios.filter { canPlayAudio(it.codec) }.ifEmpty { audios }
        val language = preferredAudioLanguage?.lowercase()
        return playable.firstOrNull { language != null && sameLanguage(it.language, language) }
            ?: playable.firstOrNull { it.isDefault } ?: playable.firstOrNull()
    }

    private fun handleSample(sample: Sample, gen: Int) {
        if (gen != generation) return
        val track = sample.track
        when (track.codec.kind) {
            Kind.TEXT -> {
                runCatching { listener.onText(sample) }
                return
            }
            Kind.VIDEO -> {
                if (!videoEnabled) return
                if (track != videoTrack && !switchToFilledVideo(sample)) return
                videoSamples++
                if (sample.keyframe) videoKeyframes++
            }
            Kind.AUDIO -> {
                if (track != audioTrack) {
                    if (live) keepOtherAudio(sample, gen)
                    return
                }
                audioTap?.let { tap -> runCatching { tap(sample) } }
            }
        }
        if (track.codec.kind == Kind.VIDEO) {
            if (sample.keyframe) startMark("erstes Schlüsselbild empfangen") else startMark("erste Bilddaten")
            noteVideoRate(sample)
            noteStreamFps(sample.timeUs)
        }
        // Erst hier entscheidet sich, ob die Probe noch gilt: Bis hierher (Ton-Auswertung) vergehen Millisekunden.
        val mine = owned(gen) {
            val end = sample.timeUs + sample.durationUs
            if (track.codec.kind == Kind.VIDEO) {
                videoQueue.addLast(sample)
                newestVideoUs = sample.timeUs
            } else {
                audioQueue.addLast(sample)
                audioHeardUs = end
            }
            queuedBytes += sample.data.size
            if (end > lastMediaUs) lastMediaUs = end
            lock.notifyAll()
        }
        if (mine && track.codec.kind == Kind.VIDEO) videoHandler?.post { feedVideo() }
    }

    /** Die gewählte Bildspur ist leer, eine andere liefert Bilder: auf diese wechseln, ab ihrem nächsten Schlüsselbild. */
    private fun switchToFilledVideo(sample: Sample): Boolean {
        if (videoSamples > 0 || ++otherVideoSamples < OTHER_VIDEO_SAMPLES || !sample.keyframe) return false
        DnaLog.w(TAG, "Bild: Spur ${videoTrack?.id} ohne Daten – weiter mit Spur ${sample.track.id}")
        videoTrack = sample.track
        listener.onTracks(sample.track, audioTracks, textTracks, audioTrack)
        return true
    }

    /** Es kommen (noch) keine Bilddaten an, der Ton läuft aber: kein Fehler, das Bild beginnt später. */
    val waitingForVideoData: Boolean get() = videoSamples == 0 && audioStarted && !inputEnded

    /** Warum noch kein Bild da ist – für die Fehlermeldung und den Kurzbericht. */
    fun noPictureReason(): String {
        val decoder = videoDecoderName
        val counts = synchronized(lock) { "Bild $videoSamples empfangen/${videoQueue.size} im Vorrat, Ton ${audioQueue.size}, ${queuedBytes / 1024} KB" }
        return when {
            videoSamples == 0 && !audioStarted && synchronized(lock) { audioQueue.isEmpty() } -> "keine Daten empfangen"
            videoSamples == 0 -> "Datei liefert nur Ton"
            surface == null -> "keine Bildfläche"
            videoKeyframes == 0 -> "kein Schlüsselbild"
            decoder == null -> "Decoder nicht gestartet"
            else -> "$decoder liefert nichts"
        } + " · $counts"
    }

    /**
     * Für den eigenen Ton-Decoder: an [first] die direkt folgenden kleinen Pakete derselben Spur anhängen (bis ~20 ms
     * bzw. 64 KB), solange sie schon im Vorrat liegen. Nur für Formate, deren Rahmen der Parser im Decoder trennt.
     */
    private fun gatherSmall(first: Sample): ByteArray {
        if (first.data.size > GATHER_BYTES / 4) return first.data
        var parts: ArrayList<ByteArray>? = null
        var total = first.data.size
        synchronized(lock) {
            while (true) {
                val next = audioQueue.firstOrNull() ?: break
                if (next.track != first.track || next.timeUs - first.timeUs >= GATHER_US || total + next.data.size > GATHER_BYTES) break
                audioQueue.removeFirst()
                queuedBytes -= next.data.size
                val list = parts ?: ArrayList<ByteArray>().also { it += first.data; parts = it }
                list += next.data
                total += next.data.size
            }
            if (parts != null) lock.notifyAll()
        }
        val all = parts ?: return first.data
        val out = ByteArray(total)
        var at = 0
        for (p in all) {
            System.arraycopy(p, 0, out, at, p.size)
            at += p.size
        }
        return out
    }

    /** [nowUs]: schon bekannte Wiedergabestelle (Hauptthread), sonst fragt die Uhr. */
    private fun bufferedAheadLocked(nowUs: Long? = null): Long {
        val now = nowUs ?: if (clock.started) clock.nowUs() else seekTargetUs
        fun ahead(q: ArrayDeque<Sample>) = q.lastOrNull()?.let { (it.timeUs - now).coerceAtLeast(0) } ?: 0L
        val v = ahead(videoQueue)
        val a = ahead(audioQueue)
        return when {
            audioTrack == null -> v
            videoTrack == null -> a
            else -> maxOf(v, a)
        }
    }

    private fun startBufferReached(): Boolean = synchronized(lock) { startBufferReachedLocked() }

    /** Wie weit der Ton-Vorrat über die Uhr hinausreicht (µs); nur unter [lock]. */
    private fun audioAheadLocked(): Long {
        val now = if (clock.started) clock.nowUs() else seekTargetUs
        return audioQueue.lastOrNull()?.let { (it.timeUs - now).coerceAtLeast(0) } ?: 0L
    }

    /**
     * Liegen noch Bilder im Vorrat? Sonst kommen sie vom Netz zu spät, nicht vom Decoder, und Auslassen brächte nichts. Am Ende des Films ist der Vorrat auch
     * fast leer, aber da kommt nichts mehr: Dort waren bis 0.80.5 die letzten Bilder zu spät zu sehen.
     */
    private fun stocked(): Boolean = inputEnded || synchronized(lock) { videoQueue.size } >= HURRY_MIN_QUEUE

    /**
     * [forAudio]: Der Ton prüft, ob ab dem ersten gezeigten Bild genug Vorrat da ist. Der Bild-Decoder (der dieses erste
     * Bild erst liefert) prüft wie bisher ab dem ersten Bild im Vorrat.
     */
    private fun startBufferReachedLocked(forAudio: Boolean = false): Boolean {
        if (clock.started || inputEnded) return true
        val first = minOf(videoQueue.firstOrNull()?.timeUs ?: Long.MAX_VALUE, audioQueue.firstOrNull()?.timeUs ?: Long.MAX_VALUE)
        val last = maxOf(videoQueue.lastOrNull()?.timeUs ?: Long.MIN_VALUE, audioQueue.lastOrNull()?.timeUs ?: Long.MIN_VALUE)
        // Mit Bild: Der Vorrat zählt erst ab dem ersten gezeigten Bild (davor liegende Bilder bis zum Schlüsselbild und
        // der Ton dazu werden ohnehin verworfen). Sonst war der Vorrat beim Start nur scheinbar da – gleich danach
        // „Vorrat leer“ (Kurzbericht Fire TV 11.11., 18:25). Kommt kein Bild, nach [VIDEO_START_WAIT_MS] wie bisher.
        val withVideo = forAudio && showsPicture
        if (withVideo && videoStartUs == Long.MIN_VALUE && SystemClock.elapsedRealtime() - openedAtMs < VIDEO_START_WAIT_MS) return false
        val from = maxOf(first, seekTargetUs, if (withVideo) videoStartUs else Long.MIN_VALUE)
        // Live mit Bild: erst starten, wenn die Datenrate gemessen ist (4K braucht mehr Vorlauf als die schnelle Vorgabe).
        if (live && videoTrack != null && videoEnabled && !rateMeasured && queuedBytes < config.maxBufferBytes / 2 && audioQueue.size < 200) return false
        val frameLimit = if (highBitrate) 180 else 90
        return (last != Long.MIN_VALUE && last - from >= startBufferUs()) || videoQueue.size > frameLimit || audioQueue.size > 400 ||
            queuedBytes > config.maxBufferBytes / 2
    }

    // ================================================================ Bild

    private fun restartVideoDecoder() {
        videoHandler?.post { releaseVideo() }
    }

    /**
     * Bild-Decoder frisch anlegen, im selben Strom ab dem nächsten Schlüsselbild (wie beim Wechsel der Bildfläche) –
     * etwa wenn die Bild-Probe des Players nur noch eine lila oder grüne Fläche in der Bildfläche findet, während der
     * Decoder weiter „Bilder“ liefert (Kurzbericht 12.12.).
     */
    fun restartVideo(reason: String) {
        videoHandler?.post {
            if (video == null && softVideo == null) return@post
            DnaLog.w(TAG, "Bild-Decoder neu: $reason")
            releaseForNext()
            feedVideo()
        }
    }

    /**
     * Notlösung für diesen Strom: selbst dekodieren (FFmpeg), weil der Decoder des Geräts hängt oder nur leere Bilder liefert.
     * false: geht hier nicht (Fernseher-Stick, 4K, Format).
     */
    fun switchToSoftwareVideo(reason: String): Boolean {
        val cfg = videoConfig ?: return false
        // Sticks: erst die App neu starten (räumt den Decoder ab), siehe PlayerActivity.onDecoderHung.
        if (softVideo != null || isTv && !hardwareBlocked() || !emergencySoftwareSupported(cfg)) return false
        return videoHandler?.post {
            if (surface == null) return@post
            DnaLog.w(TAG, "Bild: eigener Software-Decoder statt des Geräts: $reason")
            emergencySoftware = true
            releaseForNext()
            useSoftwareVideo = true
            feedVideo()
        } == true
    }

    /** Läuft gerade ein Lebenszeichen auf dem Bild-Thread? Und so viele Nachfragen lang steht er schon. */
    @Volatile private var pingOpen = false
    private var stuckTicks = 0
    private var pingGeneration = -1

    /**
     * Hängt der Decoder des Geräts mitten in diesem Strom (beim Anlegen, beim Ersetzen, beim Ausgeben)? Der Bild-Thread steht
     * dann selbst und kann es nicht melden – der Player fragt jede Sekunde. Gezählt werden die Nachfragen, nicht die Zeit: War
     * die ganze App kurz eingefroren, ist das kein Hänger.
     */
    fun checkDecoderStuck(): Boolean {
        val handler = videoHandler
        // Anderer Strom, anderer Thread: von vorn.
        if (pingGeneration != generation) {
            pingGeneration = generation
            stuckTicks = 0
            pingOpen = false
        }
        if (!running.get() || surface == null || softVideo != null || hardwareBlocked() || handler == null) {
            stuckTicks = 0
            pingOpen = false
            return false
        }
        if (!pingOpen) {
            stuckTicks = 0
            pingOpen = true
            if (!handler.post { pingOpen = false }) pingOpen = false
        } else stuckTicks++
        return stuckTicks >= (if (decoderReleases.hung) 2 else STUCK_TICKS)
    }

    /** Start des Stroms (siehe [generation]), für den der hängende Decoder schon gemeldet ist. */
    private var hungGeneration = -1
    private var hungConfirmed = false
    /** Gilt für den laufenden Strom, siehe [switchToSoftwareVideo]. */
    @Volatile private var emergencySoftware = false

    /** Auf dem Video-Thread: Proben an den Decoder geben, ihn bei Bedarf anlegen. Wirft nie. */
    private fun feedVideo() {
        try {
            feedVideoUnsafe()
        } catch (e: Exception) {
            DnaLog.w(TAG, "Bild: ${e.message}")
            releaseVideo()
            listener.onInfo("Bild-Decoder gestört (${e.javaClass.simpleName})")
        }
    }

    private fun feedVideoUnsafe() {
        // Noch ein Auftrag des alten Bild-Threads (gespult, umgeschaltet): Der Vorrat gehört schon dem neuen.
        val gen = ownPictureThread()?.gen ?: return
        if (!running.get() || gen != generation) return
        val target = surface ?: return
        // Software-Decoder läuft: er holt sich die Bilder selbst (eigener Thread).
        if (softVideo != null) return
        var decoder = video
        if (decoder == null) {
            val first = synchronized(lock) {
                // Bis zum ersten Schlüsselbild alles verwerfen (Parametersätze darin merken).
                while (videoQueue.isNotEmpty() && !videoQueue.first().keyframe) {
                    val dropped = videoQueue.removeFirst()
                    queuedBytes -= dropped.data.size
                    noteParameterSets(dropped)
                }
                videoQueue.firstOrNull()
            } ?: return
            // Film nach dem Spulen: Das Schlüsselbild liegt vor der Zielstelle (bei 4K oft 5 s und mehr). Den Decoder gleich
            // anlegen und die Bilder bis zur Zielstelle schon dekodieren (und verwerfen), während der Rest noch lädt – wie
            // ExoPlayer. Früher wartete er auf den ganzen Startvorrat hinter der Zielstelle und dekodierte erst danach:
            // Spulen in 4K dauerte über die langsame Leitung 10–13 s (Kurzbericht Fire TV 14.11.: „Bild-Decoder keiner“).
            // Die Uhr startet wie bisher erst mit genug Vorrat (der Ton wartet darauf).
            val prerollSeek = !live && first.timeUs < seekTargetUs - 1_000
            if (!prerollSeek && !startBufferReached()) return
            // Schlüsselbild ohne eigene Parametersätze: mit den zuletzt gesehenen (der Decoder bekommt sie als csd).
            val baseCfg = VideoConfig.forTrack(first.track, first.data)
                ?: parameterSets?.takeIf { parameterSetsTrack == first.track }?.let { VideoConfig.forTrack(first.track, it + first.data) }
                ?: run {
                    synchronized(lock) { videoQueue.removeFirstOrNull()?.let { queuedBytes -= it.data.size; noteParameterSets(it) } }
                    if (videoNoConfigLogged++ == 0) DnaLog.w(TAG, "Bild: Schlüsselbild ohne Parametersätze (${first.track.codec}) – warte auf das nächste")
                    videoHandler?.post { feedVideo() }
                    return
                }
            // Dolby Vision (RPU im Bild): Profil 5 braucht den Dolby-Vision-Decoder oder die Umrechnung der App (siehe DvColor).
            val cfg = if (baseCfg.mime == Codec.HEVC.mime) {
                runCatching { DolbyVision.profileOf(first.data) }.getOrNull()?.let { baseCfg.copy(dvProfile = it) } ?: baseCfg
            } else baseCfg
            if (cfg != videoConfig) {
                videoConfig = cfg
                dvDecoderNames = cfg.dvProfile?.takeIf { cfg.dolbyVisionColors }?.let { dolbyVisionDecoders(it).toSet() }.orEmpty()
                dvNoticeShown = false
                // Ohne Dolby-Vision-Decoder rechnet die Grafik die Farben um. Kann sie die rohen Bildwerte des Geräte-Decoders
                // nicht lesen, dekodiert die App gleich selbst: langsamer, aber mit richtigen Farben.
                val ownForDv = cfg.dolbyVisionColors && !GlDolbyVision.external && softVideoSupported(cfg)
                cfg.dvProfile?.let { profile ->
                    val which = if (profile > 0) "Profil $profile" else "Profil unbekannt"
                    DnaLog.i(TAG, "Bild: Dolby Vision $which – " + when {
                        dvDecoderNames.isNotEmpty() -> "Dolby-Vision-Decoder ${dvDecoderNames.joinToString()} zuerst"
                        ownForDv -> "Farben rechnet die App um, mit dem eigenen Decoder"
                        cfg.dolbyVisionColors && GlDolbyVision.external -> "Farben rechnet die App über die Grafik um"
                        cfg.dolbyVisionColors -> "kein Dolby-Vision-Decoder, und die Grafik kann die Farben nicht umrechnen"
                        else -> "Grundbild (HDR10/SDR) über den HEVC-Decoder, Dolby-Vision-Daten bleiben draußen"
                    })
                }
                videoCandidates = (dvDecoderNames.toList() + if (ownForDv) emptyList<String>() else decoderCandidates(cfg)).distinct()
                videoCandidateIndex = 0
                createRetried = false
                createRetryAt = 0L
                videoFailures = 0
                // Scheiterten die Decoder des Geräts an genau dieser Art Bild schon einmal (etwa 4K HDR10 auf MediaTek):
                // gleich der eigene – sonst kostet jeder Senderwechsel wieder mehrere Sekunden Fehlversuche.
                // 10-Bit-H.264, das kein Decoder im Gerät kann: gleich der eigene (die anderen bleiben sonst ~20 s stumm).
                val noDecoder = cfg.h264HighProfile && videoCandidates.isEmpty()
                val must = NativeVideo.preferred(cfg.mime) && softVideoSupported(cfg) || ownForDv && dvDecoderNames.isEmpty() ||
                    (noDecoder || hardwareFailedRecently(softwareKey(cfg, live))) && softVideoSupported(cfg) ||
                    emergencySoftware && emergencySoftwareSupported(cfg)
                val better = if (must) null else contestFor(cfg)
                useSoftwareVideo = must || better != null
                if (noDecoder) DnaLog.i(TAG, "Bild: H.264 mit ${cfg.bitDepth} Bit, Farbformat ${cfg.chroma} – kein Decoder im Gerät" +
                    (if (useSoftwareVideo) ", eigener Software-Decoder" else ""))
                else if (better != null) DnaLog.i(TAG, "Bild: ${videoCandidates.firstOrNull()} zeigte hiervon nur ${better.toInt()} Bilder je Sekunde, der eigene Decoder mehr – gleich der eigene")
                else if (useSoftwareVideo && NativeVideo.preferred(cfg.mime)) DnaLog.i(TAG, "Bild: ${cfg.mime} dekodiert die App selbst")
                else if (useSoftwareVideo && !ownForDv) DnaLog.i(TAG, "Bild: Decoder des Geräts scheiterten hieran schon – gleich eigener Software-Decoder")
                val sps = if (cfg.mime == Codec.HEVC.mime) cfg.csd0?.let { runCatching { de.ayutv.player.HevcSps.find(it)?.describe() }.getOrNull() } else null
                DnaLog.i(TAG, "Bild: ${cfg.mime} ${cfg.width}×${cfg.height} ${cfg.bitDepth} Bit" + (sps?.let { " · HEVC-Kopf: $it" } ?: "") +
                    " · Decoder-Reihenfolge: ${videoCandidates.joinToString()}")
                if (videoCandidates.isEmpty() && !softVideoSupported(cfg)) {
                    listener.onError("Kein Bild-Decoder für ${cfg.mime} ${cfg.width}×${cfg.height}" +
                        (if (cfg.bitDepth > 8) " mit ${cfg.bitDepth} Bit" else "") + " auf diesem Gerät", fatal = true)
                    return
                }
            }
            // Tunneling zeigt die Bilder am Player vorbei – dort lassen sich die Farben nicht umrechnen.
            if (tunnelActive && cfg.dolbyVisionColors && (useSoftwareVideo || videoCandidates.getOrNull(videoCandidateIndex) !in dvDecoderNames)) {
                tunnelFailed("Dolby Vision wird umgerechnet")
                return
            }
            // Zweiter Versuch nach einem belegten Decoder: erst nach der Wartezeit (Proben rufen feedVideo laufend auf).
            if (!useSoftwareVideo && SystemClock.elapsedRealtime() < createRetryAt) return
            // Der vorige Stream oder Player gibt seinen Decoder noch frei – der 4K-Decoder des Fire TV ist nur einmal da, und er hält die Bildfläche.
            // Kurz darauf warten, statt mit „zu hohe Anforderungen“ zu scheitern: Sonst brach der erste Start eines
            // 4K-Films ab und erst der zweite lief.
            // Der eigene Decoder zeichnet in seinem Thread und hält sie, bis der zu Ende ist. Darauf wartete hier niemand: Beim Wechsel zurück war sie noch belegt, der
            // Decoder des Geräts wurde abgelehnt und lief erst beim zweiten Versuch, mit halbem Arbeitstakt (Gerätetest 02.01., jedes Mal).
            val waited = decoderReleases.await(DECODER_RELEASE_WAIT_MS).let { it + softDrawing.await((DECODER_RELEASE_WAIT_MS - it).coerceAtLeast(0)) }
            if (waited > 1) DnaLog.i(TAG, "Bild: auf die Freigabe des vorigen Decoders gewartet ($waited ms)")
            // Inzwischen wieder gespult: Der Vorrat gehört dem nächsten.
            if (gen != generation) return
            if (useSoftwareVideo) {
                // Noch nicht fertig, aber auch noch nicht als hängend erkannt: gleich noch einmal nachsehen.
                if (decoderReleases.oldestMs() > 0 && !decoderReleases.hung) videoHandler?.postDelayed({ feedVideo() }, 100)
                else startSoftVideo(cfg, target, gen)
                return
            }
            val name = videoCandidates.getOrNull(videoCandidateIndex) ?: run {
                if (softVideoSupported(cfg)) {
                    useSoftwareVideo = true
                    startSoftVideo(cfg, target, gen)
                } else listener.onError("Bild-Decoder scheitern an ${cfg.mime} ${cfg.width}×${cfg.height}", fatal = true)
                return
            }
            // Kommt der vorige gar nicht mehr zurück, ist der Decoder des Geräts blockiert. Ein weiterer daneben lieferte nur
            // leere (grüne) Bilder und riss die ganze Bildausgabe des Fire TV mit. Deshalb nie einen zweiten anlegen: Handys
            // dekodieren bis Full HD selbst. Sticks starten erst die App neu (der Player entscheidet das) und dekodieren danach selbst.
            if (isHardwareName(name)) {
                val hung = decoderReleases.hung
                // War die App kurz eingefroren, sieht eine gerade fertige Freigabe wie ein Hänger aus: ein zweites Mal nachsehen.
                if (hung && !hungConfirmed && !hardwareBlocked()) {
                    hungConfirmed = true
                    videoHandler?.postDelayed({ feedVideo() }, 500)
                    return
                }
                if (!hung) hungConfirmed = false
                if (hung || hardwareBlocked()) {
                    // Jede weitere Probe ruft hier an, bis der Player angehalten hat: einmal melden genügt.
                    if (hungGeneration == generation) return
                    hungGeneration = generation
                    DnaLog.w(TAG, if (hung) "Bild: Der vorige Decoder hängt seit ${decoderReleases.oldestMs() / 1000} s – kein neuer daneben"
                        else "Bild: Der Decoder des Geräts hing und bleibt aus, bis das Gerät neu startet")
                    if ((!isTv || hardwareBlocked()) && emergencySoftwareSupported(cfg)) {
                        emergencySoftware = true
                        useSoftwareVideo = true
                        startSoftVideo(cfg, target, gen)
                        return
                    }
                    // Format, das der eigene nicht kann (VP9, AV1): dann der Software-Decoder von Android.
                    val plain = videoCandidates.indexOfFirst { !isHardwareName(it) }
                    if (hardwareBlocked() && plain >= 0 && cfg.width.toLong() * cfg.height <= 1920L * 1088) {
                        videoCandidateIndex = plain
                        hungGeneration = -1
                        videoHandler?.post { feedVideo() }
                    } else listener.onError(DECODER_HUNG, fatal = true)
                    return
                }
                // Noch nicht fertig, aber auch noch nicht als hängend erkannt: gleich noch einmal nachsehen.
                if (decoderReleases.oldestMs() > 0) {
                    videoHandler?.postDelayed({ feedVideo() }, 100)
                    return
                }
            }
            decoder = try {
                VideoDecoder(cfg, target, name, gen, fieldParity(cfg, first.data) != null)
            } catch (e: Exception) {
                DnaLog.w(TAG, "Video-Decoder $name: ${e.message}")
                if (gen != generation) return
                // Gerätedecoder beim Anlegen belegt: einmal kurz warten und denselben noch einmal – erst danach der nächste
                // Kandidat (der eigene Software-Decoder schafft 4K auf dem Stick nicht).
                if (!createRetried && isHardwareName(name)) {
                    createRetried = true
                    createRetryAt = SystemClock.elapsedRealtime() + DECODER_RETRY_MS
                    DnaLog.i(TAG, "Bild: $name gerade belegt – neuer Versuch in $DECODER_RETRY_MS ms")
                    videoHandler?.postDelayed({ feedVideo() }, DECODER_RETRY_MS)
                    return
                }
                nextCandidate("$name startet nicht (${e.javaClass.simpleName})")
                videoHandler?.post { feedVideo() }
                return
            }
            video = decoder
            // Beim Anlegen gespult: Gleich gibt dieser Thread ihn frei.
            if (gen != generation) return
            shownAspect = cfg.pixelAspect
            showSize(cfg.width, cfg.height)
        }
        decoder.guarded { decoder.pump() }
    }

    /** Immer wieder Sprünge zum Schlüsselbild trotz Vorrat (siehe [JumpLoop]); gilt für den ganzen Strom, über Decoder hinweg. */
    private val jumpLoop = JumpLoop()

    /** Das früheste Schlüsselbild im Vorrat ab [fromUs], [Long.MIN_VALUE] = keins (für [LateSkip]). */
    private fun keyframeFrom(fromUs: Long): Long = synchronized(lock) { videoQueue.firstOrNull { it.keyframe && it.timeUs >= fromUs }?.timeUs ?: Long.MIN_VALUE }

    private val toScreenUs: Long get() = VsyncSampler.toScreenUs

    /** Schafft der eigene Decoder mehr, wenn der des Geräts dauernd nicht nachkommt? */
    private val contest = DecoderContest()
    /** Art Bild, für die der Vergleich gilt, null = hier nicht (Format, Größe, Tunneling). */
    @Volatile private var contestKey: String? = null
    /** Und er ist noch nicht entschieden. */
    @Volatile private var contestOpen = false
    /** Der eigene gewann einmal, jetzt fängt noch einmal der des Geräts an: Kommt er nach, war es Zufall. */
    @Volatile private var contestInDoubt = false

    /** Neue Art Bild: Zeigte der eigene Decoder davon schon einmal mehr, so viele je Sekunde der des Geräts. Sonst null. */
    private fun contestFor(cfg: VideoConfig): Double? {
        contest.reset()
        contestKey = null
        contestOpen = false
        contestInDoubt = false
        // Mit 10 Bit zeigt der eigene auf Fernsehern kein HDR.
        if (contestsOff || tunnelActive || cfg.bitDepth > 8 || cfg.dolbyVisionColors || !emergencySoftwareSupported(cfg)) return null
        val key = ContestResults.kind(cfg, synchronized(lock) { videoQueue.take(CONTEST_PICTURES).map { it.timeUs } })
        val known = contests[key]
        contestKey = key
        contestOpen = known == null
        contestInDoubt = contests.inDoubt(key)
        return known?.takeIf { it > 0 }?.also { contest.reset(it) }
    }

    /** Der eigene Decoder ging kaputt. Löste er nur den des Geräts ab, kommt der zurück, sonst ist der Strom zu Ende. */
    private fun ownDecoderFailed(message: String, still: () -> Boolean) {
        if (contest.deviceRate <= 0) return listener.onError(message, fatal = true)
        contest.reset()
        contestOpen = false
        contestKey?.let { contests.note(it, 0.0, nearlyAll = false) }
        restartAtClock(message, own = false, still)
    }

    /** So oft setzte der Ton dieses Stroms bisher aus. */
    private fun soundGaps(): Int =
        if (android.os.Build.VERSION.SDK_INT >= 24) runCatching { currentAudioTrack?.underrunCount }.getOrNull() ?: 0 else 0

    /** Die nächste Probe für den Decoder des Stroms [gen], null = keine da oder er ist abgelöst. Nur unter [lock]. */
    private inline fun takePicture(gen: Int, still: () -> Boolean = { true }): Sample? {
        if (gen != generation || !still()) return null
        val sample = videoQueue.removeFirstOrNull() ?: return null
        queuedBytes -= sample.data.size
        takenPictures.took(sample, if (clock.started) clock.nowUs() else TakenPictures.ALL)
        lock.notifyAll()
        return sample
    }

    /** Auf dem Bild-Thread: Ein anderer Decoder macht in diesem Strom weiter. Was der vorige schon annahm und noch nicht dran war, bekommt der nächste ([TakenPictures]). */
    private fun releaseForNext() {
        val gen = ownPictureThread()?.gen
        releaseVideo()
        synchronized(lock) {
            if (gen == null || gen != generation) return
            for (sample in takenPictures.giveBack(if (clock.started) clock.nowUs() else TakenPictures.ALL).asReversed()) {
                videoQueue.addFirst(sample)
                queuedBytes += sample.data.size
            }
        }
    }

    /** Auf dem Bild-Thread: den Decoder frisch anlegen und mit dem Schlüsselbild beginnen, das zur Uhr passt. */
    private fun restartAtClock(reason: String) = restartAtClock(reason, own = false) { video != null }

    /** Mit dem [own] Decoder oder dem des Geräts, wenn auf dem Bild-Thread [still] gilt. */
    private fun restartAtClock(reason: String, own: Boolean, still: () -> Boolean) {
        videoHandler?.post {
            if (!still() || !running.get()) return@post
            DnaLog.w(TAG, "Bild-Decoder neu: $reason")
            releaseForNext()
            useSoftwareVideo = own
            // Bis der neue Decoder das erste Bild zeigt, vergeht ein Moment: Was dann schon vorbei ist, gar nicht erst dekodieren.
            val nowUs = clock.nowUs()
            val limit = nowUs + RESTART_AHEAD_US
            synchronized(lock) {
                val target = videoQueue.lastOrNull { it.keyframe && it.timeUs <= limit }
                while (target != null && videoQueue.first() !== target) {
                    val dropped = videoQueue.removeFirst()
                    queuedBytes -= dropped.data.size
                    droppedFrames++
                    dropToKey++
                }
                lock.notifyAll()
                videoQueue.firstOrNull { it.keyframe }?.timeUs
            }?.let { DnaLog.i(TAG, "Bild: weiter mit dem Schlüsselbild in ${(it - nowUs) / 1000} ms") }
            feedVideo()
        }
    }

    /** Dolby-Vision-Decoder für den laufenden Strom (nur bei Profil 5, siehe [DolbyVision.needsDvDecoder]). */
    @Volatile private var dvDecoderNames: Set<String> = emptySet()
    /** Hinweis „Dolby Vision, Farben falsch“ für diesen Strom schon gegeben? */
    private var dvNoticeShown = false

    /** Nötige Größe des Eingabepuffers, wenn ein Bild größer war als vorgesehen (bleibt für die Sitzung). */
    @Volatile private var inputSizeHint = 0

    /** Zuletzt im Strom gesehene Parametersätze (Annex B) und ihre Spur; nur auf dem Video-Thread bzw. unter [lock]. */
    private var parameterSets: ByteArray? = null
    private var parameterSetsTrack: Track? = null
    private var videoNoConfigLogged = 0

    private fun noteParameterSets(sample: Sample) {
        val found = runCatching { VideoConfig.parameterSets(sample.track.codec, sample.data) }.getOrNull() ?: return
        // SPS und PPS können getrennt kommen: zusammenführen, solange es dieselbe Spur ist.
        val previous = parameterSets?.takeIf { parameterSetsTrack == sample.track }
        parameterSets = if (previous == null || found.size > 2_000) found else mergeParameterSets(sample.track.codec, previous, found)
        parameterSetsTrack = sample.track
    }

    /** Je Art (VPS/SPS/PPS) den neuesten Satz behalten. */
    private fun mergeParameterSets(codec: Codec, old: ByteArray, new: ByteArray): ByteArray {
        fun type(nal: ByteArray) = if (codec == Codec.H264) nal[0].toInt() and 0x1F else (nal[0].toInt() shr 1) and 0x3F
        val byType = LinkedHashMap<Int, ByteArray>()
        (VideoConfig.nalUnits(old) + VideoConfig.nalUnits(new)).forEach { if (it.isNotEmpty()) byType[type(it)] = it }
        val out = java.io.ByteArrayOutputStream()
        byType.values.forEach { out.write(byteArrayOf(0, 0, 0, 1)); out.write(it) }
        return out.toByteArray()
    }

    /** Zum nächsten Decoder-Kandidaten (auf dem Video-Thread). */
    private fun nextCandidate(reason: String) {
        videoCandidateIndex++
        videoFailures = 0
        if (videoCandidateIndex >= videoCandidates.size) {
            // Wie VLC: Scheitern alle Decoder des Geräts, dekodiert die App selbst (FFmpeg, alle Kerne).
            val cfg = videoConfig
            if (cfg != null && softVideoSupported(cfg)) {
                useSoftwareVideo = true
                rememberHardware(softwareKey(cfg, live), failed = true)
                listener.onInfo("$reason – eigener Software-Decoder")
            } else listener.onError("Bild-Decoder scheitern an diesem Stream ($reason)", fatal = true)
        } else listener.onInfo("$reason – nächster Decoder")
    }

    /** Alle Decoder des Geräts scheiterten: eigener Software-Decoder für diese Konfiguration. */
    @Volatile private var useSoftwareVideo = false
    private var softVideo: SoftVideo?
        get() = pictureThread?.softVideo
        set(value) { pictureThread?.softVideo = value }

    /** Beide Bild-Decoder (Gerät, eigener) dieses Bild-Threads freigeben – nur auf ihm. */
    private fun releaseVideo() {
        video?.release()
        video = null
        softVideo?.release()
        softVideo = null
    }

    /** Zuletzt gemeldete Bildgröße und Breite zu Höhe der Bildpunkte. */
    private var shownWidth = 0
    private var shownHeight = 0
    @Volatile private var shownAspect = 1f

    private fun showSize(width: Int, height: Int) {
        shownWidth = width
        shownHeight = height
        listener.onVideoSize(width, height, shownAspect)
    }

    /** SD-Sender wechseln im laufenden Strom zwischen 4:3 und 16:9: in jedem Schlüsselbild nachsehen. */
    private fun noteAspect(sample: Sample) {
        if (!sample.keyframe || !live || sample.track.pixelAspect > 0f) return
        val aspect = VideoConfig.pixelAspect(sample.track, sample.data) ?: return
        if (kotlin.math.abs(aspect - shownAspect) < 0.01f) return
        DnaLog.i(TAG, "Bild: Seitenverhältnis wechselt (Bildpunkte %.2f → %.2f)".format(java.util.Locale.ROOT, shownAspect, aspect))
        shownAspect = aspect
        showSize(shownWidth, shownHeight)
    }

    private fun startSoftVideo(cfg: VideoConfig, target: Surface, gen: Int) {
        if (softVideo != null) return
        val soft = runCatching { SoftVideo(cfg, target, gen) }
            .onFailure { DnaLog.w(TAG, "Software-Decoder: ${it.message}") }.getOrNull()
        if (soft == null) {
            if (gen == generation) ownDecoderFailed("Bild-Decoder scheitern an ${cfg.mime} ${cfg.width}×${cfg.height}") { softVideo == null }
            return
        }
        softVideo = soft
        if (gen != generation) return
        shownAspect = cfg.pixelAspect
        showSize(cfg.width, cfg.height)
    }

    /**
     * Eigener Software-Decoder (FFmpeg), wie VLC, wenn kein Decoder des Geräts ein Bild liefert (etwa 4K HDR10 auf dem
     * MediaTek-Decoder des Xiaomi 11T). Zwei Threads: einer dekodiert ohne Pause (Proben aus [videoQueue] hinein, fertige
     * Bilder verkleinert auf höchstens Full HD in einen kleinen Vorrat), der andere zeigt sie zur Uhr. So dekodiert
     * FFmpeg weiter, während ein Bild auf seinen Zeitpunkt wartet, und ein schweres Bild (Schlüsselbild) verbraucht
     * den Vorrat statt zu ruckeln. Kommt er trotzdem nicht mit, spart er stufenweise (Entblockung, dann Bilder ohne
     * Bezug) – mit Geduld beim Zurückschalten, damit es nicht im Takt von Sekunden hin und her springt.
     */
    private inner class SoftVideo(val config: VideoConfig, private val surface: Surface, val gen: Int) {
        private val decoder: NativeVideo.Decoder
        @Volatile private var released = false
        @Volatile private var firstFrameShown = false
        private val frameLock = Object()
        /** Hält der Anzeige-Thread die Bildfläche noch? Seit wann das Ende läuft, zählt [softDrawing]. Beides unter [frameLock]. */
        private var drawing = true
        private var ending = 0
        /** Fertige Bilder für die Anzeige, nach Zeit. */
        private val ready = ArrayDeque<NativeVideo.Frame>()
        /** Gezeigte Bilder zum Wiederverwenden (keine neuen Puffer je Bild). */
        private val spare = ArrayDeque<NativeVideo.Frame>()
        /** So viele dürfen in [ready] warten (siehe [LateSkip.room]). */
        @Volatile private var room = SOFT_QUEUE_FRAMES
        /** So groß ist eins (nur Dekodier-Thread); vor dem ersten: kein Platz für mehr. */
        private var frameBytes = Int.MAX_VALUE
        /** Von der Anzeige verworfene (zu späte) Bilder, noch nicht beim Sparen berücksichtigt. */
        private val lateAtDisplay = java.util.concurrent.atomic.AtomicInteger()
        // Zeitsprung oder nur zu langsam? Je einmal für den Dekodier- und den Anzeige-Thread.
        private val decodedJump = TimelineJump()
        private val shownJump = TimelineJump()
        /** Weit hinter der Uhr: beim Schlüsselbild weiter, das zu ihr passt (nur Dekodier-Thread, wie die beiden folgenden). */
        private var farBehind = false
        /** Dort ging es zuletzt weiter; ältere Bilder lösen keinen weiteren Sprung aus. */
        private var landedUs = Long.MIN_VALUE
        private var lateKeptMs = 0L
        @Volatile private var lastShownMs = 0L
        /** Gleichmäßige Anzeigezeiten (nur Anzeige-Thread). */
        private val grid = FrameGrid()
        /** Welches Bild käme zu spät, und welches ist entbehrlich (nur Dekodier-Thread, siehe [LeadKeeper])? */
        private val lateSkip = LateSkip(config.mime)
        /** Wie viel schafft die Anzeige? */
        private val display = DisplayPace().also { lateSkip.display = it }
        /** Abstand der Bilder (µs), für den Anzeige-Thread. 0 = noch nicht bekannt. */
        @Volatile private var pictureUs = 0L
        private val fieldPairs = FieldPairs()
        private var skipping = false
        /** Dolby Vision Profil 5: liest die Farben aus dem Strom (nur Dekodier-Thread), je Bildzeit gemerkt, bis das Bild fertig ist. */
        private val dvReader = if (config.dolbyVisionColors) DvColorReader() else null
        private val dvColors = HashMap<Long, DvColor>()
        private var dvLast = DvColor.DEFAULT
        /** Bilder als 10-Bit-Halbfließkomma für die HDR-Anzeige? null = noch nicht entschieden (erstes Bild). */
        @Volatile private var halfOut: Boolean? = null
        /**
         * Echte HDR-Ausgabe nur mit der im HDR-Testbild gewählten Variante (Einstellungen → Wiedergabe): Auf dem Xiaomi
         * 11T war die 10-Bit-PQ-Fläche stark rotstichig und zu dunkel (Fehlerbericht 14.11.). Ohne Wahl wie bisher
         * HDR → SDR umgerechnet.
         */
        private val hdrVariantNow: HdrVariant? = chosenHdr()
        private val hdrCapable: Boolean = hdrVariantNow != null

        // Sparstufe (nur auf dem Dekodier-Thread): 4K ab Stufe 1 (Entblockung nur bei Bildern ohne Bezug aus) –
        // so macht es VLC auf schnellen Handys immer, ohne sichtbaren Unterschied.
        // Stick als Ersatz für seinen Decoder: ab 720p genauso, sonst reicht die Rechenleistung nicht.
        private val minHurry = if (config.width.toLong() * config.height > (if (isTv) 1280L * 736 else 1920L * 1088)) 1 else 0
        private var hurry = minHurry
        private var lateInWindow = 0
        private var lateWindowMs = 0L
        private var lastLateMs = 0L
        private var lastHurryChangeMs = 0L
        private var lastRelaxMs = 0L
        private var relaxAfterMs = HURRY_RELAX_MS

        private val decodeThread: Thread
        private val presentThread: Thread

        init {
            // Höchstens Full HD: reicht fürs Handy, und Fernseher rechnen ohnehin hoch – 4K in Software umzurechnen
            // kostet mehr, als die Kerne neben dem Dekodieren übrig haben. Alle Kerne zum Dekodieren (wie VLC).
            val extra = ((config.csd0 ?: ByteArray(0)) + (config.csd1 ?: ByteArray(0))).takeIf { it.isNotEmpty() }
            // Auf dem Stick bleibt ein Kern frei (Ton, Netz, Bedienung), und er wird weniger warm.
            val threads = (Runtime.getRuntime().availableProcessors() - if (isTv) 1 else 0).coerceIn(2, 8)
            val old = NativeVideo.preferred(config.mime)
            decoder = NativeVideo.open(config.mime, extra, if (old) config.width else 0, if (old) config.height else 0, 1920, 1080, threads)
                ?: throw IllegalStateException("FFmpeg ${config.mime} öffnet nicht")
            lateSkip.keeper.parallel = decoder.parallel
            if (gen == generation) videoDecoderName = "FFmpeg-Software" + if (dvReader != null) DV_NAME else ""
            DnaLog.i(TAG, "Video: eigener Software-Decoder (FFmpeg) ${config.mime} ${config.width}×${config.height} ${config.bitDepth} Bit, $threads Threads, ${decoder.parallel} Bilder zugleich")
            listener.onInfo("DNA Engine · FFmpeg-Software")
            presentThread = Thread({ presentLoop() }, "dna-soft-present").apply {
                priority = Thread.MAX_PRIORITY
                isDaemon = true
                start()
            }
            decodeThread = Thread({ decodeLoop() }, "dna-soft-video").apply {
                priority = Thread.MAX_PRIORITY - 1
                isDaemon = true
                start()
            }
        }

        private fun alive() = !released && gen == generation && running.get()

        // ------------------------------------------------------------ Dekodieren

        private fun decodeLoop() {
            var pending: Sample? = null
            /** Schon geprüft, der Decoder nahm sie nur noch nicht an. */
            var refused: Sample? = null
            var needKey = true
            var drained = false
            try {
                while (alive()) {
                    compare()
                    val pts = decoder.receive()
                    if (pts != NativeVideo.NO_FRAME) {
                        take(pts)
                        // Die Probe, die er noch nicht annahm, liegt vor dem Sprungziel.
                        if (recheck()) pending = null
                        continue
                    }
                    if (farBehind) {
                        farBehind = false
                        if (skipToClock()) {
                            pending = null
                            needKey = true
                        }
                    }
                    val sample = pending ?: synchronized(lock) {
                        // Gleich abgelöst: Der Vorrat gehört dem nächsten.
                        takePicture(gen) { !released } ?: run { lock.wait(10); null }
                    }
                    if (sample == null) {
                        // Ende des Films: Der Decoder hält je Kern ein Bild zurück, ohne die fehlte das letzte Stück.
                        if (!drained && !needKey && inputEnded && synchronized(lock) { videoQueue.isEmpty() }) {
                            drained = true
                            needKey = true
                            drain()
                        }
                        continue
                    }
                    drained = false
                    pending = null
                    if (needKey && !sample.keyframe) {
                        droppedFrames++
                        dropToKey++
                        continue
                    }
                    needKey = false
                    if (sample !== refused && skipLate(sample)) continue
                    refused = null
                    noteAspect(sample)
                    readColors(sample)
                    adjustHurry()
                    decoder.hurry(if (sample.timeUs < seekTargetUs - 1_000) NativeVideo.HURRY_SEEK else hurry)
                    val data = if (splicing && sample.keyframe) Splice.start(config.mime, sample.data) ?: sample.data else sample.data
                    when (decoder.send(data, sample.timeUs)) {
                        NativeVideo.SEND_FULL -> { // erst Bilder abholen, dann dieselbe Probe noch einmal
                            pending = sample
                            refused = sample
                            continue
                        }
                        NativeVideo.SEND_ERROR -> {
                            DnaLog.w(TAG, "FFmpeg-Software: Probe nicht dekodierbar – weiter ab dem nächsten Schlüsselbild")
                            throwAway()
                            needKey = true
                        }
                    }
                    if (sample.keyframe) splicing = false
                }
            } catch (e: InterruptedException) {
                // beendet
            } catch (e: Throwable) {
                // Auch Errors: Reicht der Speicher für ein Bild nicht, endet nur dieser Decoder, nicht die App.
                DnaLog.w(TAG, "FFmpeg-Software: ${e.javaClass.simpleName} ${e.message}")
                if (alive()) ownDecoderFailed("Software-Decoder gestört (${e.javaClass.simpleName})") { softVideo === this }
            } finally {
                released = true
                synchronized(frameLock) { frameLock.notifyAll() }
                decoder.release()
            }
        }

        /** Löste er den des Geräts ab: Zeigt er mehr als der ([DecoderContest])? Sonst kommt der zurück. */
        private fun compare() {
            if (contest.deviceRate <= 0 || !clock.started || paused || buffering) return
            if (!stocked() || playSpeed > CONTEST_SPEED) return contest.interrupt()
            val better = contest.own(clock.nowUs(), renderedFrames * (if (splitsFields) 2 else 1), soundGaps(), if (splitsFields) pictureUs / 2 else pictureUs, firstFrameShown) ?: return
            val rates = "${contest.ownRate.toInt()} statt ${contest.deviceRate.toInt()} Bilder je Sekunde"
            if (contestOpen) {
                contestOpen = false
                contestKey?.let { contests.note(it, if (better) contest.deviceRate else 0.0, contest.nearlyAll) }
                if (better) DnaLog.i(TAG, "FFmpeg-Software: zeigt $rates – der eigene Decoder bleibt" +
                    if (contestKey?.let { contests.inDoubt(it) } == true) ", beim nächsten Sender dieser Art fängt noch einmal der des Geräts an" else "")
            } else if (!better) contestKey?.let { contests.forget(it) }
            if (better) return
            contest.reset()
            restartAtClock("der eigene schafft nicht mehr ($rates)", own = false) { softVideo === this }
        }

        /** Aus jedem Bild werden zwei Halbbilder. */
        @Volatile private var splitsFields = false

        /** Holt alles aus dem Decoder, was er noch zurückhält (je Kern ein Bild), und leert ihn. Nach einem Sprung nur, solange noch eins davon pünktlich ist. */
        private fun drain() {
            decoder.drain()
            while (alive()) {
                take(decoder.receive().takeIf { it != NativeVideo.NO_FRAME } ?: break)
                if (maySkip() && lateSkip.restLate(skipClockUs(), System.nanoTime() / 1000, playSpeed)) return throwAway()
            }
            decoder.flush()
        }

        /**
         * Auslassen bis zu dem Schlüsselbild im Vorrat, das zur Uhr passt: Reicht auch das Sparen nicht, wird der Rückstand sonst nie
         * kleiner und das Bild bliebe stehen. true = es geht dort weiter.
         */
        private fun skipToClock(): Boolean {
            val now = clock.nowUs()
            var skipped = 0
            synchronized(lock) {
                if (gen != generation || released) return false
                val target = KeyTarget.pick(videoQueue.asSequence().filter { it.keyframe }.map { it.timeUs }, now, SKIP_AHEAD_US, CATCH_UP_US)
                // Liegt das nächste noch weit voraus, stünde das Bild bis dahin: lieber späte Bilder zeigen.
                if (target == Long.MIN_VALUE || target - now > KeyTarget.MAX_WAIT_US) return false
                while (videoQueue.isNotEmpty() && !(videoQueue.first().keyframe && videoQueue.first().timeUs >= target)) {
                    queuedBytes -= videoQueue.removeFirst().data.size
                    skipped++
                }
                landedUs = target
                lock.notifyAll()
            }
            LateSkip.notes?.invoke("C t${System.nanoTime() / 1_000_000} u${now / 1000} z${landedUs / 1000} weg $skipped")
            if (skipped == 0) return false
            throwAway()
            droppedFrames += skipped
            dropToKey += skipped
            DnaLog.w(TAG, "FFmpeg-Software: weit hinter der Uhr – weiter ab dem Schlüsselbild bei ${landedUs / 1000} ms (Uhr ${now / 1000} ms, $skipped ausgelassen)")
            return true
        }

        /**
         * Käme diese Probe zu spät heraus und bezieht sich nichts auf sie: auslassen, bevor sie Arbeit macht (wie beim Decoder des Geräts,
         * siehe [LeadKeeper]). Bis 0.80.5 fiel erst weg, was schon 120 ms zu spät fertig war.
         */
        private fun skipLate(sample: Sample): Boolean {
            val possible = !sample.keyframe && maySkip()
            val jumping = lateSkip.jumping
            val gone = lateSkip.skip(sample.timeUs, sample.data, sample.keyframe, fieldPairs.next(fieldParity(config, sample.data)), possible,
                if (possible) skipClockUs() else 0L, System.nanoTime() / 1000, playSpeed, ::keyframeFrom)
            if (!gone) return false
            droppedFrames++
            if (lateSkip.jumping) {
                dropToKey++
                if (!jumping) leave()
                return true
            }
            if (lateSkip.forDisplay) {
                dropDisplay++
                return true
            }
            skipping = true
            dropNonRef++
            // Zählt wie ein zu spätes Bild: Muss dauernd ausgelassen werden, spart der Decoder an der Entblockung.
            noteLate(1)
            return true
        }

        /** Nach jedem fertigen Bild, siehe [LateSkip.recheck]. true = es geht erst beim nächsten Schlüsselbild weiter. */
        private fun recheck(): Boolean {
            if (!maySkip() || !lateSkip.recheck(skipClockUs(), System.nanoTime() / 1000, playSpeed, ::keyframeFrom)) return false
            leave()
            return true
        }

        /** Abstand der Bilder, für das zweite Halbbild. */
        private val fieldFlow = InterlaceFlow()
        private var fieldsNoted = false
        /** Umrechnen in den Vorrat. */
        private val converting = HandoverTime()
        /** So lange vor seiner Zeit muss ein Bild aus dem Decoder kommen, damit es pünktlich zu sehen ist. */
        private val aheadUs: Long get() = toScreenUs + converting.us + display.paintUs

        private fun skipClockUs() = clock.nowUs() + avSyncUs + (aheadUs * playSpeed).toLong()

        /**
         * Es geht erst beim nächsten Schlüsselbild weiter. Liegt es schon bereit, arbeitet er nahtlos weiter ([Splice]). Sonst kommt gleich heraus, was noch im
         * Decoder steckt, nicht erst dort: Bei Sendern ist das Schlüsselbild oft noch nicht da, und bis dahin wäre es zu spät. Danach beginnt er frisch.
         */
        private fun leave() {
            keyJumps++
            noteLate(1)
            if (lateSkip.discards()) return throwAway()
            val key = synchronized(lock) { videoQueue.firstOrNull { it.keyframe && it.timeUs >= lateSkip.resumeUs } }
            splicing = key != null && Splice.start(config.mime, key.data) != null
            if (!splicing) drain()
        }

        /** Das nächste Schlüsselbild ist ein neuer Anfang ([Splice]). */
        private var splicing = false

        /** Was noch im Decoder steckt, käme alles zu spät: weg damit, es hielte nur das Schlüsselbild auf. */
        private fun throwAway() {
            val from = System.nanoTime()
            decoder.flush()
            // Auch die Messung muss es wissen, sonst wartet sie auf Bilder, die nie mehr kommen, und hält ihn für langsamer.
            val gone = lateSkip.emptied((System.nanoTime() - from) / 1000)
            droppedFrames += gone
            dropToKey += gone
        }

        private fun maySkip(): Boolean = firstFrameShown && clock.started && !paused && !buffering && stocked()

        /** Dolby Vision: die Farben dieser Probe für ihr Bild merken. */
        private fun readColors(sample: Sample) {
            val reader = dvReader ?: return
            reader.read(sample.data)?.let { dvLast = it }
            // Verworfene Bilder holen ihre Angaben nie ab.
            if (dvColors.size > 128) dvColors.keys.removeAll { it < sample.timeUs - 5_000_000 || it > sample.timeUs + 5_000_000 }
            dvColors[sample.timeUs] = dvLast
        }

        /** Fertiges Bild übernehmen: zu spät gleich verwerfen (spart das Umrechnen), sonst umrechnen in den Vorrat. */
        private fun take(ptsUs: Long) {
            fieldFlow.output(ptsUs)
            decodedFrames++
            if (slowerOwnMs != 0) Thread.sleep(slowerOwnMs.toLong())
            if (paused || buffering) lateSkip.keeper.interrupt()
            lateSkip.keeper.out(ptsUs, System.nanoTime() / 1000, waiting = synchronized(frameLock) { ready.size } >= room - 1, screenUs = aheadUs, room = room)
            UsualCosts.after("eigener/${config.mime}/${config.width}x${config.height}", lateSkip.keeper)
            if (stillSilent) lateSkip.keeper.interrupt(starting = true)
            // Im Bericht stand beim eigenen Decoder bis 0.80.5 immer „100 % Echtzeit“, auch wenn er weit weniger schaffte.
            lateSkip.keeper.speed?.let { decoderSpeedPercent = (it * 100).toInt().coerceAtMost(100) }
            pictureUs = lateSkip.keeper.intervalUs
            displaySpeedPercent = display.percent(pictureUs, playSpeed)
            if (ptsUs < seekTargetUs - 1_000) {
                decoder.drop()
                return
            }
            if (firstFrameShown && clock.started) {
                val earlyUs = ((ptsUs - clock.nowUs() - avSyncUs) / playSpeed).toLong()
                // Sprung im Live-Strom: Die Anzeige stellt die Uhr neu.
                val jumped = live && decodedJump.check(ptsUs, earlyUs, newestVideoUs, clock.followsAudio)
                val lateUs = aheadUs - earlyUs
                lateSkip.out(ptsUs, lateUs)
                // Es käme nach seinem Ton auf den Schirm, und das nächste pünktliche ist schon unterwegs.
                if (!jumped && !lateSkip.show(ptsUs, lateUs, (SystemClock.elapsedRealtime() - lastShownMs) * 1000, System.nanoTime() / 1000,
                        fed = stocked())
                ) {
                    decoder.drop()
                    droppedFrames++
                    if (lateSkip.replaced(ptsUs)) dropToKey++ else {
                        dropLate++
                        noteLate(1)
                        noteLateDrop(-earlyUs)
                    }
                    return
                }
                if (earlyUs < -LATE_US && !jumped) {
                    if (earlyUs < -CATCH_UP_US && ptsUs >= landedUs) farBehind = true
                    noteLate(1)
                    // Ab und zu trotzdem eins: lieber ein spätes Bild als ein stehendes.
                    val nowMs = SystemClock.elapsedRealtime()
                    if (nowMs - lateKeptMs < SOFT_LATE_SHOW_MS) {
                        decoder.drop()
                        droppedFrames++
                        dropLate++
                        noteLateDrop(-earlyUs)
                        return
                    }
                    lateKeptMs = nowMs
                }
            }
            // Vorrat voll: warten (der Decoder ist voraus – genau richtig).
            room = display.room(lateSkip.room(SOFT_QUEUE_FRAMES, SOFT_AHEAD_BYTES / frameBytes, playSpeed), SOFT_AHEAD_BYTES / frameBytes, pictureUs, toScreenUs, playSpeed)
            if (room > SOFT_QUEUE_FRAMES && memoryHeadroom?.ok() == false) room = SOFT_QUEUE_FRAMES
            val fullNs = System.nanoTime()
            var full = false
            val target = synchronized(frameLock) {
                while (alive() && ready.size >= room) {
                    // Die Anzeige hängt noch an einem Bild, und was davon bis zum nächsten zu spät wird oder zu viel ist, macht Platz. Wartete der Decoder darauf,
                    // käme auch alles danach zu spät.
                    val excess = excess()
                    if (excess >= 0) {
                        spare.addLast(ready.removeAt(excess))
                        droppedFrames++
                        dropDisplay++
                        break
                    }
                    full = true
                    frameLock.wait(20)
                }
                spare.removeFirstOrNull()
            }
            if (full) lateSkip.keeper.held((System.nanoTime() - fullNs) / 1000, System.nanoTime() / 1000)
            if (!alive()) {
                decoder.drop()
                return
            }
            // HDR10 auf einem HDR-Display: 10 Bit als Halbfließkomma an die HDR-Anzeige (einmal je Strom entschieden).
            if (halfOut == null) {
                halfOut = hdrCapable && dvReader == null && decoder.heldIsPq10()
                if (halfOut == true) DnaLog.i(TAG, "FFmpeg-Software: HDR10 auf HDR-Display – Ausgabe als echtes HDR (10 Bit)")
            }
            // Dolby Vision immer mit 10 Bit: Die Umrechnung zieht dunkle Töne weit auseinander.
            val from = System.nanoTime()
            val frame = if (halfOut == true || dvReader != null) decoder.convertHalf(target) ?: decoder.convert(target) else decoder.convert(target)
            if (frame == null) {
                if (target != null) synchronized(frameLock) { spare.addLast(target) }
                return
            }
            frameBytes = maxOf(1, frame.y.capacity() + frame.u.capacity() + frame.v.capacity())
            frame.ptsUs = ptsUs
            val split = frame.fields != 0 && this@DnaEngineCore.config.deinterlace && fieldFlow.intervalUs >= InterlaceFlow.DOUBLE_BELOW_US
            frame.secondUs = if (split) fieldFlow.intervalUs / 2 else 0L
            splitsFields = split
            if (frame.fields != 0 && !fieldsNoted) {
                fieldsNoted = true
                DnaLog.i(TAG, "FFmpeg-Software: Halbbilder, ${if (frame.fields == 1) "oberes" else "unteres"} zuerst – " +
                    if (split) "auf der Grafikkarte zu doppelt so vielen Bildern umgerechnet" else "nicht umgerechnet")
            }
            frame.dolbyVision = if (dvReader != null) dvColors.remove(ptsUs) ?: dvLast else null
            converting.add((System.nanoTime() - from) / 1000, newMemory = target == null)
            lateSkip.keeper.given()
            synchronized(frameLock) {
                ready.addLast(frame)
                frameLock.notifyAll()
            }
            if (ptsUs > newestOutUs) newestOutUs = ptsUs
        }

        /** Die Anzeige ist zu langsam: Welches der fertigen Bilder käme ohnehin zu spät oder ist zu viel? -1 = keins. Nur unter [frameLock]. */
        private fun excess(): Int {
            if (!firstFrameShown || !clock.started || paused || buffering || !display.tooSlow(pictureUs, playSpeed)) return -1
            fun earlyUs(frame: NativeVideo.Frame) = ((frame.ptsUs - clock.nowUs() - avSyncUs) / playSpeed).toLong()
            if (display.tooLate(toScreenUs + display.paintUs - earlyUs(ready.first()), pictureUs, playSpeed)) return 0
            return display.thin(ready.map { it.ptsUs }, earlyUs(ready.last()), pictureUs, toScreenUs, playSpeed)
        }

        private fun noteLate(count: Int) {
            val now = SystemClock.elapsedRealtime()
            if (now - lateWindowMs > HURRY_WINDOW_MS) {
                lateWindowMs = now
                lateInWindow = 0
            }
            lateInWindow += count
            lastLateMs = now
            // Mehrere zu späte Bilder kurz nacheinander: eine Stufe mehr sparen – aber erst, wenn die letzte Stufe
            // Zeit hatte zu wirken (die Bilder in Arbeit kommen sonst alle noch zu spät und treiben die Stufe hoch).
            // Fallen schon Bilder ohne Bezug weg, wo es nötig ist, dann nicht auch noch alle ([NativeVideo.HURRY_MAX]).
            if (lateInWindow >= 3 && hurry < (if (skipping) NativeVideo.HURRY_MAX - 1 else NativeVideo.HURRY_MAX) && now - lastHurryChangeMs >= HURRY_SETTLE_MS) {
                // Gerade erst zurückgeschaltet und schon wieder zu langsam: beim nächsten Mal länger warten.
                if (lastRelaxMs > 0 && now - lastRelaxMs < relaxAfterMs) relaxAfterMs = (relaxAfterMs * 2).coerceAtMost(HURRY_RELAX_MAX_MS)
                hurry++
                lastHurryChangeMs = now
                lateInWindow = 0
                DnaLog.i(TAG, "FFmpeg-Software: zu langsam – " + when (hurry) {
                    1 -> "Entblockung nur bei Bildern ohne Bezug aus"
                    2 -> "Entblockung ganz aus"
                    else -> "lasse Bilder ohne Bezug aus"
                })
            }
        }

        private fun adjustHurry() {
            val late = lateAtDisplay.getAndSet(0)
            if (late > 0) noteLate(late)
            if (hurry <= minHurry) return
            val now = SystemClock.elapsedRealtime()
            if (now - maxOf(lastLateMs, lastHurryChangeMs) >= relaxAfterMs) {
                hurry--
                lastHurryChangeMs = now
                lastRelaxMs = now
                DnaLog.i(TAG, "FFmpeg-Software: wieder schnell genug – Sparstufe $hurry")
            }
        }

        // ------------------------------------------------------------ Anzeige

        private fun presentLoop() {
            var renderer: GlYuvRenderer? = null
            try {
                // Erst das erste fertige Bild abwarten: Ob die Anzeige HDR (BT.2020/PQ, 10 Bit) oder SDR wird, steht erst
                // dann fest.
                synchronized(frameLock) { while (alive() && ready.isEmpty()) frameLock.wait(20) }
                val dolbyVision = dvReader != null
                val film = synchronized(frameLock) { ready.firstOrNull()?.let { it.width to it.height } }
                var hdr = if (dolbyVision) hdrCapable else synchronized(frameLock) { ready.firstOrNull()?.half == true }
                // Die Bildfläche kann noch kurz am vorigen Decoder hängen (wird gerade freigegeben): dann meldet EGL
                // „belegt“ (12291, EGL_BAD_ALLOC). Ein paar Mal kurz warten statt gleich mit Fehler abzubrechen.
                var attempt = 0
                while (renderer == null && alive()) {
                    try {
                        renderer = GlYuvRenderer(surface, hdr, hdrVariantNow ?: HdrVariant.PQ10, dolbyVision, film?.first ?: 0, film?.second ?: 0)
                    } catch (e: Exception) {
                        // HDR-Fläche geht nicht (Grafik/Display): sofort SDR wie bisher (HDR → SDR umgerechnet).
                        if (hdr && e.message?.contains("12291") != true) {
                            DnaLog.w(TAG, "FFmpeg-Software: HDR-Anzeige nicht möglich (${e.message}) – SDR")
                            hdr = false
                            halfOut = false
                            continue
                        }
                        if (++attempt >= 15) {
                            DnaLog.w(TAG, "FFmpeg-Software: ${e.message}")
                            if (alive()) listener.onError("Bild lässt sich nicht anzeigen (${e.message})", fatal = true)
                            return
                        }
                        Thread.sleep(100)
                    }
                }
                if (attempt > 0 && renderer != null) DnaLog.i(TAG, "FFmpeg-Software: Bildfläche nach ${attempt * 100} ms frei")
                while (alive()) {
                    val frame = synchronized(frameLock) {
                        while (alive() && ready.isEmpty()) frameLock.wait(20)
                        ready.removeFirstOrNull()
                    } ?: continue
                    try {
                        val r = renderer ?: break
                        // SDR-Anzeige (OpenGL ES 2) kann keine Halbfließkomma-Bilder: die wenigen vom Umschalten auslassen.
                        if (frame.half && !r.hdr && !r.dolbyVision) continue
                        show(r, frame)
                    } finally {
                        synchronized(frameLock) {
                            // Wird der Platz wieder kleiner, gehen die überzähligen zurück.
                            if (ready.size + spare.size <= room) spare.addLast(frame)
                            frameLock.notifyAll()
                        }
                    }
                }
            } catch (e: InterruptedException) {
                // beendet
            } catch (e: Throwable) {
                DnaLog.w(TAG, "FFmpeg-Software (Anzeige): ${e.javaClass.simpleName} ${e.message}")
                if (alive()) ownDecoderFailed("Software-Decoder gestört (${e.javaClass.simpleName})") { softVideo === this }
            } finally {
                released = true
                synchronized(lock) { lock.notifyAll() }
                synchronized(frameLock) { frameLock.notifyAll() }
                runCatching { renderer?.release() }
                synchronized(frameLock) {
                    drawing = false
                    softDrawing.done(ending)
                }
            }
        }

        /** Ein fertiges Bild zur Uhr zeigen – oder verwerfen, wenn es zu spät ist. */
        private fun show(renderer: GlYuvRenderer, frame: NativeVideo.Frame) {
            val ptsUs = frame.ptsUs
            if (!alive() || ptsUs < seekTargetUs - 1_000) return
            val audioPlayable = audioTrack?.let { canPlayAudio(it.codec) } == true
            val starts = !firstFrameShown && !clock.started
            if (!starts && !clock.started && !owned(gen) { startClock(ptsUs, audioPlayable) }) return
            while (alive() && firstFrameShown && (paused || buffering)) Thread.sleep(20)
            if (!alive()) return
            awaitSoundlessLead(gen)
            var earlyUs = if (starts) 0L else ((ptsUs - clock.nowUs() - avSyncUs) / playSpeed).toLong()
            if (live && !starts && shownJump.check(ptsUs, earlyUs, newestVideoUs, clock.followsAudio)) {
                DnaLog.i(TAG, "FFmpeg-Software: Zeitsprung im Strom (${earlyUs / 1000} ms neben der Uhr) – Uhr neu ab diesem Bild")
                if (!owned(gen) { restartClock(ptsUs, audioPlayable) }) return
                earlyUs = 0
            }
            val sinceShownMs = SystemClock.elapsedRealtime() - lastShownMs
            // Beim Umrechnen verspätet: Ist nach einem Sprung schon ein pünktliches unterwegs, dann das. Ebenso, wenn die Anzeige zu langsam ist.
            val slow = display.tooSlow(pictureUs, playSpeed)
            val drawn = renderer.holds(frame, halves = frame.secondUs > 0)
            val lateUs = toScreenUs + (if (drawn) 0 else display.paintUs) - earlyUs
            val behind = display.skips(lateUs, sinceShownMs * 1000, pictureUs, playSpeed, next = synchronized(frameLock) { ready.isNotEmpty() })
            val replaced = behind || !slow && lateUs > LateSkip.LATEST_US && lateSkip.replaced(ptsUs) && sinceShownMs < KeyTarget.MAX_WAIT_US / 1000
            if (firstFrameShown && (replaced || earlyUs < -LATE_US && sinceShownMs < MIN_FRAME_GAP_NS / 1_000_000)) {
                droppedFrames++
                // Ist die Anzeige schuld, hilft es nicht, wenn der Decoder an der Güte spart.
                if (slow || behind) dropDisplay++ else {
                    dropLate++
                    noteLateDrop(-earlyUs)
                    lateAtDisplay.incrementAndGet()
                }
                return
            }
            // Bis kurz vor der Anzeigezeit warten (nicht länger als 0,5 s am Stück, dann neu rechnen). Gezeichnet wird etwas vorher: Das
            // Zeichnen dauert, und die Bildfläche hält das Bild bis zu seinem Bildwechsel zurück. Bis 0.80.5 begann es erst 2 ms
            // vorher, da war der Bildwechsel oft schon vorbei – das Bild stand einen Bildwechsel zu kurz, das davor zu lang.
            val drawAheadUs = display.aheadUs(toScreenUs, pictureUs, playSpeed)
            while (firstFrameShown && alive() && earlyUs > drawAheadUs) {
                // Kein Schlafen: [release] weckt, denn beim Verlassen wartet der Hauptthread auf diesen hier.
                synchronized(frameLock) { if (alive()) frameLock.wait(((earlyUs - drawAheadUs) / 1000).coerceIn(1, if (clock.guesses) GUESS_POLL_MS else 500)) }
                if (paused || buffering) return show(renderer, frame)
                awaitSoundlessLead(gen)
                earlyUs = ((ptsUs - clock.nowUs() - avSyncUs) / playSpeed).toLong()
            }
            if (!alive()) return
            val wantedNs = System.nanoTime() + earlyUs.coerceAtLeast(0) * 1000
            val targetNs = grid.at(ptsUs, wantedNs, playSpeed)
            displaySync.onFrame(ptsUs, wantedNs, targetNs)
            val fromNs = System.nanoTime()
            // Kam es schon zu spät hierher und soll trotzdem zu sehen sein, bleibt es dabei.
            val inTime = firstFrameShown && toScreenUs + (if (drawn) 0 else display.paintUs) - earlyUs <= LateSkip.LATEST_US
            val paintUs = renderer.draw(frame, targetNs, halves = frame.secondUs > 0, finish = display.finish(pictureUs, playSpeed), late = {
                inTime && display.misses((wantedNs - System.nanoTime()) / 1000, toScreenUs, (SystemClock.elapsedRealtime() - lastShownMs) * 1000)
            })
            val tookUs = (System.nanoTime() - fromNs) / 1000
            if (!drawn) display.shown(renderer.uploadUs, paintUs, tookUs, renderer.waitedUs)
            LateSkip.notes?.invoke("Z${ptsUs / 1000} t${fromNs / 1_000_000} f${earlyUs / 1000} u${renderer.uploadUs / 1000} p${paintUs / 1000} d${tookUs / 1000} q${synchronized(frameLock) { ready.size }}/$room${if (slow) " langsam" else ""}${if (renderer.handedOver) "" else " weg"}")
            if (!renderer.handedOver) {
                droppedFrames++
                dropDisplay++
                return
            }
            lastShownMs = SystemClock.elapsedRealtime()
            renderedFrames++
            shownUs = ptsUs
            noteShown(earlyUs, tookUs)
            if (!firstFrameShown) {
                if (!alive()) return
                firstFrameShown = true
                DnaLog.i(TAG, "FFmpeg-Software: erstes Bild gezeigt (${frame.width}×${frame.height}, ${if (renderer.dolbyVision) "Dolby Vision umgerechnet" + (if (renderer.hdr) ", echtes HDR" else "") else if (frame.transfer == 16) (if (renderer.hdr) "echtes HDR10" else "HDR10 → SDR") else "SDR"})")
                listener.onFirstFrame()
                startMark("erstes Bild gezeigt")
                if (starts) awaitReserve(renderer)
                if (!owned(gen) {
                        startClock(ptsUs, audioPlayable)
                        if (videoStartUs == Long.MIN_VALUE) videoStartUs = ptsUs
                    }) return
                if (!audioPlayable) owned(gen) { setBuffering(false) }
                else awaitAudioStart(gen)
            }
            if (frame.secondUs > 0) showSecond(renderer, frame)
        }

        // Fürs Protokoll (nur Anzeige-Thread).
        private var notedMs = 0L
        private var notedEarlyUs = 0L
        private var notedCount = 0
        private var longestDrawUs = 0L

        /** Alle 5 s eine Zeile, wie beim Decoder des Geräts. Bis 0.80.5 stand vom eigenen nirgends, wie gleichmäßig er lief und was das Zeichnen kostete. */
        private fun noteShown(earlyUs: Long, tookUs: Long) {
            notedEarlyUs += earlyUs
            notedCount++
            longestDrawUs = maxOf(longestDrawUs, tookUs)
            if (notedMs == 0L) notedMs = lastShownMs
            if (lastShownMs - notedMs < 5_000) return
            val seconds = (lastShownMs - notedMs) / 1000.0
            DnaLog.routine(TAG, "Bild: im Mittel ${notedEarlyUs / notedCount / 1000} ms vor seiner Zeit gezeichnet, ${"%.0f".format(java.util.Locale.GERMANY, notedCount / seconds)} je Sekunde, " +
                "Zeichnen ${display.paintUs / 1000} ms, längstes ${longestDrawUs / 1000} ms, gezeigt $renderedFrames, verworfen $droppedFrames" +
                dropDetail().let { if (it.isEmpty()) "" else " ($it)" } +
                ", Vorrat ${synchronized(lock) { videoQueue.size }} Bilder, ${synchronized(frameLock) { ready.size }} von $room fertig")
            notedMs = lastShownMs
            notedEarlyUs = 0
            notedCount = 0
            longestDrawUs = 0
        }

        /** Das zweite Halbbild, einen halben Bildabstand nach dem ersten. Käme es zu spät, bleibt es weg, sonst hielte es auch das nächste Bild auf. */
        private fun showSecond(renderer: GlYuvRenderer, frame: NativeVideo.Frame) {
            val ptsUs = frame.ptsUs + frame.secondUs
            while (alive() && !paused && !buffering) {
                val earlyUs = ((ptsUs - clock.nowUs() - avSyncUs) / playSpeed).toLong()
                // Zu spät, oder die Uhr steht seit dem ersten Halbbild woanders. Auch dieses muss erst gezeichnet werden.
                if (display.tooLate(toScreenUs + display.paintUs - earlyUs, pictureUs, playSpeed) || earlyUs > SECOND_WAIT_MAX_US) return
                val drawAheadUs = display.aheadUs(toScreenUs, pictureUs, playSpeed)
                if (earlyUs <= drawAheadUs) {
                    renderer.drawSecond(frame, grid.at(ptsUs, System.nanoTime() + earlyUs * 1000, playSpeed))
                    return
                }
                synchronized(frameLock) { if (alive()) frameLock.wait(((earlyUs - drawAheadUs) / 1000).coerceAtLeast(1)) }
            }
        }

        /**
         * Das erste Bild ist schon zu sehen, aber Uhr und Ton laufen erst los, wenn der Decoder vorgearbeitet hat. Gerade geöffnet braucht er für ein Bild
         * ein Vielfaches seiner Zeit (Threads und Speicher anlegen), und die nächsten kämen zu spät.
         */
        private fun awaitReserve(renderer: GlYuvRenderer) {
            val until = System.nanoTime() + LateSkip.START_WAIT_US * 1000
            displayRunUpUs = { display.runUpUs(toScreenUs, spacingUs, playSpeed) }
            while (alive() && !clock.started && System.nanoTime() < until) {
                // Solange die Uhr steht, nimmt niemand das nächste weg.
                val next = synchronized(frameLock) {
                    // Gerade geöffnet steht der Abstand der Bilder noch nicht fest: Dann zählen die, die bereitliegen.
                    spacingUs = if (pictureUs > 0) pictureUs else if (ready.size < 2) 0L else (ready.last().ptsUs - ready.first().ptsUs) / (ready.size - 1)
                    ready.firstOrNull()
                }
                if (next != null && (!next.half || renderer.hdr || renderer.dolbyVision) && display.rehearses(spacingUs, playSpeed)) {
                    val paintUs = renderer.rehearse(next, halves = next.secondUs > 0)
                    display.rehearsed(renderer.uploadUs, paintUs)
                    LateSkip.notes?.invoke("V${next.ptsUs / 1000} t${System.nanoTime() / 1_000_000} p${paintUs / 1000}")
                    continue
                }
                if (synchronized(lock) { videoQueue.isEmpty() }) return
                synchronized(frameLock) { if (ready.size < room) frameLock.wait(10) else return }
            }
        }

        /** So lange ist beim Öffnen ein Bild zu sehen ([awaitReserve]), 0 = noch nicht bekannt. */
        @Volatile private var spacingUs = 0L

        fun release() {
            synchronized(frameLock) { if (drawing && ending == 0) ending = softDrawing.begin() }
            if (released) return
            released = true
            synchronized(lock) { lock.notifyAll() }
            synchronized(frameLock) { frameLock.notifyAll() }
            // Die Threads geben Decoder und Anzeige selbst frei (nie während sie arbeiten).
        }
    }

    /**
     * Ein Video-Decoder für eine Konfiguration. Eingabe aus [videoQueue], Ausgabe zum Darstellungszeitpunkt an die
     * Bildfläche. Läuft auf dem Video-Thread (Rückrufe kommen dort an). Jeder Aufruf an MediaCodec ist abgesichert.
     */
    private inner class VideoDecoder(
        val config: VideoConfig, surface: Surface, val name: String, val gen: Int,
        /** Der Sender schickt die Halbbilder einzeln (1080i), nicht als Vollbild. */
        separateFields: Boolean,
    ) {
        private val surfaceForRate: Surface? = surface
        private val codec: MediaCodec
        private val freeInputs = ArrayDeque<Int>()
        private val decoderKey = "$name/${config.mime}/${config.width}x${config.height}"
        /** Gerade geöffnet bekommt er nicht gleich alles, was er annähme. */
        private val opening = OpeningFeed(openingNeeds[decoderKey], if (separateFields) 2 else 1)
        /** Fertige Bilder, die auf ihre Zeit warten: die Nummern ihrer Ausgabepuffer. */
        private val held = HashMap<Int, Long>()
        /** Was schon auf der Bildfläche auf seine Zeit wartet. */
        private val handover = EarlyHandover(UsualPlaces[decoderKey])
        /** Er wird geleert, sobald keins mehr wartet. Bis dahin bekommt er nichts: Es wäre mit weg. */
        private var throwing = false
        /** So oft wurde er geleert: Die Nummern seiner Puffer von davor gelten nicht mehr. */
        private var emptied = 0
        /** Rückrufe von vor dem Leeren können noch unterwegs sein. */
        private var emptying = 0
        private var emptiedLogNs = 0L
        private val syncMode = android.os.Build.VERSION.SDK_INT < 31
        private var dropRasl = config.mime == Codec.HEVC.mime
        /** Als Dolby-Vision-Decoder eingerichtet (bekommt RPU und Bild unverändert). */
        private val dvMode = name in dvDecoderNames
        /** Dolby-Vision-Strom an einem normalen HEVC-Decoder: RPU und Erweiterungsebene vorher entfernen. */
        private val stripDv = config.dvProfile != null && !dvMode
        /** Dolby Vision Profil 5 an einem normalen HEVC-Decoder: Die Grafik rechnet die Farben um (siehe [GlDolbyVision]). */
        private val convertDv = config.dolbyVisionColors && !dvMode && GlDolbyVision.external
        private val dvReader = if (convertDv) DvColorReader() else null
        private var dvColor = DvColor.DEFAULT
        /**
         * Einstieg (Start, Sprung zum Schlüsselbild): Ausgaben mit früherer Zeit als dieses Schlüsselbild sind Vorlauf-Bilder,
         * die sich auf Bilder vor dem Einstieg beziehen (offene Bildgruppe, I-Bild ohne IDR). Der Decoder kennt diese nicht –
         * er zeigt sie mit grünen/grauen Blöcken. Verworfen, bis das Schlüsselbild selbst herauskommt.
         */
        private var leadingBeforeUs = Long.MIN_VALUE
        private var leadingDropped = 0
        /** Seit dem letzten Einstieg verworfene Vorlauf-Bilder; höchstens [MAX_LEADING_FRAMES] (Zeitsprung im Strom). */
        private var leadingRun = 0
        /** Späteste Zeit, die bisher in den Decoder ging, und ihr Stand beim letzten Sprung: Bis dahin sind alle Ausgaben heil. */
        private var fedUntilUs = Long.MIN_VALUE
        private var intactUntilUs = Long.MIN_VALUE
        /** Weit hinter der Uhr: Eingaben bis zum Schlüsselbild [skipTargetUs] auslassen (Decoder holt auf). */
        private var skipToKey = false
        /** Ziel des Sprungs (siehe [keyframeTarget]). */
        private var skipTargetUs = Long.MIN_VALUE
        /** Schlüsselbild, bei dem der letzte Sprung landete: Ausgaben davor lagen schon vor dem Sprung im Decoder. */
        private var skipLandedUs = Long.MIN_VALUE
        private val timelineJump = TimelineJump()
        private var skipPrevUs = Long.MIN_VALUE
        private var lastRenderNs = 0L
        /**
         * Kommt das Bild anhaltend zu spät (über [LATE_US], erst unter [ON_TIME_US] wieder pünktlich)? Steht vor dem
         * init-Block: Felder mit Objekten sind erst ab ihrer Zeile in der Datei gesetzt (siehe [syncLoop]).
         */
        private val lateWatch = LateWatch(LATE_US, ON_TIME_US, LATE_SUSTAINED_NS)
        /** Als echtes HDR, wenn im HDR-Testbild gewählt; geht das nicht, für einen normalen Bildschirm. */
        private fun dolbyVisionOutput(surface: Surface): GlDeinterlacer {
            chosenHdr()?.let { hdr ->
                runCatching { GlDeinterlacer(surface, config.height, deinterlace = false, dolbyVision = true, hdr = hdr, videoWidth = config.width) }
                    .onSuccess { DnaLog.i(TAG, "Dolby Vision: Ausgabe als echtes HDR (${hdr.label})"); return it }
                    .onFailure { DnaLog.w(TAG, "Dolby Vision: echtes HDR nicht möglich (${it.message}) – SDR") }
            }
            return GlDeinterlacer(surface, config.height, deinterlace = false, dolbyVision = true, videoWidth = config.width)
        }

        /** Tunneling für diesen Decoder (eingeschaltet und von ihm unterstützt). */
        private val tunneled: Boolean = tunnelActive && !convertDv && decoderSupportsTunneling(name, config.mime)

        /** Tunneling: Der Decoder hat ein Bild gezeigt. */
        private fun tunneledFrameShown(ptsUs: Long) {
            if (released || gen != generation) return
            renderedFrames++
            shownUs = ptsUs
            if (!firstFrameShown) {
                if (!owned(gen) { if (videoStartUs == Long.MIN_VALUE) videoStartUs = ptsUs }) return
                DnaLog.i(TAG, "$name: erstes Bild gezeigt (Tunneling)")
                firstFrameShown = true
                videoFailures = 0
                listener.onFirstFrame()
                startMark("erstes Bild gezeigt")
            }
        }

        /** Bilder über die GPU: Halbbilder umrechnen (nur 1080i, wenn eingeschaltet), Farben umrechnen oder nur durchreichen. */
        private var deinterlacer: GlDeinterlacer? = null
        /** Was der Decoder aus den Halbbildern macht (nur bei Halbbild-Sendern). */
        private val interlace: InterlaceFlow? = if (config.interlaced) InterlaceFlow() else null
        private val fieldPairs = FieldPairs()
        /** Unter diesem Schlüssel gilt, ob der Decoder die Halbbilder selbst umrechnet ([convertsFields]). */
        private val fieldsKey = "$name/${config.mime}/${if (separateFields) "einzeln" else "voll"}"
        /** Er rechnet selbst um: ohne Umweg über die Grafik direkt auf die Bildfläche. */
        private var directFields = false
        /** Über die GPU-Umrechnung erst kurz vor der Zeit freigeben (sie nimmt nur ein Bild auf einmal an), aber so früh, wie sie es braucht. */
        private val holdUs get() = deinterlacer?.aheadUs ?: HOLD_US
        /** So lange vor seiner Zeit muss ein Bild aus dem Decoder kommen, damit es pünktlich zu sehen ist. */
        private val aheadUs: Long get() = toScreenUs + (deinterlacer?.paintUs ?: 0)
        /** Gleichmäßige Anzeigezeiten im festen Abstand der Zeitstempel (wie Media3). */
        private val grid = FrameGrid()

        // Bildrate aus den Zeitstempeln (für die Bildwechselrate des Displays, Android 11+).
        private var rateFirstPts = Long.MIN_VALUE
        private var rateFrames = 0
        private var announcedFps = 0f

        /**
         * Nach 50 gezeigten Bildern die Bildrate an die Bildfläche melden (Surface.setFrameRate, wie Media3): Handys mit
         * 60/90/120 Hz schalten dann, wo möglich, auf eine passende Rate (etwa 50/100 Hz bei 25 Bildern/s) – sonst steht
         * jedes Bild mal 2, mal 3 Bildwechsel (Ruckeln). Fernseher stellt die App ohnehin selbst um.
         */
        private fun noteFrameRate(ptsUs: Long) {
            if (android.os.Build.VERSION.SDK_INT < 30 || isTv) return
            if (rateFirstPts == Long.MIN_VALUE || ptsUs < rateFirstPts) {
                rateFirstPts = ptsUs
                rateFrames = 0
                return
            }
            if (++rateFrames < 50) return
            val fps = (rateFrames * 1_000_000.0 / (ptsUs - rateFirstPts).coerceAtLeast(1)).toFloat()
            rateFirstPts = ptsUs
            rateFrames = 0
            val rounded = listOf(23.976f, 24f, 25f, 29.97f, 30f, 50f, 59.94f, 60f).minBy { kotlin.math.abs(it - fps) }
                .takeIf { kotlin.math.abs(it - fps) < 1f } ?: return
            if (rounded == announcedFps) return
            announcedFps = rounded
            runCatching {
                surfaceForRate?.setFrameRate(rounded, android.view.Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE)
                DnaLog.i(TAG, "Bildrate $rounded an die Bildfläche gemeldet")
            }
        }

        private fun releaseTimeNs(ptsUs: Long, wantedNs: Long, snap: Boolean = true): Long {
            val target = grid.at(ptsUs, wantedNs, playSpeed)
            displaySync.onFrame(ptsUs, wantedNs, target)
            return if (snap) VsyncSampler.adjust(target) else target
        }
        private var lateSumUs = 0L
        private var lateCount = 0
        private var lateLogAt = 0L
        @Volatile private var released = false
        private var firstFrameShown = false
        private var endOfStreamQueued = false
        /** Schlicht eingerichtet (wie VLC) statt wie Media3. */
        private var plainFormat = false
        /** Einrichtung dieses Versuchs (siehe [VARIANT_TUNED] …). */
        private var variant = VARIANT_TUNED
        /** Unter diesem Schlüssel wird die Einrichtung gemerkt, die ein Bild brachte (Decoder, Bittiefe, 4K). Vor init. */
        private val rememberKey = variantKey(name, config, live)

        /**
         * Synchroner Betrieb: freie Eingänge holen, Proben hinein, fertige Bilder heraus – alle paar Millisekunden.
         * Steht vor dem init-Block: Felder werden in der Reihenfolge der Datei gesetzt; dahinter war es beim ersten Aufruf
         * noch null (Absturz „Runnable.run() on a null object“ auf dem Fire TV).
         */
        private val syncInfo = MediaCodec.BufferInfo()
        private val syncLoop: Runnable = object : Runnable {
            override fun run() {
                if (released) return
                var busy = false
                try {
                    while (!released) {
                        val index = codec.dequeueInputBuffer(0)
                        if (index < 0) break
                        freeInputs.addLast(index)
                        opening.returned(index, SystemClock.elapsedRealtime())
                        busy = true
                    }
                    if (!released) pump()
                    while (!released) {
                        val out = codec.dequeueOutputBuffer(syncInfo, 0)
                        when {
                            out >= 0 -> {
                                outputAvailable(out, syncInfo.presentationTimeUs, syncInfo.flags)
                                busy = true
                            }
                            out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> formatChanged(codec.outputFormat)
                            out == MediaCodec.INFO_TRY_AGAIN_LATER -> break
                            else -> Unit // Ausgabepuffer geändert (alte Geräte): nichts zu tun
                        }
                    }
                } catch (e: Exception) {
                    DnaLog.w(TAG, "Video-Decoder-Fehler $name: ${e.javaClass.simpleName} ${e.message}")
                    if (!released) failed(e.javaClass.simpleName + (e.message?.let { ": $it" } ?: ""))
                    return
                }
                if (!released) videoHandler?.postDelayed(this, if (busy) 1L else SYNC_POLL_MS)
            }
        }

        init {
            // Auch nach dem Spulen ein neuer: Was über den vorigen gezählt ist, gilt für ihn nicht.
            contest.interrupt()
            /**
             * [tuned]: wie Media3 (Platz für Auflösungswechsel, Echtzeit-Vorrang, bei 4K Arbeitstakt 60 Bilder/s).
             * Sonst schlicht wie VLC: nur Art, Größe, Parametersätze, Eingabepuffer. Der MediaTek-Decoder des Xiaomi 11T
             * brach bei 4K HDR10 mit der Media3-Einrichtung ab (auch mit ExoPlayer), VLC spielte. Bei 10 Bit daher erst
             * schlicht, beim zweiten Versuch wie Media3; bei 8 Bit umgekehrt.
             */
            fun format(tuned: Boolean, rate: Float = 60f) = MediaFormat.createVideoFormat(if (dvMode) DolbyVision.MIME else config.mime, config.width, config.height).apply {
                // Wie Media3: Dolby Vision mit seinem Profil (der Decoder wählt danach die Verarbeitung).
                if (dvMode) DolbyVision.codecProfile(config.dvProfile ?: 0).takeIf { it > 0 }?.let { setInteger(MediaFormat.KEY_PROFILE, it) }
                config.csd0?.let { setByteBuffer("csd-0", ByteBuffer.wrap(it)) }
                config.csd1?.let { setByteBuffer("csd-1", ByteBuffer.wrap(it)) }
                // Eingabepuffer genau wie Media3 (Pixel × 3/2 ÷ Mindest-Kompression: H.264 2, HEVC 4; H.264 auf Makroblöcke
                // gerundet). Größere Bilder legen den Decoder mit größerem Puffer neu an (siehe pump).
                val w = maxOf(config.width, 1920)
                val h = maxOf(config.height, 1080)
                val pixels = if (config.mime == Codec.H264.mime) ((w + 15) / 16) * ((h + 15) / 16) * 256 else w * h
                val minCompression = if (config.mime == Codec.HEVC.mime) 4 else 2
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(pixels * 3 / (2 * minCompression), inputSizeHint))
                if (tunneled) {
                    setFeatureEnabled(MediaCodecInfo.CodecCapabilities.FEATURE_TunneledPlayback, true)
                    setInteger(MediaFormat.KEY_AUDIO_SESSION_ID, audioSessionId)
                }
                if (tuned) {
                    // Platz für Auflösungswechsel im Strom (HD ↔ 4K), ohne neu anzulegen.
                    setInteger(MediaFormat.KEY_MAX_WIDTH, maxOf(config.width, 1920))
                    setInteger(MediaFormat.KEY_MAX_HEIGHT, maxOf(config.height, 1080))
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                    // Immer ein Arbeitstakt deutlich über der Bildrate. Ohne Angabe takten manche Decoder genau auf die
                    // Bildrate, die sie selbst annehmen (Fire TV, MediaTek): Kurzbericht 22.11., RTL HD 720p25 – Decoder
                    // 99–115 % Echtzeit bei 480 Bildern Vorrat, Bild dauerhaft ~180 ms hinter dem Ton (Lippen versetzt),
                    // jeder kleine Hänger kostete einen Ton-Halt zum Aufholen (Ruckler). Mit Spielraum holt er selbst auf.
                    // Früher nur bei 4K – oder erst, nachdem er als gedrosselt erkannt war (siehe checkThrottled).
                    setFloat(MediaFormat.KEY_OPERATING_RATE, rate)
                }
            }
            // Versuche je Decoder: 8 Bit erst wie Media3, dann schlicht. 10 Bit erst schlicht, dann wie Media3, dann über
            // die GPU (Decoder → SurfaceTexture → Anzeige per OpenGL): Der MediaTek-Decoder des 11T bricht genau beim
            // Umstellen auf HDR-Ausgabe an die Anzeige ab – mit der GPU als Abnehmer bekommt er andere Puffer.
            // Gemerkt wird je Decoder UND Art Bild (Bittiefe, 4K): Früher galt die Einrichtung, die bei einem 10-Bit-Sender
            // (schlicht zuerst) ein Bild brachte, danach für alles auf diesem Decoder. Kurzbericht 10.12.: Serien in 1080p24
            // HEVC 8 Bit liefen so „schlicht wie VLC“, ohne Echtzeit-Vorrang und Arbeitstakt – der Decoder kam knapp nicht
            // mit, alle ~11 s fielen ~5 Bilder als „zu spät“ weg (1.150–1.520 je Folge), das Nachfordern des Arbeitstakts
            // im laufenden Betrieb wirkte nicht.
            val variants = variantsFor(config, live)
            val order = workingVariant[rememberKey]?.takeIf { it in variants }?.let { listOf(it) + (variants - it) } ?: variants
            variant = order[videoFailures % order.size]
            val tunedNow = variant == VARIANT_TUNED
            plainFormat = !tunedNow
            // Wie Media3: Echtzeit-Vorrang und, bei 4K, ein Arbeitstakt für 60 Bilder/s. Manche Decoder (MediaTek in
            // Handys) laufen sonst gedrosselt – 4K ruckelt oder kommt zu spät. Lehnt ein Decoder das ab, ohne diese Angaben.
            // Halbbilder (1080i): Der Decoder schreibt in die Fläche der GPU-Umrechnung, die 50 Bilder/s zeigt. Klappt das
            // Einrichten nicht, direkt (wie bisher). Nicht mit Tunneling (dort zeigt der Decoder selbst).
            val viaGpu = variant == VARIANT_GPU && !tunneled
            val wantsFields = config.interlaced && this@DnaEngineCore.config.deinterlace && !tunneled
            directFields = wantsFields && !viaGpu && convertsFields[fieldsKey] == true
            // Ohne die Umrechnung wären die Farben falsch: Lässt sie sich nicht einrichten, ist der nächste Decoder dran.
            deinterlacer = if (convertDv) dolbyVisionOutput(surface)
            else if (viaGpu || wantsFields && !directFields) {
                runCatching { GlDeinterlacer(surface, config.height, deinterlace = !viaGpu, videoWidth = config.width) }
                    .onFailure { DnaLog.w(TAG, "Deinterlacing aus: ${it.message}") }.getOrNull()
            } else null
            displayRunUpUs = deinterlacer?.let { gl -> { gl.runUpUs } }
            val target = deinterlacer?.inputSurface ?: surface
            // Arbeitstakt 60; war der Decoder in dieser Sitzung schon gedrosselt (siehe checkThrottled), bis Full HD 120.
            // Lehnt er 120 ab, erst 60, dann schlicht.
            val boosted = synchronized(throttledDecoders) { name in throttledDecoders } && config.width * config.height <= 1920 * 1088
            var how = when (variant) { VARIANT_GPU -> "über die GPU"; VARIANT_PLAIN -> "schlicht"; else -> "" }
            codec = try {
                if (tunedNow) {
                    var started: MediaCodec? = null
                    for (rate in if (boosted) listOf(120f, 60f) else listOf(60f)) {
                        started = startCodec(name, format(tuned = true, rate = rate), target, what = "Arbeitstakt ${rate.toInt()}")
                        if (started != null) {
                            how = "mit Arbeitstakt ${rate.toInt()}"
                            break
                        }
                    }
                    started ?: startCodec(name, format(tuned = false), target, last = true)!!.also { how = "schlicht (Arbeitstakt abgelehnt)" }
                } else startCodec(name, format(tuned = false), target, last = true)!!
            } catch (e: Exception) {
                deinterlacer?.release()
                if (tunneled) tunnelFailed("Decoder startet nicht")
                throw e
            }
            // Erst nach dem Konstruktor (auf demselben Thread) – und nur, wenn er durchlief: Scheiterte das Anlegen danach
            // noch, war syncLoop nie gesetzt und der Aufruf beendete die App (Absturz in 0.60.1 auf dem Fire TV).
            if (syncMode) videoHandler?.post { if (!released && video === this@VideoDecoder) syncLoop.run() }
            if (gen == generation) videoDecoderName = name + when {
                deinterlacer == null -> ""
                convertDv -> DV_NAME
                viaGpu -> " · über die GPU"
                else -> " · Halbbilder → 50 B/s"
            }
            videoSetup = how
            // Dolby Vision Profil 5, und weder das Gerät noch die App kann die Farben umrechnen: Das Bild kommt, aber grün/lila –
            // einmal je Strom sagen.
            if (config.dolbyVisionColors && !dvMode && !convertDv && !dvNoticeShown) {
                dvNoticeShown = true
                DnaLog.w(TAG, "Dolby Vision Profil 5 über $name (ohne Dolby-Vision-Decoder): Farben werden falsch (grün/lila)")
                listener.onInfo("⚠ Dieser Film ist in Dolby Vision (Profil 5) – das kann dieses Gerät nicht in richtigen Farben " +
                    "zeigen (grün/lila). Bitte eine andere Fassung wählen (ohne 4K/DV).")
            }
            DnaLog.i(TAG, "Video: $name ${config.mime} ${config.width}×${config.height} ${config.bitDepth} Bit" +
                (when (variant) { VARIANT_GPU -> " (über die GPU)"; VARIANT_PLAIN -> " (schlicht wie VLC)"; else -> " ($how)" }) +
                (if (convertDv) ", Dolby Vision: Farben über die Grafik umgerechnet" else "") +
                (if (config.interlaced) ", Halbbilder" + (if (separateFields) " einzeln" else "") +
                    (if (deinterlacer != null) " (GPU-Deinterlacing)" else if (directFields) " (rechnet der Decoder selbst um)" else "") else ""))
            listener.onInfo("DNA Engine · $name")
        }

        /** Decoder anlegen und starten; null bei Fehler (mit [last] = wirft den Fehler weiter). [what]: Einrichtung fürs Protokoll. */
        private fun startCodec(name: String, format: MediaFormat, surface: Surface, last: Boolean = false, what: String = ""): MediaCodec? {
            val starting = decoderReleases.begin(DecoderReleases.START_HUNG_MS)
            var created: MediaCodec? = null
            try {
                val codec = MediaCodec.createByCodecName(name)
                created = codec
                // Wie Media3: asynchron erst ab Android 12. Davor (alle Fire-OS-Versionen, ältere Handys) synchron im
                // Takt abfragen – die Rückrufe sind dort bei manchen Decodern (MediaTek, Amlogic) unzuverlässig.
                if (!syncMode) codec.setCallback(object : MediaCodec.Callback() {
                    override fun onInputBufferAvailable(c: MediaCodec, index: Int) = inputAvailable(index)
                    override fun onOutputBufferAvailable(c: MediaCodec, index: Int, info: MediaCodec.BufferInfo) =
                        outputAvailable(index, info.presentationTimeUs, info.flags)
                    override fun onError(c: MediaCodec, e: MediaCodec.CodecException) {
                        DnaLog.w(TAG, "Video-Decoder-Fehler $name: ${e.diagnosticInfo}")
                        if (released) return
                        failed(e.diagnosticInfo)
                    }
                    override fun onOutputFormatChanged(c: MediaCodec, format: MediaFormat) = formatChanged(format)
                }, videoHandler)
                // Tunneling: Bilder zeigt der Decoder selbst – gezählt wird über diese Meldung.
                if (tunneled && android.os.Build.VERSION.SDK_INT >= 23) {
                    codec.setOnFrameRenderedListener({ _, presentationTimeUs, _ -> tunneledFrameShown(presentationTimeUs) }, videoHandler)
                }
                codec.configure(format, surface, null, 0)
                codec.start()
                return codec
            } catch (e: Exception) {
                runCatching { created?.release() }
                if (last) throw e
                DnaLog.w(TAG, "Video-Decoder $name lehnt ${what.ifEmpty { "die Einrichtung" }} ab (${e.javaClass.simpleName}) – nächster Versuch")
                return null
            } finally {
                decoderReleases.done(starting)
            }
        }

        /** Mindestens ein Schlüsselbild ging an den Decoder (ab dann zählt die Frist für das erste Bild). */
        private var fedKeyframe = false
        private var fedAtMs = 0L
        private var inputsQueued = 0
        private var outputsSeen = 0

        private fun inputAvailable(index: Int) {
            if (released || emptying > 0) return
            freeInputs.addLast(index)
            opening.returned(index, SystemClock.elapsedRealtime())
            guarded { pump() }
        }

        private fun outputAvailable(index: Int, ptsUs: Long, flags: Int) {
            if (released || emptying > 0) return
            if (outputsSeen++ == 0) DnaLog.i(TAG, "$name: erste Ausgabe nach ${SystemClock.elapsedRealtime() - fedAtMs} ms ($inputsQueued Proben hinein)")
            if (flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                guarded { codec.releaseOutputBuffer(index, false) }
                return
            }
            opening.out(SystemClock.elapsedRealtime())
            opening.learned?.let { openingNeeds[decoderKey] = it }
            guarded { render(index, ptsUs) }
            if (!released) guarded { recheck() }
            if (braked && !syncMode && !released) guarded { pump() }
        }

        /** Nach jedem fertigen Bild, siehe [LateSkip.recheck] und [LateSkip.restLate]. */
        private fun recheck() {
            if (gen != generation || skipToKey || !maySkip()) return
            val clockUs = clock.nowUs() + avSyncUs + (aheadUs * playSpeed).toLong()
            if (lateSkip.restLate(clockUs, System.nanoTime() / 1000, playSpeed)) return throwAway()
            if (!lateSkip.recheck(clockUs, System.nanoTime() / 1000, playSpeed, ::keyframeFrom)) return
            noteJump()
            noteSlow(toKey = true)
            throwAway()
        }

        /**
         * Was noch im Decoder steckt, käme nach dem Sprung alles zu spät und hielte nur das Schlüsselbild auf: Er wird geleert ([LateSkip.discards]).
         * Beim Öffnen nimmt er bis zu 16 Bilder an, bevor sein Tempo bekannt ist, und rechnete daran bis zu 2 s.
         */
        private fun throwAway() {
            if (lateSkip.discards()) throwing = true
            // Fertige, die noch auf ihre Zeit warten, sind pünktlich und wären mit weg. Alle auf einmal freigeben geht nicht: Die Umrechnung der
            // Halbbilder nimmt nur eins an.
            if (!throwing || held.isNotEmpty()) return
            throwing = false
            val from = System.nanoTime()
            codec.flush()
            emptied++
            freeInputs.clear()
            opening.emptied()
            endOfStreamQueued = false
            if (!syncMode) {
                // Wie Media3: Was schon gemeldet, aber noch nicht zugestellt ist, nennt Puffer, die es nicht mehr gibt. Erst danach kommen neue.
                emptying++
                if (videoHandler?.post { emptying-- } != true) emptying--
                codec.start()
            }
            interlace?.emptied()
            val tookUs = (System.nanoTime() - from) / 1000
            val gone = lateSkip.emptied(tookUs)
            droppedFrames += gone
            dropToKey += gone
            skippedToKey += gone
            if (emptied == 1 || from - emptiedLogNs > 60_000_000_000L) {
                emptiedLogNs = from
                DnaLog.i(TAG, "$name geleert (${tookUs / 1000} ms): $gone Bilder darin kämen zu spät, weiter beim nächsten Schlüsselbild")
            }
        }

        /** Das fertige Bild noch einmal prüfen, wenn seine Zeit näher ist. Wird der Decoder vorher geleert, gibt es den Puffer nicht mehr. */
        private fun later(index: Int, ptsUs: Long, ms: Long) {
            val of = emptied
            held[index] = ptsUs
            videoHandler?.postDelayed({
                if (!released && of == emptied) {
                    held.remove(index)
                    guarded {
                        render(index, ptsUs, first = false)
                        if (!released) throwAway()
                    }
                }
            }, ms)
        }

        private fun formatChanged(format: MediaFormat) {
            guarded {
                val w = format.getInteger(MediaFormat.KEY_WIDTH)
                val h = format.getInteger(MediaFormat.KEY_HEIGHT)
                val cw = if (format.containsKey("crop-right")) format.getInteger("crop-right") - format.getInteger("crop-left") + 1 else w
                val ch = if (format.containsKey("crop-bottom")) format.getInteger("crop-bottom") - format.getInteger("crop-top") + 1 else h
                deinterlacer?.videoWidth = cw
                deinterlacer?.videoHeight = ch
                // HDR10 über die GPU: dort auf SDR abbilden (sonst blass und dunkel).
                if (format.containsKey(MediaFormat.KEY_COLOR_TRANSFER))
                    deinterlacer?.pq = format.getInteger(MediaFormat.KEY_COLOR_TRANSFER) == MediaFormat.COLOR_TRANSFER_ST2084
                showSize(cw, ch)
            }
        }

        /**
         * Decoder, die stumm bleiben (nehmen Daten, liefern nie ein Bild – kommt bei 4K/10 Bit vor): nicht bis zum
         * Abbruch des Players warten, sondern gleich den nächsten Kandidaten nehmen.
         */
        private fun watchFirstFrame() {
            // Hardware liefert das erste Bild in Bruchteilen einer Sekunde; Software-Decoder brauchen bei 4K länger.
            val timeout = if (isHardwareName(name)) HARDWARE_SILENT_MS else SILENT_DECODER_MS
            videoHandler?.postDelayed({
                if (!released && !firstFrameShown && gen == generation && video === this && tunneled) {
                    // Manche Geräte melden gezeigte Bilder im Tunneling nicht: läuft der Ton, gilt das Bild als da.
                    if (audioStarted) tunneledFrameShown(videoStartUs.coerceAtLeast(0)) else tunnelFailed("$name zeigt kein Bild")
                } else if (!released && !firstFrameShown && gen == generation && video === this) {
                    DnaLog.w(TAG, "Video-Decoder $name: kein Bild nach ${timeout / 1000} s ($inputsQueued Proben hinein, $outputsSeen Ausgaben)")
                    release()
                    video = null
                    giveBack()
                    // Einmal frisch mit demselben Decoder in der anderen Einrichtung (schlicht/Media3) – erst dann der nächste.
                    videoFailures++
                    if (videoFailures >= variantsFor(config, live).size) nextCandidate("$name liefert kein Bild")
                    else listener.onInfo("$name liefert kein Bild – neu eingerichtet")
                    videoHandler?.post { feedVideo() }
                }
            }, timeout)
        }

        /** Nie die App abstürzen lassen: ein Fehler macht den Decoder unbrauchbar, es geht mit einem frischen weiter. */
        fun guarded(block: () -> Unit) {
            try {
                block()
            } catch (e: Exception) {
                DnaLog.w(TAG, "Video-Decoder $name: ${e.javaClass.simpleName} ${e.message}")
                if (!released) failed(e.javaClass.simpleName + (e.message?.let { ": $it" } ?: ""))
            }
        }

        private fun failed(reason: String) {
            // Nach einem Fehler meldet MediaCodec oft zweimal (Rückruf und der nächste Aufruf am schon freigegebenen
            // Decoder): nur einmal zählen – sonst wurde die zweite Einrichtung übersprungen.
            if (failureHandled) return
            failureHandled = true
            release()
            if (video === this@VideoDecoder) video = null
            if (gen != generation) return
            // Bildfläche weg (Player verlassen, Fenster gewechselt): kein Fehler des Decoders – mit der nächsten Fläche neu.
            if (this@DnaEngineCore.surface.let { it == null || it !== surfaceForRate }) return
            giveBack()
            if (!firstFrameShown) {
                videoFailures++
                if (videoFailures >= variantsFor(config, live).size) nextCandidate("$name: $reason")
                else listener.onInfo("Bild-Decoder neu eingerichtet ($reason)")
            } else listener.onInfo("Bild-Decoder neu gestartet ($reason)")
            videoHandler?.post { feedVideo() }
        }
        private var failureHandled = false

        /** Film, vor dem ersten Bild: was der Decoder schon bekam (ab dem Schlüsselbild), siehe [giveBack]. */
        private val fedBeforeFirstFrame = ArrayList<Sample>()
        private var giveBackPossible = true

        /**
         * Kein Bild aus diesem Decoder: seine Proben zurück in den Vorrat, damit der nächste Versuch mit demselben
         * Schlüsselbild beginnt. Früher waren sie weg – er wartete auf das nächste, bei Filmen oft 10 s weiter hinten.
         */
        private fun giveBack() {
            if (firstFrameShown || gen != generation || fedBeforeFirstFrame.isEmpty()) return
            synchronized(lock) {
                for (sample in fedBeforeFirstFrame.asReversed()) {
                    videoQueue.addFirst(sample)
                    queuedBytes += sample.data.size
                }
            }
            fedBeforeFirstFrame.clear()
        }

        /** Der Decoder bekommt gerade nichts, obwohl er annähme (siehe [LeadKeeper.enough]). */
        private var braked = false
        private var brakeWatched = false

        /** Proben an freie Eingabepuffer geben. */
        fun pump() {
            // Schon gespult oder umgeschaltet: Der Vorrat gehört dem nächsten Decoder.
            while (!released && gen == generation && !throwing && freeInputs.isNotEmpty()) {
                // Gerade geöffnet, oder er kommt nicht nach, und er hat genug vor sich: weiter mit dem nächsten fertigen Bild (oder wenn keins kommt).
                val starts = !tunneled && opening.enough(SystemClock.elapsedRealtime())
                if (starts || firstFrameShown && !tunneled && clock.started && !paused && !buffering && !catchUpHold && lateSkip.keeper.enough(System.nanoTime() / 1000, playSpeed)) {
                    braked = true
                    if (!syncMode && !brakeWatched) {
                        brakeWatched = true
                        videoHandler?.postDelayed({ brakeWatched = false; if (!released) guarded { pump() } }, 5 + if (starts) OpeningFeed.PATIENCE_MS else lateSkip.keeper.stallUs / 1000)
                    }
                    return
                }
                braked = false
                val sample = synchronized(lock) { takePicture(gen) }
                if (sample == null) {
                    if (inputEnded && !endOfStreamQueued) {
                        endOfStreamQueued = true
                        codec.queueInputBuffer(freeInputs.removeFirst(), 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    }
                    return
                }
                val part = if (interlace != null) fieldPairs.next(fieldParity(config, sample.data)) else FieldPairs.Part.WHOLE
                // Nennt ein Schlüsselbild keine Reihenfolge, gilt die vorige weiter.
                if (sample.keyframe) deinterlacer?.let { gl ->
                    val upperFirst = bottomFirst(config, sample.data)?.not() ?: return@let
                    if (gl.topFirst != upperFirst) DnaLog.i(TAG, "$name: Halbbilder, ${if (upperFirst) "oberes" else "unteres"} zuerst")
                    gl.topFirst = upperFirst
                }
                if (skipToKey) {
                    // Zeitsprung zurück im Strom (Live: Neuverbinden): Das Ziel gilt nicht mehr – nächstes Schlüsselbild.
                    if (skipPrevUs != Long.MIN_VALUE && sample.timeUs < skipPrevUs - JUMP_US) skipTargetUs = Long.MIN_VALUE
                    skipPrevUs = sample.timeUs
                    if (!sample.keyframe || sample.timeUs < skipTargetUs) {
                        droppedFrames++
                        dropToKey++
                        skippedToKey++
                        continue
                    }
                    skipToKey = false
                    skipLandedUs = sample.timeUs
                    leadingBeforeUs = sample.timeUs
                    leadingRun = 0
                    intactUntilUs = fedUntilUs
                }
                // Käme es zu spät heraus und bezieht sich kein anderes Bild darauf: gar nicht erst dekodieren (siehe LateSkip).
                val useless = lateSkip.useless
                val possible = !sample.keyframe && maySkip()
                val jumping = lateSkip.jumping
                if (lateSkip.skip(sample.timeUs, sample.data, sample.keyframe, part, possible,
                        if (possible) clock.nowUs() + avSyncUs + (aheadUs * playSpeed).toLong() else 0L, System.nanoTime() / 1000, playSpeed, ::keyframeFrom)
                ) {
                    if (lateSkip.jumping && !jumping) noteJump()
                    noteSkipped(toKey = lateSkip.jumping)
                    throwAway()
                    continue
                }
                if (lateSkip.useless && !useless) {
                    hurryInput = false
                    DnaLog.w(TAG, "$name: Strom ohne Bilder ohne Bezug – Auslassen hilft nicht")
                }
                if (dropRasl) {
                    when (firstVclType(sample.data)) {
                        8, 9 -> continue // RASL nach dem Einstieg: nicht dekodierbar, verwerfen
                        in 0..31 -> if (!sample.keyframe) dropRasl = false
                    }
                }
                noteAspect(sample)
                dvReader?.let { reader ->
                    reader.read(sample.data)?.let { dvColor = it }
                    deinterlacer?.colors(sample.timeUs, dvColor)
                }
                val data = if (stripDv) DolbyVision.strip(sample.data) else sample.data
                val index = freeInputs.removeFirst()
                val buffer = codec.getInputBuffer(index) ?: continue
                if (data.size > buffer.capacity()) {
                    if (data.size <= MAX_INPUT_BYTES && data.size > inputSizeHint) {
                        // Bild größer als der Eingabepuffer (4K mit sehr hoher Datenrate): Decoder mit größerem Puffer neu,
                        // ab diesem Bild – statt es (oft ein Schlüsselbild) zu verwerfen und Bildfehler zu haben.
                        DnaLog.i(TAG, "$name: Bild mit ${data.size / 1024} KB größer als der Eingabepuffer – größerer Puffer")
                        inputSizeHint = data.size + 256 * 1024
                        freeInputs.addFirst(index)
                        synchronized(lock) {
                            videoQueue.addFirst(sample)
                            queuedBytes += sample.data.size
                        }
                        release()
                        if (video === this) video = null
                        videoHandler?.post { feedVideo() }
                        return
                    }
                    // Kaputter Strom: auslassen.
                    codec.queueInputBuffer(index, 0, 0, sample.timeUs, 0)
                    opening.queued(index, SystemClock.elapsedRealtime())
                    continue
                }
                buffer.clear()
                buffer.put(data)
                codec.queueInputBuffer(index, 0, data.size, sample.timeUs, if (sample.keyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                opening.queued(index, SystemClock.elapsedRealtime())
                inputsQueued++
                windowIn++
                // Springt die Zeit im Strom zurück, zählt ab hier die neue.
                fedUntilUs = if (sample.timeUs < fedUntilUs && fedUntilUs - sample.timeUs > JUMP_US) sample.timeUs else maxOf(fedUntilUs, sample.timeUs)
                interlace?.input(field = part != FieldPairs.Part.WHOLE)
                if (firstFrameShown || live || fedBeforeFirstFrame.size >= MAX_GIVE_BACK) {
                    fedBeforeFirstFrame.clear()
                    giveBackPossible = false
                } else if (giveBackPossible) fedBeforeFirstFrame += sample
                if (sample.keyframe && !fedKeyframe) {
                    leadingBeforeUs = sample.timeUs
                    leadingRun = 0
                }
                if (sample.keyframe && !fedKeyframe) {
                    // Tunneling: Das Bild erscheint erst, wenn der Ton läuft – der Ton darf ab diesem Schlüsselbild beginnen.
                    if (tunneled) owned(gen) { if (videoStartUs == Long.MIN_VALUE) videoStartUs = maxOf(sample.timeUs, seekTargetUs) }
                    fedKeyframe = true
                    fedAtMs = SystemClock.elapsedRealtime()
                    DnaLog.i(TAG, "$name: erstes Schlüsselbild hinein (${sample.data.size / 1024} KB, ${if (syncMode) "synchron" else "asynchron"})")
                    watchFirstFrame()
                }
            }
        }

        /**
         * Ausgabe zum passenden Zeitpunkt zeigen (oder verwerfen, wenn zu spät bzw. vor der Spulstelle). [first]: Das Bild
         * kommt gerade aus dem Decoder (nicht ein zurückgehaltenes, das erneut geprüft wird).
         */
        private fun render(index: Int, ptsUs: Long, first: Boolean = true) {
            // Schon gespult oder umgeschaltet: Das Bild gehört nicht mehr dazu (die Freigabe des Decoders läuft gleich).
            if (released || gen != generation) return
            if (first) {
                windowOut++
                if (interlace?.output(ptsUs) == false) {
                    // Dieselbe Stelle noch einmal: nicht zeichnen (kostet nur Zeit) und nicht als verworfen zählen.
                    codec.releaseOutputBuffer(index, false)
                    return
                }
                decodedFrames++
                if (slowerDeviceMs > 0) Thread.sleep(slowerDeviceMs.toLong())
            }
            noteDecodeSpeed(ptsUs, first)
            if (first && ptsUs > newestOutUs && ptsUs >= seekTargetUs - 1_000) newestOutUs = ptsUs
            if (ptsUs < seekTargetUs - 1_000) {
                // Vor der Spulstelle: dekodiert, aber nicht gezeigt.
                codec.releaseOutputBuffer(index, false)
                return
            }
            if (first && leadingBeforeUs != Long.MIN_VALUE && ptsUs > intactUntilUs) {
                // Mehr als ein paar Vorlauf-Bilder gibt es nicht: Kommen weiter frühere Zeiten, sprang die Zeit im Strom.
                if (ptsUs < leadingBeforeUs && ++leadingRun <= MAX_LEADING_FRAMES) {
                    // Vorlauf-Bild vor dem Einstiegs-Schlüsselbild (siehe leadingBeforeUs): ohne Bezug, Blöcke – nicht zeigen.
                    // Bilder von vor dem Sprung (bis intactUntilUs) gehören nicht dazu, die sind heil.
                    if (leadingDropped++ == 0) DnaLog.i(TAG, "$name: Vorlauf-Bilder vor dem Schlüsselbild verworfen (Einstieg ohne IDR – sonst grüne/graue Blöcke)")
                    if (firstFrameShown) {
                        droppedFrames++
                        dropToKey++
                    }
                    codec.releaseOutputBuffer(index, false)
                    return
                }
                leadingBeforeUs = Long.MIN_VALUE
            }
            val audioPlayable = audioTrack?.let { canPlayAudio(it.codec) } == true
            if (!clock.started && !owned(gen) { startClock(ptsUs, audioPlayable) }) return
            if ((paused || buffering) && firstFrameShown) {
                // Angehalten: Bild bis zum Weiterspielen zurückhalten (das erste wird trotzdem gezeigt).
                if (first) lateSkip.keeper.out(ptsUs, System.nanoTime() / 1000, waiting = true)
                lateSkip.keeper.interrupt()
                later(index, ptsUs, 20)
                return
            }
            awaitSoundlessLead(gen)
            val clockUs = clock.nowUs()
            val earlyUs = ((ptsUs - clockUs - avSyncUs) / playSpeed).toLong()
            if (live && timelineJump.check(ptsUs, earlyUs, newestVideoUs, clock.followsAudio)) {
                // Zeitsprung im Bild (Live): Uhr neu ab diesem Bild.
                DnaLog.i(TAG, "Bild: Zeitsprung im Strom (${earlyUs / 1000} ms neben der Uhr) – Uhr neu ab diesem Bild")
                if (!owned(gen) { restartClock(ptsUs, audioPlayable) }) return
                skipLandedUs = Long.MIN_VALUE
                lastOutNs = 0L
                offsetBaseUs = Long.MIN_VALUE
                later(index, ptsUs, 0)
                return
            }
            // Ab dem Schlüsselbild des letzten Sprungs gilt wieder alles (auch ein neuer Sprung).
            if (ptsUs >= skipLandedUs) skipLandedUs = Long.MIN_VALUE
            lastEarlyUs = earlyUs
            val lateUs = aheadUs - earlyUs
            val atUs = System.nanoTime() / 1000
            val costUs = lateSkip.keeper.costUs
            if (first) {
                handover.out(atUs, costUs)
                UsualPlaces.after(decoderKey, handover)
                lateSkip.places = if (handover.sure) handover.most else 0
                lateSkip.keeper.placesAtLeast = handover.most
                lateSkip.worksOn = handover.sure && handover.worksOn
            }
            // Kommt er nicht nach, warten fertige Bilder auf der Bildfläche statt hier: Mancher arbeitet erst weiter, wenn sie weg sind. Nicht, solange die Uhr
            // ohne den Ton läuft: Stellt er sie neu, läge das Bild daneben.
            // Ebenso im Anlauf, solange sein Tempo noch nicht gemessen ist: Mit dem Bild, das die App zurückhält, stünde er.
            val runUp = runsUp && (costUs <= 0 || stillSilent) && !clock.guesses
            val early = firstFrameShown && deinterlacer == null && !tunneled && !catchUpHold && (runUp || lateSkip.keeper.tooSlow(playSpeed)) && (clock.followsAudio || !audioPlayable)
            val passed = first && early && held.isEmpty() && !lateSkip.farAhead(ptsUs, earlyUs - handover.nextInUs(atUs), playSpeed) &&
                handover.passes(atUs, earlyUs, costUs, holdUs)
            val backUs = if (passed) 0L else if (early) handover.holdUs(atUs, earlyUs, held.values.count { it < ptsUs }, holdUs) else earlyUs - holdUs
            if (first) {
                lateSkip.keeper.out(ptsUs, atUs, waiting = backUs > 0, earlyUs, aheadUs, kept = held.size + if (backUs > 0) 1 else 0, passed = passed)
                UsualCosts.after(decoderKey, lateSkip.keeper)
                // Für die ersten Bilder bekommt er auf der Bildfläche neue Puffer: Das dauert ein Vielfaches und sagt nichts über sein Tempo ([PictureLead]).
                if (stillSilent) lateSkip.keeper.interrupt(starting = true)
                lateSkip.out(ptsUs, lateUs)
            }
            if (first && firstFrameShown && !catchUpHold) noteLead(earlyUs)
            if (firstFrameShown) noteLateness(earlyUs)
            if (first) noteFieldConversion()
            val nowNs = System.nanoTime()
            if (first) noteOutput(clockUs, nowNs)
            // Anhaltend zu spät (über LATE_US, länger als eine Sekunde) oder weit zurück: Ton kurz anhalten statt Bilder
            // zu verwerfen (siehe startCatchUpHold). Gilt nicht im Tunneling (dort gleicht das Gerät selbst ab).
            // Und nicht für Bilder von vor dem letzten Sprung: Dahinter kommt schon das passende.
            if (firstFrameShown && !tunneled && ptsUs >= skipLandedUs) {
                // Anhaltend zu spät mit Hysterese (siehe LateWatch): Schwankt der Rückstand um LATE_US, läuft die Frist
                // trotzdem ab – früher begann sie bei jedem Bild knapp unter der Grenze von vorn, der Halt kam nie.
                val sustainedLate = lateWatch.update(earlyUs, nowNs)
                // Das Auslassen selbst geschieht vor dem Dekodieren (siehe [tooSlowFor]). Hier nur: Ist es vorbei?
                if (hurryInput && nowNs - lastSkipNs > HURRY_END_NS && earlyUs > 0) hurryInput = false
                // Was bleibt, sind Ströme ohne entbehrliche Bilder und Rückstände, die nicht vom Decoder kommen: Ton kurz anhalten.
                // Ohne Messung (gerade gestartet) kein Halt: Ob der Decoder Echtzeit schafft, ist noch offen. Und nicht neben dem
                // Auslassen: Dann ist er gemessen zu langsam, das Bild fiele nach jedem Halt wieder zurück.
                val lingers = lateWatch.lingers(earlyUs, nowNs)
                if (!catchUpHold && !hurryInput) {
                    if (earlyUs < -CATCH_UP_US || sustainedLate) startCatchUpHold(-earlyUs, if (speedMeasured) decodeSpeed else 0.0)
                    else if (lingers && speedMeasured) catchUpLingering(-earlyUs, nowNs)
                }
                if (catchUpHold) {
                    if (earlyUs >= 0 && catchUpAheadNs == 0L) catchUpAheadNs = nowNs
                    // Mit etwas Vorlauf weiter, sonst läge schon das nächste Bild wieder zurück. Mehr als seine paar Ausgabepuffer kann ein
                    // Decoder nicht vorlegen: Dann genügt, was da ist.
                    val caughtUp = earlyUs >= HOLD_LEAD_US || catchUpAheadNs != 0L && nowNs - catchUpAheadNs > HOLD_LEAD_WAIT_NS
                    if (caughtUp || SystemClock.elapsedRealtime() - catchUpHoldSinceMs > CATCH_UP_HOLD_MAX_US / 1000 + 1_000) {
                        endCatchUpHold(if (caughtUp) "eingeholt" else "Zeit abgelaufen")
                        // Nicht aufgeholt: nicht gleich der nächste Halt, erst wieder nach der vollen Frist.
                        if (!caughtUp) lateWatch.restart(nowNs)
                    }
                }
            }
            when {
                passed -> {
                    droppedFrames++
                    dropPassed++
                    codec.releaseOutputBuffer(index, false)
                }
                // Halt, aber dieses Bild ist seiner Zeit schon voraus: zurückhalten, bis die Uhr wieder läuft und es dran ist.
                catchUpHold && firstFrameShown && earlyUs > 0 ->
                    later(index, ptsUs, 5)
                // Während des Halts: jedes späte Bild sofort zeigen – die Uhr steht, das Bild läuft im Takt des Decoders weiter.
                catchUpHold && firstFrameShown -> {
                    deinterlacer?.expect(ptsUs, GlDeinterlacer.AT_ONCE, pictureIntervalUs, playSpeed)
                    codec.releaseOutputBuffer(index, true)
                    noteFrameRate(ptsUs)
                    lastRenderNs = nowNs
                    renderedFrames++
                    shownUs = ptsUs
                }
                // Es käme nach seinem Ton auf den Schirm, und das nächste pünktliche ist schon unterwegs: nicht zeigen (siehe LateSkip.show).
                first && firstFrameShown && !tunneled && !lateSkip.show(ptsUs, lateUs, (nowNs - lastRenderNs) / 1000, nowNs / 1000,
                    fed = stocked()) -> {
                    droppedFrames++
                    if (lateSkip.replaced(ptsUs)) {
                        dropToKey++
                        skippedToKey++
                    } else {
                        dropLate++
                        droppedLate++
                        noteLateDrop(-earlyUs)
                    }
                    codec.releaseOutputBuffer(index, false)
                }
                // Weit zurück, aber noch aus der Zeit vor dem letzten Sprung (lag schon im Decoder): spät zeigen, ohne noch
                // einmal zu springen. Früher löste jedes dieser Bilder einen weiteren Sprung aus, jeder um ein Schlüsselbild
                // weiter – Rundgang 03.12.: 600 ms zurück, vier Sprünge in 130 ms, Bild landete Sekunden vor der Uhr und
                // stand (39 von 250 Bildern gezeigt, 196 übersprungen).
                firstFrameShown && earlyUs < -CATCH_UP_US && (skipToKey || ptsUs < skipLandedUs) -> showLate(index, ptsUs, nowNs)
                // Weit zurück (Decoder schafft das Tempo nicht): zum Schlüsselbild springen, das zur Uhr passt, falls
                // eins im Vorrat liegt – sonst wird der Rückstand nie kleiner.
                firstFrameShown && earlyUs < -CATCH_UP_US && keyframeQueued() &&
                    (!hurryInput || System.nanoTime() - hurrySinceNs > HURRY_BEFORE_SKIP_NS) -> {
                    noteJump()
                    val now = clock.nowUs()
                    val reserveUs = synchronized(lock) { videoQueue.lastOrNull()?.let { it.timeUs - now } ?: 0L }
                    if (jumpLoop.jumped(SystemClock.elapsedRealtime(), reserveUs)) {
                        droppedFrames++
                        dropToKey++
                        skippedToKey++
                        codec.releaseOutputBuffer(index, false)
                        restartAtClock("${JumpLoop.JUMPS} Sprünge zum Schlüsselbild in ${JumpLoop.WINDOW_MS / 1000} s trotz ${reserveUs / 1000} ms Vorrat")
                        return
                    }
                    skipTargetUs = keyframeTarget(now)
                    skipPrevUs = Long.MIN_VALUE
                    val target = if (skipTargetUs == Long.MIN_VALUE) "dem nächsten Schlüsselbild" else "dem Schlüsselbild bei ${skipTargetUs / 1000} ms"
                    DnaLog.w(TAG, "Bild ${-earlyUs / 1000} ms hinter der Uhr – weiter ab $target " +
                        "(Bild ${ptsUs / 1000} ms, Uhr ${now / 1000} ms, ${synchronized(lock) { videoQueue.size }} Bilder im Vorrat)")
                    skipToKey = true
                    showLate(index, ptsUs, nowNs)
                }
                // Zu spät, aber gerade erst ein Bild gezeigt: verwerfen. Sonst lieber spät zeigen als stehen bleiben.
                // (0.61.26 zeigte bei „langsamem“ Decoder Bilder bis 0,3 s zu spät: Der Fire-TV-Decoder lieferte zeitweise
                // 95 % Echtzeit und galt damit als langsam – Bild lief dauerhaft bis 0,3 s hinter dem Ton. Wieder entfernt.)
                // Nicht, solange Bilder ohne Bezug ausgelassen werden (Decoder gemessen zu langsam): Ein fertig dekodiertes Bild
                // zu verwerfen spart keine Decoder-Arbeit, es fehlt nur auf dem Bildschirm. Rundgang 22.11.: Decoder 73 %, nur
                // 72 von 250 Bildern gezeigt (14 Bilder/s), 103 fertige verworfen. Den Rückstand bauen das Auslassen vor dem
                // Dekodieren und – ab CATCH_UP_US – der Sprung zum Schlüsselbild ab.
                // Und nicht, solange der Halt oder das Auslassen noch aussteht (siehe LateWatch.brief).
                firstFrameShown && earlyUs < -LATE_US && !hurryInput &&
                    nowNs - lastRenderNs < (if (lateWatch.brief(nowNs)) BRIEF_FRAME_GAP_NS else MIN_FRAME_GAP_NS) -> {
                    droppedFrames++
                    dropLate++
                    droppedLate++
                    noteLateDrop(-earlyUs)
                    codec.releaseOutputBuffer(index, false)
                }
                firstFrameShown && backUs > 0 ->
                    later(index, ptsUs, (backUs / 1000).coerceIn(1, if (clock.guesses) GUESS_POLL_MS else 500))
                else -> {
                    val wantedNs = nowNs + earlyUs.coerceIn(0, if (firstFrameShown) EarlyHandover.MAX_EARLY_US else HOLD_US) * 1000
                    val deint = deinterlacer
                    if (deint != null) {
                        // Über die GPU: jetzt freigeben, die Umrechnung zeigt beide Halbbilder zu ihren Zeitpunkten.
                        deint.expect(ptsUs, releaseTimeNs(ptsUs, wantedNs, snap = false), pictureIntervalUs, playSpeed)
                        codec.releaseOutputBuffer(index, true)
                    } else {
                        codec.releaseOutputBuffer(index, releaseTimeNs(ptsUs, wantedNs))
                        handover.given(wantedNs / 1000, nowNs / 1000)
                        lateSkip.keeper.given()
                        LateSkip.notes?.invoke("G${ptsUs / 1000} t${nowNs / 1_000_000} q${handover.waiting(nowNs / 1000)}/${handover.most}")
                    }
                    noteFrameRate(ptsUs)
                    // Seitdem ist es zu sehen, nicht seit der Weitergabe.
                    lastRenderNs = wantedNs
                    renderedFrames++
                    if (deint != null) {
                        // Was die Grafik nicht schaffte, war nicht zu sehen.
                        val gone = deint.takeSkipped()
                        renderedFrames -= gone
                        droppedFrames += gone
                        dropDisplay += gone
                        displaySpeedPercent = deint.speedPercent
                    }
                    shownUs = ptsUs
                    if (!firstFrameShown) {
                        if (!owned(gen) { if (videoStartUs == Long.MIN_VALUE) videoStartUs = ptsUs }) return
                        DnaLog.i(TAG, "$name: erstes Bild gezeigt (${earlyUs / 1000} ms vor/nach der Uhr)")
                        firstFrameShown = true
                        videoFailures = 0
                        rememberVariant(rememberKey, variant)
                        rememberHardware(softwareKey(config, live), failed = false)
                        listener.onFirstFrame()
                        startMark("erstes Bild gezeigt")
                        if (!audioPlayable) owned(gen) { setBuffering(false) }
                        else awaitAudioStart(gen)
                    }
                }
            }
        }

        /**
         * Bild weit hinter der Uhr, während es zum Schlüsselbild geht: trotzdem zeigen, solange nichts Besseres da ist. Verworfen spart
         * es dem Decoder nichts, und das Bild steht. Auf einem langsamen Gerät (Rundgang 26.12.: 9 Bilder/s aus dem Decoder) lagen bei
         * jedem Sprung rund zehn fertige Bilder im Decoder, also eine Sekunde: Zu sehen war fast nur noch eins je Sprung, 25 in fünf
         * Sekunden. Kommen sie dicht hintereinander (der Decoder stockte nur kurz), bleibt es bei einzelnen – kein Zeitraffer.
         */
        private fun showLate(index: Int, ptsUs: Long, nowNs: Long) {
            if (nowNs - lastRenderNs < LATE_SHOW_GAP_NS) {
                droppedFrames++
                dropToKey++
                skippedToKey++
                codec.releaseOutputBuffer(index, false)
                return
            }
            deinterlacer?.expect(ptsUs, GlDeinterlacer.AT_ONCE, pictureIntervalUs, playSpeed)
            codec.releaseOutputBuffer(index, true)
            noteFrameRate(ptsUs)
            lastRenderNs = nowNs
            renderedFrames++
            shownUs = ptsUs
        }

        /** Abstand der Bilder aus dem Decoder (µs), für die Umrechnung der Halbbilder. */
        private val pictureIntervalUs: Long get() = interlace?.intervalUs ?: InterlaceFlow.DEFAULT_US

        /**
         * Rechnet der Decoder die Halbbilder nachweislich selbst um, merken: Der nächste mit derselben Art Sender schreibt dann direkt auf
         * die Bildfläche. Der Umweg über die Grafik ändert dort nichts am Bild und kostet auf dem Stick viel. Im laufenden Strom
         * bleibt es, wie es ist (ein Wechsel wäre zu sehen). Liefert ein direkt angeschlossener Decoder doch nur Vollbilder, zurück.
         */
        private fun noteFieldConversion() {
            val flow = interlace ?: return
            if (flow.decoderConverts) {
                if (convertsFields.putIfAbsent(fieldsKey, true) == null) {
                    DnaLog.i(TAG, "$name rechnet Halbbilder selbst um (${if (flow.separateFields) "einzeln" else "als Vollbild"} hinein, " +
                        "${1_000_000 / flow.intervalUs} Bilder/s heraus) – nächstes Mal direkt auf die Bildfläche")
                }
            } else if (directFields && flow.decoderConvertsNot) {
                directFields = false
                convertsFields[fieldsKey] = false // in dieser Sitzung nicht noch einmal versuchen
                restartAtClock("$name rechnet diese Halbbilder doch nicht um – wieder über die Grafik")
            }
        }

        // Proben in den Decoder und Bilder heraus seit der letzten Zeile im Protokoll (siehe noteLateness).
        private var windowIn = 0
        private var windowOut = 0
        private var windowDuplicates = 0L
        /** Wie spät die Bilder aus dem Decoder kommen (alle 5 s ins Protokoll, zur Fehlersuche auf Geräten). */
        // Warum Bilder verworfen wurden (für das Protokoll): zu spät einzeln bzw. Sprung zum nächsten Schlüsselbild.
        private var droppedLate = 0
        private var skippedToKey = 0
        /** Gerade fallen Bilder ohne Bezug vor dem Dekodieren weg, weil der Decoder nicht nachkommt. */
        @Volatile private var hurryInput = false
        /** Sagt voraus, welches Bild zu spät käme, und lässt es weg, wenn es entbehrlich ist. */
        private val lateSkip = LateSkip(config.mime)
        private var hurrySinceNs = 0L
        private var lastSkipNs = 0L
        private var droppedNonRef = 0
        private var hurryLoggedNs = 0L
        private var hurryLogged = false

        /** Darf diese Probe wegfallen, wenn sie zu spät käme? Ist der Vorrat leer, liegt es am Strom: Auslassen brächte nichts. */
        private fun maySkip(): Boolean =
            !tunneled && firstFrameShown && clock.started && !paused && !buffering && !catchUpHold &&
                stocked()

        /** Er kam nicht nach, es geht beim nächsten Schlüsselbild weiter. */
        private fun noteJump() {
            keyJumps++
            compare(jump = true)
        }

        /** Kommt er dauernd nicht nach, zeigt der eigene, ob er mehr schafft ([DecoderContest]). */
        private fun compare(jump: Boolean) {
            if (!contestOpen || playSpeed > CONTEST_SPEED || !maySkip() || memoryHeadroom?.ok() == false) return
            val intervalUs = lateSkip.keeper.intervalUs
            if (!contest.skipped(clock.nowUs(), renderedFrames * perPicture, soundGaps(), if (perPicture == 2) intervalUs / 2 else intervalUs, jump)) return
            restartAtClock("$name zeigt nur ${contest.deviceRate.toInt()} Bilder je Sekunde – schafft der eigene Decoder mehr?", own = true) { video === this }
        }

        /** So viele sind je Bild aus dem Decoder zu sehen: Halbbilder rechnet die Grafik in zwei um. */
        private val perPicture: Int get() = if (deinterlacer != null && interlace.let { it != null && it.intervalUs >= InterlaceFlow.DOUBLE_BELOW_US }) 2 else 1

        /** Ein Bild ohne Bezug fiel weg, oder ([toKey]) eins, weil es erst beim nächsten Schlüsselbild weitergeht. */
        private fun noteSkipped(toKey: Boolean) {
            droppedFrames++
            if (toKey) {
                dropToKey++
                skippedToKey++
            } else {
                dropNonRef++
                droppedNonRef++
                compare(jump = false)
            }
            noteSlow(toKey)
        }

        /** Er kommt nicht nach: ins Protokoll, und wenn es anhält, mehr Arbeitstakt verlangen. */
        private fun noteSlow(toKey: Boolean) {
            val nowNs = System.nanoTime()
            lastSkipNs = nowNs
            val first = !hurryInput
            // Zuerst: Davon hängt ab, welche Messung gilt.
            hurryInput = true
            decoderSpeedPercent = speedPercent()
            if (first) {
                hurrySinceNs = nowNs
                // Ins Protokoll höchstens einmal je Minute; wie viel ausgelassen wurde, steht in der Bild-Statistik („ohne Bezug ausgelassen“).
                if (!hurryLogged || nowNs - hurryLoggedNs > 60_000_000_000L) {
                    hurryLogged = true
                    hurryLoggedNs = nowNs
                    DnaLog.w(TAG, "$name kommt nicht nach (${speedText()}) – lasse " +
                        (if (toKey) "das Ende mancher Bildgruppen" else "einzelne Bilder ohne Bezug") + " aus, damit das Bild beim Ton bleibt")
                }
            } else if (nowNs - hurrySinceNs > THROTTLED_SKIPPING_NS && !rateBoosted) {
                // Seit einer Sekunde muss ausgelassen werden: Vielleicht taktet er nur nach einer selbst angenommenen Bildrate.
                val queued = synchronized(lock) { videoQueue.size }
                if (queued >= THROTTLED_MIN_QUEUE) boostRate(queued)
            }
        }

        /** Tempo des Decoders in Prozent, auch während Bilder wegfallen. */
        private fun speedPercent(): Int = (((if (hurryInput) lateSkip.keeper.showingSpeed else null) ?: decodeSpeed) * 100).toInt()

        /** Fürs Protokoll. Bis 0.80.5 stand dort „100 %“, solange noch nichts gemessen war: „kommt nicht nach (100 % Echtzeit)“. */
        private fun speedText(): String =
            if (speedMeasured || hurryInput && lateSkip.keeper.showingSpeed != null) "${speedPercent()} % Echtzeit" else "Tempo noch nicht gemessen"

        private var lingerHoldNs = 0L

        /**
         * Das Bild hängt dauernd ein Stück hinter dem Ton, obwohl der Decoder nachkommt (siehe [LateWatch.lingers]): Der Ton hält einmal so
         * lange an, höchstens einmal je Minute. Beim Durchreichen nur einmal: Manche Soundbar ist nach jedem Halt eine Sekunde stumm.
         */
        private fun catchUpLingering(behindUs: Long, nowNs: Long) {
            lateWatch.lingerHandled()
            if ((lingerHoldNs == 0L || !passthrough && nowNs - lingerHoldNs > LINGER_HOLD_EVERY_NS) && startCatchUpHold(behindUs, decodeSpeed)) {
                lingerHoldNs = nowNs
            }
        }

        /** Tempo des Decoders, Fenster 2 s, das erste 1 s. */
        private val speedMeter = DecoderSpeed(FIRST_SPEED_WINDOW_MS, SPEED_WINDOW_MS)
        private val decodeSpeed: Double get() = speedMeter.speed
        private val speedMeasured: Boolean get() = speedMeter.measured
        /** Bis hierher fehlen in dem, was der Decoder bekam, ausgelassene Bilder. */
        private var holesUntilUs = Long.MIN_VALUE

        /** [first]: Das Bild kommt gerade aus dem Decoder (sonst liegt es schon da und wartet auf seine Zeit). */
        private fun noteDecodeSpeed(ptsUs: Long, first: Boolean) {
            // Solange Bilder ohne Bezug ausgelassen werden, springen die Zeitstempel über die ausgelassenen Bilder, der Decoder wirkte
            // schneller, als er ist (Rundgang: 141 % gemessen bei tatsächlich 56 %). Danach kommen noch die, die er da schon hatte.
            if (hurryInput) holesUntilUs = fedUntilUs
            val holes = ptsUs <= holesUntilUs && holesUntilUs - ptsUs < JUMP_US
            // Angehalten oder Puffern: Die Zeit dazwischen ist keine Decoder-Zeit, sonst wirkt der Decoder nach jedem Puffern „langsam“.
            // Beim Halt zum Aufholen läuft das Bild dagegen weiter, so schnell der Decoder kann. Bis 0.80.5 begann die Messung auch
            // danach von vorn: Bei einem Halt alle 1,3 s war das Fenster von 2 s nie voll, und es blieb bei der Messung vom Start
            // (Rundgang 31.12.: „99 %“, geschafft wurden 84 %).
            val interrupted = paused || buffering || hurryInput || holes
            if (contestOpen && clock.started && !paused && !buffering && contest.keepsUp(clock.nowUs()) && contestInDoubt) {
                contestInDoubt = false
                contestKey?.let { contests.forget(it) }
            }
            if (!first) {
                if (interrupted) speedMeter.interrupt()
                return
            }
            if (!speedMeter.note(SystemClock.elapsedRealtime(), ptsUs, skipLandedUs, interrupted)) return
            decoderSpeedPercent = speedPercent()
            checkThrottled()
        }

        /** Zuletzt gemessener Abstand eines Bildes zur Uhr (µs, negativ = zu spät). */
        private var lastEarlyUs = 0L
        private var slowSamples = 0
        private var rateBoosted = false

        /**
         * Gedrosselter Decoder: Er liefert langsamer als Echtzeit, obwohl genug Bilder im Vorrat liegen, und das Bild hängt
         * schon hinter der Uhr. Kurzbericht Fire TV 15.11.: 25-Bilder-Sender, der Decoder lieferte phasenweise genau 24
         * Bilder/s (95–96 % Echtzeit), das Bild fiel in 5 s um 200 ms zurück, dann wurden 6 Bilder verworfen, alle 10 s
         * von vorn – während er beim Verwerfen mühelos 120 % schaffte. Manche Geräte-Decoder takten ohne Angabe nach
         * einer selbst angenommenen Bildrate: dann den Arbeitstakt ausdrücklich höher anfordern (wie Media3 bei bekannter
         * Bildrate), einmal je Decoder, und für die Sitzung merken (der nächste startet gleich damit).
         */
        private fun checkThrottled() {
            if (tunneled || !firstFrameShown || paused || buffering || catchUpHold) {
                slowSamples = 0
                return
            }
            val queued = synchronized(lock) { videoQueue.size }
            // Gedrosselt: hinter der Uhr, Vorrat da – und trotzdem nicht deutlich schneller als Echtzeit. Ein freier Decoder
            // holt mit Vorrat weit über Echtzeit auf. Früher zählte nur unter 98,5 %: Der Fire TV lieferte 99–115 % und
            // blieb so dauerhaft ~180 ms zurück (Kurzbericht 22.11., RTL HD 720p25).
            val slow = decodeSpeed < THROTTLED_SPEED * playSpeed && lastEarlyUs < -THROTTLED_LATE_US && queued >= THROTTLED_MIN_QUEUE
            slowSamples = if (slow) slowSamples + 1 else 0
            if (slowSamples >= 2 && !rateBoosted) boostRate(queued)
        }

        private fun boostRate(queued: Int) {
            rateBoosted = true
            // Mehr Spielraum als der Arbeitstakt beim Einrichten (60): 120 bis Full HD, 4K bleibt bei 60.
            val rate = if (config.width * config.height <= 1920 * 1088 || streamFrameRate > 30.5f) 120f else 60f
            val ok = runCatching {
                codec.setParameters(android.os.Bundle().apply { putFloat(MediaFormat.KEY_OPERATING_RATE, rate) })
            }.isSuccess
            synchronized(throttledDecoders) { throttledDecoders += name }
            DnaLog.w(TAG, "$name liefert zu wenig: ${speedText()} bei $queued Bildern Vorrat (Bild ${-lastEarlyUs / 1000} ms zurück) – " +
                (if (ok) "Arbeitstakt ${rate.toInt()} Bilder/s angefordert" else "Arbeitstakt lässt sich nicht ändern") +
                // Im laufenden Betrieb nachgefordert wirkt das nicht auf jedem Decoder (Kurzbericht 10.12.: MediaTek HEVC, schlicht
                // eingerichtet, danach unverändert alle ~11 s Bilder zu spät) – wie er eingerichtet ist, gehört dazu.
                videoSetup.takeIf { it.isNotEmpty() }?.let { " (eingerichtet $it)" }.orEmpty())
        }
        private var maxBehindUs = 0L
        // Vorsprung des Decoders: wie früh ein Bild aus dem Decoder kommt – nur beim ersten Mal, nicht beim erneuten Prüfen
        // eines zurückgehaltenen Bildes („im Mittel … spät“ zählt beides und liegt so meist nahe der Haltegrenze). Der
        // knappste Wert zeigt, wie nah der Decoder am Verwerfen war, bevor ein Bild als „zu spät“ wegfällt.
        private var leadSumUs = 0L
        private var leadCount = 0
        private var leadMinUs = Long.MAX_VALUE

        private fun noteLead(earlyUs: Long) {
            leadSumUs += earlyUs
            leadCount++
            if (earlyUs < leadMinUs) leadMinUs = earlyUs
        }

        // Zwischen zwei Bildern aus dem Decoder: wie lange es dauerte (siehe outputGaps). Normal ist ein Bildabstand (24 B/s:
        // 42 ms) – der Decoder läuft vor, bis seine Ausgabepuffer belegt sind, und bekommt dann je Bildwechsel einen zurück.
        private var lastOutNs = 0L
        private var lastOutClockUs = 0L
        private var windowGapMs = 0L
        // Uhr gegen echte Zeit (siehe clockJumps): Abstand beider und ein träger Mittelwert davon. Die Uhr ist geglättet (1/16
        // je Abfrage), ein Sprung der Tonausgabe verteilt sich so über einige Bilder – von Bild zu Bild gemessen bliebe jeder
        // Schritt klein. Gegen den Mittelwert zählt er einmal; seine Größe erscheint etwas zu klein (der Mittelwert zieht
        // währenddessen schon nach, nachgerechnet: 200 ms erscheinen als 120–150 ms).
        private var offsetBaseUs = Long.MIN_VALUE
        private var offsetPace = 1f
        private var jumpArmed = true
        private var windowJumpUs = 0L

        private fun noteOutput(clockUs: Long, nowNs: Long) {
            // Nicht beim Aufholen (Halt, Auslassen, Sprung zum Schlüsselbild): Dort sind Lücken und Uhr gewollt anders.
            val steady = firstFrameShown && !catchUpHold && !hurryInput && !skipToKey && skipLandedUs == Long.MIN_VALUE
            if (!steady) {
                lastOutNs = 0L
                offsetBaseUs = Long.MIN_VALUE
                return
            }
            if (lastOutNs != 0L) {
                val gapNs = nowNs - lastOutNs
                // Lief die Uhr dazwischen kaum (angehalten, gepuffert), sagt die Lücke nichts über den Decoder.
                if (clockUs - lastOutClockUs - (gapNs / 1000 * playSpeed).toLong() <= -CLOCK_JUMP_US) {
                    offsetBaseUs = Long.MIN_VALUE
                } else {
                    val gapMs = gapNs / 1_000_000
                    if (gapMs > windowGapMs) windowGapMs = gapMs
                    if (gapMs >= OUTPUT_GAP_MS) {
                        outputGaps++
                        if (gapMs > worstOutputGapMs) worstOutputGapMs = gapMs
                    }
                }
            }
            lastOutNs = nowNs
            lastOutClockUs = clockUs
            noteClockJump(clockUs, nowNs)
        }

        private fun noteClockJump(clockUs: Long, nowNs: Long) {
            if (speed * catchUp != 1f) {
                offsetBaseUs = Long.MIN_VALUE
                return
            }
            // Film an 50 Hz: Die Uhr des Films läuft gleichmäßig schneller als die echte.
            val current = pace
            if (current != offsetPace) {
                offsetPace = current
                offsetBaseUs = Long.MIN_VALUE
            }
            val offsetUs = (clockUs / current.toDouble()).toLong() - nowNs / 1000
            val base = offsetBaseUs
            if (base == Long.MIN_VALUE) {
                offsetBaseUs = offsetUs
                jumpArmed = true
                return
            }
            val aheadUs = offsetUs - base
            if (aheadUs > windowJumpUs) windowJumpUs = aheadUs
            if (jumpArmed && aheadUs >= CLOCK_JUMP_US) {
                jumpArmed = false
                clockJumps++
            }
            if (!jumpArmed) {
                if (aheadUs / 1000 > worstClockJumpMs) worstClockJumpMs = aheadUs / 1000
                // Erst wieder zählen, wenn der Mittelwert nachgezogen hat.
                if (aheadUs < CLOCK_JUMP_US / 2) jumpArmed = true
            }
            // Gleichmäßige Abweichung (Ton an die Bildwechsel angeglichen, ±0,3 %) zieht der Mittelwert mit: kein Sprung.
            offsetBaseUs = base + (offsetUs - base) / CLOCK_BASE_STEPS
        }

        private fun noteLateness(earlyUs: Long) {
            lateSumUs += -earlyUs
            lateCount++
            if (-earlyUs > maxBehindUs) maxBehindUs = -earlyUs
            val now = SystemClock.elapsedRealtime()
            if (now - lateLogAt >= 5_000 && lateCount > 0) {
                // Vorrat und Bildwechselrate dazu: Damit lässt sich aus dem Kurzbericht unterscheiden, ob der Decoder zu
                // langsam ist (Vorrat voll), der Strom zu spät kommt (Vorrat leer) oder das Display nicht passt.
                val period = VsyncSampler.periodNs
                val resample = displaySync.appliedPercent
                val seconds = if (lateLogAt > 0L) (now - lateLogAt) / 1000.0 else 0.0
                DnaLog.routine(TAG, "Bild: im Mittel ${lateSumUs / lateCount / 1000} ms spät" +
                    (if (leadCount > 0) ", Vorsprung Ø ${leadSumUs / leadCount / 1000} ms, knappster ${leadMinUs / 1000} ms" else "") +
                    // Längste Pause zwischen zwei Bildern aus dem Decoder, und ob die Uhr dabei vorsprang (siehe noteOutput).
                    (if (windowGapMs > 0) ", Decoder-Lücke bis $windowGapMs ms" else "") +
                    (if (windowJumpUs >= CLOCK_JUMP_US / 2) ", Uhr sprang +${windowJumpUs / 1000} ms" else "") +
                    ", gezeigt $renderedFrames, verworfen $droppedFrames" +
                    (if (droppedLate + skippedToKey > 0) " (zu spät $droppedLate, bis Schlüsselbild $skippedToKey, am weitesten zurück ${maxBehindUs / 1000} ms)" else "") +
                    (if (droppedNonRef > 0) ", ohne Bezug ausgelassen $droppedNonRef" else "") +
                    ", Decoder ${speedPercent()} % Echtzeit, Vorrat ${synchronized(lock) { videoQueue.size }} Bilder" +
                    (if (live) ", ${synchronized(lock) { audioAheadLocked() } / 1000} ms Ton, ${paceText()}" else "") +
                    (if (seconds > 0) ", je Sekunde ${perSecond(windowIn, seconds)} hinein, ${perSecond(windowOut, seconds)} heraus" else "") +
                    (interlace?.let { flow ->
                        val twice = flow.duplicates - windowDuplicates
                        windowDuplicates = flow.duplicates
                        " (Halbbilder ${if (flow.separateFields) "einzeln" else "als Vollbild"}, Abstand ${flow.intervalUs / 1000} ms" +
                            (if (twice > 0) ", doppelt $twice" else "") + ")"
                    } ?: "") +
                    (deinterlacer?.takeStats()?.let { (count, slowest) ->
                        if (seconds > 0) ", gezeichnet ${perSecond(count, seconds)}/s, längstes $slowest ms" else ""
                    } ?: "") +
                    (if (period > 0) ", Display ${"%.1f".format(java.util.Locale.GERMANY, 1e9 / period)} Hz" else "") +
                    // Passt der Ton zu seiner Zeit im Strom (siehe AudioDrift), und wie viel davon hat die Tonausgabe noch vor sich? Wächst
                    // das Zweite stetig, spielt sie schneller, als sie meldet.
                    (if (currentAudioTrack != null && !passthrough) ", Ton ${"%+d".format(audioOffUs / 1000)} ms" +
                        (clock.audio?.unplayedUs()?.let { ", ${it / 1000} ms in der Tonausgabe" }.orEmpty()) else "") +
                    // Ton an die Bildwechsel angeglichen (DisplaySync): Steht das dauerhaft an der Grenze (±0,30 %), laufen
                    // Uhr und Display weiter auseinander, als der Ausgleich schafft.
                    (if (kotlin.math.abs(resample) >= 0.005) ", Ton an Bildwechsel ${"%+.2f".format(java.util.Locale.GERMANY, resample)} %" else "") +
                    (if (playSpeed != 1f) ", Tempo ${"%.1f".format(java.util.Locale.GERMANY, playSpeed * 100)} %" else ""))
                windowIn = 0
                windowOut = 0
                leadSumUs = 0
                leadCount = 0
                leadMinUs = Long.MAX_VALUE
                windowGapMs = 0
                windowJumpUs = 0
                droppedNonRef = 0
                droppedLate = 0
                skippedToKey = 0
                maxBehindUs = 0
                lateLogAt = now
                lateSumUs = 0
                lateCount = 0
            }
        }

        private fun perSecond(count: Int, seconds: Double): String = "%.0f".format(java.util.Locale.GERMANY, count / seconds)

        private fun keyframeQueued(): Boolean = synchronized(lock) { videoQueue.any { it.keyframe } }

        /**
         * Schlüsselbild für den Sprung bei Uhr [nowUs]: das letzte im Vorrat bis kurz nach der Uhr ([SKIP_AHEAD_US]: so lange
         * braucht der Decoder bis zum ersten Bild), sonst das nächste. Früher immer das nächste – lag der Rückstand über
         * mehreren Schlüsselbildern, folgte Sprung auf Sprung; lag das nächste weit voraus, stand das Bild bis dahin.
         */
        private fun keyframeTarget(nowUs: Long): Long = synchronized(lock) {
            KeyTarget.pick(videoQueue.asSequence().filter { it.keyframe }.map { it.timeUs }, nowUs, SKIP_AHEAD_US, CATCH_UP_US)
        }

        fun release() {
            if (released) return
            released = true
            // Auch hier zählen: Hängt der Decoder beim Ersetzen mitten im Stream, steht dieser Thread – [decoderStuck] merkt es.
            decoderReleases.track {
                runCatching { codec.stop() }
                runCatching { codec.release() }
            }
            deinterlacer?.release()
        }
    }

    // ================================================================ Ton

    @Volatile private var currentAudioTrack: AudioTrack? = null
    /** Der Ton spielt (in diesem Strom). */
    @Volatile private var audioStarted = false
    /** Das Bild lief los, ohne dass der Ton kam: Ton steigt später an der laufenden Uhr ein. */
    @Volatile private var audioLate = false
    /** Der Ton setzt aus (Lücke beim Sender, Tonspur zu Ende), das Bild läuft allein weiter (fürs Protokoll). */
    @Volatile private var audioAway = false
    /** Der Ton sammelt noch seinen Startvorrat (Daten kommen an, nur noch nicht genug) – kein Fehler, sondern Puffern. */
    @Volatile private var audioCollecting = false
    /** Woran der Ton vor dem Start gerade ist (fürs Protokoll, wenn er nicht kommt). */
    @Volatile private var audioPhase = "startet"
    /** Ton-Thread des vorigen Stroms: Der neue legt seine Tonausgabe erst an, wenn der alte seine freigegeben hat. */
    @Volatile private var previousAudioThread: Thread? = null

    /**
     * Nach dem ersten Bild auf den Ton warten. Sammelt er nur noch Vorrat (Puffer „Stabil“, Datenrate wird gemessen),
     * wartet das Bild mit – bis [AUDIO_START_MAX_MS] –, damit Bild und Ton gemeinsam loslaufen. Früher lief das Bild nach
     * 2,5 s stumm los und der Ton sprang später hinein: genau der unsaubere Übergang nach dem Umschalten (gerade nach
     * Dolby, wenn der Fernseher den Ton umstellt). Nur wenn der Ton wirklich hängt, läuft das Bild ohne ihn los.
     */
    private fun awaitAudioStart(gen: Int) {
        var since = SystemClock.elapsedRealtime()
        var noted = false
        lateinit var check: Runnable
        check = Runnable {
            if (gen != generation || !running.get() || audioStarted || !buffering) return@Runnable
            // Angehalten (etwa der Vorlauf der Untertitel-Übersetzung gleich nach dem Start): weiter beobachten und die
            // Frist nach dem Weiterlaufen neu beginnen. Früher endete die Prüfung hier – hing der Ton danach, lief das
            // Bild nie los (Film stand bei 0).
            if (paused) {
                since = SystemClock.elapsedRealtime()
                videoHandler?.postDelayed(check, 200)
                return@Runnable
            }
            val waited = SystemClock.elapsedRealtime() - since
            // Daten kommen an bzw. die Tonausgabe wird gerade angelegt (Durchreichen: Soundbar stellt um) – mitwarten.
            if ((audioCollecting || audioPhase == PHASE_OPENING) && waited < AUDIO_START_MAX_MS) {
                if (!noted) {
                    noted = true
                    DnaLog.i(TAG, "Ton ${if (audioCollecting) "sammelt noch Vorrat" else "öffnet die Tonausgabe"} – Bild wartet, damit beide gemeinsam starten")
                }
                videoHandler?.postDelayed(check, 200)
                return@Runnable
            }
            DnaLog.w(TAG, "Ton startet nicht nach ${waited} ms (${audioDecoderName ?: "kein Decoder"}" +
                (if (audioCollecting) ", Vorrat reicht noch nicht" else "") + ", Ton $audioPhase, ${synchronized(lock) { audioQueue.size }} Proben da) – Bild läuft ohne Ton los")
            owned(gen) {
                audioLate = true
                setBuffering(false)
            }
        }
        videoHandler?.postDelayed(check, AUDIO_START_GRACE_MS)
    }

    /**
     * Auf dem Ton-Thread, bevor der erste Ton spielt: Der Bild-Decoder soll ein paar Bilder Vorlauf haben. Bis 0.80.5 lief der Ton mit dem
     * ersten Bild los, das zweite war dann oft noch in Arbeit – jeder Senderwechsel begann mit 30 bis 80 ms Rückstand (Rundgang 31.12.).
     * true = Die Tonausgabe soll mit Stille beginnen, damit der Decoder den Vorlauf doch noch bekommt ([PictureLead]).
     */
    private fun awaitPictureLead(gen: Int, lead: PictureLead): Boolean {
        // Tunneling zeigt seine Bilder nicht an.
        if (newestOutUs == Long.MIN_VALUE) return false
        while (alive(gen) && !paused) {
            val now = SystemClock.elapsedRealtime()
            val start = lead.start(newestOutUs, newestOutMs, now, newestVideoUs)
            // Liegt der Decoder voraus, hilft das einer Anzeige noch nicht, die früher anfangen muss zu zeichnen.
            val displayUs = displayRunUpUs?.invoke() ?: 0L
            if (start != PictureLead.Start.WAIT && (displayUs >= 0 || now - videoStartMs > LateSkip.START_WAIT_US / 1000)) return start == PictureLead.Start.SILENCE || displayUs != 0L
            Thread.sleep(5)
        }
        return false
    }

    /**
     * Die Uhr beginnt mit diesem Bild. Ohne Ton gibt es keine Stille, in der der Bild-Decoder vorarbeitet: Dann beginnt sie etwas vorher und wartet selbst, bis er
     * vorausliegt. Nur unter [lock].
     */
    private fun startClock(ptsUs: Long, sound: Boolean) {
        if (clock.started) return
        clock.startFromVideo(ptsUs, hasAudio = sound)
        if (sound) return
        soundlessLead = PictureLead(ptsUs, SystemClock.elapsedRealtime())
        soundlessUs = maxOf(PictureLead.KEEP_US, displayRunUpUs?.invoke() ?: 0L)
        soundlessDisplay = false
        clock.runUp((soundlessUs * playSpeed).toLong())
        runsUp = true
        stillSilent = true
    }

    /** Zeitsprung im Strom: Die Uhr beginnt mit diesem Bild neu. Der Decoder ist längst in Gang, ein Anlauf ohne Ton ([startClock]) ist vorbei. Nur unter [lock]. */
    private fun restartClock(ptsUs: Long, sound: Boolean) {
        clock.reset()
        clock.startFromVideo(ptsUs, hasAudio = sound)
        if (soundlessLead == null) return
        soundlessLead = null
        stillSilent = false
    }

    /** Ohne Ton, auf dem Faden, der die Bilder zeigt: Liegt der Decoder noch nicht voraus, oder braucht die Anzeige mehr Zeit, wartet die Uhr weiter ([startClock]). */
    private fun awaitSoundlessLead(gen: Int) {
        if (soundlessLead == null) return
        owned(gen) {
            while (true) {
                val lead = soundlessLead ?: break
                val leftUs = ((lead.fromUs - clock.nowUs()) / playSpeed).toLong()
                var moreUs = lead.moreUs(newestOutUs, newestOutMs, leftUs, soundlessUs, newestVideoUs)
                if (moreUs == 0L) break
                // Der Decoder liegt voraus, jetzt noch einmal die Anzeige.
                if (moreUs == null && !soundlessDisplay) {
                    soundlessDisplay = true
                    moreUs = ((displayRunUpUs?.invoke() ?: 0L) - leftUs).takeIf { it > 0 }
                }
                if (moreUs != null) {
                    soundlessUs += moreUs
                    clock.runUp((moreUs * playSpeed).toLong())
                    continue
                }
                soundlessLead = null
                stillSilent = false
                LateSkip.notes?.invoke("S t${System.nanoTime() / 1_000_000} u${clock.nowUs() / 1000} ohne Ton ${soundlessUs / 1000}")
                DnaLog.i(TAG, "Bild: ohne Ton, nach ${soundlessUs / 1000} ms ${(newestOutUs - lead.fromUs) / 1000} ms Vorlauf – jetzt läuft es")
            }
        }
    }

    /**
     * Der gewählte Tonweg versagt (Decoder stumm, Tonausgabe nimmt nichts an): auf den nächsten wechseln. [hard]: Die Tonausgabe meldet einen
     * echten Fehler (nicht nur „spielt noch nicht“, das kann auch ein langsames HDMI sein). [deadOutput]: Die Tonausgabe selbst ist weg
     * (ERROR_DEAD_OBJECT), nicht der Tonweg kaputt.
     */
    private class AudioPathFailed(message: String, val hard: Boolean = false, val deadOutput: Boolean = false) : Exception(message)

    /**
     * Der Ton-Faden eines Stroms: nimmt die Pakete, dekodiert sie (Gerät, eigener Decoder oder der Receiver) und gibt sie an die Tonausgabe.
     *
     * Eine eigene Klasse und mehrere kurze Methoden: Ab 10.000 Befehlen übersetzt Android eine Methode gar nicht, weder beim Installieren noch beim Laufen, und sie
     * bliebe für immer langsam. Als eine einzige Funktion war sie bei 9.860 (gemessen 01.01.). ci/check-apk.py lässt es nicht mehr so weit kommen.
     */
    private inner class SoundThread(private val gen: Int, private val previous: Thread?) {
        private var decoder: DeviceSoundDecoder? = null
        private var track: AudioTrack? = null
        private var format: AudioInfo? = null
        private var codecTrack: Track? = null
        private var passthroughMode = false
        /** Eigener Ton-Decoder (DTS, TrueHD, Formate ohne Decoder im Gerät). */
        private var native: NativeAudio.Decoder? = null
        private var firstPtsUs = Long.MIN_VALUE
        private var outRate = 0
        private var outChannels = 0
        private var epoch = clock.epoch
        private var lastSampleUs = Long.MIN_VALUE
        private var lastSampleDurUs = 0L
        private var started = false
        // Tonweg-Wechsel: Was in diesem Strom schon versagt hat, kommt nicht wieder dran.
        private var avoidPassthrough = false
        private var avoidDevice = false
        /** Nach einem Wechsel bzw. verspätetem Start: Ton, der hinter der laufenden Uhr liegt, überspringen. */
        private var joinLate = false
        // Überwachung des laufenden Tonwegs.
        private var pathSinceMs = 0L
        private var pathInputs = 0
        private var pathOutputs = 0
        private var playingSinceMs = 0L
        /** Größe der PCM-Tonausgabe zum Start (0 = nicht verstellbar), und ob sie schon gewachsen ist. */
        private var startFrames = 0
        private var deep = false
        /** Vom vorigen Sender übernommene Tonausgabe (Durchreichen), siehe [ParkedOutput]. */
        private var reusedTrack: AudioTrack? = null
        /** Durchreichen: welcher Ton zu welcher Zeit im Strom gehört (siehe [SoundTimes]); null = Rahmenlänge unbekannt. */
        private var times: SoundTimes? = null
        /** Vor dem ersten Ton dieses Stroms soll das Bild Vorlauf haben ([awaitPictureLead]); null = noch kein Bild, oder es läuft schon. */
        private var pictureLead: PictureLead? = null
        /** Seit wann der Ton auf das erste Bild wartet (ms): einmal je Strom. */
        private var awaitsPictureSinceMs = 0L
        private var timesLoggedMs = 0L
        /** Schon einmal eine vom System geschlossene Tonausgabe fürs Durchreichen neu angelegt (nur einmal je Sender). */
        private var deadOutputRetried = false
        // Uhr ohne Ton (Lücke im Ton, Wechsel des Tonwegs, Ton aufgegeben): Gepuffert wird dann nach dem Bild, siehe followVideo.
        private var videoEmptySince = 0L
        /** Der Ton kommt wieder, liegt aber hinter der Uhr: seit wann, zuletzt wann, und so oft wurde deshalb schon gewartet. */
        private var behindSince = 0L
        private var behindLast = 0L
        private var behindWaits = 0
        /** Gerade wird auf den Ton gewartet (nicht auf das Bild), damit er wieder aufschließt. */
        private var waitForAudio = false
        /** Das Durchreichen läuft in diesem Strom schon eine Weile (siehe [ReceiverMemory.works]). */
        private var worksNoted = false
        /** Fehlt im Strom Ton (siehe [AudioDrift])? */
        private val drift = AudioDrift()
        /** Die Zeiten der nächsten Ton-Pakete: Damit fällt eine Lücke auf, bevor der Ton dahinter geschrieben ist. */
        private val ahead = SoundAhead()
        private val stretcher = PcmStretch()
        private val downmix = Downmix()
        // Immer dasselbe Feld: Neue je 20 ms Ton (0,6 MB je Sekunde) machen der Speicherbereinigung Arbeit, und auf die kann der Faden warten müssen.
        private val nativePcm = NativeAudio.Pcm()
        /** Wird gerade gestreckt bzw. ausgelassen? (Einmal je Mal ins Protokoll.) */
        private var stretching = false
        private var skipping = false
        /** Liefert der Ton-Decoder des Geräts genug (siehe [AudioDecoderWatch])? */
        private val decoderWatch = AudioDecoderWatch()
        /** Womit der Decoder eingerichtet ist; der eigene, der ihn ablöst, braucht dasselbe. */
        private var decoderConfig: ByteArray? = null
        private var decoderLayer = 3
        /** Was der Decoder des Geräts bekam und noch nicht herausgab, und [PRIMING] davor: Damit löst ihn der eigene ab ([ownDecoderTakesOver]). */
        private val inside = ArrayDeque<Sample>()
        /** Wo der eigene dann genau weitermacht. */
        private val seam = SoundSeam()
        private fun releaseAll(park: Boolean = false) {
            decoderWatch.reset()
            inside.clear()
            seam.reset()
            // Erst die Uhr lösen, dann freigeben (sonst fragt die Anzeige eine freigegebene Tonausgabe ab). Läuft schon der
            // nächste Strom, gehören Uhr und Tonausgabe ihm.
            owned(gen) {
                clock.audio = null
                currentAudioTrack = null
            }
            decoder?.release()
            val t = track
            // Durchreichen, das lief: für den nächsten Sender aufheben statt schließen (siehe [ParkedOutput]).
            val keep = park && t != null && passthroughMode && !tunnelActive && started && format != null &&
                runCatching { (t.playbackHeadPosition.toLong() and 0xFFFFFFFFL) > 0 }.getOrDefault(false)
            if (keep) ParkedOutput.park(t, parkedKey(codecTrack?.codec, format!!))
            else runCatching { t?.pause(); t?.flush(); t?.release() }
            runCatching { native?.release() }
            decoder = null
            track = null
            native = null
        }
        private fun newTrack(t: AudioTrack) {
            runCatching { t.setVolume(volume) }
            if (playSpeed != 1f) setTrackSpeed(t, playSpeed)
            owned(gen) { currentAudioTrack = t }
            track = t
            playingSinceMs = 0L
            startFrames = if (passthroughMode || tunnelActive) 0 else runCatching { t.bufferSizeInFrames }.getOrDefault(0)
            deep = false
        }
        /** Spielt sie, darf mehr Ton fertig in der Tonausgabe liegen (siehe [OutputReserve]). */
        private fun deepenOutput(t: AudioTrack) {
            if (deep || startFrames == 0 || playingSinceMs == 0L || runCatching { t.playbackHeadPosition }.getOrDefault(0) == 0) return
            deep = true
            setOutputFrames(t, runCatching { t.bufferCapacityInFrames }.getOrDefault(startFrames))
        }
        /** Geleert (Zeitsprung): Sie spielt erst wieder los, wenn sie voll ist – also klein von vorn. */
        private fun shrinkOutput(t: AudioTrack) {
            if (deep) setOutputFrames(t, startFrames)
            deep = false
        }
        /** Mehrkanalton, den die Tonausgabe nicht annimmt (5.1/7.1 auf manchen Handys): so viele Kanäle auf Stereo. */
        private var downmixFrom = 0
        /** Diese Tonausgabe wurde wegen eines anderen Tempos so angelegt (dekodiert, Stereo statt Durchreichen bzw. 5.1). */
        private var openedForSpeed = false
        /**
         * Anderes Tempo (Film an 50 Hz, Tempo im Menü): Das kann nur dekodierter Ton in Stereo. Dolby zum Durchreichen und Mehrkanal
         * spielt die Tonausgabe immer im normalen Tempo – das Menü blieb dort ohne Wirkung.
         */
        private fun speedNeedsStereo(): Boolean = !live && playSpeed != 1f
        /** PCM-Tonausgabe anlegen; schafft das Gerät die Kanalzahl nicht, Stereo mit Heruntermischen. */
        private fun openPcm(rate: Int, channels: Int) {
            downmixFrom = 0
            if (channels > 2 && speedNeedsStereo()) {
                downmixFrom = channels
                openedForSpeed = true
            }
            val t = if (downmixFrom > 0) createPcmTrack(rate, 2) else try {
                createPcmTrack(rate, channels)
            } catch (e: Exception) {
                if (channels <= 2) throw e
                DnaLog.w(TAG, "Tonausgabe mit $channels Kanälen nicht möglich (${e.javaClass.simpleName}) – Stereo")
                downmixFrom = channels
                createPcmTrack(rate, 2)
            }
            newTrack(t)
            audioOutRate = rate
            configureProcessors(rate, if (downmixFrom > 0) 2 else channels)
        }
        /** Läuft die Uhr gerade ohne Ton, obwohl ein Bild zu sehen ist? Nur unter [lock]. */
        private fun videoLeads() = clock.started && clock.audio == null && videoStartUs != Long.MIN_VALUE && videoTrack != null && videoEnabled &&
            surface != null && !tunnelActive && (audioTrack == null || joinLate || audioLate)
        /**
         * Uhr ohne Ton: Das Bild entscheidet, wann gepuffert wird – früher tat das niemand, bei leerem Vorrat lief die Uhr davon und
         * danach war jedes Bild „zu spät“. Unter [lock] aufrufen, solange auf Ton gewartet wird. true = der Bild-Vorrat ist leer.
         */
        private fun followVideo(): Boolean {
            if (paused || !videoLeads()) {
                videoEmptySince = 0L
                return false
            }
            val now = SystemClock.elapsedRealtime()
            if (waitForAudio) {
                // Kommt der Ton doch nicht nach, nicht ewig stehen.
                if (!buffering || now - bufferingSinceMs > BEHIND_WAIT_MAX_MS) waitForAudio = false else return false
            }
            if (videoQueue.isNotEmpty() || inputEnded) {
                videoEmptySince = 0L
                if (buffering && (inputEnded || (videoQueue.last().timeUs - clock.nowUs()) >= resumeBufferUs() || queuedBytes > config.maxBufferBytes / 2)) {
                    setBuffering(false)
                }
                return false
            }
            if (videoEmptySince == 0L) videoEmptySince = now
            if (now - videoEmptySince < UNDERRUN_GRACE_MS) return false
            if (!buffering) {
                setBuffering(true)
                noteStall()
            }
            return true
        }
        /** Der Ton-Vorrat ist leer: Kommt wirklich keiner mehr, während das Bild reichlich da ist (siehe [AudioGap])? Unter [lock]. */
        private fun audioMissing(now: Long): Boolean {
            if (paused || tunnelActive || !clock.started || videoStartUs == Long.MIN_VALUE || videoTrack == null || !videoEnabled || surface == null) return false
            val last = videoQueue.lastOrNull()?.timeUs ?: return false
            // Ab dem Ende des Tons gerechnet (noch im Vorrat bzw. in der Tonausgabe).
            val written = if (clock.audio != null && lastSampleUs != Long.MIN_VALUE) lastSampleUs + lastSampleDurUs else Long.MIN_VALUE
            val from = maxOf(clock.nowUs(), audioQueue.lastOrNull()?.timeUs ?: written)
            return AudioGap.missing(live, last - from, if (live) config.liveBufferUs else config.vodBufferUs,
                if (buffering) now - bufferingSinceMs else 0L, full = queuedBytes > config.maxBufferBytes * 9 / 10)
        }
        /** Was die Tonausgabe noch hat, zu Ende spielen lassen (höchstens 1 s). */
        private fun playOut() {
            val until = SystemClock.elapsedRealtime() + 1_000
            while (alive(gen) && !paused && !buffering && clock.audio != null && clock.nowUs() < lastSampleUs + lastSampleDurUs &&
                SystemClock.elapsedRealtime() < until) Thread.sleep(10)
        }
        /** Das Bild läuft ohne Ton weiter, nahtlos an derselben Stelle; der Ton steigt wieder ein, sobald seine Zeit kommt. */
        private fun letVideoRunOn(why: String) {
            releaseAll(park = true)
            format = null
            joinLate = clock.started
            audioAway = true
            if (catchUp != 1f) setCatchUp(1f)
            owned(gen) { setBuffering(false) }
            DnaLog.w(TAG, "Ton: $why – Bild läuft ohne Ton weiter")
        }
        /**
         * Uhr ohne Ton, eine Probe liegt vor der Uhr: warten, bis sie dran ist (sonst spränge die Uhr zum Ton vor). Ist auch der
         * Bild-Vorrat leer, geht es mit dem Ton weiter, statt auf beides zu warten.
         */
        private fun awaitTurn(timeUs: Long) {
            waitForAudio = false
            while (alive(gen)) {
                val aheadUs = synchronized(lock) {
                    if (gen != generation) return
                    val ahead = ((timeUs - clock.nowUs()) / playSpeed).toLong()
                    val go = when {
                        ahead !in 10_000L..JOIN_WAIT_MAX_US -> true
                        videoLeads() -> followVideo()
                        else -> ahead > JUMP_US || paused || buffering
                    }
                    if (go) return
                    ahead
                }
                Thread.sleep((aheadUs / 1000).coerceIn(1, 20))
            }
        }
        /** Der Ton kommt, aber dauerhaft hinter der Uhr (versetzt gesendet): einmal warten, bis er aufgeschlossen hat. */
        private fun noteBehind(behindUs: Long) {
            val now = SystemClock.elapsedRealtime()
            if (behindSince == 0L || now - behindLast > 1_000) behindSince = now
            behindLast = now
            if (now - behindSince < BEHIND_MS || behindUs > (if (live) BEHIND_MAX_US else 3 * BEHIND_MAX_US) || behindWaits >= 2 || paused || buffering) return
            behindWaits++
            behindSince = 0L
            DnaLog.i(TAG, "Ton kommt wieder, liegt aber ${behindUs / 1000} ms zurück – Bild wartet kurz auf ihn")
            owned(gen) {
                waitForAudio = true
                setBuffering(true)
            }
        }
        private fun mix(pcm: ByteBuffer): ByteBuffer = if (downmixFrom > 2) downmix.toStereo(pcm, downmixFrom) else pcm
        /**
         * Durchreichen: Soundbar/Receiver brauchen zum Umschalten auf Dolby (DD+) oft ein paar Sekunden. Umgekehrt genauso:
         * Am Fernseher/Stick schaltet HDMI auch von Dolby zurück auf normalen Ton um – bis die Tonausgabe das erste Mal
         * spielt, dieselbe Frist (früher 3 s: der Tonweg galt als kaputt, der Senderwechsel wurde langsam und unsauber).
         */
        private fun stallLimitMs(t: AudioTrack? = track): Long {
            val notStartedYet = t != null && (t.playbackHeadPosition.toLong() and 0xFFFFFFFFL) == 0L
            return if (passthroughMode || (isTv && notStartedYet)) PASSTHROUGH_STALL_MS else OUTPUT_STALL_MS
        }
        /**
         * Tonausgabe spielen lassen und beim ersten Mal den Start melden (Puffern vorbei, Bild läuft mit). Nicht, solange
         * angehalten ist oder nach dem Start der Vorrat leer war. Auch wenn die Tonausgabe schon spielt (von außen wieder
         * gestartet): Der Start zählt, sobald der Ton tatsächlich schreibt.
         */
        private fun ensurePlaying(t: AudioTrack) {
            fun held() = paused || (buffering && started) || (catchUpHold && started)
            if (held()) return
            if (t.playState != AudioTrack.PLAYSTATE_PLAYING) steer(t) { held() }
            if (playingSinceMs == 0L) playingSinceMs = SystemClock.elapsedRealtime()
            if (!started) {
                started = true
                owned(gen) {
                    audioStarted = true
                    startMark("Ton läuft")
                    setBuffering(false)
                }
            }
        }
        /** Alles aus [data] an die Tonausgabe geben (oder erkennen, dass sie nichts annimmt). */
        private fun push(t: AudioTrack, data: ByteBuffer, ptsUs: Long) {
            // Nicht blockierend schreiben: Eine Tonausgabe, die nichts annimmt (Durchreichen ohne Receiver), darf den
            // Ton nicht für immer festhalten – sie wird erkannt und der nächste Tonweg genommen.
            var stalledSinceMs = 0L
            while (data.hasRemaining() && alive(gen)) {
                // Tunneling: mit Zeitstempel (die Tonausgabe gibt ihn an den Bild-Decoder weiter).
                val n = if (tunnelActive && android.os.Build.VERSION.SDK_INT >= 23) {
                    t.write(data, data.remaining(), AudioTrack.WRITE_NON_BLOCKING, ptsUs * 1000)
                } else t.write(data, data.remaining(), AudioTrack.WRITE_NON_BLOCKING)
                // -6 (ERROR_DEAD_OBJECT): Android hat die Tonausgabe unter uns geschlossen (HDMI/Soundbar hat neu verhandelt,
                // eine übernommene Tonausgabe wurde ungültig). Das Durchreichen selbst klappt – neu anlegen statt aufgeben.
                if (n == AudioTrack.ERROR_DEAD_OBJECT) throw AudioPathFailed("Tonausgabe meldet Fehler $n", deadOutput = true)
                if (n < 0) throw AudioPathFailed("Tonausgabe meldet Fehler $n", hard = true)
                if (n > 0) {
                    if (!passthroughMode) audioWrittenFrames += n / (2 * t.channelCount.coerceAtLeast(1))
                    stalledSinceMs = 0L
                    continue
                }
                // Noch nicht gestartet, weil gerade angehalten war (Vorlauf der Übersetzung gleich nach dem Start): Sobald
                // es weitergeht, hier starten. Früher schrieb der Ton dann ewig in eine stehende Tonausgabe – der Film
                // blieb bei 0 stehen.
                if (!started) ensurePlaying(t)
                val now = SystemClock.elapsedRealtime()
                val running = t.playState == AudioTrack.PLAYSTATE_PLAYING && !paused && !buffering && !catchUpHold
                if (running) {
                    if (stalledSinceMs == 0L) stalledSinceMs = now
                    else if (now - stalledSinceMs > stallLimitMs(t)) throw AudioPathFailed("Tonausgabe nimmt nichts an")
                } else stalledSinceMs = 0L
                Thread.sleep(
                    when {
                        !running -> OutputReserve.HELD_PAUSE_MS
                        passthroughMode -> OutputReserve.PASSTHROUGH_PAUSE_MS
                        else -> OutputReserve.pauseMs(runCatching { t.bufferSizeInFrames }.getOrDefault(0), outRate, playSpeed)
                    },
                )
                if (running) audioSinkFullMs += SystemClock.elapsedRealtime() - now
            }
        }
        /** So viele Proben Stille an die Tonausgabe geben. */
        private fun silence(t: AudioTrack, frames: Long, rate: Int, ptsUs: Long) {
            var left = frames
            while (left > 0 && alive(gen)) {
                val n = minOf(left, rate / 20L).toInt().coerceAtLeast(1)
                push(t, ByteBuffer.allocate(n * 2 * t.channelCount.coerceAtLeast(1)), ptsUs)
                left -= n
            }
        }
        /** So viele Proben werden in [us] gespielt. In doppeltem Tempo sind es doppelt so viele. */
        private fun framesIn(us: Long, rate: Int): Long = (us * playSpeed).toLong() * rate / 1_000_000L
        /** Es ist still, [frames] Proben sind geschrieben: Das geht weiter, bis der Bild-Decoder vorausliegt ([PictureLead]). */
        private fun awaitDecoder(t: AudioTrack, lead: PictureLead, frames: Long, rate: Int, ptsUs: Long) {
            var silent = frames
            fun us(frames: Long) = (frames * 1_000_000L / rate / playSpeed).toLong()
            val pace = OutputPace()
            while (alive(gen) && !buffering && !catchUpHold) {
                // Er bekommt so lange nichts Neues.
                decoderWatch.reset()
                // Neu angefangen (Zeitsprung im Bild): Was dann gilt, rechnet die Uhr neu.
                val leftMs = clock.audio?.leftMs() ?: break
                if (paused || clock.guesses) pace.reset()
                if (!paused) {
                    // Jede Verlängerung stellt die Uhr um so viel zurück.
                    // Gemessen an dem, was sie wirklich geholt hat. Bis 02.01. war es die Uhr, und die glättet: Sie verdeckte, dass die Ausgabe noch aufholte (`bild3`, c2be843: in
                    // vier von 14 Anläufen 400 bis 840 ms, der Ton lief danach anderthalbmal so schnell, und dem Bild fehlte ein Drittel).
                    val steady = clock.guesses || pace.steady(System.nanoTime() / 1_000, ((clock.audio?.playedUs() ?: break) / playSpeed).toLong())
                    // Dann braucht sie mehr Platz, als für den Anfang reicht ([PictureLead.UNEVEN_KEEP_US]).
                    if (!steady) deepenOutput(t)
                    val moreUs = lead.moreUs(newestOutUs, newestOutMs, (leftMs * 1_000 / playSpeed).toLong(), us(silent), newestVideoUs, steady) ?: break
                    if (moreUs > 0) {
                        val more = framesIn(moreUs, rate)
                        if (!owned(gen) { clock.runUpLonger(more * 1_000_000L / rate) }) return
                        silence(t, more, rate, ptsUs)
                        silent += more
                    }
                }
                Thread.sleep(5)
            }
            LateSkip.notes?.invoke("S t${System.nanoTime() / 1_000_000} u${clock.nowUs() / 1000} still ${us(silent) / 1000}")
            DnaLog.i(TAG, "Bild: nach ${us(silent) / 1000} ms Stille ${(newestOutUs - videoStartUs) / 1000} ms Vorlauf – jetzt der Ton")
        }
        /** Ins Protokoll gehören kleine Abweichungen nur ab und zu: Bei schlechtem Empfang fehlt alle paar Sekunden ein Rahmen. */
        private fun noteworthy(offUs: Long): Boolean {
            val now = SystemClock.elapsedRealtime()
            if (kotlin.math.abs(offUs) < 100_000 && timesLoggedMs != 0L && now - timesLoggedMs < TIMES_LOG_MS) return false
            timesLoggedMs = now
            return true
        }
        // [frames]: Proben in diesem Block, nur beim Durchreichen gebraucht (0 = unbekannt).
        private fun write(t: AudioTrack, data: ByteBuffer, ptsUs: Long, rate: Int, frames: Int = 0) {
            val measured = !passthroughMode && !tunnelActive
            var silentFrames = 0L
            if (firstPtsUs == Long.MIN_VALUE) {
                // Erst hier, wenn der erste Ton fertig ist: Solange Decoder und Tonausgabe aufgehen, arbeitet der Bild-Decoder schon vor. Bis 0.80.5 begann das
                // Öffnen erst nach dem Warten, und ein Decoder, der stand, stand so lange weiter (Gerätetest 01.01.: 0,35 bis 0,75 s).
                val lead = pictureLead.takeIf { !started }
                if (lead != null) {
                    audioPhase = "wartet auf den Vorlauf des Bildes"
                    // Durchreichen: Stille lässt sich nicht schreiben.
                    if (awaitPictureLead(gen, lead) && measured) {
                        // Sie spielt erst los, wenn sie voll ist: Mehr als die Stille soll dafür nicht nötig sein (größer wird sie dann in [deepenOutput]).
                        silentFrames = framesIn(maxOf(PictureLead.RUN_UP_US, displayRunUpUs?.invoke() ?: 0L), rate)
                        if (startFrames > silentFrames) silentFrames = maxOf(silentFrames, minOf(setOutputFrames(t, silentFrames.toInt()), startFrames).toLong())
                    }
                    if (!alive(gen)) return
                }
                val startUs = drift.start(ptsUs, rate, ahead)
                firstPtsUs = if (measured) startUs - silentFrames * 1_000_000L / rate else ptsUs
                val before = audioWrittenFrames
                times = if (passthroughMode && !tunnelActive && frames > 0) SoundTimes(ptsUs, rate) else null
                val audioClock = AudioClock(t, rate, firstPtsUs, reused = t === reusedTrack,
                    written = { if (measured) audioWrittenFrames - before else -1 }, times = times)
                if (!owned(gen) {
                        clock.audio = audioClock
                        clock.startFromAudio(firstPtsUs)
                        if (silentFrames > 0) {
                            runsUp = true
                            stillSilent = true
                            clock.runUp(silentFrames * 1_000_000L / rate)
                            DnaLog.i(TAG, "Bild: kaum Vorlauf (${(newestOutUs - videoStartUs) / 1000} ms) – der Ton beginnt mit Stille, bis dahin arbeitet der Decoder vor")
                        }
                    }) return
            }
            // Angehalten oder Vorrat leer: nicht weiter schreiben (AudioTrack ist pausiert).
            // Hier auch selbst prüfen, ob wieder genug Vorrat da ist: Nur dieser Thread beendet das Puffern. Kam nach einem
            // leeren Vorrat das erste Stück an, als es noch nicht reichte, wartete der Ton hier ewig – mit 7 s Vorrat
            // (Kurzbericht Fire TV 13.11., 21:26: „Hängt seit 6939 ms im Puffern … Bild 26440–33140 ms“), bis der Player
            // den Sender neu startete.
            while ((paused || (buffering && started) || (catchUpHold && started)) && alive(gen)) {
                if (!paused && buffering && started) {
                    // Der Ton selbst muss genug haben (nicht nur das Bild): sonst ging es weiter, der Ton war gleich wieder
                    // leer, und das Puffern begann von vorn.
                    // Kommt kein Ton mehr nach (Bild schon weit voraus), den Rest spielen – danach läuft das Bild allein weiter.
                    val enough = synchronized(lock) {
                        audioAheadLocked() >= resumeBufferUs() || inputEnded || audioMissing(SystemClock.elapsedRealtime())
                    }
                    if (enough) {
                        owned(gen) { setBuffering(false) }
                        break
                    }
                }
                decoderWatch.reset()
                Thread.sleep(20)
            }
            if (!alive(gen)) return
            ensurePlaying(t)
            if (silentFrames > 0) {
                try {
                    silence(t, silentFrames, rate, ptsUs)
                    pictureLead?.let { awaitDecoder(t, it, silentFrames, rate, ptsUs) }
                } finally {
                    // Auch wenn die Tonausgabe dabei versagt: Der nächste Tonweg beginnt ohne Stille.
                    owned(gen) { stillSilent = false }
                }
                if (!alive(gen)) return
            }
            pathOutputs++
            times?.let { known ->
                // Durchreichen: Stille lässt sich nicht schreiben. Fehlt Ton im Strom, geht die Uhr mit, sobald die Stelle zu hören ist.
                val nowMs = SystemClock.elapsedRealtime()
                val before = known.totalUs
                val play = known.next(ptsUs, frames, nowMs)
                if (known.totalUs != before && (timesLoggedMs == 0L || nowMs - timesLoggedMs > TIMES_LOG_MS)) {
                    timesLoggedMs = nowMs
                    DnaLog.i(TAG, "Ton (durchgereicht): ${kotlin.math.abs(known.totalUs - before) / 1000} ms " +
                        (if (known.totalUs > before) "fehlen" else "doppelt") + " im Strom, seit dem Start ${known.totalUs / 1000} ms – Bild geht mit")
                }
                if (!play) return
            }
            var pcm = data
            if (measured) {
                // Fehlt Ton im Strom oder kommt er doppelt, wieder zu seiner Zeit spielen – sonst liefen Bild und Ton ab hier auseinander.
                val offUs = drift.check(ptsUs, SystemClock.elapsedRealtime(), ahead)
                val frameBytes = 2 * t.channelCount.coerceAtLeast(1)
                audioOffUs = drift.meanUs
                if (offUs < 0) {
                    if (!skipping && noteworthy(offUs)) DnaLog.i(TAG, "Ton: ${-offUs / 1000} ms doppelt im Strom – ausgelassen")
                    skipping = true
                    // Bis auf die Probe genau: Der Rest des Blocks gehört schon dorthin, wo der Ton weitergeht.
                    val cut = -offUs * rate / 1_000_000L * frameBytes
                    if (cut >= data.remaining()) return
                    data.position(data.position() + cut.toInt())
                } else skipping = false
                if (offUs > 0) {
                    if (noteworthy(offUs)) DnaLog.i(TAG, "Ton: ${offUs / 1000} ms fehlen im Strom – mit Stille gefüllt")
                    val missing = offUs * rate / 1_000_000L
                    silence(t, missing, rate, ptsUs)
                    drift.wrote(missing.toInt())
                }
                val factor = drift.stretch()
                if (factor != 1.0) {
                    if (!stretching && noteworthy(drift.meanUs)) DnaLog.i(TAG, "Ton ist dem Bild ${kotlin.math.abs(drift.meanUs) / 1000} ms ${if (drift.meanUs > 0) "voraus" else "hinterher"} – wird unhörbar angeglichen")
                    pcm = stretcher.apply(data, t.channelCount.coerceAtLeast(1), factor)
                } else if (stretching) stretcher.reset()
                stretching = factor != 1.0
                drift.wrote(pcm.remaining() / frameBytes)
            }
            deepenOutput(t)
            push(t, pcm, ptsUs)
            if (pathOutputs <= NOTED) LateSkip.notes?.invoke("A${ptsUs / 1000} t${System.nanoTime() / 1_000_000} c${SystemClock.currentThreadTimeMillis()} p${android.os.Process.getElapsedCpuTime()}")
            // Spielt die Tonausgabe überhaupt? (Durchreichen an ein Gerät, das das Format doch nicht kann: Daten gehen
            // hinein, aber die Wiedergabe steht.)
            val since = playingSinceMs
            if (since > 0 && !paused && !buffering && !catchUpHold && SystemClock.elapsedRealtime() - since > stallLimitMs(t) &&
                t.playState == AudioTrack.PLAYSTATE_PLAYING && (t.playbackHeadPosition.toLong() and 0xFFFFFFFFL) == 0L
            ) throw AudioPathFailed("Tonausgabe spielt nicht")
            if (passthroughMode && !worksNoted && since > 0 && SystemClock.elapsedRealtime() - since > PASSTHROUGH_WORKS_MS) {
                worksNoted = true
                codecTrack?.codec?.let(::passthroughEncoding)?.let(receiver::works)
            }
        }
        private fun drainAudio(d: DeviceSoundDecoder) {
            while (alive(gen)) {
                val out = d.output()
                if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val of = d.format
                    outRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    outChannels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    if (!owned(gen) { clock.audio = null; currentAudioTrack = null }) return
                    runCatching { track?.stop(); track?.release() }
                    track = null
                    openPcm(outRate, outChannels)
                    firstPtsUs = Long.MIN_VALUE
                    continue
                }
                if (out < 0) break
                val t = track
                val atUs = d.timeUs
                if (t == null || d.size == 0 || atUs < seekTargetUs - 50_000) {
                    d.done(out)
                    continue
                }
                val pcm = d.pcm(out)
                val untilUs = atUs + d.size / (2 * outChannels.coerceAtLeast(1)) * 1_000_000L / outRate.coerceAtLeast(1)
                seam.wrote(pcm, outChannels.coerceAtLeast(1), outRate, untilUs)
                try {
                    write(t, processPcm(mix(pcm), atUs), atUs, outRate)
                } finally {
                    runCatching { d.done(out) }
                }
                while (inside.size > PRIMING && inside[PRIMING].timeUs < untilUs) inside.removeFirst()
            }
        }
        /** Ein Paket ([data]) mit dem eigenen Decoder. Löst er gerade den des Geräts ab, zählt nicht noch einmal, was der schon geschrieben hat ([seam]). */
        private fun decodeOwn(nd: NativeAudio.Decoder, data: ByteArray, timeUs: Long): Boolean {
            if (!nd.decode(data, timeUs, nativePcm)) return false
            ahead.earlyUs = nativePcm.earlyUs
            val rate = nd.sampleRate
            val channels = nd.channels
            if (track == null || rate != outRate || channels != outChannels) {
                owned(gen) { clock.audio = null; currentAudioTrack = null }
                runCatching { track?.stop(); track?.release() }
                track = null
                outRate = rate
                outChannels = channels
                openPcm(outRate, outChannels)
                firstPtsUs = Long.MIN_VALUE
            }
            var atUs = nativePcm.timeUs
            var pcm = ByteBuffer.wrap(nativePcm.bytes, 0, nativePcm.length)
            if (seam.open) {
                val rest = seam.add(nativePcm.bytes, nativePcm.length, channels, rate, atUs) ?: return true
                atUs = rest.atUs
                pcm = rest.pcm
            }
            write(track!!, processPcm(mix(pcm), atUs), atUs, outRate)
            return true
        }
        /**
         * Der Decoder des Geräts kommt nicht nach ([pace]: Anteil der Echtzeit): Der eigene macht an derselben Stelle weiter, in derselben Tonausgabe. Was
         * der andere noch hatte, dekodiert er noch einmal, und [PRIMING] Pakete davor: zum Einschwingen, und um die Stelle genau zu finden.
         */
        private fun ownDecoderTakesOver(pace: Double, leftMs: Long) {
            val codec = codecTrack?.codec ?: return
            val f = format ?: return
            val old = decoder ?: return
            val own = NativeAudio.open(codec, f.sampleRate, f.channels, decoderConfig, decoderLayer) ?: return
            DnaLog.w(TAG, "Ton: $audioDecoderName schafft nur ${(pace * 100).toInt()} % Echtzeit – eigener Decoder übernimmt, noch $leftMs ms Ton bereit")
            avoidDevice = true
            brokenDeviceDecoders += codec
            decoder = null
            native = own
            audioDecoderName = "DNA-Decoder (${NativeAudio.decoderFor(codec, decoderLayer)})"
            listener.onInfo("Ton: eigener Decoder für $codec")
            // Abseits: Er kommt gerade nicht an die Reihe, und darauf soll der Ton nicht warten.
            kotlin.concurrent.thread(name = "dna-audio-release", isDaemon = true) { old.release() }
            val waiting = inside.toList()
            inside.clear()
            seam.begin()
            for (s in waiting) if (alive(gen)) decodeOwn(own, s.data, s.timeUs)
        }
        /** Nach jedem Paket: Hält der Decoder des Geräts mit (siehe [AudioDecoderWatch])? */
        private fun watchDecoder() {
            val t = track
            if (t == null || !started || paused || buffering || catchUpHold || t.playState != AudioTrack.PLAYSTATE_PLAYING) {
                decoderWatch.reset()
                return
            }
            val leftMs = clock.audio?.leftMs() ?: 0L
            val pace = decoderWatch.check(SystemClock.elapsedRealtime(), audioWrittenFrames, outRate, playSpeed, soundDecoderTime.ms, audioSinkFullMs, leftMs) ?: return
            ownDecoderTakesOver(pace, leftMs)
        }
        /** Kein Ton möglich: Bild läuft allein weiter (die Uhr läuft dann ohne Ton). */
        private fun giveUp(message: String) {
            releaseAll()
            if (!alive(gen)) return
            // Nur der Ton stellt das Tempo nach (siehe [updateCatchUp]): nicht verlangsamt weiterlaufen.
            if (catchUp != 1f) setCatchUp(1f)
            listener.onInfo(message)
            DnaLog.w(TAG, message)
            owned(gen) {
                audioQueue.forEach { queuedBytes -= it.data.size }
                audioQueue.clear()
                audioTrack = null
                audioDecoderName = null
                passthrough = false
                clock.audio = null
                setBuffering(false)
            }
        }
        /** Der laufende Tonweg versagt: den nächsten nehmen (Durchreichen → Decoder des Geräts → eigener Decoder → ohne Ton). */
        private fun switchPath(reason: String, hard: Boolean, deadOutput: Boolean = false) {
            val codec = codecTrack?.codec
            val wasPassthrough = passthroughMode
            val wasDevice = decoder != null
            val name = audioDecoderName
            releaseAll()
            format = null
            joinLate = clock.started
            DnaLog.w(TAG, "Ton: $reason ($name)")
            when {
                // Tonausgabe von Android geschlossen (Kurzbericht Fire TV 21.11., 12:52: übernommene Dolby-Tonausgabe nach
                // 5 s „Fehler -6“): Bisher galt Durchreichen danach für die ganze Sitzung als kaputt – der Ton lief nur noch
                // im Gerät dekodiert. Einmal je Sender mit einer frischen Tonausgabe weiter durchreichen.
                wasPassthrough && deadOutput && !deadOutputRetried -> {
                    deadOutputRetried = true
                    DnaLog.i(TAG, "Ton: Tonausgabe wurde vom System geschlossen – Durchreichen mit neuer Tonausgabe")
                }
                wasPassthrough -> {
                    avoidPassthrough = true
                    // Auch für die nächsten Sender nur bei echtem Fehler oder wiederholtem Hängen, und nur für eine Weile.
                    codec?.let(::passthroughEncoding)?.let { receiver.failed(it, hard, SystemClock.elapsedRealtime()) }
                    listener.onInfo("Durchreichen an den Receiver klappt nicht ($reason) – Ton wird im Gerät dekodiert")
                }
                wasDevice -> {
                    avoidDevice = true
                    codec?.let { brokenDeviceDecoders += it }
                    listener.onInfo("Ton-Decoder des Geräts versagt ($reason) – eigener Decoder")
                }
                else -> giveUp("Ton nicht abspielbar ($reason) – Bild läuft ohne Ton")
            }
        }
        /** Richtet Decoder und Tonausgabe für die Spur von [sample] ein. false = kein Ton möglich. */
        private fun openPath(sample: Sample, f: AudioInfo): Boolean {
            releaseAll()
            // Erst wenn der Ton des vorigen Stroms seine Tonausgabe abgegeben hat (Fire TV: nur ein Weg fürs
            // Durchreichen; zwei gleichzeitig ließen den neuen stumm).
            previous?.let { p -> runCatching { p.join(PREVIOUS_AUDIO_WAIT_MS) } }
            audioPhase = PHASE_OPENING
            format = f
            audioChannels = f.channels
            codecTrack = sample.track
            firstPtsUs = Long.MIN_VALUE
            outRate = 0
            val codec = sample.track.codec
            passthroughMode = false
            openedForSpeed = false
            pathSinceMs = SystemClock.elapsedRealtime()
            pathInputs = 0
            pathOutputs = 0
            when {
                codec == Codec.PCM -> {
                    audioDecoderName = "PCM"
                    outRate = f.sampleRate.takeIf { it > 0 } ?: 48_000
                    outChannels = f.channels.coerceAtLeast(1)
                    openPcm(outRate, outChannels)
                }
                !avoidPassthrough && shouldPassThrough(codec) && !speedNeedsStereo().also { if (it) openedForSpeed = true } -> {
                    passthroughMode = true
                    audioDecoderName = "Durchreichen an Receiver ($codec)"
                    outRate = f.sampleRate.takeIf { it > 0 } ?: 48_000
                    val reused = if (tunnelActive) null else ParkedOutput.take(parkedKey(codec, f))
                    if (reused != null) DnaLog.i(TAG, "Ton: Durchreichen vom vorigen Sender übernommen (Soundbar muss nicht umstellen)")
                    reusedTrack = reused
                    newTrack(reused ?: run {
                        val openedAt = SystemClock.elapsedRealtime()
                        createPassthroughTrack(codec, outRate, f.channels).also {
                            val ms = SystemClock.elapsedRealtime() - openedAt
                            if (ms > 300) DnaLog.w(TAG, "Ton: Tonausgabe fürs Durchreichen anlegen dauerte $ms ms")
                        }
                    })
                }
                else -> {
                    val layer = mpegLayer(codec, sample.data)
                    val mime = mimeFor(codec, layer)
                    val csd = if (codec == Codec.AAC_ADTS || codec == Codec.AAC_LATM) listOfNotNull(f.config) else sample.track.csd.ifEmpty { listOfNotNull(f.config) }
                    val mf = MediaFormat.createAudioFormat(mime, f.sampleRate.takeIf { it > 0 } ?: 48_000, f.channels.coerceAtLeast(1)).apply {
                        csd.forEachIndexed { i, c -> setByteBuffer("csd-$i", ByteBuffer.wrap(c)) }
                        if (codec == Codec.AAC_ADTS || codec == Codec.AAC_LATM || codec == Codec.AAC) setInteger(MediaFormat.KEY_IS_ADTS, 0)
                    }
                    // Erst der Decoder des Geräts; hat es keinen (DTS, TrueHD …) oder versagt er, der eigene.
                    // Wie bis 0.58.1: Durchreichen, sonst der Decoder des Geräts, sonst der eigene – unabhängig davon,
                    // wie viel Speicher gerade frei ist. Das hing davon ab und gab „mal Ton, mal keinen“ (Fire TV).
                    // MP3 und MP2 immer der eigene: Androids Decoder lässt am Anfang 529 Werte weg, der Ton läge dem Bild 11 ms voraus.
                    val useDevice = !avoidDevice && codec !in brokenDeviceDecoders && (codec != Codec.MPEG_AUDIO || !NativeAudio.supports(codec))
                    decoderConfig = csd.firstOrNull()
                    decoderLayer = layer
                    ahead.earlyUs = 0
                    decoder = decoderName(mime, mf)?.takeIf { useDevice }?.let { name ->
                        runCatching { DeviceSoundDecoder.open(name, mf, soundDecoderTime) }.onFailure { DnaLog.w(TAG, "Ton-Decoder $name: ${it.message}") }.getOrNull()
                            ?.also { audioDecoderName = name }
                    }
                    if (decoder == null) {
                        native = NativeAudio.open(codec, f.sampleRate, f.channels, csd.firstOrNull(), layer)
                        if (native != null) {
                            audioDecoderName = "DNA-Decoder (${NativeAudio.decoderFor(codec, layer)})"
                            listener.onInfo("Ton: eigener Decoder für $codec")
                        } else {
                            giveUp("Kein Ton-Decoder für $codec – Bild ohne Ton")
                            return false
                        }
                    }
                }
            }
            DnaLog.i(TAG, "Ton: $codec ${f.sampleRate} Hz ${f.channels} Kanäle über ${audioDecoderName ?: "?"}")
            if (!started) audioPhase = "schreibt die ersten Daten"
            passthrough = passthroughMode
            return true
        }

        /** Ein Paket dekodieren und an die Tonausgabe geben. */
        private fun play(sample: Sample, f: AudioInfo) {
            audioThreadMs = SystemClock.currentThreadTimeMillis()
            // Spur oder Format gewechselt: Decoder bzw. Tonausgabe neu.
            if (((decoder == null && track == null && native == null) || f != format || sample.track != codecTrack) && !openPath(sample, f)) return
            // Eigener Decoder: PCM direkt; Tonausgabe nach dem ersten Rahmen (Format steht erst dann fest).
            native?.let { nd ->
                // Winzige Pakete (TrueHD in MKV: 1200 je Sekunde) gesammelt dekodieren: Der Parser im Decoder
                // trennt die Rahmen wieder, aber JNI, Ton-Verarbeitung und Tonausgabe laufen nur einmal je ~20 ms.
                val data = if (NativeAudio.parsesFrames(sample.track.codec)) gatherSmall(sample) else sample.data
                val decoded = decodeOwn(nd, data, sample.timeUs)
                pathInputs++
                if (!decoded && pathOutputs == 0 && pathInputs >= SILENT_AUDIO_INPUTS && SystemClock.elapsedRealtime() - pathSinceMs > SILENT_AUDIO_MS) {
                    throw AudioPathFailed("eigener Decoder liefert nichts")
                }
                return
            }
            // Durchreichen bzw. PCM: direkt zur Tonausgabe.
            val direct = track
            if (decoder == null && direct != null) {
                val buf = ByteBuffer.wrap(sample.data)
                write(direct, if (passthroughMode) buf else processPcm(mix(buf), sample.timeUs), sample.timeUs, outRate, f.samplesPerFrame)
                return
            }
            val d = decoder ?: return
            // Jedes Paket muss hinein: Ist kein Eingang frei, erst Fertiges ausgeben und weiter warten. (Früher
            // fiel das Paket dann weg – unter Last fehlte Ton, und die Uhr, die sich nach dem Ton richtet, lief zu
            // langsam: 3 s in 5 s.) Nimmt der Decoder gar nichts mehr an, ist er hängen geblieben.
            var queued = false
            var waitSince = SystemClock.elapsedRealtime()
            while (!queued && alive(gen)) {
                queued = d.input(sample.data, sample.timeUs)
                if (!queued) {
                    val before = pathOutputs
                    drainAudio(d)
                    val now = SystemClock.elapsedRealtime()
                    if (pathOutputs != before || paused || buffering) waitSince = now
                    else if (now - waitSince > SILENT_AUDIO_MS) throw AudioPathFailed("Decoder nimmt nichts an")
                }
            }
            pathInputs++
            inside.addLast(sample)
            // Alles Fertige ausgeben.
            drainAudio(d)
            watchDecoder()
            // Decoder, die alles annehmen und nie Ton liefern (kommt bei Dolby-Decodern vor): nicht ewig warten.
            if (pathOutputs == 0 && pathInputs >= SILENT_AUDIO_INPUTS && SystemClock.elapsedRealtime() - pathSinceMs > SILENT_AUDIO_MS) {
                throw AudioPathFailed("Decoder liefert keinen Ton")
            }
        }

        fun run() {
            try {
                while (alive(gen)) {
                    var gone = false
                    val sample = synchronized(lock) {
                        var emptySince = 0L
                        while (alive(gen) && (audioQueue.isEmpty() || !startBufferReachedLocked(forAudio = true))) {
                            if (inputEnded && audioQueue.isEmpty()) break
                            if (!started) audioPhase = if (audioQueue.isEmpty()) "wartet auf Daten" else "sammelt Vorrat"
                            // Vor dem Start: Daten kommen an, der Vorrat reicht nur noch nicht (Puffern, kein Fehler).
                            audioCollecting = !started && audioQueue.isNotEmpty()
                            // Vorrat leer (nicht am Ende): anhalten, bis wieder genug da ist – aber erst, wenn die Lücke
                            // länger dauert, als die Tonausgabe noch Vorrat hat. Kurze Lücken im Datenstrom (Netz-Schwankung)
                            // überbrückt sie; früher stand das Bild dann gleich für Sekunden.
                            if (videoLeads()) followVideo()
                            else if (started && audioQueue.isEmpty()) {
                                val now = SystemClock.elapsedRealtime()
                                if (emptySince == 0L) emptySince = now
                                // Kein Ton, aber reichlich Bild: nicht puffern, sondern den Rest ausspielen und ohne Ton weiter.
                                if (audioMissing(now)) {
                                    if (buffering || now - emptySince >= UNDERRUN_GRACE_MS) {
                                        gone = true
                                        break
                                    }
                                } else if (!buffering && OutputReserve.ranDry(now - emptySince, clock.audio?.leftMs())) {
                                    setBuffering(true)
                                    noteStall()
                                }
                            }
                            lock.wait(if (emptySince > 0L && !buffering || videoEmptySince > 0L) 20 else 50)
                        }
                        // Inzwischen gespult oder umgeschaltet: Der Vorrat gehört schon dem nächsten Strom.
                        if (gen != generation || gone) return@synchronized null
                        audioCollecting = false
                        // Weiter erst mit genug Ton (der Ton treibt die Uhr): Mit genug Bild, aber ohne Ton war der Vorrat gleich
                        // wieder leer – Fire TV 14.11.: 2348 Ruckler in 13 h bei nur 50 Neuverbindungen.
                        if (buffering && started && !videoLeads() && (audioAheadLocked() >= resumeBufferUs() || inputEnded)) setBuffering(false)
                        audioQueue.removeFirstOrNull()?.also { queuedBytes -= it.data.size; ahead.take(it, audioQueue); lock.notifyAll() }
                    }
                    if (gone) {
                        playOut()
                        // Kam inzwischen doch noch etwas?
                        if (!alive(gen) || paused || synchronized(lock) { audioQueue.isNotEmpty() }) continue
                        letVideoRunOn("setzt aus, ${synchronized(lock) { ((videoQueue.lastOrNull()?.timeUs ?: 0L) - clock.nowUs()) / 1000 }} ms Bild im Vorrat")
                        continue
                    }
                    if (sample == null) {
                        if (inputEnded) {
                            // Die Tonspur ist kürzer als das Bild: Die Uhr stünde sonst am Ende des Tons, der Film kurz vor Schluss.
                            if (started && !joinLate && !paused && !tunnelActive && clock.audio != null && videoTrack != null && videoEnabled &&
                                lastSampleUs != Long.MIN_VALUE && lastMediaUs - (lastSampleUs + lastSampleDurUs) > 300_000
                            ) {
                                playOut()
                                if (alive(gen) && !paused) letVideoRunOn("zu Ende, das Bild geht noch weiter")
                            }
                            synchronized(lock) { if (gen == generation) followVideo() }
                            Thread.sleep(50)
                        }
                        continue
                    }
                    updateCatchUp()
                    updateFilmPace()
                    // Ton aufgegeben. (Nach einem Wechsel der Spur steht im Vorrat nur, was noch gespielt werden soll.)
                    if (audioTrack == null) continue
                    // Tempo geändert: Braucht es eine andere Art Tonausgabe? Dann neu anlegen und an der laufenden Uhr einsteigen.
                    if (!live && format != null && if (speedNeedsStereo()) passthroughMode || (track?.channelCount ?: 0) > 2 else openedForSpeed) {
                        DnaLog.i(TAG, "Ton: neue Tonausgabe fürs Tempo ${"%.1f".format(java.util.Locale.GERMANY, playSpeed * 100)} %")
                        // Was sie noch hat, zu Ende spielen: Sonst bliebe es so lange still.
                        playOut()
                        releaseAll()
                        format = null
                        joinLate = clock.started
                    }
                    // Die Tonausgabe stand oder meldete Unsinn, die Uhr lief ohne sie weiter. Jetzt stimmt sie wieder: an der laufenden Uhr neu ansetzen.
                    val soundOffUs = clock.takeSoundOff()
                    if (soundOffUs != 0L && started && format != null && !tunnelActive) {
                        DnaLog.w(TAG, "Ton lief nach einer Störung ${kotlin.math.abs(soundOffUs) / 1000} ms ${if (soundOffUs < 0) "hinter dem" else "vor dem"} Bild – neu angesetzt")
                        releaseAll()
                        format = null
                        joinLate = clock.started
                    }
                    val f = sample.audio ?: AudioInfo(sample.track.sampleRate, sample.track.channels, 0, sample.track.csd.firstOrNull())
                    val durUs = if (f.samplesPerFrame > 0 && f.sampleRate > 0) f.samplesPerFrame * 1_000_000L / f.sampleRate else sample.durationUs
                    // Vor der Spulstelle: Ton überspringen.
                    if (sample.timeUs + durUs < seekTargetUs) continue
                    // Start mit Bild: Ton erst ab dem ersten gezeigten Bild (davor liegt Ton ohne Bild, bis zum ersten
                    // Schlüsselbild). Kommt kein Bild (Decoder gestört, Bild aus), nach kurzer Zeit ohne warten.
                    if (!started && showsPicture) {
                        if (videoStartUs == Long.MIN_VALUE) audioPhase = "wartet auf das erste Bild"
                        // Die Frist gilt für alle Pakete zusammen. Bis 0.80.5 begann sie mit jedem neu, und der Decoder des Geräts gibt erst nach drei oder vier etwas
                        // heraus: Ohne Bild blieb es 16 s still (Gerätetest 01.01.).
                        if (awaitsPictureSinceMs == 0L) awaitsPictureSinceMs = SystemClock.elapsedRealtime()
                        while (videoStartUs == Long.MIN_VALUE && alive(gen) && SystemClock.elapsedRealtime() - maxOf(awaitsPictureSinceMs, surfaceSinceMs) < VIDEO_START_WAIT_MS) Thread.sleep(10)
                        val from = videoStartUs
                        if (from != Long.MIN_VALUE && sample.timeUs + durUs <= from) continue
                        if (from != Long.MIN_VALUE && pictureLead == null) pictureLead = PictureLead(from, videoStartMs)
                    }
                    if (started && format != null && clock.audio != null && lastSampleUs != Long.MIN_VALUE && !tunnelActive) {
                        val endUs = lastSampleUs + lastSampleDurUs
                        // Andere Spur oder anderes Format: erst den alten Ton zu Ende spielen. Sonst spränge die Uhr um das vor, was die alte
                        // Tonausgabe noch hatte.
                        if (f != format || sample.track != codecTrack) {
                            playOut()
                            releaseAll()
                            format = null
                            joinLate = clock.started
                        } else if (videoTrack != null && videoEnabled && sample.timeUs - endUs > (if (passthroughMode) PASSTHROUGH_GAP_US else JUMP_US) &&
                            (sample.timeUs - endUs <= JUMP_US ||
                                synchronized(lock) { AudioGap.coveredByVideo(videoQueue.asSequence().map { it.timeUs }, endUs, sample.timeUs) })
                        ) {
                            // Nur der Ton hat eine Lücke, das Bild läuft durch: kein Zeitsprung. (Kürzere füllt dekodierter Ton mit Stille.)
                            playOut()
                            if (alive(gen)) letVideoRunOn("Lücke von ${(sample.timeUs - endUs) / 1000} ms")
                        }
                    }
                    // Bild läuft schon ohne Ton (Lücke im Ton, Wechsel des Tonwegs, Ton kam zu spät): an der laufenden Uhr einsteigen.
                    val joining = (joinLate || audioLate) && clock.started && clock.audio == null
                    if (joining) {
                        val nowUs = clock.nowUs()
                        if (sample.timeUs + durUs < nowUs) {
                            noteBehind(nowUs - sample.timeUs)
                            continue
                        }
                        // Was in der alten Tonausgabe noch lag, ist weg: Das Bild läuft weiter, der Ton setzt an der richtigen Stelle ein.
                        awaitTurn(sample.timeUs)
                        if (!alive(gen)) break
                        // Inzwischen von Hand auf eine andere Spur gewechselt: Diese Probe gehört noch zur alten.
                        if (sample.track != audioTrack && synchronized(lock) { audioQueue.firstOrNull()?.track } == audioTrack) continue
                    }
                    joinLate = false
                    if (audioAway) {
                        audioAway = false
                        DnaLog.i(TAG, "Ton: wieder da")
                    }
                    if (buffering && started) {
                        owned(gen) { if (audioAheadLocked() >= resumeBufferUs() || inputEnded) setBuffering(false) }
                    }
                    // Zeitsprung im Ton (Live: Neuverbinden, Werbeeinblendung): Uhr neu, Ton neu anlegen.
                    // Nach einer Lücke, in der das Bild weiterlief, passt der Ton zur Uhr: kein Sprung.
                    if (live && lastSampleUs != Long.MIN_VALUE && kotlin.math.abs(sample.timeUs - (lastSampleUs + lastSampleDurUs)) > JUMP_US &&
                        !(joining && kotlin.math.abs(sample.timeUs - clock.nowUs()) <= JUMP_US)
                    ) {
                        // Was schon in der Tonausgabe liegt, gehört noch vor den Sprung: erst zu Ende spielen. Das Bild kam inzwischen vielleicht
                        // selbst bei ihm an und hat die Uhr schon neu gestellt.
                        playOut()
                        if (!alive(gen)) break
                        owned(gen) { if (epoch == clock.epoch) clock.reset() }
                    }
                    lastSampleUs = sample.timeUs
                    lastSampleDurUs = durUs
                    if (epoch != clock.epoch) {
                        epoch = clock.epoch
                        firstPtsUs = Long.MIN_VALUE
                        inside.clear()
                        seam.reset()
                        track?.let { t -> runCatching { t.pause(); t.flush() }; shrinkOutput(t) }
                        playingSinceMs = 0L
                    }
                    try {
                        play(sample, f)
                    } catch (e: InterruptedException) {
                        throw e
                    } catch (e: Exception) {
                        if (!alive(gen)) break
                        // Jeder Fehler im Tonweg (Decoder, Tonausgabe, Format) führt zum nächsten Weg, nie zum Stillstand.
                        switchPath(if (e is AudioPathFailed) e.message ?: "gestört" else "${e.javaClass.simpleName}${e.message?.let { " $it" } ?: ""}",
                            hard = e !is AudioPathFailed || e.hard || (e.deadOutput && deadOutputRetried),
                            deadOutput = e is AudioPathFailed && e.deadOutput)
                    }
                }
            } catch (e: InterruptedException) {
                // beendet
            } catch (e: Exception) {
                DnaLog.w(TAG, "Ton: ${e.message}")
                val mine = owned(gen) {
                    clock.audio = null
                    setBuffering(false)
                }
                if (mine) listener.onInfo("Ton gestört (${e.message}) – Bild läuft weiter")
            } finally {
                releaseAll(park = !alive(gen))
            }
        }
    }

    /** Schlüssel einer Tonausgabe fürs Durchreichen (nur dieselbe Art wird übernommen). */
    private fun parkedKey(codec: Codec?, f: AudioInfo): String =
        "${codec?.let { passthroughEncoding(it) }}/${f.sampleRate.takeIf { it > 0 } ?: 48_000}/${channelMask(f.channels.coerceAtLeast(2))}"

    /** Medienzeit, an der der nächste PCM-Block für die Ton-Bearbeitung erwartet wird (MIN = neu ansetzen). */
    @Volatile private var processorNextUs = Long.MIN_VALUE
    private var processorRate = 0
    private var processorChannels = 0

    /** Nach einem leeren Vorrat weiter, sobald so viel da ist: Live kürzer (der Sender liefert in Echtzeit nach). */
    private fun resumeBufferUs(): Long {
        val value = if (!live) config.rebufferUs else {
            val base = minOf(config.rebufferUs, LIVE_REBUFFER_US)
            if (config.liveCatchUp) minOf(base * (2 + stalls) / 2, 6_000_000L) else base
        }
        // 4K: nach einem leeren Vorrat erst mit genug Polster weiter, sonst folgt der nächste Hänger gleich.
        return if (highBitrate) maxOf(value, UHD_RESUME_US) else value
    }

    private fun configureProcessors(rate: Int, channels: Int) {
        processorRate = rate
        processorChannels = channels
        processorNextUs = Long.MIN_VALUE
        pcmProcessors.forEach { p -> runCatching { p.configure(rate, channels) } }
    }

    /**
     * PCM durch die Ton-Bearbeitung. [ptsUs]: Medienzeit des Blocks. Die Bearbeitung (vor allem die Sprach-Auswertung für
     * die Untertitel-Ausrichtung) zählt die Zeit an den Proben weiter; sie wird an der echten Zeit des Blocks neu
     * angesetzt, wenn er nicht nahtlos an den vorigen anschließt – nicht an der gewünschten Spulstelle. Nach einem Sprung
     * landet die Engine oft Sekunden daneben (TS-Dateien, MKV ohne genaues Verzeichnis), und Ton vor dem ersten Bild fällt
     * weg: Mit der Spulstelle als Anfang lag das ganze Sprachsignal um diesen Betrag falsch, keine Untertitel passten.
     */
    private fun processPcm(input: ByteBuffer, ptsUs: Long): ByteBuffer {
        if (pcmProcessors.isEmpty()) return input
        val rate = processorRate
        val frameBytes = 2 * processorChannels.coerceAtLeast(1)
        if (rate > 0) {
            val expected = processorNextUs
            if (expected == Long.MIN_VALUE || kotlin.math.abs(ptsUs - expected) > PROCESSOR_JUMP_US) {
                pcmProcessors.forEach { runCatching { it.flush(ptsUs) } }
                processorNextUs = ptsUs
            }
            processorNextUs += input.remaining() / frameBytes * 1_000_000L / rate
        }
        var buf = input.order(ByteOrder.LITTLE_ENDIAN)
        for (p in pcmProcessors) {
            buf = try {
                p.process(buf)
            } catch (e: Exception) {
                buf
            }
        }
        return buf
    }

    /** Dolby/DTS durchreichen? Wenn eingestellt oder ohne eigenen Decoder – und die Ausgabe es kann. */
    private fun shouldPassThrough(codec: Codec): Boolean {
        val encoding = passthroughEncoding(codec) ?: return false
        if (!config.preferPassthrough && hasDecoder(codec.mime)) return false
        return passthroughSupported(encoding)
    }

    private fun canPlayAudio(codec: Codec): Boolean = playable(codec)

    private fun createPcmTrack(rate: Int, channels: Int): AudioTrack {
        ParkedOutput.discard()
        val mask = channelMask(channels)
        val frameBytes = 2 * channels
        val min = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(4096) / frameBytes
        fun create(frames: Int) = AudioTrack.Builder()
            .setAudioAttributes(audioAttributes()).withSession()
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(mask).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(frames * frameBytes)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        val start = OutputReserve.startFrames(rate, min)
        if (tunnelActive) return create(start)
        // Mit Platz für den großen Vorrat anlegen, aber klein beginnen (siehe [OutputReserve]). Geht das hier nicht, wie früher.
        val roomy = runCatching { create(OutputReserve.deepFrames(rate, min)) }.getOrNull() ?: return create(start)
        if (setOutputFrames(roomy, start) <= start * 3 / 2) return roomy
        runCatching { roomy.release() }
        return create(start)
    }

    /** Wie viel Ton [t] auf einmal fasst (Proben); liefert, was wirklich gilt. */
    private fun setOutputFrames(t: AudioTrack, frames: Int): Int = runCatching {
        t.setBufferSizeInFrames(frames)
        t.bufferSizeInFrames
    }.getOrDefault(Int.MAX_VALUE)

    private fun createPassthroughTrack(codec: Codec, rate: Int, channels: Int): AudioTrack {
        val encoding = passthroughEncoding(codec) ?: throw IOException("kein Durchreichen für $codec")
        val mask = channelMask(channels.coerceAtLeast(2))
        val size = (AudioTrack.getMinBufferSize(rate, mask, encoding).takeIf { it > 0 } ?: 32 * 1024) * 2
        return AudioTrack.Builder()
            .setAudioAttributes(audioAttributes()).withSession()
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(mask).setEncoding(encoding).build())
            .setBufferSizeInBytes(maxOf(size, 64 * 1024))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }

    // ================================================================ Uhr

    /** Medienzeit aus dem Ton (was der Lautsprecher gerade spielt). Wirft nie. */
    private class AudioClock(
        private val track: AudioTrack, private val rate: Int, private val firstPtsUs: Long, private val reused: Boolean,
        /** Seit [firstPtsUs] geschriebene Proben, -1 = unbekannt (Durchreichen). */
        private val written: () -> Long,
        /** Durchreichen: welche Probe zu welcher Zeit im Strom gehört. */
        private val times: SoundTimes? = null,
    ) {
        /** Siehe [AudioClockCheck]; [atUs] = gemeldete Stelle. */
        fun believable(ratio: Double, atUs: Long): Boolean {
            val frames = written()
            val unplayedUs = if (frames >= 0) firstPtsUs + frames * 1_000_000L / rate - atUs else null
            return AudioClockCheck.believable(ratio, unplayedUs, runCatching { track.bufferSizeInFrames }.getOrDefault(0) * 1_000_000L / rate)
        }

        /** Geschriebener Ton, der laut Uhr noch nicht zu hören war (µs); null = unbekannt. */
        fun unplayedUs(): Long? {
            val frames = written()
            val now = if (frames >= 0) nowUs(speed0) else null
            return now?.let { firstPtsUs + frames * 1_000_000L / rate - it }
        }

        /** Ton, den die Tonausgabe laut ihrem Abspielkopf geholt hat (µs); null = unbekannt (Durchreichen, schon geschlossen). */
        fun playedUs(): Long? {
            if (written() < 0 || rate <= 0) return null
            return runCatching { (track.playbackHeadPosition.toLong() and 0xFFFFFFFFL) * 1_000_000L / rate }.getOrNull()
        }

        /** Geschriebener Ton, den die Tonausgabe noch nicht geholt hat (ms); null = unbekannt. */
        fun leftMs(): Long? {
            val frames = written()
            if (frames < 0 || rate <= 0) return null
            val head = runCatching { track.playbackHeadPosition.toLong() and 0xFFFFFFFFL }.getOrNull() ?: return null
            return (frames - head).coerceAtLeast(0) * 1_000L / rate
        }

        private val stamp = AudioTimestamp()
        fun nowUs(speed: Float): Long? = try {
            setSpeedHint(speed)
            read(speed)
        } catch (e: Exception) {
            null
        }

        // Letzter glaubwürdiger Zeitstempel der Tonausgabe (abgespielte Proben, Zeitpunkt).
        private var hadStamp = false
        private var stampFrames = 0L
        private var stampNanos = 0L
        private var lastPollNanos = 0L
        // Anhalten/Weiter: angehalten an der Stelle, an der der Ton weiterspielen wird (siehe AudioPause); bis ein frischer
        // Zeitstempel kommt, von dort weiterzählen.
        private val pause = AudioPause().apply { preset(outputDrainUs[track.audioFormat] ?: emptyList()) }

        /** Die Engine hält an bzw. spielt weiter (ohne Sperre und ohne Systemaufruf, vom Hauptthread). */
        fun setHeld(held: Boolean, nowNanos: Long) = if (held) pause.hold(nowNanos) else pause.release(nowNanos)

        private fun underruns(): Int =
            if (android.os.Build.VERSION.SDK_INT >= 24) runCatching { track.underrunCount }.getOrDefault(-1) else -1

        /**
         * Wie Media3: Zeitstempel nur alle 10 ms abfragen, nur glaubwürdige übernehmen (höchstens 5 s vom Abspielkopf
         * entfernt) und dazwischen weiterrechnen. Liefert die Tonausgabe zwischendurch keinen Zeitstempel, wird vom letzten
         * weitergerechnet – früher fiel die Uhr dann auf den Abspielkopf zurück, der um die Latenz der Tonausgabe
         * (100–200 ms) hinterherläuft: Die Uhr sprang hin und her, Bilder wurden zurückgehalten oder verworfen (Ruckler).
         */
        @Synchronized private fun read(speed: Float): Long? {
            if (rate <= 0) return null
            val now = System.nanoTime()
            val playing = track.playState == AudioTrack.PLAYSTATE_PLAYING
            // Stelle beim Anhalten: so weit, wie die Uhr da lief (hochgerechnet; gerade erst weiter und noch ohne frischen
            // Zeitstempel: der fortgezählte Wert). Früher der letzte Zeitstempel ohne die Zeit seitdem – die Uhr stand ein
            // Stück vor der Stelle, an der der Ton angehalten wurde.
            if (!pause.follow(playing, now, speed, ::underruns) { at -> current(at, playing = true) }) {
                return pause.pausedUs { current(now, playing = false) }
            }
            if (!hadStamp || now - lastPollNanos >= 10_000_000L) {
                lastPollNanos = now
                if (track.getTimestamp(stamp) && stamp.nanoTime > pause.stampsAfterNanos) {
                    val head = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                    // Der erste gilt sonst immer (manche Tonausgaben, etwa im Emulator, melden dauerhaft einen Abstand zum
                    // Abspielkopf). Nur bei einer vom vorigen Sender übernommenen Tonausgabe (Durchreichen) muss auch er
                    // passen: Manche Geräte melden nach dem Leeren noch die alte Zahl gespielter Proben.
                    val plausible = (!hadStamp && !reused) || kotlin.math.abs(stamp.framePosition - head) * 1_000_000L / rate < 5_000_000L
                    if (plausible) {
                        hadStamp = true
                        stampFrames = stamp.framePosition
                        stampNanos = stamp.nanoTime
                        pause.freshStamp()
                    }
                }
                note(now)
            }
            // Gerade weiter: noch kein frischer Zeitstempel – ab der Stelle beim Anhalten im Takt der Zeit.
            pause.bridgeUs(now, speed)?.let { return it }
            val us = current(now, playing = true) ?: return null
            // Kurz nach dem Weiterspielen: Wo steht der Ton, wo stünde die Uhr? Der Abstand ist der Nachlauf der Tonausgabe –
            // beim nächsten Anhalten steht die Uhr gleich dort (gilt für diese Art Tonausgabe, auch beim nächsten Sender).
            if (pause.settleDue(now)) pause.settle(us, now, speed, underruns())?.let { jump ->
                outputDrainUs[track.audioFormat] = pause.samples
                DnaLog.routine(TAG, "Ton-Uhr: nach dem Anhalten ${jump / 1000} ms Abstand zur Tonausgabe – " +
                    "Nachlauf jetzt ${pause.drainUs / 1000} ms")
            }
            return us
        }

        private var noted = 0

        /** Was die Tonausgabe meldet, für die Gerätetests ([LateSkip.notes]). */
        private fun note(now: Long) {
            val log = LateSkip.notes ?: return
            if (noted++ >= NOTED_READS) return
            val head = runCatching { track.playbackHeadPosition.toLong() and 0xFFFFFFFFL }.getOrDefault(-1)
            log("T t${now / 1_000_000} s${if (hadStamp) stampFrames * 1_000 / rate else -1} a${(now - stampNanos) / 1_000_000} h${head * 1_000 / rate} w${written() * 1_000 / rate} r${underruns()}")
        }

        private fun current(now: Long, playing: Boolean): Long? {
            if (hadStamp) {
                val ageUs = if (playing) ((now - stampNanos) / 1000 * speed0).toLong() else 0L
                return inStream(stampFrames * 1_000_000L / rate + ageUs)
            }
            val head = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
            // Der Abspielkopf zählt, was die Ausgabe geholt hat. Zu hören ist es erst nach deren Laufzeit: Ohne sie liefe das Bild dem Ton
            // so weit voraus, auf Geräten ohne Zeitstempel die ganze Zeit.
            return if (head == 0L) null else inStream(head * 1_000_000L / rate - OutputLatency.us(track, rate))
        }

        /** Zeit im Strom für die Stelle [playedUs] seit dem ersten Block. */
        private fun inStream(playedUs: Long): Long = firstPtsUs + playedUs + (times?.shiftAt(playedUs * rate / 1_000_000L) ?: 0L)

        /** Tempo der letzten Abfrage (für [current]). */
        private var speed0 = 1f

        fun setSpeedHint(speed: Float) {
            speed0 = speed
        }
    }

    /** Taktgeber: Ton, wenn er läuft; sonst eine Uhr ab dem ersten Bild. */
    private class Clock {
        /** Ton-Uhr; eine neue wird erst geprüft, bevor ihr ganz vertraut wird. */
        @Volatile var audio: AudioClock? = null
            set(value) {
                val detached = field != null && value == null
                if (value !== field) heard = false
                field = value
                synchronized(this) {
                    // Tonweg gelöst (Wechsel des Decoders, neue Tonausgabe, Ton aufgegeben): ohne Ton nahtlos von der
                    // letzten Stelle weiterzählen. Sonst fiel die Uhr auf ihren Anker vom Start des Stroms zurück – lief
                    // der Ton bis dahin langsam, sprang sie um die ganze Abweichung nach vorn.
                    val here = last.at(System.nanoTime())
                    if (detached && started && here != null) {
                        anchorUs = here
                        anchorRealtime = if (pausedAt > 0) pausedAt else realtimeUs()
                    }
                    trust.reset()
                    longerUs = 0L
                    audioDistrusted = false
                    soundOffUs = 0L
                    steady.reset()
                    slowAudioNoted = false
                }
            }
        /** Die Ton-Uhr läuft nicht im Takt der Zeit (falsch gemeldete Position, etwa beim Durchreichen): Uhr ohne Ton. */
        @Volatile private var audioDistrusted = false
        /** Die Ausgabe hat schon gesagt, wo der Ton steht. */
        @Volatile private var heard = false
        /** Der Ton läuft an, aber noch sagt die Ausgabe nicht, wo er steht: Die Uhr schätzt und springt gleich auf die richtige Stelle. */
        val guesses: Boolean get() = audio != null && !heard && !audioDistrusted
        /** So oft lief die Uhr seit dem Start des Stroms deshalb ohne Ton (für [dropDetail]). */
        @Volatile var distrusts = 0
        /** Langsame Ton-Uhr schon im Protokoll (einmal je Tonausgabe). */
        private var slowAudioNoted = false
        /** Womit der Ton-Faden seine Zeit verbrachte, fürs Protokoll. */
        @Volatile var soundWork: () -> String = { "" }
        /** Die Uhr richtet sich gerade nach dem Ton. */
        val followsAudio: Boolean get() = audio != null && !audioDistrusted
        private val trust = SoundTrust()
        /**
         * Die Tonausgabe stimmt wieder, liegt aber so weit (µs, + = voraus) neben der Uhr, die inzwischen ohne sie lief: Der Ton-Thread
         * setzt den Ton neu an das Bild an ([takeSoundOff]). 0 = nichts zu tun.
         */
        @Volatile private var soundOffUs = 0L

        fun takeSoundOff(): Long {
            if (soundOffUs == 0L) return 0L
            return synchronized(this) { soundOffUs.also { soundOffUs = 0L } }
        }
        @Volatile var started = false
        @Volatile var firstUs = Long.MIN_VALUE
        /** Zählt Neuanfänge (Zeitsprung): Der Ton fängt dann ebenfalls neu an. */
        @Volatile var epoch = 0
        private var anchorUs = 0L
        private var anchorRealtime = 0L
        @Volatile private var pausedAt = 0L
        /** So lange stand die Uhr bisher (angehalten, gepuffert). */
        private var stoodUs = 0L
        @Volatile private var speed = 1f
        /** Zuletzt berechnete Uhrzeit (die Bild-/Ton-Threads fragen ständig): für den Hauptthread, ohne Sperre und ohne Systemaufruf. */
        private val last = LastPosition()

        @Synchronized fun reset() {
            epoch++
            started = false
            firstUs = Long.MIN_VALUE
            audio = null
            last.clear()
        }

        private fun realtimeUs() = SystemClock.elapsedRealtimeNanos() / 1000

        /** Echte Zeit ohne die, in der die Uhr stand (beliebiger Nullpunkt). */
        @Synchronized fun runningUs(): Long = (if (pausedAt > 0) pausedAt else realtimeUs()) - stoodUs

        @Synchronized fun startFromVideo(ptsUs: Long, hasAudio: Boolean) {
            last.clear()
            if (started) return
            // Mit Ton etwas Vorlauf lassen, bis der Ton anläuft.
            anchorUs = ptsUs - if (hasAudio) 150_000 else 0
            anchorRealtime = realtimeUs()
            if (pausedAt > 0) pausedAt = anchorRealtime
            firstUs = ptsUs
            started = true
        }

        /** Vor dem ersten Ton kommen [us] Stille: So viel früher steht auch die Schätzung, bis die Ausgabe sagt, wo er ist. */
        @Synchronized fun runUp(us: Long) {
            last.clear()
            anchorUs -= us
        }

        /** So viel Stille kam danach noch dazu: Was die Tonausgabe meldet, liegt um so viel zu weit vorn. */
        private var longerUs = 0L

        /** Die Stille vor dem ersten Ton dauert [us] länger als gedacht. */
        @Synchronized fun runUpLonger(us: Long) {
            runUp(us)
            longerUs += us
            steady.move(-us)
        }

        @Synchronized fun startFromAudio(ptsUs: Long) {
            last.clear()
            if (started) return
            anchorUs = ptsUs
            anchorRealtime = realtimeUs()
            if (pausedAt > 0) pausedAt = anchorRealtime
            firstUs = ptsUs
            started = true
        }

        @Synchronized fun setPaused(paused: Boolean) {
            trust.restart()
            steady.reset()
            val now = realtimeUs()
            val nanos = System.nanoTime()
            if (paused) {
                if (pausedAt == 0L) {
                    pausedAt = now
                    last.stop(nanos, MAIN_CLOCK_MAX_AGE_NS)
                }
            } else if (pausedAt > 0) {
                anchorRealtime += now - pausedAt
                stoodUs += now - pausedAt
                pausedAt = 0
                last.go(nanos)
            }
            audio?.setHeld(paused, nanos)
        }

        @Synchronized fun setSpeed(s: Float) {
            trust.restart()
            steady.reset()
            val now = if (pausedAt > 0) pausedAt else realtimeUs()
            anchorUs += ((now - anchorRealtime) * speed).toLong()
            anchorRealtime = now
            speed = s
        }

        fun nowUs(): Long {
            val before = epoch
            val pausedBefore = pausedAt
            val us = computeNowUs()
            synchronized(this) {
                // Dazwischen neu angefangen (gespult) oder angehalten: Der Wert gehört noch zu vorher.
                if (before == epoch && pausedBefore == pausedAt) last.note(us, System.nanoTime(), running = pausedAt == 0L, speed = speed)
            }
            return us
        }

        private fun computeNowUs(): Long {
            val source = audio
            // Auch wenn die Uhr gerade ohne den Ton läuft: weiter messen, ob er wieder stimmt.
            source?.nowUs(speed)?.let { us ->
                if (audio === source) heard = true
                if (pausedAt == 0L) verify(us, source)
                if (!audioDistrusted) smooth(us, source)?.let { return it }
            }
            val now = if (pausedAt > 0) pausedAt else realtimeUs()
            return anchorUs + ((now - anchorRealtime) * speed).toLong()
        }

        /** Letzter berechneter Wert ohne Weiterrechnen (null = noch keiner). */
        fun lastKnownUs(): Long? = last.known()

        /** Uhr aus dem Anker, ohne die Tonausgabe zu fragen (Hauptthread, solange noch kein Wert berechnet ist). */
        @Synchronized fun withoutAudioUs(): Long {
            val now = if (pausedAt > 0) pausedAt else realtimeUs()
            return anchorUs + ((now - anchorRealtime) * speed).toLong()
        }

        /** Aus dem letzten Wert weitergerechnet (steht die Uhr: genau er); null, wenn er älter als [MAIN_CLOCK_MAX_AGE_NS] ist. */
        fun recentUs(): Long? = last.at(System.nanoTime(), MAIN_CLOCK_MAX_AGE_NS)

        private val steady = SteadyClock()

        /** Bilder nach der rohen Position der Tonausgabe getaktet ruckeln leicht, siehe [SteadyClock]. */
        @Synchronized private fun smooth(rawUs: Long, source: AudioClock): Long? {
            // Inzwischen eine andere Tonausgabe: Ihre Zeit hat mit dieser nichts zu tun.
            if (audio !== source) return null
            val us = rawUs - longerUs
            if (pausedAt > 0) {
                steady.reset()
                return us
            }
            return steady.next(us, realtimeUs(), speed)
        }

        /**
         * Läuft die Ton-Uhr über einige Sekunden deutlich schneller oder langsamer als die echte Zeit, meldet die
         * Tonausgabe ihre Position falsch (kommt beim Durchreichen von Dolby vor) oder sie steht. Dann würde das Bild ewig warten oder
         * nur verworfen: ab hier die Uhr ohne Ton, nahtlos von der letzten glaubwürdigen Stelle – bis er wieder stimmt ([SoundTrust]).
         */
        @Synchronized private fun verify(audioUs: Long, source: AudioClock) {
            // Inzwischen eine andere Tonausgabe: Ihre Zeit hat mit dieser nichts zu tun.
            if (audio !== source) return
            val real = realtimeUs()
            when (trust.check(audioUs, real, speed) { source.believable(it, audioUs) }) {
                SoundTrust.Verdict.SAME -> Unit
                // Glaubwürdig, aber deutlich langsamer als die Zeit: Die Tonausgabe spielt so langsam (oder läuft immer
                // wieder leer) – Bild und Uhr folgen ihr. Einmal ins Protokoll, damit ein „Zeitlupe“-Bericht erklärbar ist.
                SoundTrust.Verdict.SLOW -> if (!slowAudioNoted) {
                    slowAudioNoted = true
                    DnaLog.w(TAG, "Ton-Uhr läuft nur mit ${(trust.ratio * 100).toInt()} % der echten Zeit – Bild folgt dem Ton (${soundWork()})")
                }
                SoundTrust.Verdict.LOST -> {
                    audioDistrusted = true
                    distrusts++
                    anchorUs = trust.goodUs - longerUs + ((real - trust.goodRealUs) * speed).toLong()
                    anchorRealtime = real
                    DnaLog.w(TAG, "Ton-Uhr läuft im Verhältnis ${"%.2f".format(trust.ratio)} zur echten Zeit – Uhr ohne Ton")
                }
                SoundTrust.Verdict.BACK -> {
                    val offUs = audioUs - longerUs - (anchorUs + ((real - anchorRealtime) * speed).toLong())
                    if (kotlin.math.abs(offUs) <= SOUND_BACK_US) {
                        audioDistrusted = false
                        steady.reset()
                        DnaLog.i(TAG, "Ton-Uhr stimmt wieder – Bild folgt wieder dem Ton")
                    } else soundOffUs = offUs
                }
            }
        }
    }

    companion object {
        /** Bild-Decoder, deren Freigabe noch läuft (voriger Stream, eben geschlossener Player) – über alle Engines. */
        internal val decoderReleases = DecoderReleases()
        /**
         * Dasselbe für die Anzeige des eigenen Decoders. Bis 0.80.0 wartete darauf niemand: Beim Verlassen zeichnete sie noch in eine
         * Bildfläche, die es nicht mehr gab („BufferQueue has no connected producer“, 30.12.). Eigene Zählung, denn hier hängt nie der
         * Decoder des Geräts, und nur dann darf die App neu starten.
         */
        internal val softDrawing = DecoderReleases()
        /** So lange wartet der Hauptthread höchstens, bis der Decoder die Bildfläche losgelassen hat (wie Media3). Üblich: unter 0,3 s. */
        private const val DETACH_WAIT_MS = 2_000L
        /** Abbruch, weil der Decoder des Geräts blockiert ist – Wiederholen ändert daran nichts, nur ein Neustart. */
        const val DECODER_HUNG = "Bild-Decoder des Geräts hängt"
        /** So viele Nachfragen (je 1 s) ohne Antwort des Bild-Threads gelten als Hänger, auch ohne laufende Freigabe. */
        private const val STUCK_TICKS = 15
        /** Eine Tonausgabe hat das Tempo für Filme an 50 Hz nicht angenommen (siehe [setTrackSpeed]). */
        @Volatile private var paceRefused = false
        /** Nur für den Rundgang: den Emulator und seine Decoder behandeln wie einen Fire TV. */
        @Volatile internal var emulatorCounts = false

        /** Nur für Tests: wieder alle Ton-Decoder des Geräts benutzen. */
        internal fun forgetSoundDecoders() = brokenDeviceDecoders.clear()

        /** Nur für Tests: So viele ms länger braucht jedes Bild, beim Decoder des Geräts und beim eigenen. Unter 0 geht der eigene daran kaputt. */
        @Volatile internal var slowerDeviceMs = 0
        @Volatile internal var slowerOwnMs = 0
        /** Nur für Tests: Der Decoder des Geräts bleibt, auch wenn der eigene mehr schafft. */
        @Volatile internal var contestsOff = false

        /** Nur für Tests: den eigenen Ton-Decoder nehmen, wo er das Format kann. */
        internal fun useOwnSoundDecoder() {
            brokenDeviceDecoders += Codec.entries.filter(NativeAudio::supports)
        }

        /** So viele Pakete braucht ein frisch geöffneter Ton-Decoder zum Einschwingen (HE-AAC: der Rahmen davor und dessen Höhen), und eins für [SoundSeam]. */
        private const val PRIMING = 3
        /** So lange läuft die Freigabe des vorigen Bild-Decoders schon (ms), 0 = keine (Rundgang, Bericht). */
        fun decoderReleaseMs(): Long = decoderReleases.oldestMs()
        /** So lange höchstens auf die Freigabe warten, ehe der neue Decoder trotzdem angelegt wird. */
        private const val DECODER_RELEASE_WAIT_MS = 1_500L
        /** Pause vor dem zweiten Versuch, wenn der Gerätedecoder belegt war. */
        private const val DECODER_RETRY_MS = 600L

        /** Hauptthread: so alt darf der zuletzt berechnete Uhrwert sein, um ohne Abfrage der Tonausgabe weiterzurechnen. */
        private const val MAIN_CLOCK_MAX_AGE_NS = 2_000_000_000L

        /** Gesammelte Dekodierung für winzige Ton-Pakete (siehe gatherSmall). */
        private const val GATHER_US = 20_000L
        private const val GATHER_BYTES = 64 * 1024

        private const val TAG = "DnaEngine"
        /** Anhang am Namen des Decoders: Die App rechnet die Farben von Dolby Vision (Profil 5) selbst um. */
        private const val DV_NAME = " · Dolby Vision umgerechnet"
        /** So oft darf ein Bild-Decoder vor dem ersten Bild scheitern, dann ist der nächste dran. */
        private const val VARIANT_TUNED = 0
        private const val VARIANT_PLAIN = 1
        private const val VARIANT_GPU = 2
        // Über die GPU nur auf Handys/Tablets: Fernseher-Sticks haben dafür bei 4K HDR zu wenig Grafikleistung und Speicher.
        // Fernseher, Film: mit Arbeitstakt zuerst (so liefen 10-Bit-Filme dort schon immer, ohne ihn drosselt der Decoder).
        // Dolby Vision Profil 5 geht ohne eigenen Decoder ohnehin über die GPU (mit Umrechnung), mit ihm nie.
        private fun variantsFor(cfg: VideoConfig, live: Boolean): List<Int> =
            if (cfg.dolbyVisionColors) listOf(VARIANT_PLAIN, VARIANT_TUNED)
            else if (cfg.bitDepth >= 10 && !isTv) listOf(VARIANT_PLAIN, VARIANT_TUNED, VARIANT_GPU)
            else if (cfg.bitDepth >= 10 && live) listOf(VARIANT_PLAIN, VARIANT_TUNED)
            else listOf(VARIANT_TUNED, VARIANT_PLAIN)

        /**
         * Eigener Software-Decoder nur auf Geräten mit Luft: nicht auf Fernseher-Sticks und nicht unter 2,5 GB Arbeitsspeicher.
         * Auf dem Fire TV Stick (1,6 GB) hätte 4K in Software Speicher und Grafik so ausgelastet, dass das ganze Gerät
         * hängen kann (Streifenbild, Absturz) – dort lieber eine klare Meldung als ein abgestürzter Stick.
         */
        @Volatile private var softVideoKnown: Boolean? = null
        private val softVideoAllowed: Boolean get() {
            if (emulatorCounts) return false
            softVideoKnown?.let { return it }
            val ctx = appContext ?: return false
            if (isTv) return false.also { softVideoKnown = it }
            val am = ctx.getSystemService(android.content.Context.ACTIVITY_SERVICE) as? android.app.ActivityManager ?: return false
            val info = android.app.ActivityManager.MemoryInfo()
            runCatching { am.getMemoryInfo(info) }
            return (!am.isLowRamDevice && info.totalMem >= 2_560L * 1024 * 1024).also { softVideoKnown = it }
        }

        /**
         * Notlösung, wenn der Decoder des Geräts hängt oder nur leere Bilder liefert: bis Full HD selbst dekodieren. Auf
         * Fernseher-Sticks erst, wenn auch ein Neustart der App nicht half (siehe [hardwareBlocked]): nicht ganz so flüssig, aber
         * mit Bild – und der hängende Decoder bleibt unberührt, der sonst die ganze Bildausgabe mitreißt.
         */
        internal fun emergencySoftwareSupported(cfg: VideoConfig): Boolean =
            softVideoSupported(cfg) || NativeVideo.supports(cfg.mime) && cfg.width.toLong() * cfg.height <= 1920L * 1088

        /** In dieser App-Sitzung den Decoder des Geräts nicht mehr anfassen (er hängt, und die App kann gerade nicht neu starten). */
        @Volatile var blockHardware = false

        /** Decoder des Geräts gesperrt: für diese Sitzung oder bis zum Neustart des Geräts. */
        fun hardwareBlocked(): Boolean = blockHardware || appContext?.let { de.ayutv.player.DecoderQuarantine.active(it) } == true

        /** Hängt gerade ein Decoder (auch der eines schon geschlossenen Players)? */
        val decoderHangs: Boolean get() = decoderReleases.hung

        /**
         * Auf Fernseher-Sticks nur, was dort kein Decoder im Gerät kann: H.264 mit 10 Bit und die alten Formate aus AVI
         * ([NativeVideo.preferred]), bis Full HD – in dieser Größe reicht die Rechenleistung meist.
         */
        internal fun softVideoSupported(cfg: VideoConfig): Boolean = NativeVideo.supports(cfg.mime) &&
            (softVideoAllowed || (cfg.h264HighProfile || NativeVideo.preferred(cfg.mime)) && cfg.width.toLong() * cfg.height <= 1920L * 1088)

        /** Im HDR-Testbild gewählte Ausgabe, wenn Anzeige und Grafik sie können; null = nach SDR umrechnen. */
        private fun chosenHdr(): HdrVariant? = hdrVariant?.takeIf { displayHdr10() && it in GlYuvRenderer.availableVariants }

        /** Kann das eingebaute Display HDR10 zeigen (Handy mit HDR-Bildschirm)? */
        @Suppress("DEPRECATION")
        fun displayHdr10(): Boolean = runCatching {
            val dm = appContext?.getSystemService(android.content.Context.DISPLAY_SERVICE) as? android.hardware.display.DisplayManager
            val types = dm?.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.hdrCapabilities?.supportedHdrTypes
            types?.contains(android.view.Display.HdrCapabilities.HDR_TYPE_HDR10) == true
        }.getOrDefault(false)
        /** Synchroner Decoder-Betrieb: so oft nachsehen, wenn gerade nichts zu tun war. */
        private const val SYNC_POLL_MS = 4L
        /** So lange darf ein Bild-Decoder nach dem ersten Schlüsselbild ohne Bild bleiben. */
        private const val SILENT_DECODER_MS = 6_000L
        /** Hardware-Decoder: so lange ohne erstes Bild nach dem ersten Schlüsselbild. */
        private const val HARDWARE_SILENT_MS = 4_000L
        /**
         * Schlüssel für [workingVariant]: Decoder, Bittiefe und 4K oder nicht – die Reihenfolge der Einrichtungen hängt
         * davon ab (siehe [variantsFor]), was bei 4K 10 Bit klappt, sagt nichts über 1080p 8 Bit.
         */
        internal fun variantKey(name: String, cfg: VideoConfig, live: Boolean): String =
            "$name/${if (cfg.bitDepth >= 10) (if (live) "10" else "10film") else "8"}/${if (cfg.width >= 3000 || cfg.height >= 2000) "4k" else "hd"}" +
                (if (cfg.dolbyVisionColors) "/dv" else "")

        /** Je Decoder und Art Bild ([variantKey]): welche Einrichtung zuletzt ein Bild brachte (siehe [VARIANT_TUNED] …). */
        private val workingVariant: MutableMap<String, Int> by lazy {
            java.util.concurrent.ConcurrentHashMap<String, Int>().also { map ->
                runCatching { decoderPrefs()?.all?.forEach { (k, v) -> if (k.startsWith("v:") && v is Int) map[k.removePrefix("v:")] = v } }
            }
        }
        /**
         * Arten Bild (Format, Bittiefe, 4K oder nicht, Live oder Film), an denen alle Decoder des Geräts scheiterten, mit
         * Zeitpunkt. Nach [HARDWARE_RETRY_MS] wird der Decoder des Geräts wieder versucht: Ein einziger Fehlschlag (etwa ein
         * 4K-Live-Strom mit Formatwechsel auf MediaTek) schickte früher bis zum nächsten Update alles in 4K – auch Filme, die
         * der Decoder des Geräts flüssig kann – in den viel langsameren Software-Decoder.
         */
        private val hardwareFailed: MutableMap<String, Long> by lazy {
            java.util.concurrent.ConcurrentHashMap<String, Long>().also { map ->
                runCatching {
                    decoderPrefs()?.getStringSet("failed_at", null)?.forEach { entry ->
                        val at = entry.substringAfterLast('@').toLongOrNull() ?: return@forEach
                        map[entry.substringBeforeLast('@')] = at
                    }
                }
            }
        }

        private fun hardwareFailedRecently(key: String): Boolean {
            val at = hardwareFailed[key] ?: return false
            if (System.currentTimeMillis() - at < HARDWARE_RETRY_MS) return true
            DnaLog.i(TAG, "Bild: Decoder des Geräts scheiterte hieran vor über ${HARDWARE_RETRY_MS / 3_600_000} h – neuer Versuch")
            return false
        }

        /**
         * Was je Gerät klappt, über App-Neustarts hinweg merken (sonst kostet der erste 4K-Sender nach jedem Start wieder
         * mehrere Fehlversuche). Mit der Versionsnummer im Namen: Eine neue App-Version probiert alles frisch.
         */
        private fun decoderPrefs(): android.content.SharedPreferences? = appContext?.let { ctx ->
            val version = runCatching {
                val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
                @Suppress("DEPRECATION")
                if (android.os.Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
            }.getOrDefault(0L)
            ctx.securePrefs("dna_decoders_$version")
        }

        /** Rechnet ein Decoder Halbbilder selbst um (siehe [InterlaceFlow])? Je Decoder und Art, für diese App-Sitzung. */
        private val convertsFields = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

        /** Welches Halbbild ist [data] (0 oben, 1 unten), null = Vollbild oder nicht erkennbar. */
        private fun fieldParity(cfg: VideoConfig, data: ByteArray): Int? {
            if (!cfg.interlaced || cfg.mime != Codec.H264.mime) return null
            val sps = cfg.h264Info ?: return null
            return runCatching { H264Sps.fieldParity(data, sps) }.getOrNull()
        }

        /** Gehört in diesem Bild das untere Halbbild zuerst gezeigt? null = nicht erkennbar. */
        private fun bottomFirst(cfg: VideoConfig, data: ByteArray): Boolean? = runCatching {
            when {
                !cfg.interlaced -> null
                cfg.mime == Codec.H264.mime -> cfg.h264Info?.let { H264Sps.bottomFirst(data, it, cfg.csd1) }
                cfg.mime == Codec.MPEG2_VIDEO.mime -> VideoConfig.mpeg2BottomFirst(data)
                else -> null
            }
        }.getOrNull()

        private fun rememberVariant(key: String, variant: Int) {
            if (workingVariant[key] == variant) return
            workingVariant[key] = variant
            runCatching { decoderPrefs()?.edit()?.putInt("v:$key", variant)?.apply() }
        }

        private fun rememberHardware(key: String, failed: Boolean) {
            val changed = if (failed) { hardwareFailed[key] = System.currentTimeMillis(); true } else hardwareFailed.remove(key) != null
            if (changed) runCatching {
                decoderPrefs()?.edit()?.putStringSet("failed_at", hardwareFailed.entries.mapTo(HashSet()) { "${it.key}@${it.value}" })?.apply()
            }
        }
        private val contests = ContestResults({ decoderPrefs()?.getStringSet("contests", null) }, { decoderPrefs()?.edit()?.putStringSet("contests", it)?.apply() })

        /** Nur für Tests. */
        internal fun forgetContests() = contests.clear()

        /** Schneller abgespielt zählt nicht: Da kommt auch ein guter Decoder nicht nach. */
        private const val CONTEST_SPEED = 1.1f
        /** Aus so vielen Bildern am Anfang ergibt sich, wie viele es je Sekunde sind. */
        private const val CONTEST_PICTURES = 16
        /** Live und Film getrennt: Live-Ströme wechseln mitten drin das Format (daran scheitern manche Decoder), Dateien nicht. */
        private fun softwareKey(cfg: VideoConfig, live: Boolean) =
            "${cfg.mime}/${cfg.bitDepth}/${if (cfg.width >= 3000) "4k" else "hd"}/${if (live) "live" else "film"}" + (if (cfg.dolbyVisionColors) "/dv" else "")
        /** Nach so langer Zeit wird ein gescheiterter Decoder des Geräts wieder versucht. */
        private const val HARDWARE_RETRY_MS = 12L * 3_600_000
        /** Höchstens so viele Vorlauf-Bilder vor dem Einstiegs-Schlüsselbild verwerfen (offene Bildgruppe: meist 2–3). */
        private const val MAX_LEADING_FRAMES = 8
        /** Bis so spät wird ein Bild noch gezeigt; danach nur, wenn seit dem letzten gezeigten [MIN_FRAME_GAP_NS] vergangen ist. */
        private const val LATE_US = 120_000L
        /** So lange (ms) ohne Bild aus dem Decoder gilt bei ruhiger Wiedergabe als Stocken (siehe outputGaps). */
        private const val OUTPUT_GAP_MS = 150L
        /** So weit (µs) darf die Uhr ihrem trägen Mittelwert gegen die echte Zeit vorauslaufen, bevor es als Sprung zählt. */
        private const val CLOCK_JUMP_US = 60_000L
        /** Träger Mittelwert für Uhrsprünge: zieht je Bild um 1/48 nach (~2 s bei 24 Bildern/s). */
        private const val CLOCK_BASE_STEPS = 48
        /** Eigener Software-Decoder: so viele fertige Bilder Vorrat (Full HD, je ~3 MB) gegen schwere Einzelbilder. */
        private const val SOFT_QUEUE_FRAMES = 6
        /** So viel dürfen fertige Bilder belegen, wenn der eigene Decoder zu langsam ist und vorarbeiten soll: 15 in Full HD, 34 in 720p. */
        private const val SOFT_AHEAD_BYTES = 48 * 1024 * 1024
        /** Zu späte Bilder werden in diesem Fenster gezählt (ab 3 eine Sparstufe mehr). */
        private const val HURRY_WINDOW_MS = 2_000L
        /** Nach einem Stufenwechsel so lange warten, bis er wirkt. */
        private const val HURRY_SETTLE_MS = 1_500L
        /** So lange ohne zu spätes Bild, bevor eine Stufe zurückgeschaltet wird (verdoppelt sich bei Hin und Her). */
        private const val HURRY_RELAX_MS = 20_000L
        private const val HURRY_RELAX_MAX_MS = 160_000L
        private const val MIN_FRAME_GAP_NS = 100_000_000L
        /** Kurz zurück: jedes Bild zeigen, höchstens eines je Bildwechsel des Fernsehers (kommen mehrere auf einmal, kein Zeitraffer). */
        private const val BRIEF_FRAME_GAP_NS = 14_000_000L
        /** Auf dem Weg zum Schlüsselbild: Mindestabstand der noch gezeigten späten Bilder (siehe showLate). */
        private const val LATE_SHOW_GAP_NS = 50_000_000L
        /** Solange die Uhr den Anlauf des Tons nur schätzt ([Clock.guesses]), wird so oft nachgesehen, ob ein Bild dran ist. */
        private const val GUESS_POLL_MS = 5L
        /** Länger wartet das zweite Halbbild nicht auf seine Zeit: Es gehört höchstens 20 ms hinter das erste. */
        private const val SECOND_WAIT_MAX_US = 100_000L
        /** Eigener Decoder kommt nicht nach: So oft wird trotzdem ein (spätes) Bild umgerechnet und gezeigt. */
        private const val SOFT_LATE_SHOW_MS = 250L
        /** Zu späte Bilder mit mehr Abstand gelten als neuer Schub (für [dropDetail]). */
        private const val LATE_BURST_GAP_NS = 1_000_000_000L
        /** Takt auf dem Bild-Thread (siehe [watchVideoThread]) … */
        private const val VIDEO_BEAT_MS = 100L
        /** … kommt er so viel später dran, stand der Thread. */
        private const val VIDEO_STALL_MS = 50L
        /** So weit hinter der Uhr: zum nächsten Schlüsselbild springen. */
        private const val CATCH_UP_US = 600_000L
        /** So lange (ns) ununterbrochen zu spät, dann hält der Ton zum Aufholen kurz an. */
        private const val LATE_SUSTAINED_NS = 1_000_000_000L
        /** Erst ab so wenig Rückstand (µs) gilt das Bild wieder als pünktlich und die Frist oben beginnt von vorn. */
        private const val ON_TIME_US = 60_000L
        /** Weiter zurück als das: kein Halt (ein so großer Rückstand ist ein Sprung), sondern wie bisher zum Schlüsselbild. */
        private const val CATCH_UP_HOLD_MAX_US = 2_500_000L
        /** Hängt das Bild nur ein Stück zurück: höchstens so oft deshalb den Ton anhalten. */
        private const val LINGER_HOLD_EVERY_NS = 60_000_000_000L
        /** Halt endet, sobald das Bild so viel Vorlauf hat (bis 0.80.5 schon 40 ms HINTER dem Ton: so weit blieb es dann zurück). */
        private const val HOLD_LEAD_US = 40_000L
        /** … oder so lange wieder pünktlich ist, ohne mehr zu schaffen. */
        private const val HOLD_LEAD_WAIT_NS = 100_000_000L
        /** Höchstens so viele Halte pro Minute (kommt das Bild dauerhaft nicht mit, hilft nur das Überspringen). */
        private const val CATCH_UP_HOLDS_PER_MINUTE = 3
        /** Gedrosselter Decoder: langsamer als das, mindestens so weit zurück (µs) und so viele Bilder im Vorrat. */
        private const val THROTTLED_SPEED = 1.25
        private const val THROTTLED_LATE_US = 40_000L
        private const val THROTTLED_MIN_QUEUE = 5
        /** Decoder, die in dieser App-Sitzung ohne Arbeitstakt zu langsam geliefert haben. */
        private val throttledDecoders = HashSet<String>()
        /** Messungen des Nachlaufs der Tonausgabe nach dem Anhalten (µs) je Art (PCM, Dolby …), in dieser App-Sitzung (AudioPause). */
        private val outputDrainUs = java.util.concurrent.ConcurrentHashMap<Int, List<Long>>()
        /** So viele Eingaben braucht ein Decoder, bevor er vorankommt ([OpeningFeed.learned]), je Decoder und Bildgröße. */
        private val openingNeeds = java.util.concurrent.ConcurrentHashMap<String, Int>()
        /** Halt nur, wenn der Decoder mindestens so schnell wie Echtzeit liefert (sonst Zeitlupe). */
        private const val CATCH_UP_MIN_SPEED = 0.97
        /** Bis zu diesem Rückstand (µs) hält der Ton auch bei knapp zu langsamem Decoder kurz an. */
        private const val SHORT_HOLD_MAX_US = 400_000L
        /** … aber nur, wenn der Decoder gemessen mindestens so schnell liefert (Fire TV gedrosselt: 93–96 %). */
        private const val SHORT_HOLD_MIN_SPEED = 0.9
        /** So lange (ns) dürfen ausgelassene Bilder ohne Bezug den Rückstand abbauen, bevor zum Schlüsselbild gesprungen wird. */
        private const val HURRY_BEFORE_SKIP_NS = 3_000_000_000L
        /**
         * Erste Messung des Decoders schon nach so vielen ms (danach alle 2 s). Ohne Messung kein Halt und kein Auslassen, nur
         * verworfene fertige Bilder – Rundgang 03.12. (0.61.50): Decoder 90 %, bis zur Messung nach 2 s 64 Bilder als „zu spät“
         * verworfen. Eine zu grobe erste Messung richtet die nächste.
         */
        private const val FIRST_SPEED_WINDOW_MS = 1_000L
        private const val SPEED_WINDOW_MS = 2_000L
        /** Sprung zum Schlüsselbild: so weit (µs) darf es nach der Uhr liegen (der Decoder braucht bis zum ersten Bild). */
        private const val SKIP_AHEAD_US = 300_000L
        /** Decoder frisch anlegen ([restartAtClock]): so viel länger als beim Sprung dauert es bis zum ersten Bild (µs). */
        private const val RESTART_AHEAD_US = 700_000L
        /** So lange (ns) fiel kein Bild mehr weg: Der Decoder kommt wieder nach. */
        private const val HURRY_END_NS = 1_000_000_000L
        /** Weniger Bilder im Vorrat: Der Strom kommt zu spät, nicht der Decoder. */
        private const val HURRY_MIN_QUEUE = 3
        /** So lange (ns) muss ausgelassen werden, bis der Decoder als gedrosselt gilt und einen höheren Arbeitstakt bekommt. */
        private const val THROTTLED_SKIPPING_NS = 1_000_000_000L
        /** Früher als das wird ein Bild zurückgehalten (sonst mit Zeitpunkt an die Bildfläche gegeben). */
        private const val HOLD_US = 80_000L
        /** Größer als das ist ein Zeitsprung (kein normales Vor- oder Nacheilen). */
        private const val JUMP_US = TimelineJump.JUMP_US
        /** Höchstens so viele Proben für den nächsten Versuch aufheben (siehe giveBack). */
        private const val MAX_GIVE_BACK = 400
        /** So viele Bilder einer anderen Spur, bevor von einer leeren Bildspur gewechselt wird. */
        private const val OTHER_VIDEO_SAMPLES = 50
        /** So lange wartet der Ton beim Start höchstens auf das erste Bild. */
        private const val VIDEO_START_WAIT_MS = 4_000L
        /** Ton-Bearbeitung: Abstand, ab dem ein PCM-Block als Sprung gilt (dann an seiner Zeit neu ansetzen). */
        private const val PROCESSOR_JUMP_US = 150_000L
        /** Tonausgabe stimmt nach einer Störung wieder: So wenig daneben fällt nicht auf, sonst wird der Ton neu angesetzt. */
        private const val SOUND_BACK_US = 40_000L
        /** So lange darf der Vorrat leer sein, bevor gepuffert wird (Ton: siehe [OutputReserve.ranDry]). */
        private const val UNDERRUN_GRACE_MS = OutputReserve.GRACE_MS
        /** So viele Stücke Ton kommen je Strom in die Mitschrift der Gerätetests ([LateSkip.notes]). */
        private const val NOTED = 60
        /** Und so viele Meldungen der Tonausgabe: Sie kommen alle 10 ms. */
        private const val NOTED_READS = 400
        /** Ausgeglichene Lücken beim Durchreichen: höchstens so oft ins Protokoll. */
        private const val TIMES_LOG_MS = 10_000L
        /** So lange muss das Durchreichen laufen, damit frühere Hänger vergessen sind. */
        private const val PASSTHROUGH_WORKS_MS = 60_000L
        /** Durchreichen: Ab so viel fehlendem Ton neu ansetzen (dekodierter Ton: siehe [AudioDrift]). */
        private const val PASSTHROUGH_GAP_US = 500_000L
        /** So lange wartet der Ton nach einer Lücke höchstens auf seine Stelle; mehr ist eine andere Zeitrechnung. */
        private const val JOIN_WAIT_MAX_US = 60_000_000L
        /** Ton nach einer Lücke dauernd hinter der Uhr: nach dieser Zeit wartet das Bild auf ihn, höchstens so lange bzw. so viel. */
        private const val BEHIND_MS = 3_000L
        private const val BEHIND_MAX_US = 10_000_000L
        private const val BEHIND_WAIT_MAX_MS = 12_000L
        /** Live: nach einem leeren Vorrat weiter ab so viel Vorrat. */
        private const val LIVE_REBUFFER_US = 1_500_000L
        /** Live ohne bekannte Hänger: Start ab so viel Vorrat (schnelles Umschalten). */
        private const val LIVE_FAST_START_US = 800_000L
        /** Live-Start nach Hängern: höchstens so viel Vorrat vor dem Start (Rest baut das Tempo auf). */
        private const val LIVE_START_MAX_US = 1_500_000L
        /** Ab dieser Datenrate des Bildes gilt ein Strom als 4K (Mbit/s). */
        private const val UHD_MBIT = 14.0
        /** 4K: Start- und Nachlade-Vorrat mindestens so groß. */
        private const val UHD_START_US = 2_500_000L
        private const val UHD_RESUME_US = 3_500_000L
        /** Live: unter so viel Vorrat (Stufe 0) langsamer weiter. */
        private const val LIVE_CATCH_UP_LOW_US = 700_000L
        private const val CATCH_UP_SLOW = 0.97f
        private const val MAX_STALL_LEVEL = 6
        /** Nach so langer Zeit ohne Hänger eine Stufe zurück. */
        private const val STALL_DECAY_MS = 10 * 60_000L
        /** So oft nahm eine Tonausgabe in dieser App-Sitzung ein anderes Tempo nur scheinbar an (siehe [SoundPace.ignored]). */
        @Volatile private var paceIgnored = 0
        /** Ab so vielen Malen gar nicht mehr versuchen: Das Gerät kann es nicht. */
        private const val PACE_IGNORED_MAX = 2

        /** Hänger je Sender (Adresse), für die ganze App-Sitzung. */
        private val stallMemory = object : LinkedHashMap<String, Int>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>?) = size > 300
        }
        /** Größer ist kein echtes Bild (kaputter Strom). */
        private const val MAX_INPUT_BYTES = 24 * 1024 * 1024
        /** Tonausgabe nimmt so lange nichts an bzw. spielt nicht: nächster Tonweg. */
        private const val OUTPUT_STALL_MS = 3_000L
        private const val PASSTHROUGH_STALL_MS = 8_000L
        /** Ton-Decoder ohne jede Ausgabe nach so vielen Paketen und so langer Zeit: nächster Tonweg. */
        private const val SILENT_AUDIO_INPUTS = 25
        private const val SILENT_AUDIO_MS = 3_000L
        /** So lange nach dem ersten Bild wartet das Bild höchstens auf den Ton, dann läuft es allein los. */
        private const val AUDIO_START_GRACE_MS = 2_500L
        /** So lange wartet das Bild höchstens auf einen Ton, der noch seinen Startvorrat sammelt. */
        private const val AUDIO_START_MAX_MS = 9_000L
        /** So lange wartet der Ton eines neuen Stroms höchstens, bis der vorige seine Tonausgabe abgegeben hat. */
        private const val PREVIOUS_AUDIO_WAIT_MS = 1_500L
        private const val PHASE_OPENING = "öffnet die Tonausgabe"
        private const val STUCK_LOG_MS = 6_000L

        /** Formate, bei denen der Decoder des Geräts in dieser Sitzung versagte oder nicht nachkam (dann gleich der eigene). */
        private val brokenDeviceDecoders: MutableSet<Codec> = java.util.concurrent.ConcurrentHashMap.newKeySet()

        private val ATTRIBUTES: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build()

        private val codecList by lazy { MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { !it.isEncoder } }

        private fun channelMask(channels: Int) = when (channels) {
            1 -> AudioFormat.CHANNEL_OUT_MONO
            2 -> AudioFormat.CHANNEL_OUT_STEREO
            3 -> AudioFormat.CHANNEL_OUT_STEREO or AudioFormat.CHANNEL_OUT_FRONT_CENTER
            4 -> AudioFormat.CHANNEL_OUT_QUAD
            5 -> AudioFormat.CHANNEL_OUT_QUAD or AudioFormat.CHANNEL_OUT_FRONT_CENTER
            6 -> AudioFormat.CHANNEL_OUT_5POINT1
            8 -> AudioFormat.CHANNEL_OUT_7POINT1_SURROUND
            else -> AudioFormat.CHANNEL_OUT_STEREO
        }

        /** Spielt die DNA Engine diesen Ton (Decoder des Geräts, eigener Decoder oder Durchreichen)? */
        fun playable(codec: Codec): Boolean =
            codec == Codec.PCM || hasDecoder(codec.mime) || NativeAudio.supports(codec) || passthroughEncoding(codec)?.let(::passthroughSupported) == true

        /** MPEG-Audio: Layer aus dem Rahmenkopf (1, 2, 3); sonst 3. */
        fun mpegLayer(codec: Codec, frame: ByteArray): Int =
            if (codec == Codec.MPEG_AUDIO && frame.size > 1 && (frame[0].toInt() and 0xFF) == 0xFF) (4 - ((frame[1].toInt() shr 1) and 3)).coerceIn(1, 3) else 3

        /** MIME für MediaCodec (MP2 hat einen eigenen Typ). */
        fun mimeFor(codec: Codec, layer: Int): String = when {
            codec != Codec.MPEG_AUDIO -> codec.mime
            layer == 1 -> "audio/mpeg-L1"
            layer == 2 -> "audio/mpeg-L2"
            else -> codec.mime
        }

        fun passthroughEncoding(codec: Codec): Int? = when (codec) {
            Codec.AC3 -> AudioFormat.ENCODING_AC3
            Codec.EAC3 -> AudioFormat.ENCODING_E_AC3
            Codec.DTS -> AudioFormat.ENCODING_DTS
            else -> null
        }

        /** Was der Receiver annimmt (mit Verfallszeit); erfährt vom [FrameRateMatcher][de.ayutv.player.FrameRateMatcher], wann HDMI umschaltet. */
        val receiver = ReceiverMemory()

        /** Die [last] letzten Meldungen der Engine (für den Fehlerbericht). */
        fun journal(last: Int = Int.MAX_VALUE): List<String> = DnaLog.journal(last)

        /** Tunneling ist in dieser App-Sitzung schon gescheitert: nicht wieder versuchen. */
        @Volatile var tunnelBroken = false

        /** Kann irgendein Bild-Decoder des Geräts für [mime] Tunneling? */
        fun supportsTunneling(mime: String): Boolean = codecList.any { info ->
            info.supportedTypes.any { it.equals(mime, true) } && runCatching {
                info.getCapabilitiesForType(mime).isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_TunneledPlayback)
            }.getOrDefault(false)
        }

        fun decoderSupportsTunneling(name: String, mime: String): Boolean = codecList.firstOrNull { it.name == name }?.let { info ->
            runCatching { info.getCapabilitiesForType(mime).isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_TunneledPlayback) }.getOrDefault(false)
        } ?: false

        /** Fernseher/Stick (Leanback): Dort stellt die App die Bildwechselrate selbst um (FrameRateMatcher). */
        // Erst merken, wenn der App-Kontext da ist: Früh abgefragt (vor dem ersten Player) blieb sonst „kein Fernseher“
        // bzw. „kein Software-Decoder“ für den ganzen Lauf stehen.
        @Volatile private var isTvKnown: Boolean? = null
        private val isTv: Boolean get() = emulatorCounts || isTvKnown ?: appContext?.let { ctx ->
            runCatching { ctx.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK) }.getOrDefault(false)
                .also { isTvKnown = it }
        } ?: false

        /**
         * Ton-Bild-Abgleich (µs): Beamer und Fernseher mit Bildverarbeitung zeigen das Bild verzögert, die Soundbar spielt
         * den Ton sofort. Positiv = Bild entsprechend früher ausgeben (wirkt wie „Ton später“), negativ = Bild später.
         * Gilt sofort, auch während der Wiedergabe; im Tunneling gleicht das Gerät selbst ab.
         */
        @Volatile var avSyncUs: Long = 0

        /** Im HDR-Testbild gewählte Ausgabe für HDR10 im eigenen Software-Decoder (null = nach SDR umrechnen). */
        @Volatile var hdrVariant: HdrVariant? = null

        /** App-Kontext (setzt die App): für die HDMI-Fähigkeiten vor Android 10. */
        @Volatile var appContext: android.content.Context? = null
            set(value) {
                field = value
                receiver.forget()
            }

        /**
         * Vor Android 10 (Fire OS 6/7) wie Media3: Auf Amazon-Geräten zählt die Einstellung „Surround-Sound“ (Dolby an den
         * Receiver), sonst die Formate, die der Fernseher bzw. Receiver über HDMI meldet.
         */
        private fun legacyPassthrough(encoding: Int): Boolean {
            val context = appContext ?: return false
            if (android.os.Build.MANUFACTURER.equals("Amazon", ignoreCase = true)) {
                val surround = runCatching { android.provider.Settings.Global.getInt(context.contentResolver, "external_surround_sound_enabled", 0) }.getOrDefault(0)
                if (surround == 1 && encoding in setOf(AudioFormat.ENCODING_AC3, AudioFormat.ENCODING_E_AC3)) return true
            }
            val plug = runCatching {
                context.registerReceiver(null, android.content.IntentFilter(android.media.AudioManager.ACTION_HDMI_AUDIO_PLUG))
            }.getOrNull() ?: return false
            if (plug.getIntExtra(android.media.AudioManager.EXTRA_AUDIO_PLUG_STATE, 0) != 1) return false
            return plug.getIntArrayExtra(android.media.AudioManager.EXTRA_ENCODINGS)?.contains(encoding) == true
        }

        @Suppress("DEPRECATION")
        fun passthroughSupported(encoding: Int): Boolean = receiver.supported(encoding, SystemClock.elapsedRealtime()) {
            if (android.os.Build.VERSION.SDK_INT < 29) legacyPassthrough(encoding) else runCatching {
                AudioTrack.isDirectPlaybackSupported(
                    AudioFormat.Builder().setEncoding(encoding).setSampleRate(48_000).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build(),
                    ATTRIBUTES,
                )
            }.getOrDefault(false)
        }

        /**
         * Bild-Decoder für eine Konfiguration, in Reihenfolge: Hardware, die das Format laut Gerät kann; Hardware ohne
         * passende Angabe (viele Geräte geben 4K oder 10 Bit falsch an und können es doch); dann Software des Geräts.
         * Scheitern alle, übernimmt der eigene Software-Decoder ([SoftVideo]).
         */
        fun decoderCandidates(config: VideoConfig): List<String> {
            val probe = MediaFormat.createVideoFormat(config.mime, config.width, config.height)
            val matching = codecList.filter { info -> info.supportedTypes.any { it.equals(config.mime, true) } }
            val supported = matching.filter { info ->
                runCatching {
                    val caps = info.getCapabilitiesForType(config.mime)
                    caps.isFormatSupported(probe) || caps.videoCapabilities?.isSizeSupported(config.width, config.height) == true
                }.getOrDefault(false)
            }
            val hardware = supported.filter(::isHardware)
            val hardwareUnlisted = matching.filter { isHardware(it) && it !in supported }
            val software = supported.filter { !isHardware(it) } + matching.filter { !isHardware(it) && it !in supported }

            // Wie Media3/VLC: Hardware zuerst. Software-Decoder des Geräts nur, wenn sie das Profil können – die
            // Android-eigenen HEVC-Decoder (c2.android, OMX.google) können kein 10 Bit (Main10) und nehmen solche Ströme an,
            // ohne je ein Bild zu liefern; dafür gibt es den eigenen Software-Decoder (FFmpeg) danach.
            if (config.h264HighProfile) {
                // Ohne passendes Profil nehmen die Decoder den Strom an und liefern nie ein Bild (oder nur Blöcke).
                val wanted = setOf(MediaCodecInfo.CodecProfileLevel.AVCProfileHigh444) + when {
                    config.chroma > 2 -> emptySet()
                    config.chroma == 2 -> setOf(MediaCodecInfo.CodecProfileLevel.AVCProfileHigh422)
                    else -> setOf(MediaCodecInfo.CodecProfileLevel.AVCProfileHigh422, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh10)
                }
                return (hardware + hardwareUnlisted + software).filter { info ->
                    runCatching { info.getCapabilitiesForType(config.mime).profileLevels.any { it.profile in wanted } }.getOrDefault(false)
                }.map { it.name }.distinct()
            }
            val tenBit = config.mime == Codec.HEVC.mime && config.bitDepth >= 10
            fun canMain10(info: MediaCodecInfo): Boolean = runCatching {
                val levels = info.getCapabilitiesForType(config.mime).profileLevels
                levels.isEmpty() || levels.any {
                    it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 ||
                        it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 ||
                        it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus
                }
            }.getOrDefault(true)
            val ordered = (hardware + hardwareUnlisted).let { hw -> if (tenBit) hw.sortedBy { if (canMain10(it)) 0 else 1 } else hw } +
                software.filter { !tenBit || canMain10(it) || emulatorCounts }
            // Zweitnamen desselben Decoders (OMX.MTK… = c2.mtk… auf Android 10+) nur einmal: sonst scheitert er doppelt.
            return ordered.distinctBy { if (android.os.Build.VERSION.SDK_INT >= 29) it.canonicalName else it.name }.map { it.name }
        }

        /** Dolby-Vision-Decoder des Geräts für [profile] (Hardware zuerst); leer, wenn keiner. */
        fun dolbyVisionDecoders(profile: Int): List<String> {
            val wanted = DolbyVision.codecProfile(profile)
            return codecList.filter { info -> info.supportedTypes.any { it.equals(DolbyVision.MIME, true) } }
                .filter { info ->
                    runCatching {
                        val levels = info.getCapabilitiesForType(DolbyVision.MIME).profileLevels
                        wanted == 0 || levels.isEmpty() || levels.any { it.profile == wanted }
                    }.getOrDefault(false)
                }
                .sortedBy { if (isHardware(it)) 0 else 1 }
                .map { it.name }
        }

        /** Ton-Decoder: Hardware bevorzugt, notfalls einer ohne passende Angaben (die sind dort oft unvollständig). */
        fun decoderName(mime: String, format: MediaFormat): String? {
            val candidates = codecList.filter { info -> info.supportedTypes.any { it.equals(mime, true) } }
            val supported = candidates.filter { runCatching { it.getCapabilitiesForType(mime).isFormatSupported(format.withoutCsd()) }.getOrDefault(false) }
            return (supported.ifEmpty { candidates }).sortedBy { if (isHardware(it)) 0 else 1 }.firstOrNull()?.name
        }

        private fun MediaFormat.withoutCsd(): MediaFormat = MediaFormat().also { copy ->
            listOf(MediaFormat.KEY_MIME, MediaFormat.KEY_WIDTH, MediaFormat.KEY_HEIGHT, MediaFormat.KEY_SAMPLE_RATE, MediaFormat.KEY_CHANNEL_COUNT).forEach { key ->
                if (containsKey(key)) when (key) {
                    MediaFormat.KEY_MIME -> copy.setString(key, getString(key))
                    else -> copy.setInteger(key, getInteger(key))
                }
            }
        }

        fun isHardwareName(name: String): Boolean = emulatorCounts ||
            codecList.firstOrNull { it.name == name }?.let(::isHardware) ?: !(name.startsWith("OMX.google.") || name.startsWith("c2.android."))

        private fun isHardware(info: MediaCodecInfo): Boolean =
            if (android.os.Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated else !info.name.startsWith("OMX.google.") && !info.name.startsWith("c2.android.")

        fun hasDecoder(mime: String): Boolean = codecList.any { it.supportedTypes.any { t -> t.equals(mime, true) } }

        /**
         * H.264: Bild, auf das sich kein anderes bezieht (alle Slices mit nal_ref_idc 0, etwa B-Bilder bei IBBP) – lässt
         * sich auslassen, ohne dass folgende Bilder Fehler bekommen.
         */
        /** NAL-Typ des ersten Bild-NALs (HEVC), -1 wenn keiner. */
        fun firstVclType(data: ByteArray): Int {
            var i = 0
            while (i + 3 < data.size) {
                if (data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() == 1) {
                    val type = (data[i + 3].toInt() shr 1) and 0x3F
                    if (type <= 31) return type
                    i += 3
                } else i++
            }
            return -1
        }

        fun sameLanguage(a: String?, b: String?): Boolean {
            if (a == null || b == null) return false
            fun norm(s: String) = when (val l = s.lowercase().take(3)) { "deu", "ger" -> "de"; "eng" -> "en"; "tur" -> "tr"; "fra", "fre" -> "fr"; else -> l.take(2) }
            return norm(a) == norm(b)
        }
    }
}

private fun Any.wait(ms: Long) = (this as Object).wait(ms)
private fun Any.notifyAll() = (this as Object).notifyAll()

/**
 * Tonausgabe fürs Durchreichen (Dolby an Soundbar/Receiver) zwischen zwei Sendern aufheben: Schließen und neu Öffnen
 * lässt HDMI zweimal umschalten (Dolby → normal → Dolby). Soundbar und Fernseher brauchen dafür jedes Mal Sekunden –
 * nach dem Umschalten blieb der Ton oft stumm, bei schnellem Umschalten hing sogar der Fernseher kurz. Hat der nächste
 * Sender dieselbe Art Ton, übernimmt er die offene Tonausgabe; sonst (oder nach [KEEP_MS]) wird sie geschlossen.
 */
private object ParkedOutput {
    private const val KEEP_MS = 4_000L
    private var track: android.media.AudioTrack? = null
    private var key: String? = null

    @Synchronized fun park(t: android.media.AudioTrack, k: String) {
        runCatching { t.pause(); t.flush() }.onFailure {
            runCatching { t.release() }
            return
        }
        releaseLocked()
        track = t
        key = k
        kotlin.concurrent.thread(name = "dna-audio-park", isDaemon = true) {
            Thread.sleep(KEEP_MS)
            synchronized(this) { if (track === t) releaseLocked() }
        }
    }

    /** Die aufgehobene Tonausgabe, wenn sie zu [k] passt; eine unpassende wird geschlossen. */
    @Synchronized fun take(k: String): android.media.AudioTrack? {
        val t = track ?: return null
        track = null
        if (key == k && t.state == android.media.AudioTrack.STATE_INITIALIZED) return t
        runCatching { t.release() }
        return null
    }

    /** Vor einer anderen Tonausgabe (PCM): die aufgehobene schließen, damit HDMI frei ist. */
    @Synchronized fun discard() = releaseLocked()

    private fun releaseLocked() {
        track?.let { runCatching { it.release() } }
        track = null
        key = null
    }
}
