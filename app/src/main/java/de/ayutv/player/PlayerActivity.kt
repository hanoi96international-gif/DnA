@file:OptIn(UnstableApi::class)

package de.ayutv.player

import de.ayutv.data.security.sealedLines
import de.ayutv.data.security.readSealed
import de.ayutv.data.security.writeSealed
import de.ayutv.data.security.securePrefs
import de.ayutv.data.parse.headline
import de.ayutv.data.parse.sportHeadline
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.Build
import android.content.pm.PackageManager
import de.ayutv.Log
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope as pageScope
import de.ayutv.guarded
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import de.ayutv.AyuApp
import de.ayutv.data.AppSettings
import de.ayutv.data.AspectMode
import de.ayutv.data.AudioMode
import de.ayutv.data.PlayerMemory
import de.ayutv.data.SubtitleBackground
import de.ayutv.data.SubtitleColor
import de.ayutv.ui.keepWindowPrivate
import de.ayutv.data.SubtitlePosition
import de.ayutv.data.AudioOutput
import de.ayutv.data.BufferProfile
import de.ayutv.data.Languages
import de.ayutv.data.attempt
import de.ayutv.data.record.Recording
import de.ayutv.data.LiveFormat
import de.ayutv.data.parse.Episodes
import de.ayutv.hideSystemBars
import de.ayutv.ui.components.FitToScreen
import de.ayutv.ui.components.hasTouchscreen
import de.ayutv.data.repo.ContentRepository
import de.ayutv.data.db.ChannelEntity
import de.ayutv.data.db.HistoryEntity
import de.ayutv.data.db.HistoryKind
import de.ayutv.data.db.ProgrammeEntity
import de.ayutv.data.repo.SubtitleRepository
import de.ayutv.data.repo.Translators
import de.ayutv.data.parse.Srt
import de.ayutv.data.parse.SrtCue
import de.ayutv.ui.theme.AyuTheme
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.isActive
import de.ayutv.data.parse.pairing
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.yield
import java.io.File
import java.util.Locale
import kotlin.math.abs

enum class Overlay { NONE, INFO, CHANNELS, CONTROLS, TRACKS }

class PlayerActivity : ComponentActivity() {

    private val container by lazy { (application as AyuApp).container }
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var frameRateMatcher: FrameRateMatcher
    private lateinit var settings: AppSettings
    private var headers: HeaderProvider? = null
    /** Beim Laden mitgelesene eingebettete Untertitel (für Übersetzung mit Vorlauf). */
    private var embedded: EmbeddedSubtitles? = null
    private var asyncDecodingActive = false
    /** Zähler des zuletzt beendeten Video-Decoders (für den Fehlerbericht). */
    private var lastVideoCounters: String? = null
    /** Nach einem Decoder-Fehler schon einmal mit schnellem Dekodieren versucht (nur einmal pro Player-Sitzung). */
    private var triedAsyncAfterDecoderError = false
    private var forcePcmActive = false
    private val rebufferTimes = ArrayDeque<Long>()
    private var bufferAdviceShown = false
    private var lastAudioHintFor: String? = null

    // Zustand, den die Compose-Oberfläche liest
    /**
     * DNA Player auf der eigenen DNA Engine ([de.ayutv.player.dna.engine.DnaEnginePlayer]) hinter der gemeinsamen
     * Media3-Schnittstelle (Bildfläche, Steuerung, Spuren, Untertitel-Anzeige).
     */
    var player by mutableStateOf<Player?>(null); private set
    private val dna: de.ayutv.player.dna.engine.DnaEnginePlayer? get() = player as? de.ayutv.player.dna.engine.DnaEnginePlayer

    /** Handy (Touch, kein Fernseher): eigene Steuerung der Bildwiederholrate. */
    val isPhoneDevice: Boolean by lazy { de.ayutv.data.DeviceInfo.isPhone(this) }

    /** DNA Engine, Live: Zeitversatz-Speicher auf dem Gerät (Aufzeichnung beim Anbieter, Engine liest über 127.0.0.1). */
    private var dnaTimeshift: de.ayutv.player.dna.engine.LiveTimeshift? = null
    /**
     * Zeitversatz „erst beim Anhalten“: Adresse und Abruf des laufenden Senders (direkt vom Anbieter), solange er läuft. Mit
     * der Pause übernimmt die Aufzeichnung (siehe [dnaStartShiftOnPause]), zurück bei Live liest die Engine wieder direkt.
     */
    private var dnaPendingShift: Pair<String, okhttp3.OkHttpClient>? = null
    /** Empfangszeit (elapsedRealtime) der Stelle, ab der die DNA Engine zuletzt im Zeitversatz-Speicher liest. */
    private var dnaShiftOpenedAt = 0L
    /** Spulen im Zwischenspeicher: Ziel der schnell gedrückten Sprünge, solange sie noch gesammelt werden. */
    private var pendingShift: Long? = null
    private var shiftJob: Job? = null
    private var lastShiftAt = 0L
    /** Eine Taste zum Spulen oder Umschalten wird gerade gehalten (sie wiederholt sich), zuletzt gesehen um [heldSeenAt]. */
    private var keyHeld = false
    private var heldSeenAt = 0L
    /** Kam das Loslassen nicht an (Fenster gewechselt), gilt sie nach einer Weile ohne Wiederholung als losgelassen. */
    private val holding: Boolean get() = keyHeld && SystemClock.elapsedRealtime() - heldSeenAt < HOLD_LOST_MS

    /** Kennung des gerade gewählten Streams (Film/Folge oder Sender). */
    private fun streamKey(): String? = vod?.key ?: playing?.key

    /** Gespieltes Bildformat, mit beiden Engines (die DNA Engine meldet ihre Spuren über die Spurliste). */
    private val Player.videoFormat: Format? get() = selectedFormat(C.TRACK_TYPE_VIDEO)

    /** Gespieltes Tonformat, mit beiden Engines. */
    private val Player.audioFormat: Format? get() = selectedFormat(C.TRACK_TYPE_AUDIO)

    private fun Player.selectedFormat(type: Int): Format? = currentTracks.groups.firstOrNull { it.type == type && it.isSelected }
        ?.let { g -> (0 until g.length).firstOrNull(g::isTrackSelected)?.let(g::getTrackFormat) }

    /** Gezeigte Bilder der DNA Engine (Bildrate, Ruckel-Erkennung). */
    private val Player.renderedFrames: Long? get() = (this as? de.ayutv.player.dna.engine.DnaEnginePlayer)?.renderedFrames?.toLong()
    var isLive by mutableStateOf(true); private set
    var overlay by mutableStateOf(Overlay.NONE); private set
    var overlayToken by mutableIntStateOf(0); private set
    var channels by mutableStateOf<List<ChannelEntity>>(emptyList()); private set
    /** Überschrift der Senderliste: Gruppe, Favoriten oder alle Sender. */
    var listTitle by mutableStateOf(""); private set
    var current by mutableStateOf<ChannelEntity?>(null); private set
    var nowNext by mutableStateOf<List<ProgrammeEntity>>(emptyList()); private set
    /** Laufende Sendung je Kennung; mit null eingetragen = gelesen, aber gerade nichts im TV-Guide. */
    var nowPlayingMap by mutableStateOf<Map<String, ProgrammeEntity?>>(emptyMap()); private set
    var numberInput by mutableStateOf(""); private set
    var message by mutableStateOf<String?>(null); private set
    var buffering by mutableStateOf(true); private set
    /** Angehalten, und das Bild dieser Stelle steht schon: Der Ton läuft erst beim Weiterschauen los, geladen ist aber alles. */
    var pausedPicture by mutableStateOf(false); private set
    /** Endgültiger Fehler: Bild schwarz statt des letzten Bildes vom vorigen Sender. */
    var fatalError by mutableStateOf(false); private set
    var showTech by mutableStateOf(false); private set

    /** Technik-Zeile (Puffer, Datenrate, Decoder) ein-/ausblenden – auf dem Handy über das Menü (keine Info-Taste). */
    fun toggleTech() {
        showTech = !showTech
        closeOverlay()
        showOverlay(if (vod != null && !isLive) Overlay.CONTROLS else Overlay.INFO)
    }
    /** Gepufferte Sekunden (nur aktualisiert, solange die Stream-Info sichtbar ist). */
    var bufferedMs by mutableLongStateOf(0L); private set
    /** Abbrüche der Verbindung zum Anbieter beim laufenden Sender, für die Technik-Anzeige. */
    var dropInfo by mutableStateOf(""); private set
    /** Senderangaben im Strom (DVB-SDT/EIT): Programmname, laufende und nächste Sendung – für Infoleiste, Stream-Info und Bericht. */
    var streamService by mutableStateOf<de.ayutv.player.dna.engine.StreamService?>(null); private set
    var streamNow by mutableStateOf<de.ayutv.player.dna.engine.StreamEvent?>(null); private set
    var streamNext by mutableStateOf<de.ayutv.player.dna.engine.StreamEvent?>(null); private set
    /** Abgleich TV-Guide ↔ Strom: einmal je Sendung ([guideCheckedTitle]); Ergebnis für den Bericht. */
    private var guideCheckJob: Job? = null
    private var guideCheckedTitle: String? = null
    private var guideCheckNote = ""
    private var seenDrops = 0
    private var dropWarnedAt = 0L
    /** Live: Wiedergabe läuft gerade minimal langsamer, um wieder Vorrat aufzubauen. */
    var cushionActive by mutableStateOf(false); private set
    var stats by mutableStateOf(StreamStats()); private set
    var vodTitle by mutableStateOf(""); private set
    var positionMs by mutableLongStateOf(0L); private set
    var durationMs by mutableLongStateOf(0L); private set
    var isFavorite by mutableStateOf(false); private set
    var tracks by mutableStateOf(Tracks.EMPTY); private set
    var textDisabled by mutableStateOf(false); private set
    var subtitleScale by mutableFloatStateOf(1f); private set
    private var subtitleStatusState by mutableStateOf<String?>(null)
    var subtitleStatus: String?
        get() = subtitleStatusState
        set(value) {
            subtitleStatusState = value
            if (value != null) {
                statusHistory += value
                subLog(value)
            }
        }
    /** Wiedergabefehler dieser Sitzung (Neustarts des Players), für Diagnose und Tests. */
    var playerErrors = 0; private set
    /** Statusmeldungen dieser Sitzung, die letzten [STATUS_HISTORY_MAX] (für Diagnose und Tests). */
    val statusHistory: MutableList<String> = object : ArrayList<String>() {
        // Begrenzt: Ein wackliger Sender trägt bei jeder Neuverbindung ein – über Stunden wuchs die Liste sonst ohne Ende.
        override fun add(element: String): Boolean {
            if (size >= STATUS_HISTORY_MAX) removeAt(0)
            return super.add(element)
        }
    }
    val onlineSubtitlesAvailable: Boolean get() = !isLive && ::settings.isInitialized && settings.onlineSubtitlesEnabled

    private var vod: VodRequest? = null
    /** Zuletzt gesehener anderer Sender: ◀ springt dorthin zurück (wie die Zurück-Taste am Fernseher). */
    var previousChannel by mutableStateOf<ChannelEntity?>(null); private set
    /** Sender, den der Player gerade wirklich spielt ([current] zeigt beim schnellen Zappen schon das Ziel). */
    private var playing: ChannelEntity? = null
    private var retries = 0
    /** Langsame Wiederholungen nach einem Ausfall des Senders (siehe [SLOW_RETRY_SECONDS]). */
    private var slowRetries = 0
    private var triedHls = false
    private var zapStartedAt = 0L
    private var everReady = false
    /** Dieser Stream hat schon einmal nachgeladen: erst dann greift das Puffer-Polster. */
    private var rebufferedThisStream = false
    private var fpsSample: Pair<Long, Long>? = null
    private val liveEndings = ArrayDeque<Long>()
    /** Bis hierhin gelten Fehler als Folge des HDMI-Moduswechsels (Bildwiederholrate), nicht des Streams. */
    private var displaySwitchGraceUntil = 0L
    private var displaySwitchErrors = 0
    private var resumeAfterSwitch = false
    private var progressJob: Job? = null
    private var numberJob: Job? = null
    private var watchdogJob: Job? = null
    private var infoJob: Job? = null
    private var zapJob: Job? = null
    private var groupJob: Job? = null
    private var lastZapAt = 0L
    private var zapTarget: ChannelEntity? = null
    /** ▲ ▼ gedrückt, bevor die Senderliste geladen war: so viele Schritte folgen, sobald sie da ist. */
    private var waitingZap = 0
    private var seekJob: Job? = null
    private var pendingSeekMs = C.TIME_UNSET
    private var lastAudioErrorAt = 0L
    /** Zählt jeden neuen Stream (Sender, Neuverbindung, neuer Player): Der Watchdog fängt dann von vorn an. */
    private var streamGeneration = 0
    /** Nachgeladene/übersetzte Untertitel nach Sprache. Alle hängen gleichzeitig am Film, Umschalten ist sofort. */
    private val subtitleFiles = LinkedHashMap<String, File>()
    private var autoSubtitleTried = false
    private var subtitleJob: Job? = null
    private var fileTranslationJob: Job? = null
    private val cueTranslations = HashMap<String, String>()
    private var cueJob: Job? = null

    /** Live-Übersetzung eingebetteter Untertitel: Zielsprache, oder null wenn aus. */
    var liveTranslateTarget by mutableStateOf<String?>(null); private set
    /** Geladene (oder gerade übersetzte) Untertitel, die DnA-TV selbst einblendet: Sprache, oder null. */
    var externalLanguage by mutableStateOf<String?>(null); private set
    /** Sprachen mit gespeicherten Untertiteln zu diesem Film (für das Menü). */
    var loadedLanguages by mutableStateOf<List<String>>(emptyList()); private set
    /** Von Hand eingestellte Verschiebung der geladenen Untertitel (zusätzlich zur automatischen). */
    var subtitleDelayMs by mutableLongStateOf(0L); private set
    /** Automatisch erkannte Lage der geladenen Untertitel (an eingebetteten Untertiteln ausgerichtet). */
    var subtitleTiming by mutableStateOf(SubtitleTiming()); private set
    var subtitleAutoSynced by mutableStateOf(false); private set
    /** Untertitel kommen nicht vom Player, sondern aus DnA-TV (Übersetzung oder geladene Datei). */
    val ownSubtitles: Boolean get() = liveTranslateTarget != null || externalLanguage != null
    /** Live-Übersetzung von Bild-Untertiteln: Die aktuelle Zeile ist noch nicht übersetzt, das Original bleibt sichtbar. */
    var originalVisible by mutableStateOf(false); private set
    private var externalCues: List<TimedCue> = emptyList()
    private var externalTexts: java.util.concurrent.atomic.AtomicReferenceArray<String>? = null
    private var externalJob: Job? = null
    /** Startzeiten eingebetteter Untertitel (Filmzeit): Taktgeber für die automatische Ausrichtung. */
    private val referenceStarts = ArrayList<Long>()
    private var referenceShowing = false
    private var ignoreReferenceUntil = 0L
    private var syncJob: Job? = null
    /** Mitgehörter Ton (nur Filme): zeigt, wann gesprochen wird, wenn der Film keine eigenen Untertitel hat. */
    private val heardSpeech = SpeechActivity()
    /** Ton, den die App nebenbei selbst dekodiert (wenn er als Dolby/DTS an die Soundbar geht), 20–30 s voraus. */
    private val aheadSpeech = SpeechActivity(detector = SpeechNet::create)
    private val audioAhead = AudioAhead(aheadSpeech)
    /** Nachtmodus / Dialoge verstärken, im Ton des Players. */
    private val enhance = AudioEnhance()
    var audioMode by mutableStateOf(AudioMode.NORMAL); private set
    /** Untertitel-Aussehen aus den Einstellungen. */
    var subtitleLook by mutableStateOf(SubtitleLook()); private set
    /** Gemerkte Spuren dieses Senders/dieser Serie schon angewendet. */
    private var memoryApplied = false
    /** Schlaf-Timer: Ende (Uhrzeit, ms) oder 0 = aus. */
    var sleepAt by mutableLongStateOf(0L); private set
    private var sleepJob: Job? = null
    private var heardSpeechKey: String? = null
    /** Wie viele Sekunden Ton schon mitgehört wurden (für den Gerätetest). */
    val speechHeardSeconds: Int get() = heardSpeech.seconds()
    private var speechJob: Job? = null
    /** Woran die geladenen Untertitel zuletzt ausgerichtet wurden: am gesprochenen Ton (sonst eingebettete Untertitel). */
    var syncedBySpeech by mutableStateOf(false); private set
    private var syncedByReference = false
    /** Zeile für Zeile an den eingebetteten Untertiteln ausgerichtet (null = noch nicht oder nicht möglich). */
    private var elasticTiming: ElasticTiming? = null
    /** So viele Zeilen der geladenen Untertitel sind sicher Einblendungen der Spur des Films zugeordnet (für den Gerätetest). */
    val alignedLines: Int get() = elasticTiming?.size ?: 0
    /** Geladene Datei automatisch gegen die Übersetzung der Spur tauschen, wenn sie zu schlecht passt. */
    private var autoSwitch = false
    private var autoSwitchNext = false
    private var sourceDecided = false
    /** Wie gut die geladene Datei zur Spur des Films passt, in Prozent (null = noch nicht gemessen). */
    var matchPercent by mutableStateOf<Int?>(null); private set
    private var elasticJob: Job? = null
    private var sparseJob: Job? = null
    /** Lage aus den wenigen Einblendungen für fremdsprachige Stellen ([SparseAlign]), null = (noch) keine. Je Datei nur einmal. */
    private var sparseTiming: SubtitleTiming? = null
    /** Sprachen, für die schon weitere Dateien verglichen wurden (je Film einmal, das kostet Downloads). */
    private val comparedLanguages = HashSet<String>()
    private var pcmForSpeechTried = false
    /** Länge und Bildrate des laufenden Films: helfen bei der Wahl der Untertitel-Datei. */
    private fun filmInfo() = SubtitleRepository.FilmInfo(
        durationMs = player?.duration?.takeIf { it != C.TIME_UNSET && it > 0 } ?: 0L,
        frameRate = stats.frameRate.takeIf { it > 1f },
    )
    /** Die geladenen Untertitel passen nachweislich zur Datei (OpenSubtitles-Hash): nichts umstellen. */
    private var externalExact = false
    /** Lage stützt sich auf einen Datei-Hash (eigene Datei oder Zeitvorlage), und der Ton hat sie noch nicht bestätigt. */
    private val hashUnproven: Boolean get() = !hashProven && !manualSync && (externalExact || syncedByReference && hasHashReference)
    private var hashProven = false
    private var hashCheck = SpeechRecheck.HashCheck()
    private var hashNextCheckMs = 0L
    /**
     * Zeitvorlage: Startzeiten einer Untertitel-Datei in anderer Sprache, die per Datei-Hash genau zu diesem Film gehört
     * ([SubtitleRepository.timingReference]) – Taktgeber wie eine eingebettete Spur. Dazu der Film, für den sie gilt.
     */
    private var hashReference: List<Long> = emptyList()
    private var hashReferenceKey: String? = null
    private var hashReferenceJob: Job? = null
    private val hasHashReference: Boolean get() = hashReference.isNotEmpty() && hashReferenceKey == vod?.key
    /** Taktgeber für geladene Untertitel: die Zeitvorlage, sonst die Einblendungen der eingebetteten Spur. */
    private fun timingReferences(): List<Long> =
        if (hasHashReference) hashReference else embedded?.referenceStarts().orEmpty().let { if (isSideTrack(it.size, externalCues.size)) emptyList() else it }

    /**
     * Die Spur des Films hat im ganzen Film nur [starts] Einblendungen, die geladene Datei ein Vielfaches davon ([lines]): Sie zeigt nur
     * Schilder oder Liedtexte. Als Takt taugt sie nicht (eine richtige Datei gälte als falsch) und zum Übersetzen auch nicht.
     */
    private fun isSideTrack(starts: Int, lines: Int): Boolean = starts * 3 < lines && embedded?.knowsWholeFilm() == true
    private val referenceName: String get() = if (hasHashReference) "an einer zeitgenauen Datei zum Film" else "an der Spur des Films"
    /** Was die Ausrichtung am Ton gerade tut, in Worten (steht im Untertitel-Menü). */
    var speechSyncInfo by mutableStateOf<String?>(null); private set
    /** Abbrüche der Verbindung zum Anbieter beim laufenden Sender (DNA Engine und Zeitversatz-Aufzeichnung melden sie). */
    private val liveDrops = ConnectionDrops()
    /** Live: Das Bild kommt aus dem Zwischenspeicher (angehalten oder zeitversetzt). */
    var timeshifted by mutableStateOf(false); private set
    /** So weit liegt das Bild hinter dem Live-Bild (ms). */
    var behindLiveMs by mutableLongStateOf(0L); private set
    /** So weit lässt sich gerade zurückspulen (ms). */
    var rewindableMs by mutableLongStateOf(0L); private set
    /** Sendezeit (im Zwischenspeicher) am Anfang des laufenden zeitversetzten Abschnitts. */
    private var timeshiftErrors = 0
    /** Serien: nächste Folge in der letzten Minute ([EpisodeExtras]). */
    private val episodes = EpisodeExtras(object : EpisodeExtras.Host {
        override val player get() = this@PlayerActivity.player
        override val vod get() = this@PlayerActivity.vod
        override val positionMs get() = this@PlayerActivity.positionMs
        override val durationMs get() = this@PlayerActivity.durationMs
        override val scope get() = lifecycleScope
        override val container get() = this@PlayerActivity.container
        override val autoNextEpisode get() = settings.autoNextEpisode
        override fun closeOverlay() = this@PlayerActivity.closeOverlay()
        override fun startEpisode(next: ContentRepository.NextEpisode) {
            saveProgress()
            finishFor(vodIntent(
                this@PlayerActivity,
                VodRequest(
                    key = Episodes.key(next.series.key, next.episode.id),
                    kind = HistoryKind.EPISODE,
                    title = Episodes.title(next.series.name, next.episode),
                    subtitle = next.episode.title,
                    image = next.episode.image ?: next.series.cover,
                    url = next.url,
                ),
            ))
        }
    })
    val nextEpisode get() = episodes.nextEpisode
    val nextCardVisible get() = episodes.nextCardVisible
    val nextCountdown get() = episodes.nextCountdown
    fun playNextEpisode() = episodes.playNext()
    private var liveSourceLanguage: String? = null
    /** Übersetzung eingebetteter Untertitel mit Vorlauf: Quellspur, Ergebnisse je Einblendung (Startzeit). */
    private var aheadFormat: Format? = null
    private val aheadTranslations = HashMap<Long, String>()
    /** Beginn der Zeilen, die schon vor diesem Schauen übersetzt waren (früher geschaut, nachts vorbereitet). */
    @Volatile private var storedAhead: Set<Long> = emptySet()
    private var aheadJob: Job? = null
    /** Kurzer Vorlauf vor der Übersetzung: Anteil (0–1), solange der Film dafür angehalten ist, sonst null. */
    var prerollProgress by mutableStateOf<Float?>(null); private set
    private var prerollJob: Job? = null
    /** Der Film lief vor dem Vorlauf (dann danach weiter abspielen). */
    private var prerollResume = false
    var translatedCue by mutableStateOf<String?>(null); private set
    var languagePicker by mutableStateOf(false); private set
    /** Auswahl „Programm zuordnen“ (TV-Guide von Hand) für den laufenden Sender. */
    var epgPicker by mutableStateOf(false); private set
    var epgChoices by mutableStateOf<List<de.ayutv.data.repo.PlaylistRepository.GuideChannel>>(emptyList()); private set
    /** Von Hand gewählte Zuordnung des laufenden Senders, oder null. */
    var epgOverride by mutableStateOf<String?>(null); private set
    val preferredSubtitleLanguage: String get() = if (::settings.isInitialized) settings.subtitleLanguage else "en"
    val translationAvailable: Boolean get() = ::settings.isInitialized && settings.translationEnabled

    /** Siehe [de.ayutv.ui.UiPerformance.describesTask]. */
    override fun setTaskDescription(description: android.app.ActivityManager.TaskDescription?) {
        if (de.ayutv.ui.UiPerformance.describesTask(this)) super.setTaskDescription(description)
    }

    /** Scheitert eine Aufgabe des Players (Verlauf schreiben, Untertitel laden …), läuft das Bild weiter. */
    private val lifecycleScope: kotlinx.coroutines.CoroutineScope by lazy { pageScope.guarded() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Bis das Bild da ist, macht das Laden von Playlist und TV-Guide Pause.
        de.ayutv.data.UserFirst.reserve(6_000)
        // Fernseher: ohne Fensteranimation öffnen und schließen – währenddessen gilt die verlangte Bildwiederholrate nicht.
        FrameRateMatcher.withoutTransitionAnimation(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Verhindert Screenshots und Screen-Recording (auch Fire-TV-eigene Funktion und die meisten Mirror-Apps).
        // Die Menüs und der Stream erscheinen in Aufnahmen schwarz.
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        keepWindowPrivate()
        watchMirroring()
        // Proxy an: einmal nachsehen, mit welcher IP und welchem Land die Streams laufen (für die Stream-Info) – je Proxy,
        // bei der Kette also Proxy 1 und Proxy 1 → Proxy 2. Neu, sobald andere Proxys eingestellt sind.
        if (de.ayutv.data.net.AppProxy.current.active && !de.ayutv.data.net.AppProxy.resting && de.ayutv.data.net.ProxyCheck.stale(de.ayutv.data.net.AppProxy.current)) {
            lifecycleScope.launch { runCatching { de.ayutv.data.net.ProxyCheck.run(container.http, de.ayutv.data.net.AppProxy.current, askDirect = false) } }
        }
        frameRateMatcher = FrameRateMatcher(this)
        FrameRateMatcher.prefetchModes(this)
        // Beim Öffnen genau den Modus verlangen, in dem der Fernseher gerade läuft: Ohne Vorgabe schaltete er auf den
        // Standard (60 Hz) und dann wieder auf 50 Hz – jedes Mal schwarz. Ob umgeschaltet wird, entscheiden die Regeln.
        FrameRateMatcher.holdCurrent(this)
        frameRateMatcher.liveHome = container.playerMemory.liveHome
        frameRateMatcher.onSwitch = ::onDisplaySwitch
        frameRateMatcher.onIgnored = {
            subtitleStatus = "Der Fire TV hat nicht auf die Bildrate umgeschaltet. " +
                "Fire-TV-Einstellungen → Display & Audio → Display → „Originalbildrate anpassen“ einschalten"
        }
        frameRateMatcher.onBounces = {
            showNotice("Der Fernseher springt immer wieder auf 60 Hz zurück. Fest einstellen: Fire-TV-Einstellungen → Display & Audio → " +
                "Display → Videoauflösung → 4K 50 Hz (oder 1080p 50 Hz)", 20_000)
        }
        vod = intent.getVodRequest()
        isLive = vod == null
        intent.getStringExtra(EXTRA_RESTARTED)?.let {
            val text = "App neu gestartet, weil der Bild-Decoder hing ($it)"
            statusHistory += text
            de.ayutv.player.dna.engine.DnaLog.w(TAG, text)
            // Nicht über den Handler: Den räumt der Senderstart leer, bei Live-TV kam der Hinweis deshalb nie.
            if (DecoderQuarantine.active(this)) lifecycleScope.launch {
                delay(4_000)
                showNotice(QUARANTINE_TEXT, 20_000)
            }
        }

        if (hasTouchscreen()) hideSystemBars()
        // LocalContainer auch hier: Teile aus dem Menü (Vereinswappen in der Senderliste) brauchen ihn – ohne stürzte
        // die App ab, sobald in der Senderliste des Players ein Spiel lief.
        setContent {
            androidx.compose.runtime.CompositionLocalProvider(de.ayutv.ui.LocalContainer provides container) {
                AyuTheme { FitToScreen { PlayerScreen(this) } }
            }
        }
        watchFirstPicture()

        // Anstoß eines gefolgten Vereins (oder andere Erinnerung), während hier etwas läuft: einblenden.
        lifecycleScope.launch {
            container.dueReminder.collect { reminder ->
                if (reminder == null) return@collect
                container.dueReminder.value = null
                if (reminder.channelKey == playing?.key) return@collect
                showReminder(reminder)
            }
        }

        lifecycleScope.launch {
            settings = container.settings.current()
            // „Fest 50 Hz“: Meist stehen die Menüs schon auf 50 Hz, dann passiert nichts. Kam der Player direkt (ohne
            // Menüs, etwa aus den Fire-TV-Empfehlungen), jetzt einmal umstellen – noch bevor das Bild läuft.
            if (afrFixed) frameRateMatcher.matchFixed()
            initialChannelKey = intent.getStringExtra(EXTRA_CHANNEL_KEY)
            val castOnStart = intent.getBooleanExtra(EXTRA_CAST_ON_START, false)
            // Einmaliges Laden eines Sprachmodells für die Übersetzung auf dem Gerät anzeigen.
            Translators.remote.onProgress = { text -> runOnUiThread { subtitleStatus = text } }
            subtitleScale = settings.subtitleSize.scale
            subtitleLook = SubtitleLook(settings.subtitleColor, settings.subtitleBackground, settings.subtitlePosition)
            audioMode = settings.audioMode
            enhance.mode = settings.audioMode
            enhance.leveling = settings.loudnessLevel
            loudnessLevel = settings.loudnessLevel
            resetManualAvSyncOnce()
            avSyncMs = settings.avSyncMs
            applyAvSync()
            de.ayutv.player.dna.engine.DnaEngineCore.hdrVariant =
                de.ayutv.player.dna.engine.HdrVariant.entries.firstOrNull { it.name == settings.hdrVariant }
            textDisabled = vod != null && !settings.subtitlesAutoOn
            installPlayer(settings.asyncDecoding || phoneAsyncDefault(), settings.audioOutput == AudioOutput.PCM)
            startWatchdog()
            // Lief gerade etwas auf dem Fernseher (anderer Sender aus der Senderliste der App gewählt): dort weiter.
            if (hasTouchscreen()) activeTv?.let { tv ->
                castTarget = tv
                castingTo = tv.name
            }

            val request = vod
            if (request != null) {
                vodTitle = request.title
                val handedOver = intent.getLongExtra(EXTRA_START_AT, 0L)
                val resume = when {
                    handedOver > 0 -> handedOver // vom Handy übergeben: an derselben Stelle weiter
                    intent.getBooleanExtra(EXTRA_FROM_START, false) -> 0L
                    else -> container.content.resumePosition(request.key)
                }
                // Datei-Hash, bevor der Player verbindet (danach nie parallel): Damit findet OpenSubtitles
                // Untertitel, die zeitgenau zu genau dieser Datei passen.
                if (settings.onlineSubtitlesEnabled && request.kind != HistoryKind.CATCHUP) {
                    container.subtitles.prepareHash(request.url, settings.userAgent)
                    // Schneller: Suche bei OpenSubtitles schon jetzt (parallel zum Verbinden), nicht erst, wenn das Bild läuft.
                    val remembered = memoryKey()?.let { container.playerMemory.get(it) }?.takeUnless { it.textOff }?.load
                    if (settings.subtitlesAutoOn || remembered != null) {
                        container.subtitles.prefetch(request.key, request.url, request.title, remembered ?: settings.subtitleLanguage, settings)
                    }
                }
                val tv = castTarget
                if (tv != null) {
                    // Auf dem Fernseher weiter: Das Handy spielt nicht mit (Konten mit einer Verbindung). Dort, wo der
                    // Film zuletzt stand – bisher begann er auf dem Fernseher immer von vorn.
                    castStartPositionMs = resume
                    castTo(tv, switching = true)
                } else startVod(request, resume)
            } else {
                val key = intent.getStringExtra(EXTRA_CHANNEL_KEY)
                val group = intent.getStringExtra(EXTRA_GROUP)
                val favoritesOnly = intent.getBooleanExtra(EXTRA_FAVORITES, false)
                alternatives = intent.getStringArrayListExtra(EXTRA_ALTERNATIVES).orEmpty()
                listTitle = when {
                    favoritesOnly -> "★ Favoriten"
                    group != null -> container.content.groupLabel(group)
                    else -> "Alle Sender"
                }
                // Erst den Sender starten, dann die (evtl. zehntausende Einträge lange) Zapp-Liste laden.
                // Vom Handy übergeben und hier nicht in der Playlist: direkt über die Adresse spielen.
                val handedUrl = intent.getStringExtra(EXTRA_LIVE_URL)
                val direct = key?.let { container.content.channel(it) } ?: handedUrl?.let { url ->
                    ChannelEntity(
                        key = "handy:$url", playlistId = -1, name = intent.getStringExtra(EXTRA_LIVE_NAME) ?: "Vom Handy",
                        groupTitle = "Vom Handy", logo = intent.getStringExtra(EXTRA_LIVE_LOGO), url = url, epgId = null, number = 0,
                        userAgent = intent.getStringExtra(EXTRA_LIVE_AGENT),
                    )
                }
                if (direct != null) playChannel(direct)
                val list = container.content.zapList(group, favoritesOnly, merge = settings.mergeVariants)
                val start = direct ?: list.firstOrNull()
                if (start == null) {
                    finish()
                    return@launch
                }
                if (direct == null) playChannel(start)
                zapListLoaded(if (list.none { it.key == start.key }) listOf(start) + list else list)
            }
            // Mit „📺 Fernseher“ gestartet: gleich die Auswahl der Fernseher.
            if (castOnStart && castAvailable && castTarget == null && castingTo == null) handler.post { if (!isFinishing) toggleCast() }
        }
    }

    // ---------------------------------------------------------------- Stabilität

    /** DNA Player mit der eigenen DNA Engine: liest den Strom selbst über den Proxy der App (keine Weiterleitung nötig). */
    private fun installPlayer(asyncDecoding: Boolean = false, forcePcm: Boolean = false) {
        asyncDecodingActive = asyncDecoding
        forcePcmActive = forcePcm
        val agent = headers?.userAgent ?: settings.userAgent
        headers = HeaderProvider(agent)
        val client = container.http.newBuilder()
            .apply { if (!settings.proxyStreams) proxy(java.net.Proxy.NO_PROXY) }
            .readTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .build()
        val saver = settings.dataSaver && onMeteredNetwork()
        val (liveBufferUs, vodBufferUs) = when (settings.bufferProfile) {
            BufferProfile.FAST -> 5_000_000L to 20_000_000L
            BufferProfile.BALANCED -> 10_000_000L to 40_000_000L
            BufferProfile.STABLE -> 20_000_000L to 80_000_000L
        }
        // Speicher: Sticks mit wenig Arbeitsspeicher bekommen einen kleineren Vorrat (4K braucht viele MB je Sekunde).
        // Auf Geräten mit mehr Luft und bei STABLE darf der Puffer etwas größer werden.
        val activityManager = getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager
        val memoryClass = activityManager.largeMemoryClass
        val baseMax = (memoryClass.toLong() * 1024 * 1024 / 3).coerceIn(32L * 1024 * 1024, 160L * 1024 * 1024)
        val wanted = if (settings.bufferProfile == BufferProfile.STABLE && memoryClass >= 256) {
            (baseMax * 3 / 2).coerceAtMost(256L * 1024 * 1024)
        } else if (settings.bufferProfile == BufferProfile.STABLE) {
            (baseMax * 5 / 4).coerceAtMost(192L * 1024 * 1024)
        } else baseMax
        // Obergrenze nach dem Arbeitsspeicher des Geräts (der Heap allein sagt nicht, wie viel es hat): höchstens ein Achtel,
        // auf dem Fire TV mit 1,7 GB also ~208 MB. Wichtig für Filme: Die Ausrichtung am Ton wertet den vorausgeladenen Ton
        // aus und braucht dafür ~90 s Vorrat – bei 4K (20–25 Mbit/s) um 250 MB. Live-Sender nutzen davon nur 20 s.
        // (0.61.40 hatte ein Zwölftel wegen „vom System beendet: zu wenig Speicher“ am 29.11. – das geschah aber bei Live-TV,
        // wo der Vorrat nur ~20 MB groß ist; die Ursache zeigt erst die neue Speicherzeile im Kurzbericht.)
        val totalRam = runCatching { android.app.ActivityManager.MemoryInfo().also(activityManager::getMemoryInfo).totalMem }.getOrDefault(0L)
        val maxBytes = if (totalRam > 0) wanted.coerceAtMost((totalRam / 8).coerceAtLeast(64L * 1024 * 1024)) else wanted
        lastBufferBudgetMb = (maxBytes / (1024 * 1024)).toInt()
        de.ayutv.player.dna.engine.DnaEngineCore.appContext = applicationContext
        val config = de.ayutv.player.dna.engine.DnaEngineCore.Config(
            liveBufferUs = liveBufferUs,
            vodBufferUs = vodBufferUs,
            maxBufferBytes = maxBytes,
            // Datensparmodus bei mobilen Daten: HLS höchstens in 720p.
            maxVideoHeight = if (saver) 720 else 2160,
            maxBandwidth = if (saver) 3_500_000 else 0,
            preferPassthrough = settings.audioOutput == AudioOutput.AUTO && !forcePcm,
            deinterlace = settings.deinterlace,
            displaySync = settings.displaySync,
            liveCatchUp = settings.liveCatchUp,
            // Nur wo der Fernseher nicht auf die Rate des Films umschaltet: fest 50 Hz, Anpassung aus oder kein Modus dafür.
            filmPace = settings.filmPace && (!settings.matchFrameRate || afrFixed || !frameRateMatcher.hasFilmMode()),
            tunneling = settings.tunneling,
        )
        val processors = listOfNotNull(
            PcmAdapter(SpeechTapProcessor(heardSpeech)).takeIf { vod != null },
            PcmAdapter(AudioEnhanceProcessor(enhance)),
        )
        val store = EmbeddedSubtitles()
        embedded = store
        val dna = de.ayutv.player.dna.engine.DnaEnginePlayer(
            client,
            userAgent = { headers?.userAgent ?: settings.userAgent },
            resolve = { item -> dnaSource(item, client) },
            onStopped = ::closeDnaTimeshift,
            isLive = { isLive },
            config = config,
            processors = processors,
        )
        dna.textSink = { format, timeUs, durationUs, cues -> store.add(format, timeUs, durationUs, cues) }
        dna.textIndexSink = { format, text -> store.setIndex(format, text.startsUs, text.shownUs, text.sure) }
        dna.onDrop = { reason -> liveDrops.add(reason) }
        dna.onStreamService = ::onStreamService
        dna.onReplay = { text ->
            providerReplays.addLast(SystemClock.elapsedRealtime())
            offerSisterIfSourceStalls("liefert nach dem Neuverbinden nur schon Gesendetes")
            statusHistory += "${java.text.SimpleDateFormat("HH:mm:ss", Locale.GERMANY).format(java.util.Date())} $text"
        }
        dna.onStreamEvent = ::onStreamEvent
        // Hinweise der Engine (etwa Dolby Vision, das dieses Gerät nicht in richtigen Farben zeigen kann): sichtbar machen.
        dna.onNotice = { text ->
            statusHistory += text
            showNotice(text, 12_000)
        }
        // Ton nebenbei auswerten (Untertitel-Ausrichtung, wenn der Ton an Soundbar/Receiver geht).
        dna.audioSink = { format, timeUs, data -> if (audioAhead.wants(format, timeUs)) audioAhead.offer(format, timeUs, data) }
        dna.addListener(playerListener)
        cushionActive = false
        streamGeneration++
        player = dna
    }

    /**
     * Adressen für die DNA Engine: Live mit Zeitversatz liest sie aus dem Ringspeicher auf dem Gerät (der zeichnet beim
     * Anbieter auf – weiterhin nur eine Verbindung), ohne direkt vom Anbieter. Erstes: Start, zweites: Neuverbinden/Live.
     */
    private fun dnaSource(item: MediaItem, client: okhttp3.OkHttpClient): Pair<String, String>? {
        val uri = item.localConfiguration?.uri?.toString() ?: return null
        closeDnaTimeshift()
        dnaPendingShift = null
        timeshifted = false
        val hls = uri.substringBefore('?').lowercase().let { it.endsWith(".m3u8") || it.endsWith(".m3u") }
        if (!isLive || hls || !settings.liveTimeshift || !(uri.startsWith("http://") || uri.startsWith("https://"))) return uri to uri
        // Erst beim Anhalten: Bis dahin schreibt nichts auf den Speicher des Geräts (Fire TV: Flash und Prozessor geschont).
        if (settings.timeshiftOnPause) {
            dnaPendingShift = uri to client
            return uri to uri
        }
        val shift = openDnaTimeshift(uri, client) ?: return uri to uri
        dnaTimeshift = shift
        dnaShiftOpenedAt = SystemClock.elapsedRealtime()
        return shift.liveUrl to shift.liveUrl
    }

    private fun openDnaTimeshift(uri: String, client: okhttp3.OkHttpClient, startDelayMs: Long = 0): de.ayutv.player.dna.engine.LiveTimeshift? {
        // Bekommt die Aufzeichnung nichts, sagt sie es dem Player: Der liest nur sie und zeigte sonst für immer „lädt …“.
        var own: de.ayutv.player.dna.engine.LiveTimeshift? = null
        fun stopped(reason: String) = handler.post {
            if (own != null && dnaTimeshift === own && !timeshifted) dna?.sourceStopped(reason)
        }
        val shift = runCatching {
            val dir = File(cacheDir, "timeshift").apply { mkdirs() }
            val capacity = de.ayutv.player.dna.engine.LiveTimeshift.capacityFor(dir)
            if (capacity > 0) {
                de.ayutv.player.dna.engine.LiveTimeshift(
                    uri, client, headers?.userAgent ?: settings.userAgent, dir, capacity, settings.timeshiftMinutes * 60_000L, startDelayMs,
                    onStopped = ::stopped,
                )
            } else null
        }.onFailure { Log.w(TAG, "Zeitversatz der DNA Engine nicht gestartet", it) }.getOrNull() ?: return null
        own = shift
        shift.onDrop = { reason -> handler.post { liveDrops.add(reason) } }
        shift.reserveMs = { dna?.reserveMs ?: 0L }
        return shift
    }

    private var busyNotice: String? = null

    /** Sender: Wie weit sein Leser ist, solange noch nichts von ihm kam ([de.ayutv.player.dna.engine.LiveStart]). null bei HLS und Filmen. */
    private val liveStart: de.ayutv.player.dna.engine.LiveStart? get() = if (!isLive) null else dnaTimeshift?.start ?: dna?.liveStart
    /** Zuletzt gezeigter Grund, warum der Sender noch nicht läuft: Nur ihn ersetzt der nächste, keine andere Meldung. */
    private var startNotice: String? = null
    private var notedTrouble: de.ayutv.player.dna.engine.LiveStart.Trouble? = null

    /** Der Sender läuft noch nicht an: im Bild sagen, woran es liegt, und für den Kurzbericht merken. */
    private fun showTrouble(start: de.ayutv.player.dna.engine.LiveStart) {
        val trouble = start.trouble?.takeIf { it !== notedTrouble } ?: return
        notedTrouble = trouble
        opening?.note(trouble.text)
        if (busyNotice != null || message != null && message != startNotice) return
        startNotice = "${trouble.text} – neuer Versuch läuft …"
        message = startNotice
    }

    /**
     * Der Leser hat es mehrmals versucht, und so wird es nichts: gleich eine andere Fassung nehmen, sie liegt oft auf einem anderen Server. Gibt es
     * keine, in Abständen weiter. Bis 0.80.5 begann derselbe Sender alle 20 s von vorn, für immer (Kurzbericht 31.12.: „Sender nicht geöffnet“).
     */
    private fun startFailed(reason: String, errorCode: Int = PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED) {
        val start = liveStart
        if (start != null) showTrouble(start)
        // Schon der Anbieter war nicht zu erreichen: An der Fassung liegt es nicht, und nur eine von einem anderen Server kann helfen.
        val way = start?.trouble?.way == true
        // Die Aufzeichnung versuchte es sonst weiter und hielte dem nächsten Versuch die einzige Verbindung besetzt.
        leaveTimeshift()
        if (!tryNextVariant(reason, countFailure = !way, elsewhere = way) { retrySlowly(reason, errorCode) }) retrySlowly(reason, errorCode)
    }

    /** Nach [START_STALL_SECONDS] kam noch nichts vom Sender, und sein Leser gab auch nicht auf. */
    private fun startStalls(start: de.ayutv.player.dna.engine.LiveStart) {
        val trouble = start.trouble
        // Der Weg zum Anbieter ist zu, und der Leser versucht es alle paar Sekunden: öfter als jeder Neustart. Nur anderswo könnte es gehen.
        if (trouble?.way == true) {
            playing?.key?.let { key -> tryNextVariant(trouble.text, countFailure = false, elsewhere = true) { failedVariants -= key } }
            return
        }
        player?.stop()
        startFailed(trouble?.text ?: "Vom Sender kommt nichts")
    }

    /**
     * Kam statt des Senders ein Ersatzfilm, holt ihn der Leser gerade neu ([de.ayutv.player.dna.engine.SenderCheck]): true = nicht dazwischengehen, von vorn
     * anzufangen hielte das nur auf. Gibt es für den Sender wirklich nur ein stehendes Bild, geht es mit einer anderen Fassung weiter, wenn eine da ist.
     */
    private fun awaitSender(): Boolean {
        val url = originalUrl()
        val check = de.ayutv.player.dna.engine.SenderCheck
        val waits = check.waiting(url)
        // Bis dahin kann die App nur warten: Ein anderes Gerät schaut mit demselben Zugang, oder der Anbieter zählt eine alte Verbindung noch mit.
        if (waits && !everReady && check.busyMs(url) > BUSY_NOTE_MS) {
            val text = "Dein Anbieter meldet deinen Zugang noch als belegt. Der Sender startet von selbst, sobald er frei ist."
            if (busyNotice == null) presenceNote("Zugang laut Anbieter belegt")
            busyNotice = text
            message = text
            opening?.noteOnce("Zugang laut Anbieter belegt")
        } else if (busyNotice != null) {
            if (message == busyNotice) message = null
            busyNotice = null
        }
        if (waits && !everReady && check.busyMs(url) == 0L) opening?.noteOnce("Ersatzfilm statt des Senders")
        if (!waits && !timeshifted && !castingRemote && check.stands(url) && hasAlternative()) tryNextVariant("schickt nur ein stehendes Bild")
        return waits
    }

    /**
     * Zeitversatz „erst beim Anhalten“: Die Aufzeichnung übernimmt die Verbindung zum Anbieter (die direkte schließt sofort,
     * die Aufzeichnung ruft kurz danach ab – weiterhin nur eine Verbindung), die Engine liest ab jetzt aus dem Speicher und
     * zeigt das erste Bild davon angehalten. false = nicht möglich (kein Platz …), dann nur anhalten.
     */
    private fun dnaStartShiftOnPause(p: de.ayutv.player.dna.engine.DnaEnginePlayer): Boolean {
        val (uri, client) = dnaPendingShift ?: return false
        p.playWhenReady = false
        val shift = openDnaTimeshift(uri, client, startDelayMs = SHIFT_HANDOVER_MS) ?: return false
        dnaTimeshift = shift
        dnaShiftOpenedAt = SystemClock.elapsedRealtime() + SHIFT_HANDOVER_MS
        p.openUrl(shift.urlAt(0), liveAddress = shift.liveUrl)
        timeshifted = true
        statusHistory += "${java.text.SimpleDateFormat("HH:mm:ss", Locale.GERMANY).format(java.util.Date())} Zeitversatz: Aufzeichnung ab der Pause"
        updateTimeshiftState(p)
        return true
    }

    /** Zeitversatz „erst beim Anhalten“ wieder bei Live: Aufzeichnung beenden, die Engine liest wieder direkt beim Anbieter. */
    private fun dnaEndShiftAtLive(p: de.ayutv.player.dna.engine.DnaEnginePlayer): Boolean {
        val (uri, _) = dnaPendingShift ?: return false
        closeDnaTimeshift()
        p.openUrl(uri, liveAddress = uri)
        p.playWhenReady = true
        timeshifted = false
        updateTimeshiftState(p)
        return true
    }

    private fun closeDnaTimeshift() {
        val shift = dnaTimeshift ?: return
        dnaTimeshift = null
        // Sofort: bricht den Abruf beim Anbieter ab (nur eine Verbindung erlaubt), bevor der nächste beginnt.
        runCatching { shift.close() }
    }

    // ------------------------------------------------ DNA Engine: Zeitversatz

    /** Gerade gezeigte Sendezeit (elapsedRealtime): Lesestelle plus seitdem gespielte Zeit. */
    private fun dnaShownRealtime(p: Player): Long = dnaShiftOpenedAt + p.currentPosition.coerceAtLeast(0)

    /**
     * Live anhalten bzw. weiter: Die Aufzeichnung läuft weiter, die Engine hält einfach an – beim Weiterschauen geht es
     * genau dort weiter (ohne Neuverbinden, ohne Schwarzbild).
     */
    private fun dnaToggleLivePause(p: de.ayutv.player.dna.engine.DnaEnginePlayer, code: Int) {
        val ts = dnaTimeshift
        val play = when (code) {
            KeyEvent.KEYCODE_MEDIA_PLAY -> true
            KeyEvent.KEYCODE_MEDIA_PAUSE -> false
            else -> !p.playWhenReady
        }
        // Erst beim Anhalten: Ab jetzt aufzeichnen, Weiterschauen geht genau hier weiter.
        if (ts == null && !play && p.playWhenReady && dnaStartShiftOnPause(p)) return
        if (ts == null || !ts.hasData) {
            // Ohne Speicher: anhalten; weiter geht es wieder live.
            if (play) {
                p.seekToDefaultPosition()
                p.play()
            } else p.pause()
            return
        }
        if (!play) {
            p.playWhenReady = false
            timeshifted = true
        } else p.playWhenReady = true
        updateTimeshiftState(p)
    }

    /** Live: um [deltaMs] springen (zurück, oder vor bis zu Live). */
    private fun dnaShiftLive(p: de.ayutv.player.dna.engine.DnaEnginePlayer, deltaMs: Long) {
        val ts = dnaTimeshift
        if (ts == null || !ts.hasData) {
            showNotice(when {
                ts != null -> "Zeitversatz startet gerade …"
                dnaPendingShift != null -> "Zurückspulen erst nach dem Anhalten (Einstellungen → Bedienung → Zwischenspeichern)"
                else -> "Zurückspulen ist aus (Einstellungen → Bedienung → Live-TV anhalten und zurückspulen)"
            }, 3_000)
            return
        }
        val now = SystemClock.elapsedRealtime()
        val wanted = (pendingShift ?: if (timeshifted) dnaShownRealtime(p) else now) + deltaMs
        val oldest = now - ts.rewindableMs
        if (wanted < oldest) showNotice("Weiter zurück geht nicht – Anfang des Zwischenspeichers", 3_000)
        val target = wanted.coerceAtLeast(oldest + 1_000).coerceAtMost(now)
        val burst = holding || now - lastShiftAt < ZAP_BURST_MS
        lastShiftAt = now
        if (!burst && shiftJob == null) {
            dnaJumpTo(p, target)
            return
        }
        // Gedrückt gehalten oder schnell hintereinander: nur die Anzeige wandert mit, gesprungen wird kurz nach dem letzten Druck (wie
        // beim Spulen im Film). Bisher öffnete jeder Druck den Zwischenspeicher neu – bis zu 20 neue Bild-Decoder in der Sekunde.
        pendingShift = target
        updateTimeshiftState(p)
        shiftJob?.cancel()
        shiftJob = lifecycleScope.launch {
            awaitRelease(SHIFT_COMMIT_MS)
            // Inzwischen umgeschaltet: Das Ziel gehörte zum vorigen Sender.
            if (dnaTimeshift === ts) commitShift() else dropShift()
        }
    }

    /**
     * Springen und umschalten erst [settleMs] nach dem letzten Druck, und solange die Taste gehalten wird, gar nicht: Auf einem
     * beschäftigten Gerät kommen ihre Wiederholungen weiter auseinander, und jede öffnete den Stream neu – mit neuem Decoder und beim
     * Umschalten neuer Verbindung (gebremster Test 25.12.: neunmal in 1,5 s).
     */
    private suspend fun awaitRelease(settleMs: Long) {
        delay(settleMs)
        while (holding) delay(50)
    }

    /** Gesammelte Sprünge im Zwischenspeicher jetzt ausführen. */
    private fun commitShift() {
        val target = pendingShift
        dropShift()
        if (target != null) dna?.let { dnaJumpTo(it, target) }
    }

    private fun dropShift() {
        shiftJob?.cancel()
        shiftJob = null
        pendingShift = null
    }

    private fun dnaJumpTo(p: de.ayutv.player.dna.engine.DnaEnginePlayer, realtime: Long) {
        if (realtime >= SystemClock.elapsedRealtime() - LIVE_EDGE_MS) dnaGoLive(p) else dnaReopenAt(p, realtime)
    }

    private fun dnaGoLive(p: de.ayutv.player.dna.engine.DnaEnginePlayer) {
        val ts = dnaTimeshift
        // Erst beim Anhalten: zurück bei Live wird nicht weiter aufgezeichnet.
        if (ts != null && dnaEndShiftAtLive(p)) return
        if (ts == null) {
            if (!p.playWhenReady) {
                p.seekToDefaultPosition()
                p.play()
            }
            return
        }
        val (offset, at) = ts.offsetAt(SystemClock.elapsedRealtime() - 1_000)
        dnaShiftOpenedAt = at
        p.openUrl(ts.urlAt(offset))
        p.playWhenReady = true
        timeshifted = false
        updateTimeshiftState(p)
    }

    private fun dnaReopenAt(p: de.ayutv.player.dna.engine.DnaEnginePlayer, realtime: Long) {
        val ts = dnaTimeshift ?: return
        val (offset, at) = ts.offsetAt(realtime)
        dnaShiftOpenedAt = at
        p.openUrl(ts.urlAt(offset))
        p.playWhenReady = true
        timeshifted = true
        updateTimeshiftState(p)
    }

    /** Player für den nächsten Stream (immer der DNA Player). */
    private fun ensureEngineFor(@Suppress("UNUSED_PARAMETER") key: String?, @Suppress("UNUSED_PARAMETER") name: String? = null, @Suppress("UNUSED_PARAMETER") url: String? = null): Player? = player

    /** Für Anzeige und Fehlerbericht: „DNA Player · DNA Engine · Decoder“. */
    val engineLabel: String
        get() = "DNA Player · DNA Engine" + (dna?.videoDecoderName?.let { " · $it" } ?: "")

    /**
     * Handy ab Android 12: Media3 dekodiert dort von sich aus asynchron, und genau so sind die Hardware-Decoder
     * (MediaTek im Xiaomi 11T, Snapdragon, Exynos) für 4K HEVC/HDR getestet. Der erzwungene langsame Modus führte beim
     * Xiaomi 11T nach dem ersten Flush zu „Decoder-Fehler“. Nur wenn es auf diesem Gerät schon einmal scheiterte, bleibt
     * es aus.
     */
    private fun phoneAsyncDefault(): Boolean =
        hasTouchscreen() && Build.VERSION.SDK_INT >= 31 &&
            !securePrefs(DECODER_PREFS).getBoolean(PHONE_ASYNC_BROKEN, false)

    /** Player mit anderer Decoder-Konfiguration neu aufbauen und an derselben Stelle weiterspielen. */
    private fun rebuildPlayer(
        asyncDecoding: Boolean = asyncDecodingActive,
        forcePcm: Boolean = forcePcmActive,
    ) {
        val old = player ?: return
        val item = old.currentMediaItem
        val position = old.currentPosition
        val parameters = old.trackSelectionParameters
        val userAgent = headers?.userAgent
        old.removeListener(playerListener)
        old.release()
        installPlayer(asyncDecoding, forcePcm)
        val p = player ?: return
        userAgent?.let { headers?.userAgent = it }
        p.trackSelectionParameters = parameters
        if (isLive) p.repeatMode = Player.REPEAT_MODE_ONE
        if (item != null) {
            if (isLive) p.setMediaItem(item) else p.setMediaItem(item, position)
            p.prepare()
            p.playWhenReady = true
        }
    }

    /**
     * IPTV-Streams frieren oft ein, ohne dass ein Fehler kommt: Der Player puffert endlos
     * oder die Position steht still. Der Watchdog erkennt das und verbindet neu.
     */
    private fun startWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = lifecycleScope.launch {
            // Nur im Vordergrund: Im Hintergrund ist der Live-Stream ohnehin gestoppt.
            repeatOnLifecycle(Lifecycle.State.STARTED) { de.ayutv.BackgroundErrors.restarting { watch() } }
        }
    }

    private suspend fun watch() {
        var lastPosition = -1L
        var stalledSeconds = 0
        var lastReconnect = 0L
        var lastFrames = -1L
        var framesAdvancing = false
        var frozenVideoSeconds = 0
        var seenGeneration = -1
        while (true) {
            delay(1_000)
            val p = player ?: continue
            // Nur gezählt, solange wirklich etwas läuft oder lädt: Angehaltene Filme (auch „Fernseher aus“) zählten bisher
            // mit – Kurzbericht 28.11.: 45-Minuten-Folgen standen mit 160 min im Protokoll, „35,9 h geschaut“ in 48 h.
            if (watchStartedAt != 0L && !stoppedForTvOff && p.playWhenReady &&
                p.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE &&
                (p.playbackState == Player.STATE_READY || p.playbackState == Player.STATE_BUFFERING)
            ) watchActiveMs += 1_000
            pausedPicture = !p.playWhenReady && (dna?.shownMs ?: -1L) >= 0
            sampleNetRate()
            refreshEngineStats()
            if (isLive) {
                updateTimeshiftState(p)
                checkDrops()
            }
            if (seenGeneration != streamGeneration) {
                seenGeneration = streamGeneration
                stalledSeconds = 0
                frozenVideoSeconds = 0
                lastFrames = -1
                framesAdvancing = false
                lastPosition = -1
            }
            // Fernseher aus: Die Wiedergabe ist absichtlich angehalten – nicht neu verbinden.
            if (displaySwitching() || stoppedForTvOff) {
                stalledSeconds = 0
                continue
            }
            // Der Bild-Decoder hängt mitten im Stream (Bild steht, der Bild-Thread antwortet nicht mehr).
            if (dna?.checkDecoderStuck() == true) {
                onDecoderHung("hängt mitten im Bild")
                continue
            }
            probeFrame(p)
            beacon(p)
            val active = p.playWhenReady && p.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE
            val waiting = active && p.playbackState == Player.STATE_BUFFERING
            // Laden nach dem Spulen ist kein Ruckler: Kurzbericht 10.12. – Folgen mit 22–24 s Puffer standen mit „Ruckler 2–3“
            // im Protokoll, gezählt war jedes Spulen am Anfang (Vorspann übersprungen, viermal ±30 s).
            // Bleibt ein Player beim Spulen bereit (Ziel schon im Puffer), kommt kein Wechsel des Zustands: hier zurücksetzen.
            if (p.playbackState == Player.STATE_READY) seekWaiting = false
            val stalled = waiting && !seekWaiting
            if (everReady && stalled && !liveWaiting) {
                watchStalls++
                if (isLive) {
                    liveStalls.addLast(SystemClock.elapsedRealtime())
                    stepDownIfTooSlow()
                }
            }
            // Auch bei Filmen: Kurzbericht 29.11. 21:47 – 4K-Film puffert ständig, im Protokoll standen weder Ruckler
            // noch Puffer noch Datenrate (nur bei Sendern gezählt).
            if (everReady) sampleWatch(p, stalled)
            liveWaiting = stalled
            val frozen = active && p.playbackState == Player.STATE_READY && p.currentPosition == lastPosition
            lastPosition = p.currentPosition
            stalledSeconds = if (waiting || frozen) stalledSeconds + 1 else 0
            if (isLive && awaitSender()) stalledSeconds = 0
            // Bild steht, Ton läuft weiter (Decoder hängt): an den Decoder-Zählern erkennen.
            // Nur wenn die Zähler auf diesem Gerät überhaupt laufen (sonst nie eingreifen).
            val frames = if (p.videoFormat != null) p.renderedFrames else null
            if (frames != null && lastFrames in 0 until frames) framesAdvancing = true
            frozenVideoSeconds = if (frames != null && frames == lastFrames && framesAdvancing && p.isPlaying) frozenVideoSeconds + 1 else 0
            lastFrames = frames ?: -1
            // Beim ersten Verbinden hat der Loader eigene Wiederholversuche: die nicht abwürgen.
            val start = liveStart?.takeIf { !it.started }
            if (start != null) showTrouble(start)
            val limit = when {
                start != null -> START_STALL_SECONDS
                !everReady -> FIRST_CONNECT_STALL_SECONDS
                isLive -> LIVE_STALL_SECONDS
                else -> VOD_STALL_SECONDS
            }
            estimateFrameRate(p)
            if (isLive && !timeshifted) keepLiveCushion(p)
            if (showTech) bufferedMs = p.totalBufferedDuration
            val now = SystemClock.elapsedRealtime()
            if (stalledSeconds >= limit && now - lastReconnect > 20_000) {
                stalledSeconds = 0
                lastReconnect = now
                if (start != null) {
                    startStalls(start)
                    continue
                }
                // Hängt derselbe Sender binnen 3 Minuten zum dritten Mal und läuft dasselbe Spiel woanders: dorthin.
                while (hangs.isNotEmpty() && now - hangs.first() > 180_000) hangs.removeFirst()
                hangs.addLast(now)
                if (isLive && hangs.size >= 3 && hasAlternative() && tryNextVariant("Stream hängt immer wieder")) {
                    hangs.clear()
                    continue
                }
                reconnect("Stream hängt, verbinde neu …")
            } else if (frozenVideoSeconds >= VIDEO_FREEZE_SECONDS && now - lastReconnect > 20_000) {
                frozenVideoSeconds = 0
                lastReconnect = now
                reconnect("Bild hängt, verbinde neu …")
            }
        }
    }

    // ---------------------------------------------------------------- Bild-Probe

    /**
     * Alle [PROBE_EVERY_S] Sekunden nachsehen, was wirklich in der Bildfläche liegt (siehe [FrameProbe]). Kurzbericht
     * 12.12.: DAZN 1 lief laut Engine normal, der Fernseher zeigte nur eine lila Fläche. Ins Engine-Protokoll kommt jeder
     * Wechsel (mit Inhalt, schwarz, einfarbig lila …) – so sagt der nächste Bericht, ob das Bild schon im Decoder kaputt
     * war oder erst hinter dem Gerät (HDMI, Fernseher). Bleibt die Fläche lila oder grün, während der Decoder weiter
     * Bilder liefert, wird er ersetzt (siehe [PictureFault]).
     */
    private var frameProbe: FrameProbe? = null
    private val heat = de.ayutv.data.DeviceHeat()
    private var probeTick = 0
    /** Beginn des Streams für die Bild-Probe (elapsedRealtime): danach seltener prüfen. */
    private var probeStreamSince = 0L
    private var probeGeneration = -1
    private var probeLast: FrameLook.Kind? = null
    private var probeFault = PictureFault()
    private var probeErrorLogged = false
    private var probeStuckLogged = false
    /** Letztes Ergebnis mit Uhrzeit, für den Fehlerbericht (Zeile „Bild:“). */
    private var probeSummary = ""

    private var beaconTick = 0

    /**
     * Alle [BEACON_EVERY_S] s ein Lebenszeichen der Wiedergabe (siehe [de.ayutv.data.PlaybackBeacon]): Stürzt der Stick ab,
     * steht beim nächsten Start im Bericht, was lief und was die Engine zuletzt meldete.
     */
    private fun beacon(p: Player) {
        if (++beaconTick % BEACON_EVERY_S != 0 || !p.isPlaying) return
        if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) return
        val title = (if (isLive) playing?.name.orEmpty() else vodTitle) + " · " + engineLabel
        val picture = dna?.let {
            "Bild: Decoder ${it.videoDecoderName ?: "?"}, gezeigt ${it.renderedFrames}, verworfen ${it.droppedFrames}, " +
                "Decoder ${it.decoderSpeedPercent} % Echtzeit, Display ${frameRateMatcher.currentRefreshRate()} Hz" +
                (if (probeSummary.isNotEmpty()) " · Bild-Probe: $probeSummary" else "")
        }
        val lines = listOfNotNull(picture) + de.ayutv.player.dna.engine.DnaEngineCore.journal(BEACON_LINES)
        val appContext = applicationContext
        val who: Any = this
        container.scope.launch(Dispatchers.IO) { de.ayutv.data.PlaybackBeacon.beat(appContext, who, title, lines) }
    }

    private fun probeFrame(p: Player) {
        // In der ersten Minute je Stream alle [PROBE_EVERY_S] s, danach seltener, solange das Bild Inhalt zeigt: Jede Probe
        // kopiert die Bildfläche über die Grafik. Auffälliges Bild (schwarz, lila, grün …): wieder im schnellen Takt.
        val calm = probeGeneration == streamGeneration && SystemClock.elapsedRealtime() - probeStreamSince >= PROBE_FAST_MS &&
            !probeFault.suspicious && probeLast == FrameLook.Kind.CONTENT
        // Verdacht auf ein kaputtes Bild: jede Sekunde, damit es nach zwei Sekunden repariert ist und nicht nach zehn.
        if (++probeTick % (if (probeFault.suspicious) 1 else if (calm) PROBE_CALM_EVERY_S else PROBE_EVERY_S) != 0) return
        val engine = dna ?: return
        // Nur das Bild hier im Fenster, ohne Menü darüber (die Kopie läuft auf dem Grafik-Thread der Oberfläche).
        if (inPip || mirrorDisplay != null || castingRemote || overlay != Overlay.NONE || !p.isPlaying) return
        if (probeGeneration != streamGeneration) {
            probeGeneration = streamGeneration
            probeStreamSince = SystemClock.elapsedRealtime()
            probeLast = null
            probeFault = PictureFault()
        }
        val view = engine.videoSurfaceView ?: return
        val probe = frameProbe ?: FrameProbe().also { frameProbe = it }
        val busy = probe.busySinceMs
        if (busy != 0L) {
            val ms = SystemClock.elapsedRealtime() - busy
            if (ms > PROBE_STUCK_MS && !probeStuckLogged) {
                probeStuckLogged = true
                de.ayutv.player.dna.engine.DnaLog.w(PROBE_TAG, "Bild-Probe hängt seit ${ms / 1000} s – die Grafik des Geräts liefert die Bildfläche nicht")
            }
            return
        }
        val gen = streamGeneration
        val framesBefore = engine.renderedFrames
        probe.request(view) { look, code ->
            if (!isDestroyed && gen == streamGeneration && dna === engine) onFrameLook(engine, look, code, framesBefore)
        }
    }

    private fun onFrameLook(engine: de.ayutv.player.dna.engine.DnaEnginePlayer, look: FrameLook.Look?, code: Int, framesBefore: Int) {
        if (look == null) {
            // -1: Fläche gerade nicht bereit (Umschalten) – kein Befund. Sonst kann das Gerät die Fläche nicht kopieren.
            if (code != -1 && !probeErrorLogged) {
                probeErrorLogged = true
                de.ayutv.player.dna.engine.DnaLog.i(PROBE_TAG, "Bild-Probe auf diesem Gerät nicht möglich (PixelCopy $code)")
            }
            return
        }
        val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.GERMANY).format(java.util.Date())
        probeSummary = "${look.describe()} um $time"
        val decoder = engine.videoDecoderName ?: "?"
        if (look.kind != probeLast) {
            val text = "Bild-Probe: in der Bildfläche ${look.describe()} · Decoder $decoder, ${engine.renderedFrames} Bilder gezeigt"
            if (look.colorFault || look.kind == FrameLook.Kind.PURPLE_TINT) de.ayutv.player.dna.engine.DnaLog.w(PROBE_TAG, text)
            else de.ayutv.player.dna.engine.DnaLog.i(PROBE_TAG, text)
            probeLast = look.kind
        }
        // Liefert der Decoder weiter Bilder und bleibt die Fläche trotzdem einfarbig: frisch anlegen, dann selbst dekodieren.
        val step = probeFault.onLook(look, SystemClock.elapsedRealtime(), framesBefore)
        if (step == PictureFault.Step.NONE) return
        val what = "Bild am Gerät ${look.describe()} seit ${probeFault.lastedMs / 1000} s, ${probeFault.delivered} Bilder von $decoder"
        val software = step == PictureFault.Step.SOFTWARE && engine.switchToSoftwareVideo(what)
        statusHistory += "$time $what – " + when {
            step == PictureFault.Step.RESTART -> "Bild-Decoder neu"
            software -> "eigener Software-Decoder"
            else -> "auch ein neuer Decoder half nicht"
        }
        if (step == PictureFault.Step.RESTART) engine.restartVideo(what)
        else if (!software) {
            // Nicht weiter gegen einen kaputten Decoder anspielen: anhalten, bevor die ganze Bildausgabe hängt.
            onDecoderHung(EMPTY_PICTURES)
        }
    }

    /**
     * Der Bild-Decoder des Geräts ist blockiert: Wiedergabe anhalten und die App einmal komplett neu starten – mit ihrem Prozess
     * räumt Android auch den hängenden Decoder ab, danach läuft dasselbe weiter. Half das eben schon nicht, bleibt der Decoder
     * bis zum Neustart des Geräts gesperrt, und die App dekodiert bis Full HD selbst. Während einer Aufnahme gleich hier.
     */
    internal fun onDecoderHung(what: String) {
        val again = resumeIntent()
        saveProgress()
        dna?.stop()
        fatalError = true
        val now = System.currentTimeMillis()
        val decision = AppRestart.decide(
            now, AppRestart.lastMs(this), recording = container.recordings.running,
            visible = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && !inPip && castTarget == null && castingTo == null &&
                !UhdSelfTest.isTest(vod?.key),
            blocked = de.ayutv.player.dna.engine.DnaEngineCore.hardwareBlocked(),
        )
        de.ayutv.player.dna.engine.DnaLog.w(TAG, "Bild-Decoder $what – " + when (decision) {
            AppRestart.Decision.RESTART -> "App startet neu"
            AppRestart.Decision.QUARANTINE -> "Neustart der App half eben nicht: Decoder gesperrt, bis das Gerät neu startet, App dekodiert selbst"
            AppRestart.Decision.SOFTWARE -> "kein Neustart der App, eine Aufnahme läuft: App dekodiert selbst"
            AppRestart.Decision.GIVE_UP -> "schon gesperrt, und dieses Bild ist für den eigenen zu groß"
            AppRestart.Decision.NOT_VISIBLE -> "angehalten"
        })
        // Das Engine-Protokoll geht mit dem Prozess verloren; die Ursache steht aber genau darin.
        val appContext = applicationContext
        val lines = de.ayutv.player.dna.engine.DnaEngineCore.journal(120)
        container.scope.launch(Dispatchers.IO) { de.ayutv.data.Diagnostics.saveDecoderHang(appContext, lines) }
        when (decision) {
            AppRestart.Decision.NOT_VISIBLE -> {
                message = RestartActivity.DECODER_RESTART_TEXT
                return
            }
            // 4K: auf die HD-Fassung desselben Senders, sonst sagen, was hilft.
            AppRestart.Decision.GIVE_UP -> {
                val text = if (what == EMPTY_PICTURES) RestartActivity.DECODER_RESTART_TEXT else RestartActivity.NO_4K_TEXT
                if (!isLive || !tryNextVariant(text, countFailure = false)) message = text
                return
            }
            AppRestart.Decision.SOFTWARE -> {
                de.ayutv.player.dna.engine.DnaEngineCore.blockHardware = true
                // Der hängende Decoder hält die alte Bildfläche noch fest: Das Bild braucht eine neue.
                dna?.renewSurface()
                fatalError = false
                streamGeneration++
                restartStream()
                showNotice("Der Bild-Decoder dieses Geräts hängt. DnA-TV dekodiert selbst weiter, damit die Aufnahme nicht abbricht. " +
                    "Bitte das Gerät danach neu starten.", 20_000)
                return
            }
            AppRestart.Decision.QUARANTINE -> DecoderQuarantine.start(this)
            AppRestart.Decision.RESTART -> Unit
        }
        AppRestart.mark(this, now)
        AppRestart.open(this, RestartActivity.intent(this, again.putExtra(EXTRA_RESTARTED, what)))
        finishNow()
    }

    /**
     * Hinweis für [ms] im Bild. Anders als „Verbindung wird wiederhergestellt“ bleibt er auch stehen, wenn das Bild
     * inzwischen läuft: Was der Zuschauer wissen soll (Decoder hängt, andere Fassung …), war sonst nach einer Sekunde weg.
     */
    private fun showNotice(text: String, ms: Long = 5_000) {
        notice = text
        message = text
        handler.postDelayed({
            if (notice == text) notice = null
            if (message == text) message = null
        }, ms)
    }
    /** Laufender Hinweis aus [showNotice]: Nur ihn räumt „Bild läuft“ nicht weg. */
    private var notice: String? = null

    /** Aufruf, mit dem ein neuer Player genau hier weitermacht: derselbe Sender oder Film an derselben Stelle. */
    private fun resumeIntent(): Intent {
        val request = vod
        if (request != null) {
            val again = vodIntent(this, request)
            val at = player?.currentPosition ?: 0L
            if (at >= 5_000) again.putExtra(EXTRA_START_AT, at)
            else if (request.key == intent.getStringExtra(EXTRA_VOD_KEY)) {
                again.putExtra(EXTRA_START_AT, intent.getLongExtra(EXTRA_START_AT, 0L))
                    .putExtra(EXTRA_FROM_START, intent.getBooleanExtra(EXTRA_FROM_START, false))
            }
            return again
        }
        val key = playing?.key ?: initialChannelKey
        return Intent(intent).putExtra(EXTRA_CHANNEL_KEY, key).apply {
            removeExtra(EXTRA_CAST_ON_START)
            // Andere Fassungen gehören zum zuerst geöffneten Sender.
            if (key != initialChannelKey) removeExtra(EXTRA_ALTERNATIVES)
        }
    }

    /**
     * Die Datenquelle verbindet nach einem Abbruch selbst neu (der Puffer überbrückt das). Passiert das
     * oft, liegt es meist am WLAN oder an zu vielen Verbindungen beim Anbieter: einmal deutlich sagen.
     */
    private fun checkDrops() {
        val drops = liveDrops
        if (drops.count == seenDrops) return
        seenDrops = drops.count
        val recent = drops.recent(DROP_WINDOW_MS)
        val last = recent.lastOrNull() ?: return
        // Für den Fehlerbericht: jede Trennung mit Uhrzeit und Grund (nicht nur die letzte).
        statusHistory += "Trennung ${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.GERMANY).format(java.util.Date())}: ${last.reason}" +
            " (${playing?.name.orEmpty()}, Puffer ${player?.totalBufferedDuration?.div(1000) ?: 0} s)"
        val closed = recent.count { it.reason.startsWith("Anbieter hat") }
        val silent = recent.count { "Zeitüberschreitung" in it.reason }
        dropInfo = "Trennungen ${recent.size}× in 10 Min. (vom Anbieter beendet: $closed, keine Daten: $silent, andere: ${recent.size - closed - silent}; zuletzt: ${last.reason})"
        Log.i(TAG, "Verbindung zum Anbieter abgerissen: ${last.reason} (${recent.size}× in 10 Min.)")
        if (drops.endedByProvider()) offerSisterIfSourceStalls("kommt gerade nicht: Der Anbieter beendet ihn immer gleich wieder")
        else if (silent > 0) offerSisterIfSourceStalls("schickt immer wieder keine Daten")
        val now = SystemClock.elapsedRealtime()
        // Unsichtbar überbrückt (der Puffer lief weiter): kein Hinweis, nur in der Stream-Info und im Fehlerbericht.
        while (liveStalls.isNotEmpty() && now - liveStalls.first() > DROP_WINDOW_MS) liveStalls.removeFirst()
        if (recent.size < DROP_WARN_COUNT || liveStalls.isEmpty()) return
        // Kein automatischer Wechsel auf HLS mehr (0.45): Der Neustart war selbst ein sichtbarer Hänger, und HLS lief
        // bei vielen Anbietern schlechter. Wer HLS will, stellt es unter Einstellungen → Wiedergabe → Technik ein.
        val channel = playing
        if (message == null && (dropWarnedAt == 0L || now - dropWarnedAt > DROP_WINDOW_MS)) {
            dropWarnedAt = now
            val oneConnection = channel?.let { container.accountLimits.maxConnections(it.playlistId) } == 1
            val text = when {
                closed >= silent && oneConnection ->
                    "Der Anbieter beendet die Verbindung immer wieder (${recent.size}× in 10 Min.). Dein Zugang erlaubt nur 1 Verbindung: " +
                        "Läuft er gerade noch auf einem anderen Gerät (Handy, PC, zweiter Fire TV, andere App)?"
                closed >= silent ->
                    "Der Anbieter beendet die Verbindung immer wieder (${recent.size}× in 10 Min.). Das liegt am Anbieter oder an " +
                        "zu vielen Geräten mit demselben Zugang. DnA-TV verbindet jedes Mal neu."
                streamViaProxy() ->
                    "Vom Anbieter kamen mehrmals einige Sekunden lang keine Daten an (${recent.size}× in 10 Min.). Der Sender läuft über " +
                        "${de.ayutv.data.net.AppProxy.current.label}: Meist hakt es auf diesem Weg oder beim Anbieter, nicht im WLAN. " +
                        "DnA-TV verbindet jedes Mal neu."
                else ->
                    "Vom Anbieter kamen mehrmals einige Sekunden lang keine Daten an (${recent.size}× in 10 Min.). Meist liegt das am WLAN: " +
                        "LAN-Kabel oder Router näher hilft. DnA-TV verbindet jedes Mal neu."
            }
            showNotice(text, 10_000)
        }
    }

    /** Sender, bei denen wegen zu langsamer Leitung schon auf eine kleinere Fassung gewechselt wurde (nicht wieder hoch). */
    private val steppedDown = HashSet<String>()

    /**
     * 4K stockt, weil die Leitung (meist der Proxy) zu langsam ist: Dreimal binnen 3 Minuten leerer Puffer bei einer
     * 4K/UHD-Fassung → einmal deutlich sagen, woran es liegt. 4K bleibt 4K: Es wird nicht mehr von selbst auf Full HD
     * gewechselt (der Nutzer entscheidet, ob er die HD-Fassung in der Senderliste wählt).
     */
    private fun stepDownIfTooSlow() {
        val channel = playing ?: return
        if (castingRemote) return
        val uhd = de.ayutv.data.parse.ChannelVariants.rank(channel.name) == 2 || (player?.videoFormat?.height ?: 0) >= 2000
        if (!uhd || channel.key in steppedDown) return
        val now = SystemClock.elapsedRealtime()
        if (liveStalls.count { now - it < 180_000 } < 3) return
        steppedDown += channel.key
        val proxy = de.ayutv.data.net.AppProxy.proxies(runCatching { java.net.URI(channel.url).host }.getOrNull())
        showNotice("4K stockt – " + (if (proxy) "der Proxy" else "die Leitung") + " ist zu langsam für 4K (bleibt in 4K)", 8_000)
    }

    /** Sichtbare Hänger im Live-Bild (Puffer leer), für die Einordnung der Trennungen. */
    private val liveStalls = ArrayDeque<Long>()
    private var liveWaiting = false

    /**
     * Der Fernseher wechselt die Bildwiederholrate: HDMI synchronisiert neu, Bild und Ton fallen
     * kurz aus. In dieser Zeit pausieren (wie Kodi), statt Ton- und Bildfehler als Stream- oder
     * Decoder-Problem zu behandeln und den Player umzubauen.
     */
    private fun onDisplaySwitch(active: Boolean) {
        val p = player
        if (active) {
            displaySwitchGraceUntil = SystemClock.elapsedRealtime() + DISPLAY_SWITCH_GRACE_MS
            displaySwitchErrors = 0
            resumeAfterSwitch = p?.playWhenReady == true
            p?.playWhenReady = false
        } else {
            displaySwitchGraceUntil = SystemClock.elapsedRealtime() + DISPLAY_SWITCH_GRACE_MS
            // Bildwiederholrate nach dem Wechsel neu lesen: Sie wurde nur beim Messen der Bildrate gesetzt – vor dem
            // Umschalten. Im Wiedergabe-Protokoll stand dann „50 fps auf 59,9 Hz“, obwohl der Fernseher längst 50 Hz hatte.
            frameRateMatcher.currentRefreshRate().takeIf { it > 0f }?.let { stats = stats.copy(displayHz = it) }
            // Fernseher aus: nicht wieder anlaufen lassen, das macht [tvOn].
            if (p != null && !isFinishing && !handover.leaving && !stoppedForTvOff && (resumeAfterSwitch || isLive && !timeshifted) && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                if (p.playbackState == Player.STATE_IDLE) p.prepare()
                p.playWhenReady = true
            }
            resumeAfterSwitch = false
        }
    }

    /**
     * Live-Streams kommen in Echtzeit an: Der Puffer wächst von selbst nie, jeder Netz-Schluckauf
     * friert das Bild ein. Hat ein Stream schon einmal gestockt und ist der Vorrat wieder knapp,
     * läuft die Wiedergabe unhörbar 1,5 % langsamer, bis
     * wieder genug gepuffert ist (Tonhöhe bleibt gleich). Bei durchgereichtem Dolby/DTS und im
     * Tunneling-Modus ignoriert das Gerät die Geschwindigkeit; dann bleibt alles wie bisher.
     */
    private fun keepLiveCushion(p: Player) {
        if (!p.isPlaying || dna?.audioPassthrough == true) return
        // Jede Tempoänderung kostet bei 50 Hz ab und zu ein doppeltes Bild. Deshalb nur bei Streams,
        // die schon einmal gestockt haben; alle anderen laufen exakt in Originalgeschwindigkeit.
        if (!cushionActive && !rebufferedThisStream) return
        val buffered = p.totalBufferedDuration
        val wanted = when {
            !cushionActive && buffered < CUSHION_LOW_MS -> true
            cushionActive && buffered > CUSHION_HIGH_MS -> false
            else -> return
        }
        cushionActive = wanted
        p.setPlaybackSpeed(if (wanted) CUSHION_SPEED else 1f)
    }

    /** So lange dauert es wirklich, [mediaMs] zu sehen: Tempo im Menü, Film an 50 Hz (siehe FilmPace). */
    fun realMs(mediaMs: Long): Long {
        val speed = (player?.playbackParameters?.speed ?: 1f) * ((player as? de.ayutv.player.dna.engine.DnaEnginePlayer)?.displayPace ?: 1f)
        return if (speed > 0f) (mediaMs / speed).toLong() else mediaMs
    }

    private fun displaySwitching() = frameRateMatcher.switching || SystemClock.elapsedRealtime() < displaySwitchGraceUntil

    private fun resetStreamState() {
        memoryApplied = false
        aspect = memoryKey()?.let { container.playerMemory.get(it).aspect } ?: AspectMode.FIT
        everReady = false
        rebufferedThisStream = false
        fatalError = false
        fpsSample = null
    }

    /**
     * Viele TS-Streams nennen keine Bildrate (fps = -1). Dann wird sie aus den Decoder-Zählern
     * gemessen und auf den nächsten Standardwert gerundet. Erst damit kann die Bildwiederholrate
     * des Fernsehers bei Live-TV auf 50 Hz umschalten.
     */
    private fun estimateFrameRate(p: Player) {
        if (stats.frameRate > 0f || p.playbackState != Player.STATE_READY || !p.isPlaying) return
        // DNA Engine: Bildrate aus den Zeitstempeln des Stroms (zählt auch verworfene/übersprungene Bilder richtig).
        (p as? de.ayutv.player.dna.engine.DnaEnginePlayer)?.streamFrameRate?.takeIf { it > 0f }?.let { fromStream ->
            stats = stats.copy(frameRate = fromStream, frameRateMeasured = true, displayHz = frameRateMatcher.currentRefreshRate())
            memoryKey()?.let { container.playerMemory.rememberFrameRate(it, fromStream, isLive) }
            suggestFrameRateMatching()
            if (afrActive) frameRateMatcher.match(fromStream, isLive)
            return
        }
        val frames = (p as? de.ayutv.player.dna.engine.DnaEnginePlayer)?.let { (it.renderedFrames + it.droppedFrames).toLong() } ?: return
        // Gegen die Wiedergabeposition messen (Frames pro Sekunde Video), nicht gegen die Uhr:
        // so stört es nicht, wenn der Decoder anfangs gepufferte Frames schubweise abarbeitet.
        val position = p.currentPosition
        val sample = fpsSample
        if (sample == null) {
            fpsSample = position to frames
            return
        }
        val elapsedMedia = position - sample.first
        if (elapsedMedia < 0) {
            fpsSample = null
            return
        }
        if (elapsedMedia < 4_000) return
        val measured = (frames - sample.second) * 1000f / elapsedMedia
        val snapped = STANDARD_FRAME_RATES.minByOrNull { abs(it - measured) }
            ?.takeIf { abs(it - measured) / it < 0.06f } ?: return
        stats = stats.copy(frameRate = snapped, frameRateMeasured = true, displayHz = frameRateMatcher.currentRefreshRate())
        memoryKey()?.let { container.playerMemory.rememberFrameRate(it, snapped, isLive) }
        suggestFrameRateMatching()
        if (afrActive) frameRateMatcher.match(snapped, isLive)
    }

    /** Mehrfaches Nachladen in kurzer Zeit: größeren Puffer empfehlen (einmal pro Sitzung). */
    private fun onRebuffer() {
        rebufferedThisStream = true
        val now = SystemClock.elapsedRealtime()
        rebufferTimes.addLast(now)
        while (rebufferTimes.isNotEmpty() && now - rebufferTimes.first() > 120_000) rebufferTimes.removeFirst()
        if (rebufferTimes.size >= 3 && !bufferAdviceShown && settings.bufferProfile != BufferProfile.STABLE) {
            bufferAdviceShown = true
            subtitleStatus = "Leitung schwankt: in den Einstellungen Puffer auf „Stabil (4K)“ stellen"
        }
    }

    /** Gibt es Ton, aber keine abspielbare Spur, wird das gesagt statt stumm zu bleiben. */
    private fun checkAudioSupport(tracks: Tracks) {
        val audio = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        if (audio.isEmpty() || audio.any { group -> (0 until group.length).any(group::isTrackSupported) }) return
        val mime = audio.first().getTrackFormat(0).sampleMimeType
        val key = (current?.key ?: vod?.key) + mime
        if (key == lastAudioHintFor) return
        lastAudioHintFor = key
        subtitleStatus = unsupportedAudioMessage(mime)
    }

    /** Im Ton-Menü eine nicht abspielbare Spur gewählt: erklären statt nichts zu tun. */
    fun explainUnsupportedAudio(format: androidx.media3.common.Format) {
        closeOverlay()
        subtitleStatus = unsupportedAudioMessage(format.sampleMimeType)
    }

    private fun unsupportedAudioMessage(mime: String?): String {
        val name = when (mime) {
            MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_HD, MimeTypes.AUDIO_DTS_EXPRESS -> "DTS"
            MimeTypes.AUDIO_TRUEHD -> "Dolby TrueHD"
            MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC -> "Dolby Digital Plus"
            MimeTypes.AUDIO_AC3 -> "Dolby Digital"
            else -> mime?.substringAfter('/') ?: "unbekannt"
        }
        val hint = " – Soundbar/Receiver anschließen oder eine andere Tonspur wählen"
        return "Tonformat $name kann dieses Gerät nicht wiedergeben$hint"
    }

    private fun unsupportedFormatMessage(): String {
        val format = tracks.groups.firstOrNull { it.type == C.TRACK_TYPE_VIDEO }
            ?.let { group -> (0 until group.length).map(group::getTrackFormat).maxByOrNull { it.height } }
        val codec = when (format?.sampleMimeType) {
            MimeTypes.VIDEO_H265 -> "HEVC"
            MimeTypes.VIDEO_H264 -> "H.264"
            MimeTypes.VIDEO_AV1 -> "AV1"
            MimeTypes.VIDEO_VP9 -> "VP9"
            MimeTypes.VIDEO_MPEG2 -> "MPEG-2"
            MimeTypes.VIDEO_DOLBY_VISION -> "Dolby Vision"
            null -> "dieses Videoformat"
            else -> format.sampleMimeType?.substringAfter('/') ?: "dieses Videoformat"
        }
        val bits = format?.colorInfo?.lumaBitdepth?.takeIf { it > 8 }?.let { " $it Bit" }.orEmpty()
        val resolution = format?.height?.takeIf { it > 0 }?.let { if (it >= 2000) " in 4K" else " in ${it}p" }.orEmpty()
        // Erst nach allen Ausweichwegen (ohne Tunneling, ohne schnelles Dekodieren): Der Decoder lehnt ab.
        return "Der Decoder lehnt diesen Stream ab ($codec$bits$resolution) – auch ohne Tunneling und schnelles Dekodieren"
    }

    private fun onLiveStreamEnded() {
        val now = SystemClock.elapsedRealtime()
        liveEndings.addLast(now)
        while (liveEndings.isNotEmpty() && now - liveEndings.first() > 60_000) liveEndings.removeFirst()
        // Endet der Stream ständig sofort wieder, ist er wirklich weg: dann langsamer probieren und es sagen.
        val delayMs = if (liveEndings.size > 5) 3_000L else 200L
        if (liveEndings.size > 5) message = "Sender liefert nichts, versuche es weiter …"
        handler.postDelayed({ if (player?.playbackState == Player.STATE_ENDED) reconnect(null) }, delayMs)
    }

    private fun reconnect(reason: String?) {
        val p = player ?: return
        if (timeshifted) {
            // Zeitversetzt: An derselben Stelle neu ansetzen; am Live-Rand ohne neue Daten zurück zu Live.
            if (behindLiveMs < LIVE_EDGE_MS) goLive() else dna?.let { dnaReopenAt(it, dnaShownRealtime(it)) }
            return
        }
        if (reason != null) message = reason
        streamGeneration++
        val position = p.currentPosition
        p.stop()
        if (isLive) p.seekToDefaultPosition() else p.seekTo(position)
        p.prepare()
        p.playWhenReady = true
    }

    private fun originalUrl(): String? = vod?.url ?: playing?.let { adaptLiveUrl(it.url) }

    /** Für die Stream-Info: Vorrat der DNA Engine. */
    fun bufferLabel(): String {
        val p = player ?: return ""
        return "Vorrat %.1f s".format(p.totalBufferedDuration / 1000f) + (dna?.let { " · Bilder ${it.renderedFrames}, verworfen ${it.droppedFrames}" } ?: "")
    }

    /** Läuft dieser Stream über den Proxy (bzw. Proxy 1 → Proxy 2)? */
    fun streamViaProxy(): Boolean = settings.proxyStreams && de.ayutv.data.net.AppProxy.proxies(de.ayutv.data.net.AppProxy.hostOf(originalUrl()))

    /** Für die Stream-Info: „Weg: …“ ([routeText]). */
    fun routeLabel(): String = "Weg: " + routeText()

    /**
     * Weg dieses Streams: „direkt“ oder „über Proxy 1 (SOCKS5 · Netherlands (NL) · 5.6.7.8) → Proxy 2 (HTTP · Germany (DE)
     * · 9.9.9.9) → Anbieter · geprüft 21.11. 12:52“ – bei „nur Proxy 1“ bzw. „nur Proxy 2“ nur dieser eine. [live]: dazu,
     * wie viele Verbindungen gerade durch die Kette laufen (nur für die Anzeige, nicht fürs Protokoll). Dazwischen steht, wie das Video
     * ankommt: „ganz verschlüsselt“, „bis zum VPN-Server verschlüsselt“ …
     */
    fun routeText(live: Boolean = true): String {
        val url = originalUrl()
        val host = de.ayutv.data.net.AppProxy.hostOf(url)
        val proxied = de.ayutv.data.net.AppProxy.proxies(host)
        val encrypted = de.ayutv.data.net.ProviderTls.arrival(url)?.let { " · $it" }.orEmpty()
        if (proxied && !settings.proxyStreams) return "direkt (${de.ayutv.data.net.AppProxy.current.label} nur für Listen und Anmeldung)$encrypted"
        // Land/IP stammen aus der letzten Proxy-Prüfung, nicht aus diesem Stream: Wechselt der Proxy den Ausgang, stand hier
        // ein alter Standort (Kurzbericht 21.11.: Wiedergabe „France“, Prüfung desselben Tages „Austria“). Deshalb mit Zeit.
        val tunnels = de.ayutv.data.net.AppProxy.chainTunnels()?.takeIf { live && proxied }
            ?.let { " · Kette: $it ${if (it == 1) "Verbindung" else "Verbindungen"} offen" }.orEmpty()
        return de.ayutv.data.net.ProxyCheck.routeText(host) + encrypted + tunnels
    }

    /** Zeiten (elapsedRealtime) der letzten Bild-Decoder-Fehler nach dem ersten Bild, für [decoderStorm]. */
    private val decoderErrorTimes = ArrayDeque<Long>()

    /**
     * Scheitert der Bild-Decoder nach dem ersten Bild immer wieder (dritter Fehler in 2 Minuten): Pause von 5, 10, dann 20 s
     * vor dem nächsten Versuch, statt ihn im Sekundentakt neu anzulegen. Kurzbericht Fire TV 12.12.: DAZN 1 – 22 Fehler
     * in 9 Minuten („Bild-Decoder scheitern an video/avc“), jeder Neustart legte zwei Decoder je zweimal an; der Stick
     * stürzte mehrfach ab und zeigte danach grüne/lila Flächen. true = Pause eingeplant, nichts weiter tun.
     */
    private fun decoderStorm(error: PlaybackException): Boolean {
        if (!everReady || displaySwitching() || !(error.isVideoDecoderError() || error.isUnsupportedFormat())) return false
        val now = SystemClock.elapsedRealtime()
        decoderErrorTimes.addLast(now)
        while (decoderErrorTimes.isNotEmpty() && decoderErrorTimes.first() < now - DECODER_STORM_WINDOW_MS) decoderErrorTimes.removeFirst()
        val count = decoderErrorTimes.size
        if (count < 3) return false
        val waitS = minOf(5 shl minOf(count - 3, 2), 20)
        val text = "Bild-Decoder scheiterte ${count}× in 2 Minuten – $waitS s Pause, damit er sich erholt"
        statusHistory += text
        de.ayutv.player.dna.engine.DnaLog.w(TAG, text)
        val notice = "Bild-Decoder erholt sich – neuer Versuch in $waitS s"
        message = notice
        val generation = streamGeneration
        handler.postDelayed({
            if (generation != streamGeneration || isFinishing) return@postDelayed
            if (message == notice) message = null
            restartStream(keepPaused = true)
        }, waitS * 1000L)
        return true
    }

    /**
     * Live-Sender fallen beim Anbieter oder auf dem Proxy-Weg oft nur kurz aus: in größeren Abständen selbst weiter versuchen,
     * statt aufzugeben. Umschalten geht jederzeit. (Bis 0.74.5 griff das nie: Die Suche nach einer anderen Fassung gab vorher
     * auf, und das Bild blieb nach einem Ausfall von einer Minute für immer schwarz.)
     */
    private fun retrySlowly(reason: String, errorCode: Int) {
        val wait = if (isLive) LiveRetry.waitSeconds(slowRetries, errorCode) else null
        if (wait == null) {
            fatalError = true
            message = if (isLive || isPhoneDevice) reason else "$reason\nOK versucht es noch einmal"
            return
        }
        slowRetries++
        retries = 0
        presenceNote("Sender liefert nichts, neuer Versuch in $wait s ($slowRetries.)")
        message = "$reason – neuer Versuch in $wait s (▲▼ anderer Sender)"
        val generation = streamGeneration
        handler.postDelayed({
            if (generation != streamGeneration) return@postDelayed
            // Alle Fassungen sind ausgefallen, also lag es nicht an ihnen: wieder mit dem gewählten Sender anfangen.
            failedVariants.clear()
            val chosen = chosenChannel?.takeIf { it.key != playing?.key && !castingRemote && player?.playWhenReady == true }
            if (chosen == null) restartStream(keepPaused = true)
            else {
                switchingVariant = true
                try { playChannel(chosen) } finally { switchingVariant = false }
            }
            if (isLive) {
                startNotice = "$reason – neuer Versuch läuft …"
                message = startNotice
            }
        }, wait * 1000L)
    }

    /** Sender und Filme, für die hier schon nach einem verschlüsselten Weg gesucht wurde. */
    private val searchedEncrypted = HashSet<String>()

    /**
     * „Nur verschlüsselt“ sperrt diesen Sender oder Film ([reason]), und beim nächsten Versuch wäre es genauso: gleich eine andere Fassung nehmen.
     * Gibt es keine, sucht die App einen verschlüsselten Weg. Bis 0.80.0 versuchte sie es immer wieder und schrieb „Keine Verbindung zum Server“.
     */
    private fun onlyEncryptedStops(reason: String) {
        val url = blockedUrl()
        // Gleich sagen, was hilft. Gesucht wird trotzdem weiter: Findet sich ein ganz verschlüsselter Weg, läuft der Sender von selbst.
        encryptOffer = url?.let(de.ayutv.data.net.ProviderTls::wouldPlayOn)
        val hopeless = url != null && de.ayutv.data.net.ProviderTls.hopeless(url)
        if (hopeless || !tryNextVariant(reason, countFailure = false) { searchEncrypted(reason) }) searchEncrypted(reason)
    }

    /** Der Sender (den der Zuschauer gewählt hat, nicht eine Ausweich-Fassung) oder Film, um den es bei „Nur verschlüsselt“ geht. */
    private fun blockedUrl(): String? = vod?.url ?: (chosenChannel ?: playing)?.url

    /**
     * „Durchgehend“ sperrt den Sender oder Film, mit „An“ liefe er – verschlüsselt bis hierhin („VPN-Server“ oder „Proxy“). Der Player bietet
     * das an: Bis 0.80.2 blieb das Bild schwarz, und wer nicht in die Einstellungen fand, sah nichts mehr (Rückmeldung 30.12.).
     */
    var encryptOffer by mutableStateOf<String?>(null); private set
    /** Die Suche nach einem ganz verschlüsselten Weg läuft gerade. */
    var searchingEncrypted by mutableStateOf(false); private set

    fun dismissEncryptOffer() {
        encryptOffer = null
    }

    /**
     * Der Anbieter lehnt den VPN-Server ab (HTTP-Code), und die Proxys ruhen: Der Player bietet an, sie zu benutzen. Bis 0.80.4 versuchte er es
     * endlos weiter und schrieb nur „Stream hängt“ (Foto 30.12.).
     */
    var proxyOffer by mutableStateOf<Int?>(null); private set

    fun dismissProxyOffer() {
        proxyOffer = null
    }

    private fun vpnRefused(code: Int) {
        presenceNote("Anbieter lehnt den VPN-Server ab (HTTP $code), die Proxys ruhen")
        proxyOffer = code
        fatalError = true
        message = de.ayutv.player.dna.engine.VpnRefusal.reason(code) + if (isLive || isPhoneDevice) "" else "\nOK versucht es noch einmal"
    }

    /** Angebot angenommen: „Proxys ohne Verschlüsselung“ auf „Benutzen“ stellen. Mit „Durchgehend“ gälte das nicht, deshalb dann auch „An“. */
    fun acceptProxyOffer() {
        proxyOffer ?: return
        proxyOffer = null
        changeAndRestart(
            "Proxys im Player auf „Benutzen“ gestellt",
            "Läuft jetzt über ${de.ayutv.player.dna.engine.VpnRefusal.proxies("deinen Proxy", "deine Proxys")}. Zurückstellen: Einstellungen → Netz & Daten → Proxy",
            waiting = { de.ayutv.data.net.AppProxy.resting },
        ) { it.copy(proxyEvenOpen = true).let { s -> if (s.encryption == de.ayutv.data.net.OnlyEncrypted.THROUGHOUT) s.withEncryption(de.ayutv.data.net.OnlyEncrypted.ON) else s } }
    }

    /** Angebot angenommen: „Nur verschlüsselt“ auf „An“ stellen, für alle Sender, und gleich abspielen. */
    fun acceptEncryptOffer() {
        val end = encryptOffer ?: return
        encryptOffer = null
        changeAndRestart("„Nur verschlüsselt“ im Player auf „An“ gestellt", "„Nur verschlüsselt“ steht jetzt auf „An“: bis zum $end verschlüsselt",
            waiting = { de.ayutv.data.net.ProviderTls.throughout }) { it.withEncryption(de.ayutv.data.net.OnlyEncrypted.ON) }
    }

    /** Einstellung ändern und den Sender oder Film gleich noch einmal starten. [waiting]: Bei der Verbindung ist sie noch nicht angekommen. */
    private fun changeAndRestart(note: String, notice: String, waiting: () -> Boolean, change: (de.ayutv.data.AppSettings) -> de.ayutv.data.AppSettings) {
        searchingEncrypted = false
        val film = vod
        val channel = if (film == null) chosenChannel ?: playing else null
        // Eine Suche, die noch läuft, betrifft das nicht mehr.
        streamGeneration++
        fatalError = false
        retries = 0
        message = "Einen Moment …"
        val generation = streamGeneration
        lifecycleScope.launch {
            container.settings.update(change)
            // Die Einstellung kommt einen Augenblick später bei der Verbindung an.
            kotlinx.coroutines.withTimeoutOrNull(3_000) { while (waiting()) delay(30) }
            if (generation != streamGeneration || isFinishing || hidden || castingRemote) return@launch
            message = null
            failedVariants.clear()
            presenceNote(note)
            if (channel == null) restartStream()
            else {
                switchingVariant = true
                try { playChannel(channel) } finally { switchingVariant = false }
            }
            showNotice(notice, 6_000)
        }
    }

    private fun searchEncrypted(reason: String) {
        // Lief schon eine Ausweich-Fassung: Es geht um den Sender, den der Zuschauer gewählt hat.
        val channel = if (vod == null) chosenChannel ?: playing else null
        val url = vod?.url ?: channel?.url ?: return
        val generation = streamGeneration
        fun gone() = generation != streamGeneration || isFinishing || hidden || castingRemote
        fun giveUp() {
            fatalError = true
            message = if (isLive || isPhoneDevice) reason else "$reason\nOK versucht es noch einmal"
        }
        if (url in searchedEncrypted) return giveUp()
        message = "$reason\nSuche einen verschlüsselten Weg …"
        searchingEncrypted = true
        lifecycleScope.launch {
            val way = try { container.encryption.now(url, ::gone) } finally { if (generation == streamGeneration) searchingEncrypted = false }
            if (generation != streamGeneration || isFinishing) return@launch
            message = null
            // Nicht mehr zu sehen oder auf einem Fernseher: Beim Zurückkommen fängt er neu an.
            if (gone()) return@launch
            searchedEncrypted += url
            presenceNote(if (way) "Verschlüsselter Weg gefunden" else "Kein verschlüsselter Weg")
            if (!way) return@launch giveUp()
            failedVariants.clear()
            if (channel == null) restartStream(keepPaused = true)
            else {
                switchingVariant = true
                try { playChannel(channel) } finally { switchingVariant = false }
            }
        }
    }

    private fun retryLater() {
        val generation = streamGeneration
        handler.postDelayed({ if (generation == streamGeneration) restartStream(keepPaused = true) }, 800L * retries.coerceAtLeast(1))
    }

    /**
     * Das VPN ist weg, also ging nichts hinaus: weder Sender noch Film sind gestört. Warten, bis es wieder läuft, und dann ohne Tastendruck
     * weiter – ein Film blieb sonst nach drei Versuchen stehen, ein Sender rutschte auf eine andere Fassung.
     */
    private fun resumeWhenGateOpens() {
        val generation = streamGeneration
        message = GATE_CLOSED_TEXT
        presenceNote("VPN weg, Wiedergabe wartet")
        lifecycleScope.launch {
            // Immer mit Pause: Geht eine Verbindung trotz VPN an ihm vorbei, scheitert sie sofort wieder.
            do delay(1_000) while (generation == streamGeneration && !withContext(Dispatchers.IO) { de.ayutv.data.net.AppProxy.gateOpen() })
            if (generation != streamGeneration) return@launch
            presenceNote("VPN wieder da, Wiedergabe geht weiter")
            if (message == GATE_CLOSED_TEXT) message = null
            retries = 0
            restartStream(keepPaused = true)
        }
    }

    /** Player gerade nicht zu sehen (Startseite, Gerät schläft): Dann beginnt hier nichts Neues, [onStart] setzt an. */
    private var hidden = false

    /**
     * Nach Fehler oder Hintergrund neu starten: Live am Live-Rand (wichtig für HLS), Filme an derselben Stelle.
     * [keepPaused]: nach einem Fehler – hat der Zuschauer angehalten, bleibt es angehalten (der Film lief sonst von selbst los).
     */
    private fun restartStream(keepPaused: Boolean = false) {
        // Läuft es auf einem Fernseher, bleibt das Handy still (sonst nähme es dem Fernseher die Verbindung weg).
        if (castingRemote) return
        // Nicht zu sehen oder Fernseher aus: Ein noch geplanter Versuch startete den Sender sonst mit Ton im Hintergrund.
        if (hidden || stoppedForTvOff) return
        val p = player ?: return
        val play = !keepPaused || p.playWhenReady
        if (isLive) p.seekToDefaultPosition()
        p.prepare()
        p.playWhenReady = play
    }

    // ---------------------------------------------------------------- Live

    /** Fassungen dieses Senders, die schon ausgefallen sind (beim Wechsel auf die nächste Fassung). */
    private val failedVariants = HashSet<String>()
    private var switchingVariant = false
    /** Der selbst gewählte Sender – läuft gerade eine Ausweich-Fassung, geht es nach einem Ausfall wieder mit ihm los. */
    private var chosenChannel: ChannelEntity? = null
    private val failedChannels = FailedChannels()
    /**
     * Andere Sender mit derselben Übertragung (aus dem Sport-Guide: „auch auf …“). Fallen alle Fassungen des laufenden
     * Senders aus, geht es dort weiter. Gilt, bis man selbst einen anderen Sender wählt.
     */
    private var alternatives: List<String> = emptyList()
    private fun hasAlternative() = alternatives.any { it !in failedVariants && it != playing?.key }
    /** Neuverbindungen des Watchdogs (Zeitpunkte) beim jetzigen Sender: Hängt er wiederholt, ausweichen. */
    private val hangs = ArrayDeque<Long>()

    /**
     * Sender fällt aus: auf die nächste Fassung desselben Senders wechseln (HD → 4K → SD → Backup), statt
     * nur einen Fehler zu zeigen. Liefert false, wenn es keine gibt (dann zeigt der Aufrufer [reason]).
     */
    private fun tryNextVariant(
        reason: String, countFailure: Boolean = true,
        /** Nur Fassungen von einem anderen Server: Der Anbieter selbst ist gerade nicht zu erreichen. */
        elsewhere: Boolean = false,
        /** Auch keine andere Fassung läuft: Was dann? Ohne Angabe bleibt [reason] stehen. */
        exhausted: () -> Unit = { fatalError = true; message = reason },
    ): Boolean {
        // Diese Fassung ist ausgefallen: beim nächsten Mal weiter hinten einsortieren. Nicht, wenn nur der Decoder dieses
        // Geräts sie nicht schafft ([countFailure] false): Der Sender ist dann in Ordnung – etwa 4K, das das Handy nicht
        // dekodiert, der Fernseher beim Übertragen aber schon. Sonst bekäme auch der Fernseher nur noch HD.
        // Es zählt erst, wenn gleich danach etwas anderes läuft ([FailedChannels]): Sonst ist die Leitung oder der Anbieter weg.
        if (isLive && countFailure) playing?.let { failedChannels.failed(it.key, SystemClock.elapsedRealtime()) }
        if (vod != null || (!settings.mergeVariants && alternatives.isEmpty())) return false
        val channel = playing ?: return false
        failedVariants += channel.key
        val generation = streamGeneration
        val host = de.ayutv.data.net.AppProxy.hostOf(channel.url)
        fun fits(other: ChannelEntity) = !elsewhere || de.ayutv.data.net.AppProxy.hostOf(other.url) != host
        // Lief er noch gar nicht, ist auch bei der nächsten Fassung noch offen, ob sie läuft.
        val then = if (everReady) "läuft jetzt über" else "weiter mit"
        lifecycleScope.launch {
            val next = (if (settings.mergeVariants) container.content.variantsOf(channel).firstOrNull { it.key !in failedVariants && fits(it) } else null)
                // Keine Fassung mehr: ein anderer Sender mit derselben Übertragung (Sport), in dessen bester Fassung.
                ?: alternatives.firstOrNull { it !in failedVariants && it != channel.key }?.let { key ->
                    failedVariants += key
                    container.content.channel(key)?.let { runCatching { container.content.bestForSport(it) }.getOrDefault(it) }?.takeIf(::fits)
                }
            if (generation != streamGeneration || playing?.key != channel.key) return@launch
            if (next == null) {
                exhausted()
                return@launch
            }
            Log.i(TAG, "${channel.name} gestört ($reason), wechsle auf ${next.name}")
            switchingVariant = true
            try { playChannel(next) } finally { switchingVariant = false }
            // Mit Grund (z. B. „Decoder lehnt 4K ab“): sonst sähe man nur, dass plötzlich eine kleinere Fassung läuft.
            showNotice("${channel.name}: $reason – $then ${next.name}", 8_000)
            statusHistory += "${channel.name}: $reason → ${next.name}"
        }
        return true
    }

    /** Angebot im Bild: andere Fassung desselben Senders, weil die Quelle beim Anbieter stockt (OK schaltet um). */
    data class VariantOffer(val from: ChannelEntity, val to: ChannelEntity, val reason: String)
    var variantOffer by mutableStateOf<VariantOffer?>(null); private set
    /** Sender, für die in dieser Sitzung schon eine andere Fassung angeboten wurde (einmal je Sender). */
    private val variantOffered = HashSet<String>()
    /** Lange Wiederholungen des Anbieters nach dem Neuverbinden (Zeitpunkte) beim jetzigen Sender. */
    private val providerReplays = ArrayDeque<Long>()

    /**
     * Die Quelle beim Anbieter steht (Kurzbericht 12.12.: „Sendername“ 1 HD lieferte nach jedem Neuverbinden nur schon
     * Gesendetes, die UHD-Fassung lief sauber): Das Bild stockte wiederholt, und der Anbieter schickte mehrmals keine Daten
     * oder nur Wiederholungen. Dann die beste andere Fassung anbieten – nicht selbst wechseln (HD/UHD wählt der Zuschauer).
     */
    private fun offerSisterIfSourceStalls(reason: String) {
        val channel = playing ?: return
        if (!isLive || timeshifted || castingRemote || vod != null || channel.key in variantOffered || variantOffer != null) return
        val now = SystemClock.elapsedRealtime()
        while (providerReplays.isNotEmpty() && now - providerReplays.first() > DROP_WINDOW_MS) providerReplays.removeFirst()
        val silent = liveDrops.recent(DROP_WINDOW_MS).count { "keine Daten" in it.reason }
        val stalls = liveStalls.count { now - it < DROP_WINDOW_MS }
        if (!liveDrops.endedByProvider() && (stalls < 2 || silent + providerReplays.size < 3)) return
        variantOffered += channel.key
        val generation = streamGeneration
        lifecycleScope.launch {
            val sister = container.content.variantsOf(channel).firstOrNull { it.key != channel.key && it.key !in failedVariants } ?: return@launch
            if (generation != streamGeneration || playing?.key != channel.key) return@launch
            val offer = VariantOffer(channel, sister, reason)
            variantOffer = offer
            statusHistory += "${channel.name} $reason (Stocken $stalls×, keine Daten $silent×, Wiederholungen ${providerReplays.size}× in 10 Min.) – angeboten: ${sister.name}"
            handler.postDelayed({ if (variantOffer == offer) variantOffer = null }, VARIANT_OFFER_VISIBLE_MS)
        }
    }

    /** Angebot angenommen (OK oder Tippen): auf die andere Fassung, die stockende ans Ende der Reihe. */
    fun acceptVariantOffer() {
        val offer = variantOffer ?: return
        variantOffer = null
        if (playing?.key != offer.from.key) return
        de.ayutv.data.parse.ChannelQuality.recordFailure(offer.from.key)
        failedVariants += offer.from.key
        statusHistory += "${offer.from.name} → ${offer.to.name} (angenommen)"
        switchingVariant = true
        try { playChannel(offer.to) } finally { switchingVariant = false }
        showNotice("Läuft jetzt über ${offer.to.name}", 4_000)
    }

    fun dismissVariantOffer() {
        variantOffer = null
    }

    /** Seit wann der jetzige Sender läuft und wie viele Wiedergabefehler es da schon gab (für die Stabilitätswertung). */
    private var watchStartedAt = 0L
    private var watchErrorsAtStart = 0

    // Für den Kurzbericht (WatchLog): je Sender Ruckler, knappster Puffer, Datenrate und Netz.
    /** Gespult, Player noch nicht wieder bereit: Laden gilt nicht als Ruckler. */
    private var seekWaiting = false
    private var watchStalls = 0
    private var watchStallSeconds = 0
    private var watchMinBufferMs = -1L
    private var watchRateSum = 0L
    private var watchRateSeconds = 0
    private var watchRateLow = 0L
    /** Zeit und Bytezähler der letzten [RATE_WINDOW_MS] Wiedergabe (für [watchRateLow]). */
    private val watchRateWindow = ArrayDeque<LongArray>()
    /** Zähler beim Start: Läuft ein Film gar nicht an, steht im Kurzbericht, wie viel trotzdem ankam. */
    private var watchBytesAtStart = 0L
    private var watchRequestsAtStart = 0L
    /** Seit dem Start wurde ein Bild gezeigt. */
    private var watchPictureSeen = false
    /** Tonweg, der seit dem Start wirklich lief (auch wenn die Engine gerade neu ansetzt). */
    private var watchAudioDecoder = ""
    private var watchNet = ""
    private var watchWorstRssi = 0
    private var watchTicks = 0
    private var watchLastError = ""
    /** Erster Fehler am Sender: Bei vielen Fehlern hintereinander ist er meist die Ursache, der letzte nur die Folge. */
    private var watchFirstError = ""
    /** Wirklich geschaut (Bild läuft oder lädt), ohne Pausen und Zeit im Hintergrund. */
    private var watchActiveMs = 0L

    /** Geschaute Zeit seit [watchStartedAt]: höchstens die verstrichene Zeit, Pausen nicht mitgezählt. */
    private fun watchedSinceStart(): Long =
        (SystemClock.elapsedRealtime() - watchStartedAt).coerceAtMost(watchActiveMs + 1_000).coerceAtLeast(0L)

    private fun resetWatchStats() {
        seekWaiting = false
        watchStalls = 0
        watchStallSeconds = 0
        watchMinBufferMs = -1L
        watchRateSum = 0L
        watchRateSeconds = 0
        watchRateLow = 0L
        watchRateWindow.clear()
        netRateBps = 0L
        watchBytesAtStart = de.ayutv.player.dna.engine.NetRate.total()
        watchRequestsAtStart = de.ayutv.player.dna.engine.NetRate.requests()
        watchPictureSeen = false
        watchAudioDecoder = ""
        watchTicks = 0
        watchLastError = ""
        watchFirstError = ""
        watchActiveMs = 0L
        speechRounds = 0
        speechCpuMs = 0L
        val net = de.ayutv.data.net.NetInfo.sample(this)
        watchNet = net.label
        watchWorstRssi = net.rssi
    }

    /** Jede Sekunde (Sender, Film, Serie): Hänger-Dauer, Puffer, Datenrate; Netz jede Minute. */
    private fun sampleWatch(p: Player, waiting: Boolean) {
        if (watchStartedAt == 0L) return
        watchTicks++
        if (waiting) watchStallSeconds++
        // Erst nach dem Einschwingen (20 s): Davor ist der Puffer noch im Aufbau und die Datenrate geschätzt.
        if (SystemClock.elapsedRealtime() - watchStartedAt < 20_000) return
        // Knappster Puffer nicht, wenn der Rest des Films schon geladen ist: Zum Ende hin läuft der Vorrat planmäßig auf 0
        // (Kurzbericht 10.12.: „Puffer am knappsten 0 s“ bei einer Folge ohne einen einzigen Ruckler – es war ihr Ende).
        val duration = p.duration
        val loadedToEnd = !isLive && duration != C.TIME_UNSET && duration > 0 && p.bufferedPosition >= duration - END_LOADED_SLACK_MS
        if (p.isPlaying && !loadedToEnd) {
            val buffered = p.totalBufferedDuration
            if (watchMinBufferMs < 0 || buffered < watchMinBufferMs) watchMinBufferMs = buffered
            val rate = stats.bandwidth
            if (rate > 0) {
                watchRateSum += rate
                watchRateSeconds++
            }
            // Tiefster Wert über eine Spanne: Sender, die in Abschnitten von 10 s kommen, stehen zwischendurch immer bei 0.
            val total = de.ayutv.player.dna.engine.NetRate.total()
            val now = SystemClock.elapsedRealtime()
            watchRateWindow.addLast(longArrayOf(now, total))
            while (watchRateWindow.size > 2 && now - watchRateWindow[1][0] >= RATE_WINDOW_MS) watchRateWindow.removeFirst()
            val (since, before) = watchRateWindow.first()
            if (now - since >= RATE_WINDOW_MS) {
                val low = (total - before) * 8_000 / (now - since)
                if (watchRateLow == 0L || low < watchRateLow) watchRateLow = low
            }
        } else watchRateWindow.clear()
        // Bildrate nachprüfen (nach 30 s, dann alle 5 min): Nach Neuverbindungen lief 4K mit 50 fps eine Stunde lang auf
        // 59,94 Hz (Kurzbericht 28.11., 15:40), weil nur beim ersten Messen umgeschaltet wurde. Ob tatsächlich umgeschaltet
        // wird, entscheiden die schonenden Regeln (FrameRatePolicy): Ist der Fernseher von selbst zurückgesprungen, gibt
        // es höchstens einen weiteren Versuch, frühestens nach 5 min; einen nicht angenommenen Modus gar keinen.
        if (afrActive && (watchTicks == 30 || watchTicks % 300 == 0) && p.isPlaying && !displaySwitching()) {
            val fps = stats.frameRate
            val pal = fps in 24.5f..25.5f || fps in 49.5f..50.5f
            if (pal && frameRateMatcher.currentRefreshRate() in 59f..61f) frameRateMatcher.match(fps, isLive)
        }
        // „Fest 50 Hz“ ebenso, zur Sicherheit: Sonst kümmert sich FrameRateMatcher.keepFixed laufend darum.
        if (afrFixed && (watchTicks == 30 || watchTicks % 300 == 0) && !displaySwitching() &&
            !FrameRatePolicy.fits(frameRateMatcher.currentRefreshRate(), FrameRateMatcher.FIXED_FPS)
        ) frameRateMatcher.matchFixed()
        if (watchTicks % 60 == 0) {
            val net = de.ayutv.data.net.NetInfo.sample(this)
            if (net.rssi < 0 && (watchWorstRssi == 0 || net.rssi < watchWorstRssi)) watchWorstRssi = net.rssi
        }
    }

    /** Für „Best of“: wie lange der Sender lief und wie oft dabei die Verbindung abbrach. Erst ab einer Minute. */
    private fun recordWatch() {
        // Filme und Serien auch ins Wiedergabe-Protokoll (ab 10 s): Kurzbericht 21.11. – der Fernseher hing beim Start
        // einer 4K-Serie, im Bericht stand davon nichts (nur Sender wurden gezählt).
        if (!isLive) {
            if (watchStartedAt == 0L) return
            val watched = watchedSinceStart()
            val sinceStart = SystemClock.elapsedRealtime() - watchStartedAt
            watchStartedAt = 0L
            if (watched >= 10_000 && vodTitle.isNotBlank()) logWatch(de.ayutv.data.parse.WatchLog.VOD_PREFIX + vodTitle, watched, sinceStart)
            return
        }
        val channel = playing ?: return
        if (watchStartedAt == 0L) return
        val watched = watchedSinceStart()
        val sinceStart = SystemClock.elapsedRealtime() - watchStartedAt
        watchStartedAt = 0L
        // Datenrate des Senders merken (ab 20 s Schauen ist die Schätzung eingeschwungen): Bei doppelten Sendern gewinnt
        // bei gleicher Auflösung die Fassung, die der Anbieter mit mehr Daten (schärfer) schickt.
        // Das Mittel, nicht der letzte Wert: Der ist der Empfang genau beim Umschalten – nach einer Neuverbindung ein Schub
        // (Kurzbericht 23.12.: 34,8 statt 14,8 Mbit/s), in einer Lücke fast nichts. So gewann mal die falsche Fassung.
        if (watched >= 20_000 && watchRateSeconds >= RATE_MIN_SECONDS) {
            de.ayutv.data.parse.ChannelQuality.recordBitrate(channel.key, (watchRateSum / watchRateSeconds / 1000).toInt())
        }
        if (watched >= 30_000) logWatch(channel.name, watched, sinceStart)
        if (watched < 60_000) return
        de.ayutv.data.parse.ChannelQuality.recordWatch(channel.key, watched, liveDrops.count + (playerErrors - watchErrorsAtStart))
    }

    /** Gewählter Sender, auf dessen erstes Bild der Zuschauer wartet; null = es ist da. */
    private var opening: de.ayutv.data.parse.OpenLog.Opening? = null

    /** Das erste Bild ist da, oder der Zuschauer wartet nicht länger: für den Kurzbericht festhalten, ob und wie schnell der Sender aufging. */
    private fun closeOpening() {
        val done = opening ?: return
        opening = null
        notedTrouble = null
        val entry = done.close(
            SystemClock.elapsedRealtime(), picture = watchPictureSeen, sound = everReady && player?.videoFormat == null,
            shown = playing?.name.orEmpty(), route = de.ayutv.data.parse.WatchLog.routeKind(routeText(live = false)),
        ) ?: return
        val file = java.io.File(filesDir, de.ayutv.data.Diagnostics.OPEN_FILE)
        container.scope.launch(Dispatchers.IO) {
            runCatching {
                synchronized(de.ayutv.data.parse.OpenLog) {
                    file.writeSealed(de.ayutv.data.parse.OpenLog.append(file.sealedLines(), entry, System.currentTimeMillis()).joinToString("\n") + "\n")
                }
            }
        }
    }

    /** Eine Zeile ins Wiedergabe-Protokoll des Kurzberichts (klein, nur auf dem Gerät, höchstens 60 Einträge / 48 h). */
    private fun logWatch(name: String, watchedMs: Long, sinceStartMs: Long = watchedMs) {
        // Trennungen über die ganze Zeit seit dem Start zählen, auch in Pausen (Zeitversatz): Der Mitschnitt läuft weiter.
        val recentDrops = liveDrops.recent(sinceStartMs)
        val drops = recentDrops.groupingBy { de.ayutv.data.parse.WatchLog.kindOf(it.reason) }.eachCount()
        // Häufigster Grund unter „andere“: Im Kurzbericht stand nur die Anzahl (28.11.: „andere 11“), nicht, was es war.
        val otherReason = recentDrops.map { it.reason }.filter { de.ayutv.data.parse.WatchLog.kindOf(it) == de.ayutv.data.parse.WatchLog.KIND_OTHER }
            .groupingBy { it }.eachCount().maxByOrNull { it.value }?.let { (reason, count) -> "$reason ($count×)" }.orEmpty()
        val entry = de.ayutv.data.parse.WatchLog.Entry(
            at = System.currentTimeMillis(), channel = name, watchedS = (watchedMs / 1000).toInt(),
            height = stats.height, fps = stats.frameRate, displayHz = stats.displayHz.takeIf { it > 0f } ?: frameRateMatcher.currentRefreshRate(),
            codec = stats.videoCodec, avgKbps = if (watchRateSeconds > 0) (watchRateSum / watchRateSeconds / 1000).toInt() else 0,
            lowKbps = (watchRateLow / 1000).toInt(), minBufferS = if (watchMinBufferMs < 0) -1 else (watchMinBufferMs / 1000).toInt(),
            stalls = watchStalls, stallS = watchStallSeconds, drops = drops, droppedFrames = stats.droppedFrames,
            startMs = stats.startupMs.toInt(), errors = playerErrors - watchErrorsAtStart,
            route = routeText(live = false), net = watchNet, worstRssi = watchWorstRssi,
            audio = if (stats.audioCodec.isBlank()) "" else listOfNotNull(
                stats.audioCodec, stats.audioChannels.takeIf { it > 0 }?.let { "${it}ch" },
                // Durchreichen hat auch einen Namen („Durchreichen an Receiver (AC3)“) – zählte bisher als „im Gerät“
                // (Kurzbericht 21.11.: alle 17 Sender „Ton im Gerät dekodiert“, obwohl Dolby durchgereicht wurde).
                // Ohne Namen lief gar kein Ton an (Kurzbericht 22.12.: Film ohne Bild stand mit „durchgereicht“ im Protokoll).
                when {
                    watchAudioDecoder.isBlank() -> "nicht gestartet"
                    watchAudioDecoder.startsWith("Durchreichen") -> "durchgereicht"
                    else -> "im Gerät"
                },
            ).joinToString(" "),
            lastError = watchLastError,
            firstError = watchFirstError,
            // Ohne Start fehlte bisher jede Zahl (Kurzbericht 23.12.: Film mit 0,4 Mbit/s auf dem Schirm, im Bericht nichts davon).
            notStarted = if (isLive || watchPictureSeen) "" else de.ayutv.data.parse.WatchLog.arrived(
                de.ayutv.player.dna.engine.NetRate.total() - watchBytesAtStart,
                de.ayutv.player.dna.engine.NetRate.requests() - watchRequestsAtStart, sinceStartMs,
            ),
            otherDrop = otherReason,
            // Dazu, wie viel die Ausrichtung am Ton nebenbei rechnete (Kurzbericht 05.12.: verworfene Bilder fast nur dort).
            dropDetail = listOf(dna?.dropDetail().orEmpty(), speechWorkDetail()).filter { it.isNotBlank() }.joinToString(", "),
            afr = frameRateReason(),
        )
        val file = java.io.File(filesDir, de.ayutv.data.Diagnostics.WATCH_FILE)
        container.scope.launch(Dispatchers.IO) {
            runCatching {
                synchronized(de.ayutv.data.parse.WatchLog) {
                    val lines = file.sealedLines()
                    file.writeSealed(de.ayutv.data.parse.WatchLog.append(lines, entry, System.currentTimeMillis()).joinToString("\n") + "\n")
                }
            }
        }
    }

    // ---------------------------------------------------------------- Schnellumschalter

    /** Leiste mit zuletzt gesehenen Sendern und Favoriten (◀ halten); null = zu. */
    var quickZap by mutableStateOf<List<ChannelEntity>?>(null); private set
    var quickIndex by mutableIntStateOf(0); private set
    private var quickOpenedThisPress = false
    private var quickHide: kotlinx.coroutines.Job? = null

    private fun openQuickZap() {
        lifecycleScope.launch {
            val current = playing?.key
            val recent = runCatching { container.db.history().recentLiveKeys(20) }.getOrDefault(emptyList())
                .mapNotNull { container.db.channels().byKey(it) }
            val favorites = runCatching { container.content.zapList(null, favoritesOnly = true, merge = settings.mergeVariants) }.getOrDefault(emptyList())
            val list = (listOfNotNull(previousChannel) + recent + favorites).filter { it.key != current }.distinctBy { it.key }.take(16)
            if (list.isEmpty()) {
                openChannelList()
                return@launch
            }
            quickZap = list
            quickIndex = 0
            armQuickHide()
        }
    }

    private fun armQuickHide() {
        quickHide?.cancel()
        quickHide = lifecycleScope.launch {
            delay(6_000)
            quickZap = null
        }
    }

    /** Tasten, solange die Schnellwahl offen ist: ◀ ▶ wählen, OK schaltet um, Zurück schließt. */
    private fun handleQuickKey(event: KeyEvent): Boolean {
        val list = quickZap ?: return false
        val code = event.keyCode
        if (event.action != KeyEvent.ACTION_DOWN) {
            if (code == KeyEvent.KEYCODE_DPAD_LEFT) quickOpenedThisPress = false
            return code in setOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_BACK)
        }
        when (code) {
            KeyEvent.KEYCODE_DPAD_LEFT -> if (!quickOpenedThisPress) quickIndex = (quickIndex - 1).coerceAtLeast(0)
            KeyEvent.KEYCODE_DPAD_RIGHT -> quickIndex = (quickIndex + 1).coerceAtMost(list.size - 1)
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                val target = list.getOrNull(quickIndex)
                quickZap = null
                quickHide?.cancel()
                target?.let { playChannel(it) }
                return true
            }
            KeyEvent.KEYCODE_BACK -> {
                quickZap = null
                quickHide?.cancel()
                return true
            }
            else -> {
                // Andere Tasten (Umschalten, Menü …) schließen die Leiste und wirken wie gewohnt.
                quickZap = null
                return false
            }
        }
        armQuickHide()
        return true
    }

    /** Zum vorherigen Sender; null, wenn es keinen gibt. */
    fun backZap(): Unit? {
        val previous = previousChannel?.takeIf { it.key != playing?.key } ?: return null
        playChannel(previous)
        showNotice("◀ Zurück: ${previous.name}", 2_500)
        return Unit
    }

    fun playChannel(channel: ChannelEntity) {
        // Schon wieder verlassen (Sender noch gar nicht geladen): nichts mehr öffnen.
        if (handover.leaving) return
        val p = ensureEngineFor(channel.key, channel.name, adaptLiveUrl(channel.url)) ?: return
        if (castTarget == null && activeTv == null) freeConnection()
        recordWatch()
        watchStartedAt = SystemClock.elapsedRealtime()
        watchErrorsAtStart = playerErrors
        resetWatchStats()
        // Eine andere Fassung gehört noch zum selben Versuch: Gewählt hat der Zuschauer nur einmal.
        if (!switchingVariant) {
            closeOpening()
            if (!castingRemote) opening = de.ayutv.data.parse.OpenLog.Opening(channel.name, System.currentTimeMillis(), SystemClock.elapsedRealtime())
            chosenChannel = channel
            slowRetries = 0
            failedVariants.clear()
            // Selbst einen anderen Sender gewählt (nicht eine der Ausweich-Übertragungen): kein Ausweichen mehr.
            if (channel.key !in alternatives && playing != null) alternatives = emptyList()
        }
        hangs.clear()
        // Selbst einen Sender gewählt: vorher gedrückte ▲ ▼ gelten nicht mehr (beim ersten Sender noch).
        if (playing != null) waitingZap = 0
        // Beim Ausweichen auf eine andere Fassung bleibt der Sender derselbe: kein „vorheriger Sender“.
        if (!switchingVariant) playing?.takeIf { it.key != channel.key }?.let { previousChannel = it }
        playing = channel
        current = channel
        // Verzögerte Wiederholungen und Rückrufe vom vorigen Sender dürfen den neuen nicht treffen.
        handler.removeCallbacksAndMessages(null)
        zapJob?.cancel()
        zapJob = null
        zapTarget = null
        streamGeneration++
        resetStreamState()
        retries = 0
        triedHls = false
        message = null
        notice = null
        zapStartedAt = SystemClock.elapsedRealtime()
        stats = StreamStats()
        if (cushionActive) {
            cushionActive = false
            p.setPlaybackSpeed(1f)
        }
        headers?.userAgent = channel.userAgent ?: settings.userAgent
        // Bildwiederholrate NICHT zurücksetzen: Sonst schaltet der Fernseher bei jedem Zappen zweimal
        // um (zurück auf Standard, dann wieder auf 50 Hz) und wird jedes Mal kurz schwarz. Ein für den vorigen Sender
        // geplanter Wechsel fällt weg; der neue Sender muss erst eine Weile laufen.
        frameRateMatcher.onContentStart(live = true)

        loadSourceAvSync()
        val url = adaptLiveUrl(channel.url)
        leaveTimeshift()
        // Läuft es auf einem Fernseher, spielt das Handy nicht mit: Es ist dann die Fernbedienung, und viele Konten
        // erlauben nur eine Verbindung (die braucht der Fernseher).
        val remote = castingRemote
        liveDrops.clear()
        seenDrops = 0
        dropInfo = ""
        clearStreamInfo()
        stopLiveTranslation()
        // Zurück auf einen Sender mit Untertiteln: auch dort wieder von selbst übersetzen. Lief dazwischen einer ohne
        // Untertitel, galt der vorige weiter als „schon eingeschaltet“, und die Übersetzung blieb aus.
        autoLiveSubtitlesFor = null
        embedded?.clear()
        if (!remote) {
            presetFromMemory(p)
            p.setMediaItem(mediaItem(url, guessMime(url)))
            // Schließt der Server die Verbindung (bei IPTV alltäglich), baut der Player die nächste schon
            // auf, während der Puffer noch läuft: nahtlos weiter statt Standbild und Neustart.
            p.repeatMode = Player.REPEAT_MODE_ONE
            // Inzwischen verlassen (Startseite gedrückt, während der Sender noch gesucht wurde): erst beim Zurückkommen.
            if (!hidden) p.prepare()
            p.playWhenReady = true
            matchKnownFrameRate(channel.key, live = true)
            showOverlay(Overlay.INFO)
        } else {
            p.stop()
        }

        loadChannelInfo(channel)
        checkConnectionLimit(channel)
        container.scope.launch { container.content.recordLive(channel) }
        checkMobileData()
        preferSmallVariant(channel)
        // Läuft gerade auf einem Fernseher: den neuen Sender direkt dort weiterspielen (DLNA, DnA-TV, Chromecast) –
        // ohne erneute Auswahl des Fernsehers.
        val tv = castTarget
        when {
            tv != null -> castTo(tv, switching = true)
            castingToDnaTv -> forwardToDnaTv(channel)
            else -> castingTo?.let { startCasting(it) }
        }
    }

    // ---------------------------------------------------------------- Zeitversatz (Live anhalten)

    /** Live: Pause hält das Bild an, der Sender wird weiter zwischengespeichert. Erneut drücken spielt genau dort weiter. */
    private fun toggleLivePause(code: Int) {
        val p = dna ?: return
        commitShift()
        dnaToggleLivePause(p, code)
        showOverlay(Overlay.INFO)
    }

    /** Zurück- oder vorspulen; über das Live-Bild hinaus geht es wieder live. */
    private fun shiftLive(deltaMs: Long) {
        val p = dna ?: return
        dnaShiftLive(p, deltaMs)
        showOverlay(Overlay.INFO)
    }

    /** Wieder live (aus dem Zwischenspeicher, ohne neue Verbindung zum Anbieter). */
    private fun goLive() {
        val p = dna ?: return
        dropShift()
        dnaGoLive(p)
        showOverlay(Overlay.INFO)
    }

    private fun leaveTimeshift() {
        dropShift()
        timeshifted = false
        timeshiftErrors = 0
        behindLiveMs = 0
    }

    private fun setLiveItem(p: Player, channel: ChannelEntity) {
        val url = adaptLiveUrl(channel.url)
        p.setMediaItem(mediaItem(url, guessMime(url)))
        p.repeatMode = Player.REPEAT_MODE_ONE
    }

    private fun updateTimeshiftState(p: Player) {
        val ts = dnaTimeshift
        rewindableMs = ts?.rewindableMs ?: 0L
        val at = pendingShift ?: if (timeshifted) dnaShownRealtime(p) else null
        behindLiveMs = if (at != null && ts != null) (SystemClock.elapsedRealtime() - at).coerceIn(0L, rewindableMs) else 0L
    }

    /**
     * Läuft beim selben Anbieter eine Aufnahme und erlaubt das Konto nur eine Verbindung, gleich sagen,
     * warum das Bild ausbleibt (sonst sieht es aus wie ein kaputter Sender).
     */
    private fun checkConnectionLimit(channel: ChannelEntity) {
        if (container.accountLimits.maxConnections(channel.playlistId) != 1) return
        val running = container.recordings.all.value.filter { it.state == Recording.State.RUNNING && it.kind == Recording.Kind.RECORDING }
        if (running.isEmpty()) return
        lifecycleScope.launch {
            val busy = running.any { r -> r.channelKey?.let { container.content.channel(it) }?.playlistId == channel.playlistId }
            if (!busy || current?.key != channel.key) return@launch
            val text = "Gerade läuft eine Aufnahme, und dein Konto erlaubt nur 1 Verbindung. Dieser Sender startet erst, wenn die Aufnahme fertig ist."
            message = text
            handler.postDelayed({ if (message == text) message = null }, 8_000)
        }
    }

    /** EPG und Favorit für die Infoleiste; eine ältere Abfrage überschreibt nie die des neuen Senders. */
    private fun loadChannelInfo(channel: ChannelEntity) {
        infoJob?.cancel()
        infoJob = lifecycleScope.launch {
            // Titel und Partie gleich im Hintergrund bestimmen (siehe ProgrammeLabels): In der Infoleiste sperrte das die Bedienung.
            nowNext = container.content.upcoming(channel, 3).also { de.ayutv.data.parse.ProgrammeLabels.prepare(it) }
            isFavorite = container.db.favorites().isFavorite(channel.key)
        }
    }

    /**
     * Einmal drücken schaltet sofort um. Schnell hintereinander gedrückt wandert nur die Anzeige mit,
     * umgeschaltet wird kurz nach dem letzten Druck: Sonst öffnet jeder Druck eine Verbindung, und
     * Anbieter mit nur einer erlaubten Verbindung sperren kurz (403).
     */
    private fun zap(step: Int) {
        val list = channels
        // Der Sender läuft schon, die Liste (evtl. zehntausende Einträge) lädt noch. Früher verfiel der Tastendruck.
        if (list.isEmpty()) {
            waitingZap += step
            return
        }
        val from = zapTarget ?: current ?: return
        if (list.size < 2) return
        val index = list.indexOfFirst { it.key == from.key }.coerceAtLeast(0)
        val target = list[Math.floorMod(index + step, list.size)]
        val now = SystemClock.elapsedRealtime()
        val burst = holding || now - lastZapAt < ZAP_BURST_MS
        lastZapAt = now
        if (!burst && zapJob == null) {
            playChannel(target)
            return
        }
        zapTarget = target
        previewChannel(target)
        zapJob?.cancel()
        zapJob = lifecycleScope.launch {
            awaitRelease(ZAP_COMMIT_MS)
            zapJob = null
            zapTarget = null
            playChannel(target)
        }
    }

    /** Die Senderliste ist da: nachholen, was inzwischen gedrückt wurde (▲ ▼, Liste geöffnet). */
    private fun zapListLoaded(list: List<ChannelEntity>) {
        // Inzwischen schon eine Kategorie gewählt: deren Liste bleibt.
        if (channels.isEmpty()) channels = list
        if (overlay == Overlay.CHANNELS) lifecycleScope.launch { nowPlayingMap = nowPlayingOf(channels) }
        val steps = waitingZap
        waitingZap = 0
        if (steps == 0) return
        Log.i(TAG, "Umschalten nachgeholt: Senderliste erst jetzt geladen (${list.size} Sender)")
        zap(steps)
    }

    /** Infoleiste zeigt schon den Zielsender, der Player bleibt noch beim alten. */
    private fun previewChannel(channel: ChannelEntity) {
        current = channel
        showOverlay(Overlay.INFO)
        loadChannelInfo(channel)
    }

    private fun adaptLiveUrl(url: String): String =
        if (settings.liveFormat == LiveFormat.HLS && "/live/" in url && url.endsWith(".ts") &&
            de.ayutv.data.net.AppProxy.hostOf(url).let { it == null || it !in noHlsHosts }
        ) url.removeSuffix(".ts") + ".m3u8" else de.ayutv.data.net.ProviderTls.playable(url)

    /** Läuft gerade die HLS-Fassung eines eigentlich als MPEG-TS gelieferten Senders (Einstellung „Live-Format: HLS“ oder nur so verschlüsselt)? */
    private fun playingAdaptedHls(p: Player): Boolean {
        val channelUrl = playing?.url ?: return false
        val now = p.currentMediaItem?.localConfiguration?.uri?.toString() ?: return false
        return channelUrl.endsWith(".ts") && now.endsWith(".m3u8")
    }

    fun toggleFavorite() {
        val channel = current ?: return
        lifecycleScope.launch { isFavorite = container.content.toggleFavorite(channel.key) }
    }

    /**
     * Live-TV: Zurück öffnet links die Senderliste, das Bild läuft rechts klein weiter. Ein Sender (auch derselbe)
     * holt es wieder ins Vollbild; noch einmal Zurück verlässt den Player.
     */
    var miniVideo by mutableStateOf(false)
        private set

    private fun openMiniChannelList() {
        miniVideo = true
        openChannelList()
    }

    /** Das Loslassen der OK-Taste, die gerade die Senderliste geöffnet hat, nicht an die Liste weitergeben. */
    private var swallowOkUp = false

    /** Senderliste zeigt die Kategorien (‹ oben links oder ◀): eine wählen lädt deren Sender. */
    var groupMode by mutableStateOf(false); private set
    var groupChoices by mutableStateOf<List<Pair<String?, String>>>(emptyList()); private set

    fun showGroups() {
        groupMode = true
        lifecycleScope.launch {
            val groups = runCatching { container.content.groups.first() }.getOrDefault(emptyList())
            // Eigene Gruppen wie in Live TV gleich nach den Favoriten – sie fehlten hier, und waren alle anderen Gruppen
            // ausgeblendet, war die Liste bis auf Favoriten und „Alle Sender“ leer.
            val own = runCatching { container.content.customGroups.first() }.getOrDefault(emptyList())
            groupChoices = listOf<Pair<String?, String>>(FAVORITES_GROUP to "★ Favoriten") +
                own.map { de.ayutv.data.repo.customGroupKey(it.id) to "📁 ${it.name}  ·  ${it.count}" } +
                listOf<Pair<String?, String>>(null to "Alle Sender") +
                groups.map { it.name to "${it.name}  ·  ${it.count}" }
        }
    }

    fun hideGroups() {
        groupMode = false
    }

    /** Andere Kategorie: deren Sender in die Liste (Zappen mit ▲ ▼ folgt ihr). */
    fun switchGroup(group: String?) {
        groupMode = false
        // Schnell noch einmal gewählt: Die ältere Liste darf die neue nicht überschreiben („Alle Sender“ lädt länger als eine Kategorie).
        groupJob?.cancel()
        groupJob = lifecycleScope.launch {
            val favoritesOnly = group == FAVORITES_GROUP
            val name = if (favoritesOnly) null else group
            val list = attempt { container.content.zapList(name, favoritesOnly, merge = settings.mergeVariants) }.getOrDefault(emptyList())
            if (list.isEmpty()) {
                showNotice("Keine Sender in dieser Kategorie")
                return@launch
            }
            listTitle = when {
                favoritesOnly -> "★ Favoriten"
                name != null -> container.content.groupLabel(name)
                else -> "Alle Sender"
            }
            channels = list
            nowPlayingMap = nowPlayingOf(list)
        }
    }

    /** Laufende Sendungen; die Texte rund um den laufenden Sender (dort öffnet sich die Liste) sind schon fertig. */
    private suspend fun nowPlayingOf(list: List<ChannelEntity>): Map<String, ProgrammeEntity?> {
        val running = container.content.nowPlaying(list)
        val at = list.indexOfFirst { it.key == current?.key }.coerceAtLeast(0)
        de.ayutv.data.parse.ProgrammeLabels.prepare(list.subList((at - 8).coerceAtLeast(0), (at + 16).coerceAtMost(list.size)).mapNotNull { running[it.epgId] })
        return withContext(Dispatchers.Default) { list.mapNotNull { it.epgId }.associateWith { running[it] } }
    }

    fun openChannelList() {
        showOverlay(Overlay.CHANNELS)
        lifecycleScope.launch { nowPlayingMap = nowPlayingOf(channels) }
    }

    fun closeOverlay() {
        overlay = Overlay.NONE
        groupMode = false
        miniVideo = false
        syncPanel = false
        // Beim nächsten Öffnen wieder das normale Menü, nicht die Unterauswahl von vorhin.
        epgPicker = false
        pipChoices = null
        menuPage = null
    }

    private fun onDigit(digit: Int) {
        numberInput = (numberInput + digit).takeLast(4)
        numberJob?.cancel()
        // Kann keine Sendernummer mit dieser Eingabe weitergehen, sofort umschalten statt 1,5 s zu warten.
        val typed = numberInput
        val custom = container.channelNumbers.all.value.values.map { it.number }
        val canGrow = channels.isEmpty() || (channels.map { it.number } + custom).any { n ->
            n.toString().let { it.length > typed.length && it.startsWith(typed) }
        }
        numberJob = lifecycleScope.launch {
            if (canGrow) delay(1_500)
            val number = numberInput.toIntOrNull()
            numberInput = ""
            // Eigene Sendernummern zuerst: Die Playlist kann dieselbe Nummer noch für einen anderen Sender haben.
            val target = number?.let { n ->
                container.channelNumbers.keyFor(n)?.let { key -> channels.firstOrNull { it.key == key } ?: container.content.channel(key) }
                    ?: channels.firstOrNull { it.number == n } ?: container.content.channelByNumber(n)
            }
            if (target != null) playChannel(target) else showNotice("Kein Sender mit Nummer $number", 3_000)
        }
    }

    /**
     * Gemerkte Bildrate dieses Senders oder Films: Filme schalten damit schon beim Start um, solange der Stream noch
     * lädt. Bei Sendern planen die Regeln den Wechsel erst, wenn der Sender eine Weile läuft (nie beim Durchzappen).
     * Keine Schätzung mehr für unbekannte Sender (früher: Rate des zuletzt geschauten): Stimmte sie nicht, schaltete der
     * Fernseher zweimal um. Die Messung kommt rechtzeitig.
     */
    private fun matchKnownFrameRate(key: String, live: Boolean) {
        if (!settings.matchFrameRate || afrFixed || (live && settings.frameRateFilmsOnly)) return
        val fps = container.playerMemory.frameRate(key)
        if (fps > 0f) frameRateMatcher.match(fps, live)
    }

    // ---------------------------------------------------------------- VOD

    private fun startVod(request: VodRequest, resumeMs: Long) {
        if (handover.leaving) return
        val p = ensureEngineFor(request.key, request.title) ?: return
        loadSourceAvSync()
        watchStartedAt = SystemClock.elapsedRealtime()
        watchErrorsAtStart = playerErrors
        resetWatchStats()
        if (castTarget == null && activeTv == null) freeConnection()
        // Neuer Film/neue Folge: auf dem Fernseher an derselben Stelle wie hier beginnen.
        castStartPositionMs = resumeMs
        headers?.userAgent = settings.userAgent
        streamGeneration++
        resetStreamState()
        // Schon einmal geladene oder übersetzte Untertitel stehen im Menü sofort bereit.
        subtitleFiles.clear()
        subtitleFiles.putAll(container.subtitles.cachedAll(request.key))
        embedded?.clear()
        if (heardSpeechKey != request.key) {
            heardSpeech.clear()
            audioAhead.reset()
        }
        heardSpeechKey = request.key
        loadedLanguages = subtitleFiles.keys.toList()
        presetFromMemory(p)
        p.setMediaItem(vodItem(request), resumeMs.coerceAtLeast(0))
        if (!hidden) p.prepare()
        p.playWhenReady = true
        frameRateMatcher.onContentStart(live = false)
        matchKnownFrameRate(Episodes.seriesKeyOf(request.key) ?: request.key, live = false)
        showOverlay(Overlay.CONTROLS)
        if (request.kind == HistoryKind.EPISODE) episodes.prepare(request)
        checkMobileData()
        progressJob?.cancel()
        progressJob = lifecycleScope.launch {
            var tick = 0
            de.ayutv.BackgroundErrors.restarting {
                while (true) {
                    if (pendingSeekMs == C.TIME_UNSET) positionMs = p.currentPosition
                    durationMs = p.duration.takeIf { it != C.TIME_UNSET } ?: 0L
                    if (request.kind == HistoryKind.EPISODE) {
                        episodes.update(request)
                        prefetchNextSubtitles()
                    }
                    if (++tick % 15 == 0) saveProgress()
                    delay(1_000)
                }
            }
        }
    }

    // ---------------------------------------------------------------- Serien

    /** Folge, für die die Untertitel-Suche schon läuft (siehe [prefetchNextSubtitles]). */
    private var nextSubtitlesPrefetched: String? = null

    /**
     * In den letzten [NEXT_SUBTITLE_PREFETCH_MS] einer Folge die Untertitel der nächsten schon bei OpenSubtitles suchen
     * (nur Abfragen, kein Download, keine Verbindung zum Film). Beim Start der nächsten Folge steht die Trefferliste dann
     * schon fest – Rückmeldung 12.12.: Untertitel bei Serien sollen schneller da sein. Gleiche Sprache wie beim Start.
     */
    private fun prefetchNextSubtitles() {
        val next = episodes.nextEpisode ?: return
        val nextKey = Episodes.key(next.series.key, next.episode.id)
        if (nextSubtitlesPrefetched == nextKey || castingRemote) return
        val duration = durationMs
        val position = positionMs
        if (duration <= 0 || position < duration / 2 || duration - position > NEXT_SUBTITLE_PREFETCH_MS) return
        if (!settings.onlineSubtitlesEnabled) return
        val remembered = memoryKey()?.let { container.playerMemory.get(it) }
        if (remembered?.textOff == true || !settings.subtitlesAutoOn && remembered?.load == null) return
        val language = remembered?.load ?: settings.subtitleLanguage
        nextSubtitlesPrefetched = nextKey
        container.subtitles.prefetch(nextKey, next.url, Episodes.title(next.series.name, next.episode), language, settings)
        subLog("Nächste Folge: Untertitel ($language) schon gesucht")
    }

    /**
     * Geladene Untertitel, die noch am Ton ausgerichtet werden: den Ton nebenbei selbst dekodieren, so wie der Player
     * ihn lädt (20–50 s vor dem Bild). So steht der Versatz früher fest, und auch Ton, der als Dolby/DTS an Soundbar
     * oder Receiver geht, lässt sich auswerten, ohne den Raumklang abzuschalten.
     */
    private fun updateAudioAhead() {
        val format = player?.audioFormat
        val searching = !externalExact && !syncedByReference
        val forSubtitles = vod != null && externalLanguage != null && (searching || hashUnproven)
        val wanted = (forcedAhead || forSubtitles) && format != null && !heat.hot
        audioAhead.untilMs = Long.MAX_VALUE
        // Für die Ausrichtung weit vorausladen: Der Ton von ~2,5 Minuten liegt dann nach wenigen Sekunden ausgewertet
        // vor – Versatz und passende Datei stehen fest, bevor viel vom Film gelaufen ist.
        dna?.extraReadAheadUs = if (forSubtitles && searching && format != null && !subtitleAutoSynced) SUBTITLE_READ_AHEAD_US else 0L
        if (wanted != audioAhead.active) {
            audioAhead.active = wanted
            if (wanted) dna?.let { audioAhead.catchUp(it.bufferedAudio()) }
            Log.i(TAG, if (wanted) "Ton-Auswertung nebenbei an (${format.sampleMimeType})" else "Ton-Auswertung nebenbei aus")
        }
    }

    /**
     * Sprachsignal für die Ausrichtung: die erkannte Sprache aus dem nebenbei dekodierten Ton; solange davon zu wenig da
     * ist, die Lautstärke des gehörten Tons, wo nichts gehört wurde die des nebenbei dekodierten.
     */
    private fun speechSignal(fromMs: Long, toMs: Long): SpeechSignal {
        if (aheadSpeech.seconds() == 0) return heardSpeech.signal(fromMs, toMs)
        val ahead = aheadSpeech.signal(fromMs, toMs)
        if (ahead.voice) return ahead
        val heard = heardSpeech.signal(fromMs, toMs)
        for (i in heard.values.indices) if (heard.values[i].isNaN() && i < ahead.values.size) heard.values[i] = ahead.values[i]
        return heard
    }

    /** Sekunden Ton, die für die Ausrichtung bereitstehen (gehört oder nebenbei dekodiert). */
    private fun speechSeconds(): Int = maxOf(heardSpeech.seconds(), aheadSpeech.seconds())

    private var forcedAhead = false

    /** Gerätetest: Ton-Auswertung nebenbei erzwingen (im Emulator geht kein Ton an eine Soundbar). */
    fun forceAudioAhead() {
        forcedAhead = true
        updateAudioAhead()
    }

    /** So viele Sekunden Ton hat die Auswertung nebenbei schon (für Test und Fehlerbericht). */
    val aheadSeconds: Int get() = aheadSpeech.seconds()

    private fun passesThrough(format: Format): Boolean {
        if (settings.audioOutput == AudioOutput.PCM || format.sampleMimeType == null) return false
        // Die DNA Engine sagt, ob der Ton gerade an Receiver/Soundbar geht.
        return dna?.audioPassthrough == true
    }

    /** Genau an [to] springen (sonst springt der Film zum nächsten Schlüsselbild, bei Serien oft Sekunden daneben). */
    private fun seekExact(p: Player, to: Long) = p.seekTo(to) // die DNA Engine zeigt ohnehin genau ab der Stelle

    /** Beginn der letzten Untertitel-Suche (für die Zeiten im Kurzbericht), 0 = keine. */
    private var subtitleSearchStartedAt = 0L

    /** Sender, bei dem die Untertitel schon automatisch eingeschaltet wurden (je Sender einmal, nicht bei jedem Spurwechsel). */
    private var autoLiveSubtitlesFor: String? = null
    private var liveSubtitlesLoggedFor: String? = null

    /**
     * Live-TV, für alle Sender: Mit „Untertitel automatisch an“ die Untertitel des Senders zeigen – in der gewünschten
     * Sprache direkt, sonst live übersetzt (DeepL bzw. DnA-Übersetzer). Quelle sind Videotext-Untertitel (Tafel 150/777,
     * für Hörgeschädigte) und DVB-Untertitel. Bisher blieben sie bei Sendern aus, bis man sie von Hand wählte.
     */
    private fun maybeAutoLiveSubtitles() {
        val key = playing?.key ?: return
        noteSubtitleVariant()
        if (!settings.subtitlesAutoOn || !settings.liveSubtitlesAuto || castingRemote || autoLiveSubtitlesFor == key) return
        // Kurzbericht: je Sender festhalten, ob er überhaupt Untertitel mitschickt.
        val available = textTracks().map { (g, i) -> g.getTrackFormat(i).let { f -> listOfNotNull(f.label, f.language).joinToString(" ") } }
        if (available.isEmpty()) {
            if (liveSubtitlesLoggedFor != key) {
                liveSubtitlesLoggedFor = key
                subLog("Live ${playing?.name}: keine Untertitel-Spur im Strom (Anbieter schickt keinen Videotext/DVB-Untertitel)")
            }
            return
        }
        autoLiveSubtitlesFor = key
        subLog("Live ${playing?.name}: Untertitel-Spuren ${available.joinToString()}")
        val language = liveSubtitleLanguage
        if (hasTextTrack(language)) {
            selectTextLanguage(language)
            subtitleStatus = "Untertitel: ${Languages.label(language)}"
            return
        }
        if (!settings.translationEnabled || liveTranslateTarget == language) return
        bestTranslationSource(allowForced = false)?.let { startLiveTranslation(language, it) }
    }

    /**
     * Nur wenn "Untertitel automatisch an" eingestellt ist: Fehlt eine eingebettete Spur in der
     * bevorzugten Sprache, wird sie geladen (OpenSubtitles, sonst Übersetzung).
     */
    private fun maybeAutoSubtitles() {
        if (vod == null || autoSubtitleTried || UhdSelfTest.isTest(vod?.key)) return
        // Serie: Untertitel, die man bei einer Folge geladen hat, kommen bei der nächsten von selbst.
        val remembered = memoryKey()?.let { container.playerMemory.get(it) }?.takeUnless { it.textOff }?.load
        if (!settings.subtitlesAutoOn && remembered == null) return
        autoSubtitleTried = true
        val language = remembered ?: settings.subtitleLanguage
        if (remembered != null) {
            loadSubtitles(language)
            return
        }
        if (hasTextTrack(language)) return
        if (language in subtitleFiles || settings.onlineSubtitlesEnabled || settings.translationEnabled) loadSubtitles(language)
    }

    /**
     * Untertitel in [language] einschalten, ohne dass etwas eingerichtet sein muss. Reihenfolge:
     * 1. eingebettete Spur in der Sprache, 2. gespeicherte Datei oder OpenSubtitles (automatisch ausgerichtet),
     * 3. nur wenn es dort nichts Passendes gibt, eine vollständige eingebettete Spur übersetzen (DeepL bzw. Gerät; auch
     * Bild-Untertitel, per Texterkennung), 4. erzwungene eingebettete Untertitel übersetzen, 5. eine Online-Vorlage
     * vorausschauend übersetzen, 6. ehrlich sagen, woran es fehlt. [via]: von Hand gewählte Quelle ([PlayerMemory.SOURCE_FILE] = OpenSubtitles,
     * [PlayerMemory.SOURCE_TRANSLATE] = Spur des Films übersetzen), wird je Film bzw. Serie gemerkt.
     */
    fun loadSubtitles(language: String, via: String? = null) {
        val request = vod
        if (request != null) memoryKey()?.let { key -> container.playerMemory.update(key) { it.copy(text = null, load = language) } }
        if (request != null && via != null) memoryKey()?.let { container.playerMemory.setSubtitleSource(it, via) }
        // Von Hand geholt, bevor die Automatik an der Reihe war: Sie finge sonst mitten in der Suche noch einmal von vorn an.
        if (request != null) autoSubtitleTried = true
        val chosen = via ?: memoryKey()?.let { container.playerMemory.subtitleSource(it) }
        val decided = request?.let { container.playerMemory.subtitleSource(PlayerMemory.autoKey(it.key)) }
        languagePicker = false
        closeOverlay()
        stopLiveTranslation()
        if (hasTextTrack(language)) {
            selectTextLanguage(language)
            subtitleStatus = "Untertitel: ${Languages.label(language)}"
            return
        }
        val label = Languages.label(language)
        subtitleJob?.cancel()
        unnamedJob?.cancel()
        subtitleJob = lifecycleScope.launch {
            if (request != null && chosen != PlayerMemory.SOURCE_FILE) {
                if (recognizeTextTrack(language, RECOGNIZE_WAIT_MS)) {
                    selectTextLanguage(language)
                    subtitleStatus = "Untertitel: $label"
                    return@launch
                }
                watchUnnamedTracks(request, language)
            }
            // 2. Eingebettete Untertitel einer anderen Sprache übersetzen (auch Bild-Untertitel per Texterkennung), wenn
            //    so gewählt oder für diesen Film schon entschieden, und bei Sendern. Englisch geht vor (direkte Modelle).
            //    Kurzer Vorlauf: Die erste Minute wird übersetzt, bevor es weitergeht.
            val embeddedSource = if (settings.translationEnabled) bestTranslationSource(allowForced = false) else null
            val translate = chosen == PlayerMemory.SOURCE_TRANSLATE ||
                chosen == null && decided == PlayerMemory.SOURCE_TRANSLATE || request == null
            if (embeddedSource != null && translate) {
                startLiveTranslation(language, embeddedSource, preroll = true)
                return@launch
            }
            // Übersetzung ausdrücklich gewählt, aber keine eigene Spur: gleich eine Datei in anderer Sprache (meist
            // Englisch) übersetzen (DeepL bzw. Gerät), statt erst OpenSubtitles in der Zielsprache zu nehmen.
            if (request != null && embeddedSource == null && settings.translationEnabled && chosen == PlayerMemory.SOURCE_TRANSLATE) {
                val template = attempt {
                    container.subtitles.findSource(request.key, request.url, request.title, language, settings, filmInfo()) { subtitleStatus = it }
                }.onFailure { Log.w(SUBTITLE_TAG, "Vorlage fehlgeschlagen", it) }.getOrNull()
                if (template != null) {
                    startFileTranslation(request, language, template.file, template.language)
                    return@launch
                }
                subtitleStatus = "Keine Vorlage zum Übersetzen gefunden – lade Untertitel von OpenSubtitles"
            }
            // 3. OpenSubtitles zuerst (menschlich übersetzt): Datei laden und an der Spur des Films ausrichten. Passt sie
            //    nach dem Abgleich unter [FIT_PERCENT], wird auf die Übersetzung der Spur gewechselt (nur mit DeepL).
            var onlineProblem: String? = null
            if (request != null) {
                if (settings.onlineSubtitlesEnabled) subtitleStatus = "Suche Untertitel ($label) …"
                subtitleSearchStartedAt = SystemClock.elapsedRealtime()
                val found = attempt {
                    container.subtitles.find(request.key, request.url, request.title, language, settings, filmInfo()) { subtitleStatus = it }
                }.onFailure {
                    Log.w(SUBTITLE_TAG, "Suche fehlgeschlagen", it)
                    onlineProblem = describeOnlineProblem(it)
                }.getOrNull()
                // Für den Kurzbericht: Wie lange Suche und Download gedauert haben.
                subLog("Suche ${if (found != null) "fertig (${found.source})" else "ohne Treffer"} nach ${SystemClock.elapsedRealtime() - subtitleSearchStartedAt} ms")
                // Der Film hat eine eigene Spur, die sich übersetzen ließe, und die Datei wurde nur nach dem Titel gefunden: Kennt die App
                // schon die Zeiten der Spur, steht sofort fest, ob sie passt – dann gleich Zeile für Zeile ausgerichtet zeigen. Sonst zeigt
                // sie der Player trotzdem zuerst (Wunsch vom 25.12.: OpenSubtitles immer vor DeepL) und wechselt erst zur Übersetzung,
                // wenn weder diese noch ein anderer Treffer zur Spur passt ([decideSource]). Bis 0.74.8 lief zuerst die Übersetzung.
                if (found != null && embeddedSource != null && chosen == null && found.source == SubtitleRepository.Source.TITLE) {
                    subtitleFiles[language] = found.file
                    loadedLanguages = subtitleFiles.keys.toList()
                    val cues = withContext(Dispatchers.IO) { parseCues(found.file) }
                    if (cues.isNotEmpty() && adoptIfFitting(language, cues)) return@launch
                }
                if (found != null) {
                    autoSwitchNext = embeddedSource != null && chosen != PlayerMemory.SOURCE_FILE
                    attachLoaded(language, found)
                    return@launch
                }
            }
            if (embeddedSource != null) {
                startLiveTranslation(language, embeddedSource, preroll = true)
                if (chosen == PlayerMemory.SOURCE_FILE) subtitleStatus = (onlineProblem ?: noFileReason(language)) + " – übersetze stattdessen die Spur des Films"
                return@launch
            }
            if (!settings.translationEnabled) {
                subtitleStatus = onlineProblem ?: "Keine Untertitel in $label gefunden (Übersetzung ist in den Einstellungen aus)"
                return@launch
            }
            // 4. Nur erzwungene eingebettete Untertitel: besser als nichts
            bestTranslationSource()?.let { source ->
                startLiveTranslation(language, source)
                return@launch
            }
            // 5. Vorlage (gespeichert oder online) vorausschauend übersetzen
            if (request != null) {
                val template = attempt {
                    container.subtitles.findSource(request.key, request.url, request.title, language, settings, filmInfo()) { subtitleStatus = it }
                }.onFailure { Log.w(SUBTITLE_TAG, "Vorlage fehlgeschlagen", it) }.getOrNull()
                if (template != null) {
                    startFileTranslation(request, language, template.file, template.language)
                    return@launch
                }
            }
            // 6. Nichts da, was sich übersetzen ließe
            onlineProblem?.let {
                subtitleStatus = it
                return@launch
            }
            subtitleStatus = when {
                request == null -> "Dieser Sender hat keine Untertitel, die übersetzt werden könnten"
                !settings.onlineSubtitlesEnabled ->
                    "Dieser Film hat keine Untertitel. " + noFileReason(language) + " – damit gibt es welche für fast jeden Film"
                else -> "Für diesen Film gibt es weder eingebettete noch Online-Untertitel"
            }
        }
    }

    private var deadlineJob: kotlinx.coroutines.Job? = null

    /**
     * Ziel: spätestens [SUBTITLE_DEADLINE_MS] nach der Suche zeitgenaue Untertitel. Ist es dann nicht so, einmal ins
     * Protokoll, woran es hängt – damit der Kurzbericht zeigt, welcher Schritt fehlt (Ton zum Ausrichten, eingebettete
     * Einblendungen, Vorrat), statt nur, dass es dauerte.
     */
    private fun watchSubtitleDeadline(language: String) {
        deadlineJob?.cancel()
        // Weitere Datei Minuten nach der Suche: ab dem Laden zählen. Sonst stand „Nach 20 s noch nicht ausgerichtet“ in
        // derselben Sekunde wie „Geladen“ (Kurzbericht 22.12.).
        val now = SystemClock.elapsedRealtime()
        val started = subtitleSearchStartedAt.takeIf { it > 0 && now - it < SUBTITLE_DEADLINE_MS } ?: now
        deadlineJob = lifecycleScope.launch {
            delay((started + SUBTITLE_DEADLINE_MS - SystemClock.elapsedRealtime()).coerceAtLeast(0))
            if (externalLanguage != language || externalExact || subtitleAutoSynced) return@launch
            val p = player
            val ahead = p?.let { (it.bufferedPosition - it.currentPosition) / 1000 } ?: -1
            subLog("Nach ${SUBTITLE_DEADLINE_MS / 1000} s noch nicht ausgerichtet: ${speechSeconds()} s Ton ausgewertet " +
                "(nötig ab ${SpeechSync.MIN_SECONDS}, meist ~90), ${embedded?.referenceStarts()?.size ?: 0} eingebettete Einblendungen, " +
                "$ahead s vorausgeladen, Ton ${if (dna?.audioPassthrough == true) "durchgereicht" else "im Gerät"}, " +
                "Vorrat höchstens $lastBufferBudgetMb MB")
        }
    }

    /** Warum keine Datei von OpenSubtitles kam – ohne eigenen API-Schlüssel auf diesem Gerät wird gar nicht gesucht. */
    private fun noFileReason(language: String): String = when {
        settings.openSubtitlesApiKey.isBlank() ->
            "OpenSubtitles: auf diesem Gerät ist kein API-Key eingetragen (Einstellungen → Untertitel & Übersetzung)"
        !settings.onlineSubtitles -> "OpenSubtitles ist in den Einstellungen aus"
        else -> vod?.let { container.subtitles.mislabelledNote(it.key, language) } ?: "Keine Datei bei OpenSubtitles"
    }

    private suspend fun attachLoaded(language: String, result: SubtitleRepository.Result) {
        lastOnlineProblem = null
        subtitleFiles[language] = result.file
        loadedLanguages = subtitleFiles.keys.toList()
        if (overlay == Overlay.TRACKS) closeOverlay()
        if (!showLoadedNow(language)) return
        if (result.source == SubtitleRepository.Source.HASH) externalExact = true
        val sinceSearch = if (subtitleSearchStartedAt > 0) SystemClock.elapsedRealtime() - subtitleSearchStartedAt else -1L
        if (externalExact) subLog(if (result.source == SubtitleRepository.Source.CACHE) "Gespeicherte Datei passt genau (Datei-Hash)" else "Zeitgenau per Datei-Hash nach ${sinceSearch / 1000} s ab Suche")
        watchSubtitleDeadline(language)
        subtitleStatus = when (result.source) {
            SubtitleRepository.Source.HASH -> "Untertitel geladen, passend zur Datei"
            SubtitleRepository.Source.TITLE -> "Untertitel geladen (nach Titel gefunden). Daneben? ☰ → Untertitel-Zeit einstellen"
            SubtitleRepository.Source.TRANSLATED -> "Untertitel übersetzt (${result.translator})"
            SubtitleRepository.Source.CACHE -> "Untertitel: ${Languages.label(language)}"
        }
    }

    /**
     * Eingebettete Spur, die sich am besten übersetzen lässt: vollständige vor erzwungenen (die nur
     * fremdsprachige Stellen zeigen), Englisch zuerst (direkte Modelle, beste Qualität), Text vor
     * Bild-Untertiteln (die erst per Texterkennung gelesen werden), normale vor SDH.
     */
    private fun bestTranslationSource(allowForced: Boolean = true): Pair<Tracks.Group, Int>? {
        val candidates = textTracks().filter { (g, i) ->
            val format = g.getTrackFormat(i)
            (allowForced || !format.isForcedSubtitle()) && (!format.isBitmapSubtitle() || settings.translationEnabled)
        }
        return candidates.sortedWith(
            compareBy<Pair<Tracks.Group, Int>> { (g, i) -> g.getTrackFormat(i).isForcedSubtitle() }
                .thenBy { (g, i) -> textLanguage(g.getTrackFormat(i)) != "en" }
                .thenBy { (g, i) -> g.getTrackFormat(i).isBitmapSubtitle() }
                .thenBy { (g, i) -> g.getTrackFormat(i).isSdhSubtitle() }
        ).firstOrNull()
    }

    private fun textTracks(): List<Pair<Tracks.Group, Int>> = player?.currentTracks?.groups.orEmpty()
        .filter { it.type == C.TRACK_TYPE_TEXT }
        .flatMap { group -> (0 until group.length).filter(group::isTrackSupported).map { group to it } }

    /** Vollständige Spur in [language] (erzwungene Untertitel zählen nicht, sie zeigen nur einzelne Stellen). */
    private fun fullTextTrack(language: String): Pair<Tracks.Group, Int>? = textTracks()
        .filter { (g, i) -> g.getTrackFormat(i).let { textLanguage(it) == Languages.normalize(language) && !it.isForcedSubtitle() } }
        .minByOrNull { (g, i) -> if (g.getTrackFormat(i).isSdhSubtitle()) 1 else 0 }

    private fun hasTextTrack(language: String): Boolean = fullTextTrack(language) != null

    /** Sprache der Spur laut Datei, sonst an ihren Zeilen erkannt. */
    private fun textLanguage(format: Format): String? = Languages.normalize(format.language) ?: embedded?.recognizedLanguage(format)

    /**
     * Hinterlegte Untertitel ohne Sprachangabe („Spur 1“): an den ersten gelesenen Zeilen erkennen, ob sie in [language] sind. Früher
     * suchte die App im Internet nach etwas, das im Film schon steckt. Ohne solche Spur wird nicht gewartet.
     */
    private suspend fun recognizeTextTrack(language: String, waitMs: Long): Boolean {
        val unknown = textTracks().map { (g, i) -> g.getTrackFormat(i) }
            .filter { Languages.normalize(it.language) == null && !it.isForcedSubtitle() && !it.isBitmapSubtitle() }
        if (unknown.isEmpty()) return false
        val started = SystemClock.elapsedRealtime()
        while (!hasTextTrack(language)) {
            if (unknown.all { textLanguage(it) != null } || SystemClock.elapsedRealtime() - started > waitMs) return false
            delay(if (waitMs <= RECOGNIZE_WAIT_MS) 100 else 500)
        }
        subLog("Spur ohne Angabe als ${Languages.label(language)} erkannt nach ${SystemClock.elapsedRealtime() - started} ms")
        return true
    }

    private var unnamedJob: Job? = null

    /**
     * Beginnt der Film ohne Gespräch, steht erst später fest, in welcher Sprache eine Spur ohne Angabe ist. Bis dahin gibt es die Datei
     * aus dem Internet oder die Übersetzung; dann löst die Spur des Films sie ab, sie ist immer zeitgenau.
     */
    private fun watchUnnamedTracks(request: VodRequest, language: String) {
        unnamedJob?.cancel()
        unnamedJob = lifecycleScope.launch {
            if (!recognizeTextTrack(language, RECOGNIZE_LATE_MS)) return@launch
            // Inzwischen anderer Film, andere Sprache, ausgeschaltet oder von Hand ausgerichtet: so lassen.
            val wanted = memoryKey()?.let { container.playerMemory.get(it) }
            if (vod?.key != request.key || wanted == null || wanted.textOff || wanted.load != language || externalLanguage != null && manualSync) return@launch
            subtitleJob?.cancel()
            stopLiveTranslation()
            selectTextLanguage(language)
            subtitleStatus = "Untertitel: ${Languages.label(language)}"
        }
    }

    private fun selectTextLanguage(language: String) {
        val p = player ?: return
        val track = fullTextTrack(language)
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .setPreferredTextLanguage(language)
            .apply { track?.let { (group, index) -> setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, index)) } }
            .build()
        textDisabled = false
    }

    fun openEpgPicker() {
        val channel = current ?: return
        epgOverride = container.epgOverrides.get(channel.key)
        epgPicker = true
        epgChoicesLoading = true
        overlayToken++
        lifecycleScope.launch {
            // Laden und nach Ähnlichkeit sortieren im Hintergrund: Es sind oft Tausende Sender, im
            // Bedienungs-Thread stand der Fire TV dabei sekundenlang still.
            epgChoices = withContext(Dispatchers.Default) {
                val all = container.playlists.guideChannels(channel.playlistId)
                de.ayutv.data.parse.EpgMatcher.rank(channel.name, all, { it.id }, { it.name })
            }
            epgChoicesLoading = false
        }
    }

    /** Die Liste der TV-Guide-Sender wird noch geladen und sortiert. */
    var epgChoicesLoading by mutableStateOf(false); private set

    fun closeEpgPicker() {
        epgPicker = false
    }

    /** Programm für den laufenden Sender festlegen ([guideId] = null: wieder automatisch) und den TV-Guide neu laden. */
    fun assignEpg(guideId: String?) {
        val channel = current ?: return
        container.epgOverrides.set(channel.key, guideId)
        epgPicker = false
        closeOverlay()
        showNotice(if (guideId == null) "Zuordnung zurückgesetzt – TV-Guide wird neu geladen …" else "TV-Guide wird neu zugeordnet …", 3_000)
        container.scope.launch {
            container.playlists.syncEpg(channel.playlistId)
            container.content.channel(channel.key)?.let { fresh -> withContext(Dispatchers.Main) { if (current?.key == fresh.key) loadChannelInfo(fresh) } }
        }
    }

    // ------------------------------------------------ Senderangaben im Strom (DVB) und Abgleich mit dem TV-Guide

    private fun clearStreamInfo() {
        variantOffer = null
        encryptOffer = null
        proxyOffer = null
        searchingEncrypted = false
        providerReplays.clear()
        // Hänger des vorigen Senders zählen nicht für diesen (Angebot einer anderen Fassung, Hinweise zu Trennungen).
        liveStalls.clear()
        streamService = null
        streamNow = null
        streamNext = null
        guideCheckJob?.cancel()
        guideCheckJob = null
        guideCheckedTitle = null
        guideCheckNote = ""
    }

    /** Sendung laut Strom für die Infoleiste – nur für den Sender, der gerade wirklich läuft (nicht beim Vorblättern). */
    fun streamShowFor(channelKey: String): Pair<de.ayutv.player.dna.engine.StreamEvent, de.ayutv.player.dna.engine.StreamEvent?>? {
        if (!isLive || playing?.key != channelKey || timeshifted) return null
        val now = streamNow ?: return null
        // Abgelaufen (der Sender hat nichts Neues geschickt): lieber nichts als eine alte Sendung.
        if (now.durationMs > 0 && now.startMs > 0 && now.startMs + now.durationMs < System.currentTimeMillis() - 60_000L) return null
        return now to streamNext
    }

    /** Für die Stream-Info: was der Sender selbst im Strom nennt. */
    fun streamSiLabel(): String {
        val service = streamService
        val now = streamNow
        if (service == null && now == null) return ""
        return "Im Strom: ${service?.name ?: "–"}" + (now?.let { " · läuft: ${it.title}" } ?: "") +
            guideCheckNote.takeIf { it.isNotEmpty() }?.let { " · $it" }.orEmpty()
    }

    private fun onStreamService(service: de.ayutv.player.dna.engine.StreamService) {
        if (!isLive || playing == null) return
        // Platzhalter mancher Umverpacker („Service01“, „FFmpeg“): sagt nichts über den Sender.
        if (PLACEHOLDER_SERVICE.matches(service.name.trim())) return
        if (streamService == service) return
        streamService = service
        de.ayutv.player.dna.engine.DnaLog.i(TAG, "Sender im Strom: ${service.name}" + service.provider.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty())
    }

    private fun onStreamEvent(event: de.ayutv.player.dna.engine.StreamEvent) {
        if (!isLive || playing == null) return
        if (!event.present) {
            streamNext = event
            return
        }
        streamNow = event
        val clock = java.text.SimpleDateFormat("HH:mm", Locale.GERMANY)
        val span = if (event.startMs > 0) " (${clock.format(java.util.Date(event.startMs))}–${clock.format(java.util.Date(event.startMs + event.durationMs))})" else ""
        de.ayutv.player.dna.engine.DnaLog.i(TAG, "Läuft laut Sender: ${event.title}$span")
        scheduleGuideCheck()
    }

    /**
     * TV-Guide gegen die Sendung im Strom prüfen (kurz nach dem Umschalten, einmal je Sendung). Passt er nicht, zeigt aber
     * genau ein anderer Eintrag derselben Senderfamilie diese Sendung ([de.ayutv.data.parse.StreamGuideCheck]): dorthin
     * umziehen – sofort für diesen Sender und seine Fassungen mit demselben falschen Programm, und für die nächsten Ladevorgänge,
     * wenn es sich bestätigt ([de.ayutv.data.parse.StreamEvidence]). Von Hand zugeordnete Sender bleiben, wie sie sind.
     */
    private fun scheduleGuideCheck() {
        val channel = playing ?: return
        val event = streamNow ?: return
        if (timeshifted || guideCheckedTitle == event.title) return
        guideCheckedTitle = event.title
        guideCheckJob?.cancel()
        guideCheckJob = lifecycleScope.launch {
            // Erst wenn der Sender eine Weile läuft: beim schnellen Durchzappen nichts tun.
            delay(GUIDE_CHECK_DELAY_MS)
            if (playing?.key != channel.key || streamNow?.title != event.title || timeshifted) return@launch
            val fresh = runCatching { checkGuide(channel, event) }
                .onFailure { Log.w(TAG, "TV-Guide-Abgleich", it) }.getOrNull() ?: return@launch
            if (current?.key == fresh.key) current = fresh
            if (playing?.key == fresh.key) playing = fresh
            loadChannelInfo(fresh)
            val text = "TV-Guide angepasst – laut Sender läuft „${event.title}“"
            presenceNote(text)
            showNotice(text, 6_000)
        }
    }

    /** Liefert den Sender mit neuer Zuordnung, wenn umgezogen wurde; sonst null (Ergebnis in [guideCheckNote]). */
    private suspend fun checkGuide(channel: ChannelEntity, event: de.ayutv.player.dna.engine.StreamEvent): ChannelEntity? {
        val ownStorage = container.content.guideEpgId(channel)
        return withContext(Dispatchers.IO) {
            val db = container.db
            val now = System.currentTimeMillis()
            // Großzügiges Fenster für den eigenen Eintrag: Sender wechseln nicht auf die Sekunde mit dem TV-Guide.
            val from = minOf(now, event.startMs.takeIf { it > 0 } ?: now) - 10 * 60_000L
            val own = ownStorage?.let { id -> db.programmes().inRange(listOf(id), maxOf(from, now - 3 * 3_600_000L), now + 10 * 60_000L) }.orEmpty()
                .filter { it.playlistId == channel.playlistId }
            val airing = container.content.airing(now).filter { it.playlistId == channel.playlistId }
            val members = db.channels().forEpgNow(channel.playlistId)
            val guide = container.playlists.guideChannels(channel.playlistId)
            val names = HashMap<String, MutableList<String>>()
            members.forEach { m -> m.epgId?.takeIf { it.isNotBlank() }?.let { names.getOrPut(it) { ArrayList(1) } += m.name } }
            guide.forEach { g -> names.getOrPut(g.id) { ArrayList(1) } += g.name }
            fun entry(p: ProgrammeEntity) = de.ayutv.data.parse.StreamGuideCheck.Entry(p.channelEpgId, p.title, p.subtitle)
            val guideTitle = own.firstOrNull { it.start <= now && it.stop > now }?.title
            val result = de.ayutv.data.parse.StreamGuideCheck.check(
                channel.name, event.title, own.map(::entry), airing.map(::entry), ownStorage,
            ) { names[it].orEmpty() }
            val log = "TV-Guide-Abgleich ${channel.name}: Strom „${event.title}“, TV-Guide „${guideTitle ?: "–"}“ (${ownStorage ?: "ohne"})"
            when (result) {
                de.ayutv.data.parse.StreamGuideCheck.Fits -> {
                    guideCheckNote = "TV-Guide passt"
                    container.epgOverrides.confirm(channel.key, ownStorage)
                    de.ayutv.player.dna.engine.DnaLog.i(TAG, "$log – passt")
                    null
                }
                de.ayutv.data.parse.StreamGuideCheck.Unclear -> {
                    guideCheckNote = if (guideTitle == null) "TV-Guide ohne Sendung" else "TV-Guide: „$guideTitle“"
                    de.ayutv.player.dna.engine.DnaLog.i(TAG, "$log – keine sichere Zuordnung")
                    null
                }
                is de.ayutv.data.parse.StreamGuideCheck.Move -> {
                    if (container.epgOverrides.get(channel.key) != null) {
                        guideCheckNote = "TV-Guide von Hand zugeordnet, laut Sender wäre es ${result.storage}"
                        de.ayutv.player.dna.engine.DnaLog.i(TAG, "$log – passt zu ${result.storage}, aber von Hand zugeordnet: bleibt")
                        return@withContext null
                    }
                    // Dieser Sender und seine Fassungen mit demselben (falschen) Programm.
                    val variant = de.ayutv.data.parse.ChannelVariants.key(channel.name)
                    val targets = members.filter {
                        it.id == channel.id || (variant != null && it.epgId == channel.epgId && de.ayutv.data.parse.ChannelVariants.key(it.name) == variant)
                    }
                    db.runInTransaction(Runnable { targets.forEach { db.channels().setEpgId(it.id, result.storage) } })
                    // Vormerken; für die nächsten Ladevorgänge gilt es, wenn eine zweite Sendung dasselbe zeigt. Nur eine Kennung des
                    // TV-Guides selbst taugt als Zuordnung.
                    if (guide.any { it.id == result.storage }) container.epgOverrides.learn(channel.key, result.storage, event.title)
                    guideCheckNote = "TV-Guide angepasst"
                    de.ayutv.player.dna.engine.DnaLog.i(TAG, "$log – umgezogen auf ${result.storage} (${targets.size} Fassung(en))")
                    container.content.channel(channel.key)
                }
            }
        }
    }

    fun openLanguagePicker() {
        languagePicker = true
        overlayToken++
        warmUpTranslator()
    }

    private var warmUpJob: Job? = null

    /**
     * Während die Sprache gewählt wird, schon das Modell der zuletzt gewählten Richtung laden: Auf dem
     * Fire TV Stick dauert das bis zu einer Minute, so steht die erste Zeile früher da.
     */
    private fun warmUpTranslator() {
        val translator = translator()
        if (warmUpJob?.isActive == true || liveTranslateTarget != null || translator == null) return
        val target = settings.lastTranslationTarget.ifEmpty { return }
        val source = bestTranslationSource()?.let { (g, i) -> textLanguage(g.getTrackFormat(i)) } ?: return
        if (source == target || Translators.remote.isWarm(source, target)) return
        // Rechnet das Handy mit oder übersetzt DeepL, braucht der Fernseher das Modell nicht. Ist das DeepL-Kontingent
        // leer, übersetzt das Gerät: dann das Modell wie ohne DeepL vorab laden.
        if (de.ayutv.data.translate.PhoneHelper.usable) return
        if (translator.online(target)) return
        warmUpJob = lifecycleScope.launch {
            runCatching { Translators.remote.translate(listOf("Hello."), target, source) }
                .onFailure { subLog("Übersetzer vorab laden: ${it.message}") }
        }
    }

    fun closeLanguagePicker() {
        languagePicker = false
        overlayToken++
    }

    /**
     * Übersetzt eine eingebettete Spur live in [target]: Jede Zeile wird beim Erscheinen übersetzt
     * und zwischengespeichert; die Originalzeilen werden dafür ausgeblendet.
     */
    fun startLiveTranslation(target: String, source: Pair<Tracks.Group, Int>? = bestTranslationSource(), preroll: Boolean = false) {
        languagePicker = false
        closeOverlay()
        if (!settings.translationEnabled) {
            subtitleStatus = "Übersetzung ist in den Einstellungen ausgeschaltet"
            return
        }
        if (source == null) {
            subtitleStatus = "Keine Untertitel zum Übersetzen vorhanden"
            return
        }
        val (group, index) = source
        val format = group.getTrackFormat(index)
        // Nur die Vorlage: Gemerkt wird die gewünschte Sprache. Sonst zeigte die nächste Folge die Spur in der Fremdsprache.
        selectTrack(group, index, remember = false)
        if (vod != null) memoryKey()?.let { key -> container.playerMemory.update(key) { it.copy(text = null, load = target) } }
        liveSourceLanguage = textLanguage(format)
        unlabelledTexts.clear()
        cueTranslations.clear()
        liveTranslateTarget = target
        if (settings.lastTranslationTarget != target) container.scope.launch { container.settings.update { it.copy(lastTranslationTarget = target) } }
        startAhead(format, target)
        if (preroll && vod != null && !isLive) startPreroll(format, thorough = onlineTranslation(target))
        val via = translator()?.let { " " + translatorLabel(it, target) }.orEmpty()
        val kind = if (format.isBitmapSubtitle()) "Bild-Untertitel " else ""
        subtitleStatus = "Übersetze ${kind}${liveSourceLanguage?.let { Languages.label(it) + " " }.orEmpty()}→ ${Languages.label(target)}$via"
    }

    /**
     * Übersetzt die mitgelesenen Einblendungen der Spur [format], bevor sie zu sehen sind (der Player
     * puffert 30–60 s voraus). Bild-Untertitel werden vorher per Texterkennung gelesen. Angezeigt
     * wird zur exakten Zeit der Spur: synchron, ohne Verzögerung. Liest der Player die Spur nicht
     * mit (z. B. HLS), übernimmt die Übersetzung beim Erscheinen ([onCuesChanged]).
     */
    private fun startAhead(format: Format, target: String) {
        aheadJob?.cancel()
        saveAheadTranslations()
        aheadTranslations.clear()
        aheadDone.clear()
        storedAhead = emptySet()
        aheadFormat = format
        val request = vod
        aheadKey = request?.let { Triple(it.key, EmbeddedSubtitles.trackKey(format), target) }
        val translator = translator() ?: return
        val bitmap = format.isBitmapSubtitle()
        if (bitmap) {
            embedded?.readImagesOf(format)
            // Bilder der schon gepufferten Minute wurden nicht gelesen: ab hier neu laden (kurzes Nachpuffern).
            if (!isLive) player?.let { it.seekTo(it.currentPosition) }
        }
        aheadJob = lifecycleScope.launch {
            // Schon früher übersetzte Zeilen dieser Spur (Zurückspulen, erneutes Schauen): sofort da, nichts neu rechnen.
            aheadKey?.let { (key, track, language) ->
                val stored = withContext(Dispatchers.IO) { container.subtitles.lineTranslations(key, track, language) }
                aheadTranslations.putAll(stored)
                aheadDone.putAll(stored)
                storedAhead = stored.keys
                if (stored.isNotEmpty()) subLog("${stored.size} schon übersetzte Zeilen geladen")
            }
            var unsaved = 0
            launch {
                // Für den Kurzbericht: Wie spät erscheint eine Übersetzung gegenüber ihrer Einblendung? (Rückmeldung:
                // nach einem Ruckler leicht versetzt.) Je Minute Mittel und Größtwert ins Untertitel-Protokoll.
                var lastShown = Long.MIN_VALUE
                var lagSum = 0L
                var lagMax = 0L
                var lagCount = 0
                var lagLoggedAt = SystemClock.elapsedRealtime()
                while (true) {
                    val store = embedded
                    if (store != null && store.hasEntries(format)) {
                        val position = player?.currentPosition ?: 0L
                        val entry = store.at(format, position)
                        val translated = entry?.let { aheadTranslations[it.startMs]?.ifEmpty { null } }
                        if (entry != null && translated != null && entry.startMs != lastShown) {
                            lastShown = entry.startMs
                            val lag = (position - entry.startMs).coerceAtLeast(0)
                            lagSum += lag
                            lagCount++
                            if (lag > lagMax) lagMax = lag
                        }
                        if (lagCount > 0 && SystemClock.elapsedRealtime() - lagLoggedAt >= 60_000) {
                            subLog("Übersetzung erscheint im Mittel ${lagSum / lagCount} ms nach der Einblendung, höchstens $lagMax ms ($lagCount Zeilen)")
                            lagSum = 0; lagMax = 0; lagCount = 0
                            lagLoggedAt = SystemClock.elapsedRealtime()
                        }
                        // Noch nicht übersetzt: das Original zeigen (Text selbst, Bild-Untertitel über den Player)
                        // statt gar nichts, solange der Übersetzer lädt oder nicht hinterherkommt. Mit DeepL kommt die
                        // Übersetzung meist binnen einer Sekunde: so lange nichts zeigen, statt Englisch und dann Deutsch.
                        val waitForOnline = entry != null && translated == null && !bitmap && translator.online(target) &&
                            position - entry.startMs < ONLINE_HOLD_MS
                        translatedCue = (translated ?: if (bitmap || waitForOnline) null else entry?.text)?.let(SubtitleLines::dedupe)
                        originalVisible = bitmap && entry != null && translated == null
                    }
                    delay(100)
                }
            }
            // Namen der Serie (aus früheren Folgen gemerkt), laufend aus den gesehenen Zeilen ergänzt.
            val namesKey = request?.key?.let { de.ayutv.data.parse.Episodes.seriesKeyOf(it) ?: it }
            val seriesNames = de.ayutv.data.translate.SeriesNames(this@PlayerActivity)
            var names = namesKey?.let { seriesNames.get(it) }.orEmpty()
            var smart = de.ayutv.data.translate.SubtitleTranslator(translator, names)
            // Blöcke nur über DeepL selbst, ohne Ausweichen aufs Gerät: Klappt DeepL nicht (Kontingent leer, Netz weg), geht
            // es unten Zeile für Zeile auf dem Gerät weiter. Früher übersetzte dann das Gerät den ganzen Block von bis zu
            // 40 Zeilen auf einmal – minutenlang ohne Untertitel (Kurzbericht 04.12.: „DeepL läuft nicht wirklich“).
            val onlineOnly = (translator as? de.ayutv.data.translate.DeepLTranslator)?.alone()
            var smartOnline = onlineOnly?.let { de.ayutv.data.translate.SubtitleTranslator(it, names) }
            // Nach einem gescheiterten Block eine Weile nur Zeile für Zeile (sonst ginge derselbe Block sofort wieder hinaus).
            var blocksPausedUntil = 0L
            val seen = ArrayList<String>()
            // Vorherige Zeile mit Übersetzung und Ende: Zusammenhang für eine kurze nächste Zeile.
            var lastLine: Triple<String, String, Long>? = null
            var failures = 0
            var hangs = 0
            // Wie lange eine Zeile gerade dauert (gleitender Mittelwert, ohne das erste Laden des Modells).
            var lineMs = 0L
            var done = 0
            val skipped = HashSet<Long>()
            var slowWarned = false
            val wanted: (EmbeddedSubtitles.Entry) -> Boolean =
                { it.startMs !in aheadTranslations && (it.text != null || it.image != null) }
            while (true) {
                val store = embedded ?: break
                // Spur ohne Angabe, erst jetzt erkannt: Sie ist schon in der gewünschten Sprache und braucht keine Übersetzung.
                if (store.recognizedLanguage(format) == target) {
                    subLog("Spur ohne Angabe ist schon ${Languages.label(target)} – keine Übersetzung nötig")
                    stopLiveTranslation()
                    subtitleStatus = "Untertitel: ${Languages.label(target)}"
                    return@launch
                }
                val position = player?.currentPosition ?: 0L
                // Kommt das Gerät nicht hinterher, die Zeilen überspringen, die vorbei wären, bevor ihre
                // Übersetzung fertig ist: lieber jede zweite Zeile übersetzt als jede zu spät (dann bliebe alles im Original).
                val earliest = position - 2_000
                val ready = position + lineMs * 13 / 10
                fun lateFor(entry: EmbeddedSubtitles.Entry) = lineMs > 0 && (if (entry.endMs >= 0) entry.endMs else entry.startMs + ASSUMED_LINE_MS) <= ready
                val next = store.upcoming(format, earliest, 1) { wanted(it) && !lateFor(it) }.firstOrNull()
                if (next == null) {
                    delay(250)
                    continue
                }
                store.upcoming(format, earliest, 20, untilMs = next.startMs) { wanted(it) && lateFor(it) }.forEach { skipped += it.startMs }
                // Übersetzer im Internet (DeepL): alle schon gelesenen Zeilen auf einmal schicken statt jede einzeln,
                // so ist die nächste Minute mit einer Anfrage (unter einer Sekunde) übersetzt. Nur solange DeepL wirklich
                // übersetzt (Kontingent frei, erreichbar) – sonst gleich Zeile für Zeile auf dem Gerät.
                val blockTranslator = smartOnline
                if (blockTranslator != null && SystemClock.elapsedRealtime() >= blocksPausedUntil && translator.online(target)) {
                    val batch = store.upcoming(format, earliest, ONLINE_BATCH) { wanted(it) && !it.text.isNullOrBlank() }
                    if (batch.size > 1) {
                        val done = try {
                            translateBatch(batch, blockTranslator, target, lastLine?.let { (src, tr, _) -> src to tr })
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(SUBTITLE_TAG, "Übersetzung im Block fehlgeschlagen", e)
                            null
                        }
                        if (done != null) {
                            lastLine = done
                            if (++unsaved >= 10) {
                                unsaved = 0
                                saveAheadTranslations()
                            }
                            continue
                        }
                        // DeepL ging gerade nicht: sagen, warum, und Zeile für Zeile weiter (auf dem Gerät, solange DeepL nicht kann).
                        blocksPausedUntil = SystemClock.elapsedRealtime() + BLOCK_RETRY_MS
                        val why = (translator as? de.ayutv.data.translate.DeepLTranslator)?.offlineReason(target) ?: de.ayutv.data.translate.DeepLTranslator.problem
                        subLog("DeepL-Block fehlgeschlagen (${why ?: "unbekannt"}) – Zeile für Zeile weiter")
                        if (!translator.online(target)) subtitleStatus = "${why ?: "DeepL nicht erreichbar"} – übersetze auf dem Gerät (langsamer)"
                    }
                }
                try {
                    val started = SystemClock.elapsedRealtime()
                    val text = next.text ?: next.image?.let { image -> Translators.remote.recognize(image).also { next.text = it; next.image = null } }.orEmpty()
                    // Geht der Satz in den nächsten Einblendungen weiter, alle zusammen übersetzen und wieder aufteilen.
                    val chain = if (text.isBlank() || bitmap) emptyList() else sentenceAfter(store, format, next, text)
                    if (text.isNotBlank() && !bitmap) {
                        seen += text
                        if (seen.size % 25 == 0 && namesKey != null) {
                            // Abseits des Hauptthreads: lernt jedes Mal aus allen bisher gesehenen Zeilen (wächst über den Film).
                            val lines = seen.toList()
                            val learned = withContext(Dispatchers.Default) {
                                seriesNames.add(namesKey, de.ayutv.data.translate.TranslationNames.learn(lines))
                            }
                            if (learned != names) {
                                names = learned
                                smart = de.ayutv.data.translate.SubtitleTranslator(translator, names)
                                smartOnline = onlineOnly?.let { de.ayutv.data.translate.SubtitleTranslator(it, names) }
                            }
                        }
                    }
                    val before = lastLine?.takeIf { (_, _, end) -> next.startMs - end in 0..CONTEXT_GAP_MS }?.let { (src, tr, _) -> src to tr }
                    if (text.isBlank()) {
                        aheadTranslations[next.startMs] = ""
                    } else if (chain.isEmpty()) {
                        aheadTranslations[next.startMs] = smart.translate(listOf(text), target, sourceFor(text), before).first()
                        lastLine = Triple(text, aheadTranslations.getValue(next.startMs), if (next.endMs >= 0) next.endMs else next.startMs + ASSUMED_LINE_MS)
                    } else {
                        val all = listOf(next) + chain
                        val texts = all.map { it.text.orEmpty() }
                        val sentence = smart.translate(listOf(texts.joinToString(" ") { de.ayutv.data.translate.SubtitleSentences.plain(it) }), target, sourceFor(text), before).first()
                        val lastEntry = all.last()
                        lastLine = Triple(texts.joinToString(" "), sentence, if (lastEntry.endMs >= 0) lastEntry.endMs else lastEntry.startMs + ASSUMED_LINE_MS)
                        val parts = de.ayutv.data.translate.SubtitleSentences.split(sentence, texts.map { it.length })
                        all.forEachIndexed { k, entry ->
                            val part = de.ayutv.data.translate.SubtitleSentences.wrap(parts[k])
                            aheadTranslations[entry.startMs] = part
                            if (k > 0) aheadDone[entry.startMs] = part
                        }
                    }
                    val took = SystemClock.elapsedRealtime() - started
                    if (text.isNotBlank()) {
                        aheadDone[next.startMs] = aheadTranslations.getValue(next.startMs)
                        if (++unsaved >= 10) {
                            unsaved = 0
                            saveAheadTranslations()
                        }
                    }
                    subLog("Vorlauf ${(next.startMs - position) / 1000} s, $took ms: $text → ${aheadTranslations[next.startMs]}", routine = true)
                    if (text.isNotBlank() && done++ > 0) lineMs = if (lineMs == 0L) took else (lineMs * 3 + took) / 4
                    if (!slowWarned && done >= 8 && skipped.size >= done) {
                        slowWarned = true
                        subtitleStatus = slowTranslationHint(target, lineMs)
                        subLog("Gerät zu langsam: $done Zeilen übersetzt, ${skipped.size} übersprungen, $lineMs ms pro Zeile")
                        // Ein DeepL-Schlüssel ist gespeichert, übersetzt wird aber auf dem Gerät (Kurzbericht 22.11.: 17 s pro Zeile,
                        // die Hälfte blieb im Original): von selbst auf DeepL wechseln und die Übersetzung neu starten.
                        if (settings.translationProvider != de.ayutv.data.TranslationProvider.DEEPL && settings.deeplKey.isNotBlank() &&
                            de.ayutv.data.translate.DeepLTranslator(Translators.http, settings.deeplKey, null, Translators.deeplBase).online(target)
                        ) {
                            settings = settings.copy(translationProvider = de.ayutv.data.TranslationProvider.DEEPL)
                            container.scope.launch { container.settings.update { it.copy(translationProvider = de.ayutv.data.TranslationProvider.DEEPL) } }
                            subLog("Auf DeepL umgestellt (Schlüssel vorhanden, Gerät zu langsam)")
                            val restart = aheadFormat
                            val source = bestTranslationSource(allowForced = false)
                            lifecycleScope.launch {
                                subtitleStatus = "Gerät zu langsam – übersetze jetzt mit DeepL (Einstellungen → Untertitel & Übersetzung)"
                                if (restart != null && source != null) startLiveTranslation(target, source)
                            }
                            return@launch
                        }
                    }
                    failures = 0
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: de.ayutv.data.translate.RemoteTranslator.NoAnswer) {
                    // Übersetzer hängt (vom System beendet und lädt neu, oder belegt): neu starten und weiter übersetzen,
                    // diese Zeile im Original. Erst wenn er auch nach zwei Neustarts nicht antwortet, das Original zeigen.
                    Log.w(SUBTITLE_TAG, "Übersetzer antwortet nicht", e)
                    // Nicht im Vorlauf stehen bleiben, solange der Übersetzer neu startet: Der Film läuft weiter.
                    endPreroll()
                    Translators.remote.abort(e.message ?: "keine Antwort")
                    aheadTranslations[next.startMs] = next.text.orEmpty()
                    if (++hangs > MAX_TRANSLATOR_RESTARTS) {
                        showOriginalInstead(format, "${e.message}. Test: Einstellungen → Netz & Daten → Prüfen & Testen → Übersetzer testen")
                        break
                    }
                    subtitleStatus = "Übersetzer hing, startet neu ($hangs/$MAX_TRANSLATOR_RESTARTS) – solange Original"
                    lineMs = 0L
                } catch (e: Exception) {
                    Log.w(SUBTITLE_TAG, "Übersetzung mit Vorlauf fehlgeschlagen", e)
                    // Übersetzer ausgefallen (z. B. vom System beendet): nicht im Vorlauf warten, der Film läuft weiter.
                    endPreroll()
                    // Diese Zeile im Original zeigen. Hakt es öfter, kurz durchatmen (Speicher, Modell lädt neu) und weiter;
                    // erst wenn es dauerhaft nicht geht, die ganze Spur im Original, nie eine heruntergeladene Datei.
                    aheadTranslations[next.startMs] = next.text.orEmpty()
                    failures++
                    if (failures >= 6) {
                        showOriginalInstead(format, e.message ?: e.javaClass.simpleName)
                        break
                    }
                    if (failures == 3) delay(15_000)
                }
            }
        }
    }

    /**
     * Mehrere Zeilen in einem Aufruf übersetzen (Übersetzer im Internet): satzweise zusammengefasst und wieder auf die
     * Einblendungen verteilt, wie beim nächtlichen Vorbereiten. Liefert die letzte Zeile als Zusammenhang für die nächste.
     */
    private suspend fun translateBatch(
        batch: List<EmbeddedSubtitles.Entry>,
        smart: de.ayutv.data.translate.SubtitleTranslator,
        target: String,
        before: Pair<String, String>?,
    ): Triple<String, String, Long> {
        val cues = batch.map { de.ayutv.data.translate.SubtitleSentences.Cue(it.startMs, if (it.endMs >= 0) it.endMs else it.startMs + ASSUMED_LINE_MS, it.text.orEmpty()) }
        val groups = de.ayutv.data.translate.SubtitleSentences.groups(cues)
        val texts = groups.map { de.ayutv.data.translate.SubtitleSentences.joined(cues, it) }
        val result = smart.translate(texts, target, sourceFor(cues.first().text), before)
        groups.forEachIndexed { k, range ->
            val sentence = result.getOrNull(k) ?: return@forEachIndexed
            val parts = de.ayutv.data.translate.SubtitleSentences.split(sentence, range.map { de.ayutv.data.translate.SubtitleSentences.plain(cues[it].text).length })
            range.forEachIndexed { j, index ->
                val part = de.ayutv.data.translate.SubtitleSentences.wrap(parts[j])
                aheadTranslations[cues[index].startMs] = part
                aheadDone[cues[index].startMs] = part
            }
        }
        subLog("Block: ${batch.size} Zeilen in einem Aufruf übersetzt", routine = true)
        return Triple(texts.last(), result.lastOrNull().orEmpty(), cues.last().endMs)
    }

    /** Folgende Text-Einblendungen, in denen der Satz von [first] weitergeht (höchstens zwei, noch nicht übersetzt). */
    private fun sentenceAfter(store: EmbeddedSubtitles, format: Format, first: EmbeddedSubtitles.Entry, text: String): List<EmbeddedSubtitles.Entry> {
        val chain = ArrayList<EmbeddedSubtitles.Entry>()
        var previous = first
        var previousText = text
        for (entry in store.upcoming(format, first.startMs + 1, 2) { true }) {
            val next = entry.text ?: break
            if (entry.startMs in aheadTranslations) break
            val gap = if (previous.endMs >= 0) entry.startMs - previous.endMs else entry.startMs - previous.startMs - ASSUMED_LINE_MS
            if (gap > 1_500 || !de.ayutv.data.translate.SubtitleSentences.continues(previousText, next)) break
            chain += entry
            previous = entry
            previousText = next
        }
        return chain
    }

    /**
     * Kurzer Vorlauf (höchstens [PREROLL_MAX_MS]): Der Film hält an, bis die Zeilen der nächsten Minute übersetzt
     * sind, dann bleibt die Übersetzung beim Schauen vorn. Der Player puffert währenddessen weiter, so liegen die
     * Zeilen schon vor. Was schon übersetzt ist (über Nacht, früheres Schauen), braucht keinen Vorlauf.
     * OK oder Zurück: sofort weiterschauen.
     */
    private fun startPreroll(format: Format, thorough: Boolean = false) {
        endPreroll()
        val p = player ?: return
        val from = p.currentPosition
        val until = from + PREROLL_WINDOW_MS
        prerollResume = p.playWhenReady
        prerollJob = lifecycleScope.launch {
            // Gespeicherte Übersetzungen laden lassen: Sind sie schon da, geht es ohne Halt weiter.
            delay(400)
            val started = SystemClock.elapsedRealtime()
            val translatorDeaths = de.ayutv.data.translate.RemoteTranslator.disconnects
            var paused = false
            while (isActive) {
                val player = this@PlayerActivity.player ?: break
                // Übersetzer wurde beendet (Speicher, Absturz): Er muss erst neu laden – nicht darauf warten, der Film läuft
                // weiter und die Übersetzung holt danach auf.
                if (de.ayutv.data.translate.RemoteTranslator.disconnects != translatorDeaths) {
                    subLog("Übersetzer neu gestartet – Vorlauf beendet, der Film läuft weiter")
                    break
                }
                val store = embedded
                val loadedUntil = minOf(until, player.bufferedPosition)
                // Puffer voll (lädt nicht mehr) oder Fenster geladen: mehr Zeilen kommen vorerst nicht dazu.
                val loaded = loadedUntil >= until || !player.isLoading && player.bufferedPosition > from
                // Ab der aktuellen Stelle: Schon vorbeigezogene Zeilen (übersprungen) halten nichts mehr auf.
                val lines = store?.upcoming(format, maxOf(from, player.currentPosition), 400, untilMs = loadedUntil) { true }.orEmpty()
                val done = lines.count { it.startMs in aheadTranslations }
                val elapsed = SystemClock.elapsedRealtime() - started
                if (thorough) {
                    // Übersetzer im Internet: 8–10 s anhalten. In der Zeit lädt der Player weit voraus und DeepL
                    // übersetzt alles Geladene; danach bleibt die Übersetzung beim Schauen sicher vorn. Nur wenn
                    // die Stelle schon übersetzt ist (früher geschaut, nachts vorbereitet), geht es ohne Halt weiter.
                    // (Gespeicherte Übersetzungen kommen kurz nach dem Start aus der Datenbank.)
                    if (elapsed < 2_000 && prepared(player.currentPosition)) break
                    val soon = player.currentPosition + ONLINE_LEAD_MS
                    val missing = lines.any { it.startMs !in aheadTranslations && it.startMs < soon }
                    val ahead = loaded || player.bufferedPosition >= soon
                    if (paused && elapsed >= ONLINE_PAUSE_MIN_MS && !missing && ahead || elapsed >= ONLINE_PAUSE_MAX_MS) break
                } else if ((loaded && done >= lines.size) || elapsed >= PREROLL_MAX_MS) {
                    break
                } else if (!paused && (done >= lines.size || elapsed > PREROLL_DECIDE_MS)) {
                    // Nur anhalten, wenn wirklich Zeilen fehlen, und nur gleich zu Beginn: Ist alles Bekannte schon
                    // übersetzt (über Nacht vorbereitet), läuft der Film einfach weiter, statt mitten drin zu stoppen.
                    if (done >= lines.size && elapsed <= PREROLL_DECIDE_MS) {
                        delay(250)
                        continue
                    }
                    break
                }
                if (!paused) {
                    paused = true
                    player.playWhenReady = false
                }
                val coverage = ((loadedUntil - from).toFloat() / PREROLL_WINDOW_MS).coerceIn(0f, 1f)
                val share = if (lines.isEmpty()) 0f else done.toFloat() / lines.size
                val byTime = elapsed.toFloat() / (if (thorough) ONLINE_PAUSE_MAX_MS else PREROLL_MAX_MS)
                prerollProgress = maxOf(byTime, coverage * 0.3f + share * coverage * 0.7f).coerceIn(0.02f, 0.99f)
                delay(250)
            }
            if (paused) {
                subLog("Vorlauf fertig nach ${SystemClock.elapsedRealtime() - started} ms")
                endPreroll()
            } else {
                prerollProgress = null
                prerollJob = null
            }
        }
    }

    /** Sind die nächsten Minuten ab [positionMs] schon übersetzt (früher geschaut, nachts vorbereitet)? */
    private fun prepared(positionMs: Long): Boolean =
        storedAhead.count { it in positionMs..positionMs + PREPARED_WINDOW_MS } >= PREPARED_MIN_LINES

    /**
     * Übersetzt gerade wirklich ein Dienst im Internet (DeepL) nach [target]? Dann lohnt kurzes Warten auf die Übersetzung.
     * Nicht, solange das DeepL-Kontingent leer ist oder DeepL gerade nicht erreichbar war: Dann rechnet das Gerät, und
     * früher wurde trotzdem auf DeepL gewartet und in DeepL-Blöcken übersetzt (Kurzbericht 04.12.).
     */
    private fun onlineTranslation(target: String): Boolean = translator()?.online(target) == true

    /**
     * Übersetzer gemäß Einstellung für das, was gerade läuft. Sender (Live-TV) lassen bei DeepL einen Rest des
     * Kontingents für Filme und Serien übrig ([de.ayutv.data.translate.DeepLUsage]).
     */
    private fun translator(): de.ayutv.data.repo.Translator? = Translators.from(
        settings,
        if (isLive) de.ayutv.data.translate.DeepLUsage.Purpose.LIVE else de.ayutv.data.translate.DeepLUsage.Purpose.FILM,
    )

    /** Wer nach [target] gerade wirklich übersetzt, für Hinweise: „mit DeepL“ oder „auf dem Gerät (DeepL: …)“. */
    private fun translatorLabel(translator: de.ayutv.data.repo.Translator, target: String): String {
        val deepl = translator as? de.ayutv.data.translate.DeepLTranslator ?: return "mit ${translator.name}"
        val why = deepl.offlineReason(target) ?: return "mit ${translator.name}"
        return "auf dem Gerät ($why)"
    }

    /** Vorlauf beenden und den Film weiterlaufen lassen (falls er vorher lief). */
    fun endPreroll() {
        val job = prerollJob ?: return
        prerollJob = null
        job.cancel()
        if (prerollProgress != null) {
            prerollProgress = null
            if (prerollResume) player?.playWhenReady = true
        }
    }

    /**
     * Übersetzer streikt: die eingebettete Spur im Original zeigen (zeitgenau). Nie auf eine heruntergeladene
     * Datei wechseln, die kann zu einer anderen Fassung gehören. Die gewählte Sprache bleibt gemerkt.
     */
    private fun showOriginalInstead(format: Format, reason: String) {
        val track = textTracks().firstOrNull { (g, i) -> g.getTrackFormat(i).let { it == format || it.id != null && it.id == format.id } }
        stopLiveTranslation()
        val p = player
        if (track != null && p != null) {
            val (group, index) = track
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, index))
                .build()
            textDisabled = false
        }
        val original = Languages.normalize(format.language)?.let { Languages.label(it) } ?: "Original"
        subtitleStatus = "Übersetzung gerade nicht möglich ($reason). Zeige die eingebetteten Untertitel ($original). Neu versuchen: ☰ → Untertitel"
    }

    /** Ehrlich sagen, dass das Gerät nicht mitkommt, und was stattdessen hilft. */
    private fun slowTranslationHint(target: String, lineMs: Long): String {
        val seconds = String.format(Locale.GERMAN, "%.1f", lineMs / 1000f)
        val tip = if (vod != null) " Über Nacht vorbereitet ist alles übersetzt: Film in „Meine Liste“ legen." else ""
        return "Dieses Gerät ist für Live-Übersetzung zu langsam ($seconds s pro Zeile). Ein Teil der Zeilen bleibt im Original.$tip"
    }

    /** Erfolgreich übersetzte Zeilen der laufenden Live-Übersetzung (werden gespeichert) und wofür (Film, Spur, Sprache). */
    private val aheadDone = HashMap<Long, String>()
    private var aheadKey: Triple<String, String, String>? = null

    private fun saveAheadTranslations() {
        val (key, track, language) = aheadKey ?: return
        if (aheadDone.isEmpty()) return
        val lines = HashMap(aheadDone)
        container.scope.launch(Dispatchers.IO) { container.subtitles.saveLineTranslations(key, track, language, lines) }
    }

    /** Gelesene Zeilen einer Spur ohne Sprachangabe, um ihre Sprache zu erkennen. */
    private val unlabelledTexts = ArrayList<String>()

    /**
     * Sprache der Quellspur. Nennt die Spur keine (Live-TV: „Spur 1“), wird sie am Text erkannt, sonst
     * würde deutscher Text als Englisch übersetzt.
     */
    private fun sourceFor(text: String): String? {
        liveSourceLanguage?.let { return it }
        unlabelledTexts += text
        if (unlabelledTexts.size > 20) unlabelledTexts.removeAt(0)
        return Languages.guess(unlabelledTexts)?.also {
            liveSourceLanguage = it
            subtitleStatus = "Untertitel erkannt als ${Languages.label(it)}"
        }
    }

    /** Beendet Live-Übersetzung und eigene Einblendung geladener Untertitel. */
    fun stopLiveTranslation() {
        liveTranslateTarget = null
        externalLanguage = null
        speechSyncInfo = null
        translatedCue = null
        cueJob?.cancel()
        fileTranslationJob?.cancel()
        fileTranslationJob = null
        fileTranslationInfo = null
        externalJob?.cancel()
        externalJob = null
        elasticJob?.cancel()
        elasticJob = null
        sparseJob?.cancel()
        sparseJob = null
        elasticTiming = null
        elasticFromSpeech = false
        matchPercent = null
        syncJob?.cancel()
        speechJob?.cancel()
        speechJob = null
        externalCues = emptyList()
        externalTexts = null
        externalIsTranslation = false
        endPreroll()
        aheadJob?.cancel()
        aheadJob = null
        aheadFormat = null
        saveAheadTranslations()
        aheadKey = null
        aheadDone.clear()
        aheadTranslations.clear()
        originalVisible = false
        embedded?.readImagesOf(null)
    }

    // ---------------------------------------------------------------- Geladene Untertitel

    /**
     * Gespeicherte Untertitel in [language] einblenden (Menü). false, wenn für die Sprache (noch) keine Datei da ist;
     * sonst wird sie im Hintergrund gelesen und dann gezeigt.
     */
    fun showLoaded(language: String): Boolean {
        if (overlay == Overlay.TRACKS) closeOverlay()
        if (subtitleFiles[language] == null) return false
        lifecycleScope.launch { showLoadedNow(language) }
        return true
    }

    /**
     * Wie [showLoaded]; die Datei wird abseits des Hauptthreads gelesen und zerlegt (Kurzbericht 04.12.: Srt.parse
     * 817 ms im Hauptthread – das Bild stand so lange). false, wenn die Datei leer oder kaputt ist.
     */
    private suspend fun showLoadedNow(language: String): Boolean {
        val file = subtitleFiles[language] ?: return false
        val cues = withContext(Dispatchers.IO) { parseCues(file) }
        // Inzwischen eine andere Datei für die Sprache (Menü, Vergleich): die gilt.
        if (subtitleFiles[language] != file) return false
        if (cues.isEmpty()) {
            subtitleStatus = "Die gefundenen Untertitel sind leer"
            return false
        }
        stopLiveTranslation()
        beginExternal(language, cues, texts = null)
        return true
    }

    private fun parseCues(file: File): List<TimedCue> =
        runCatching { Srt.parse(file.readSealed()) }.getOrDefault(emptyList())
            .mapNotNull { cue -> TimedCue(srtMillis(cue.start) ?: return@mapNotNull null, srtMillis(cue.end) ?: return@mapNotNull null, Srt.plainText(cue.text), cue) }
            .sortedBy { it.start }

    /**
     * Geladene Untertitel selbst einblenden statt über den Player: So lassen sie sich zeitlich
     * verschieben. Der Player spielt währenddessen unsichtbar eine eingebettete Spur als Taktgeber.
     */
    private fun beginExternal(language: String, cues: List<TimedCue>, texts: java.util.concurrent.atomic.AtomicReferenceArray<String>?) {
        externalLanguage = language
        autoSwitch = autoSwitchNext
        autoSwitchNext = false
        sourceDecided = false
        manualAnchor = null
        manualSync = false
        seekRecheckFrom = -1L
        compareRounds = 0
        lastComparePlayedMs = -COMPARE_ROUND_GAP_MS
        sameTimingFiles = false
        wrongFileChecked = false
        speechMarginal = false
        dropComparedAlternatives()
        externalCues = cues
        externalTexts = texts
        externalIsTranslation = texts != null
        referenceStarts.clear()
        referenceShowing = false
        elasticTiming = null
        elasticFromSpeech = false
        matchPercent = null
        // Nur, wenn die gespeicherte Lage zu genau dieser Datei gehört (nicht zur Übersetzung in derselben Sprache oder umgekehrt).
        val saved = vod?.let { container.subtitles.timing(it.key, language) }?.takeIf { it.lines == cues.size || it.lines == 0 && texts == null }
        subtitleTiming = saved?.let { SubtitleTiming(it.ratio, it.offsetMs) } ?: SubtitleTiming()
        subtitleDelayMs = saved?.manualMs ?: 0L
        // Beim letzten Mal Zeile für Zeile ausgerichtet: gleich wieder so zeigen (wird wie eine Lage am Ton nachgeprüft).
        if (saved != null && saved.anchors.isNotEmpty()) {
            elasticTiming = ElasticTiming(saved.anchors, saved.ratio)
            elasticFromSpeech = true
        }
        // Nur die Bildrate aus der Filmlänge voreingestellt (Versatz 0): der Versatz muss noch gesucht werden.
        subtitleAutoSynced = saved != null && (saved.offsetMs != 0L || saved.manualMs != 0L || elasticTiming != null)
        syncedBySpeech = false
        syncedByReference = false
        // Auch beim nächsten Ansehen (aus dem Speicher) gilt: per Datei-Hash gefunden, passt genau.
        externalExact = saved?.exact == true
        hashProven = false
        hashCheck = SpeechRecheck.HashCheck()
        hashNextCheckMs = 0L
        speechSyncInfo = if (subtitleAutoSynced) "Gespeicherte Ausrichtung, wird am Ton nachgeprüft" else null
        textDisabled = false
        selectSyncReference()
        startSpeechSync()
        startElasticSync(language, cues)
        startSparseSync(language, cues)
        if (!externalExact) loadHashReference(language)
        if (!subtitleAutoSynced && !externalExact) adoptTimingFromOtherLanguage(language, cues)
        externalJob?.cancel()
        externalJob = lifecycleScope.launch {
            while (true) {
                val position = player?.currentPosition ?: 0L
                // Zeilen-Abgleich ohne Anker in der Nähe (gerade weit gesprungen): lieber kurz nichts als falsche Zeilen,
                // bis die Einblendungen dort gelesen und neu ausgerichtet sind (dauert wenige Sekunden).
                if (!elasticCovers(position)) {
                    translatedCue = null
                    delay(100)
                    continue
                }
                val at = subtitleTimeAt(position)
                val shown = externalTexts
                translatedCue = cues.indices.filter { cues[it].start <= at && cues[it].end > at }
                    .takeIf { it.isNotEmpty() }
                    ?.let { now -> SubtitleLines.distinctLines(now.map { shown?.get(it) ?: cues[it].text }).ifEmpty { null } }
                delay(100)
            }
        }
    }

    /**
     * Der Film hat keine eigene vollständige Untertitelspur: eine Zeitvorlage besorgen (Datei in beliebiger Sprache, die per
     * Datei-Hash genau zu diesem Film gehört). [startElasticSync] richtet die geladene Datei dann sofort an ihr aus.
     */
    private fun loadHashReference(language: String) {
        val request = vod ?: return
        if (hashReferenceKey == request.key || UhdSelfTest.isTest(request.key)) return
        if (textTracks().any { (g, i) -> !g.getTrackFormat(i).isForcedSubtitle() }) return
        hashReferenceKey = request.key
        hashReference = emptyList()
        hashReferenceJob?.cancel()
        hashReferenceJob = lifecycleScope.launch {
            // Hier lesen: Den Player darf nur der Hauptthread fragen. Im Hintergrund brach es jedes Mal ab („wrong thread“), und zu
            // keinem Film kam je eine Zeitvorlage.
            val film = filmInfo()
            val starts = withContext(Dispatchers.IO) {
                runCatching { container.subtitles.timingReference(request.key, request.url, language, settings, film)?.let { file -> parseCues(file).map { it.start } } }
                    .onFailure { Log.w(SUBTITLE_TAG, "Zeitvorlage: ${it.message}") }.getOrNull()
            }.orEmpty()
            if (vod?.key != request.key || starts.size < HASH_REFERENCE_MIN_LINES) return@launch
            hashReference = starts
            subLog("Zeitvorlage zu genau dieser Filmdatei: ${starts.size} Einblendungen")
        }
    }

    /**
     * Ist für diesen Film schon eine andere Sprache ausgerichtet (am Ton, an einer Zeile, per Datei-Hash), deren
     * Zeiten als Taktgeber nehmen: Gesprochen wird in jeder Sprache zur selben Zeit. So passt eine Übersetzung oder
     * eine zweite Sprache sofort, ohne erneut zuzuhören. Aus derselben Vorlage übersetzte Dateien passen exakt.
     */
    private fun adoptTimingFromOtherLanguage(language: String, cues: List<TimedCue>) {
        val request = vod ?: return
        if (cues.size < SubtitleSync.MIN_REFERENCES) return
        lifecycleScope.launch {
            val fit = withContext(Dispatchers.Default) {
                container.subtitles.cachedAll(request.key).filterKeys { it != language }.firstNotNullOfOrNull { (other, file) ->
                    val timing = container.subtitles.timing(request.key, other)?.takeIf { it.offsetMs != 0L || it.manualMs != 0L || it.exact } ?: return@firstNotNullOfOrNull null
                    val reference = SubtitleTiming(timing.ratio, timing.offsetMs)
                    val starts = parseCues(file).map { reference.toVideo(it.start) + timing.manualMs }
                    SubtitleSync.estimate(starts, cues.map { it.start })?.let { other to it }
                }
            } ?: return@launch
            if (externalLanguage != language || subtitleAutoSynced) return@launch
            val (other, found) = fit
            subLog("Ausrichtung von ${Languages.label(other)} übernommen: ${found.timing}")
            applyFit(found.timing, bySpeech = false, toleranceMs = 0)
            speechSyncInfo = "Von den schon ausgerichteten Untertiteln (${Languages.label(other)}) übernommen, wird am Ton nachgeprüft"
        }
    }

    /**
     * Der Film hat nur Einblendungen für fremdsprachige Stellen, Schilder oder Lieder: An den wenigen lässt sich nicht Zeile für Zeile
     * ausrichten, für den Versatz genügen aber oft schon drei ([SparseAlign]). Reichen sie allein nicht, zählt der bis dahin gehörte Ton
     * dazu – zusammen steht die Lage viel früher fest als am Ton allein. [startSpeechSync] prüft sie danach weiter nach.
     */
    private fun startSparseSync(language: String, cues: List<TimedCue>) {
        sparseJob?.cancel()
        sparseTiming = null
        if (vod == null) return
        val lines = cues.map { it.start to it.end }
        sparseJob = lifecycleScope.launch {
            var shown = emptyList<SparseAlign.Shown>()
            var align: SparseAlign? = null
            var lastHeard = 0
            // Erst den Aufrufer fertig werden lassen (siehe [startElasticSync]).
            yield()
            while (isActive && externalLanguage == language) {
                val store = embedded
                val open = !subtitleAutoSynced && !externalExact && !manualSync && !syncedByReference && sparseTiming == null
                if (open && store != null && timingReferences().size < SubtitleSync.MIN_REFERENCES) {
                    val position = player?.currentPosition ?: 0L
                    val heard = if (heat.hot) 0 else speechSeconds()
                    val fit = speechWork {
                        val now = store.sparseReferences()
                        val more = now != shown
                        if (more) {
                            shown = now
                            align = SparseAlign(now, lines).takeIf { it.usable }
                        }
                        val few = align
                        if (few == null || !more && heard < lastHeard + SPARSE_MORE_SECONDS) null else {
                            val voice = if (heard < SPARSE_MIN_SECONDS) null else {
                                lastHeard = heard
                                SpeechSync.voiceScores(speechSignal(position - SPEECH_WINDOW_MS, position + SPEECH_AHEAD_MS), lines, SPARSE_MIN_SECONDS)
                            }
                            few.fit(position, voice)
                        }
                    }
                    if (externalLanguage != language) break
                    if (fit != null && !subtitleAutoSynced && !manualSync && !syncedByReference) {
                        sparseTiming = fit.timing
                        subLog("An den wenigen Einblendungen des Films ausgerichtet: ${fit.timing}, ${fit.matched} von ${fit.references} haben eine Zeile" +
                            if (lastHeard > 0) ", dazu $lastHeard s Ton" else "")
                        applyFit(fit.timing, bySpeech = false, toleranceMs = 0)
                        speechSyncInfo = "An den wenigen Einblendungen des Films ausgerichtet, wird am Ton nachgeprüft"
                    }
                }
                delay(SPARSE_CHECK_MS)
            }
        }
    }

    /** Gibt es beim Zeilen-Abgleich einen Anker in der Nähe von [position]? (Ohne Zeilen-Abgleich immer.) */
    private fun elasticCovers(position: Long): Boolean =
        elasticFromSpeech || hasHashReference || elasticTiming?.let { it.distanceTo(position - subtitleDelayMs) <= ELASTIC_COVER_MS } ?: true

    /** Filmzeit, zu der die geladene Zeile [text] eingeblendet wird (für den Gerätetest). */
    fun shownAt(text: String): Long? = externalCues.firstOrNull { it.text.replace('\n', ' ') == text }
        ?.let { (elasticTiming?.toVideo(it.start) ?: subtitleTiming.toVideo(it.start)) + subtitleDelayMs }

    /** Filmposition → Zeit in der geladenen Datei (automatische und manuelle Verschiebung eingerechnet). */
    private fun subtitleTimeAt(position: Long): Long =
        elasticTiming?.toSubtitle(position - subtitleDelayMs) ?: subtitleTiming.toSubtitle(position - subtitleDelayMs)

    /**
     * Zeile für Zeile ausrichten: Die eingebetteten Untertitel des Films (jede Sprache, auch Bild-Untertitel) geben den Takt.
     * Meist nennt das Verzeichnis der Datei die Zeiten aller Einblendungen gleich beim Öffnen ([EmbeddedSubtitles.setIndex]) –
     * dann steht die Lage für den ganzen Film sofort nach dem Laden fest. Sonst liest der Player sie 30–60 s voraus mit.
     * Jede Zeile der geladenen Datei bekommt den Versatz ihrer Umgebung, so passt eine andere Fassung auch nach fehlenden Szenen
     * oder Werbepausen. Passt die Datei nur mäßig, werden einmal bis zu zwei weitere
     * Dateien derselben Suche verglichen und die beste genommen.
     */
    private fun startElasticSync(language: String, cues: List<TimedCue>) {
        elasticJob?.cancel()
        val starts = cues.map { it.start }
        elasticJob = lifecycleScope.launch {
            var lastCount = 0
            // Hat schon eine Messung ein Urteil ergeben (Gesamtlage oder Zeilen-Abgleich)? Vorher heißt „0 %“ nur
            // „noch zu wenig Einblendungen“ – nicht „passt nicht“.
            var verdict = false
            // Erst den Aufrufer fertig werden lassen (er setzt nach [beginExternal] noch die bekannte Lage), dann sofort los.
            yield()
            while (isActive && externalLanguage == language) {
                val references = timingReferences()
                // Schnell: Der Player liest 20–30 s voraus. Schon mit den ersten Einblendungen dort den Versatz bestimmen und
                // sofort übernehmen, bevor die Zeilen zu sehen sind (nicht erst warten, bis sie gezeigt wurden).
                if (references.size >= SubtitleSync.MIN_REFERENCES && references.size != lastCount && elasticTiming == null && !manualSync) {
                    val fit = withContext(SideWork.dispatcher) { SubtitleSync.estimate(references, starts) }
                    if (externalLanguage != language) break
                    if (fit != null) {
                        verdict = true
                        syncedByReference = true
                        applyFit(fit.timing, bySpeech = false, toleranceMs = 150)
                    }
                    matchPercent = fit?.let { SubtitleSync.coverage(references, starts, it.timing) } ?: 0
                }
                if (references.size >= SubtitleAlign.MIN_REFERENCES && references.size != lastCount) {
                    lastCount = references.size
                    val (global, result) = withContext(SideWork.dispatcher) { alignTo(references, starts) }
                    if (externalLanguage != language) break
                    // Zeilen-Abgleich noch ohne Ergebnis (zu wenige sichere Zuordnungen): die Schnellprüfung gilt weiter.
                    result?.let { matchPercent = it.percent; verdict = true }
                    // Nur erschlossene Zeiten (Bild-Untertitel ohne Dauer im Verzeichnis) dürfen keine Datei verwerfen: Passt es damit
                    // nicht klar, zählen allein die gelesenen Einblendungen.
                    if ((result?.percent ?: 0) < fitPercent(references.size) && !hasHashReference && embedded?.dropUnsureIndex() == true) {
                        if (result == null) {
                            delay(100)
                            continue
                        }
                        verdict = false
                    }
                    if (result != null && result.percent >= ELASTIC_MIN_PERCENT && !manualSync) {
                        val first = elasticTiming == null
                        elasticTiming = result.timing
                        elasticFromSpeech = false
                        // Gesamtversatz mitführen (Anzeige, Speichern, Rückfall, wenn der Zeilen-Abgleich später wegfällt).
                        global?.let { subtitleTiming = it }
                        syncedByReference = true
                        syncedBySpeech = false
                        subtitleAutoSynced = true
                        // Die eigene Spur des Films bestätigt auch eine per Datei-Hash gefundene Datei: keine Gegenprobe am Ton nötig.
                        if (!hasHashReference) hashProven = true
                        saveTiming()
                        if (first) {
                            subLog("Zeile für Zeile $referenceName ausgerichtet: ${result.matched} von ${result.references} Einblendungen, ${result.percent} %")
                            subtitleStatus = "Untertitel Zeile für Zeile $referenceName ausgerichtet – passt ${result.percent} %"
                        }
                    }
                    // OpenSubtitles oder Übersetzung der Spur: entscheiden, sobald es sicher ist.
                    if (autoSwitch && !sourceDecided) {
                        if (decideSource(language, references, verdict)) return@launch
                        delay(1_000)
                        continue
                    }
                    // Die Zeiten des ganzen Films sind bekannt, und die Datei hat damit keinen gemeinsamen Takt: Sie gehört zu einem
                    // anderen Film. Gleich die nächste holen – früher fiel das erst nach 60 gezeigten Einblendungen auf.
                    if ((result?.percent ?: 0) < WRONG_FILE_PERCENT && references.size >= WHOLE_FILM_MIN && embedded?.knowsWholeFilm() == true &&
                        !hasHashReference && !subtitleAutoSynced && !externalExact && !manualSync && externalTexts == null
                    ) {
                        subLog("Datei passt zu keiner Stelle des Films (${references.size} Einblendungen der Spur, ${result?.percent ?: 0} %)")
                        if (replaceWrongSubtitles()) return@launch
                    }
                    // Passt mäßig (oder gar nicht): einmal weitere Dateien vergleichen und die beste nehmen.
                    if (language !in comparedLanguages && references.size >= COMPARE_REFERENCES &&
                        (result?.percent ?: 0) < de.ayutv.data.repo.OpenSubtitlesQuota.compareBelowPercent
                    ) {
                        comparedLanguages += language
                        if (compareCandidates(language, references, result?.percent ?: 0)) return@launch
                    }
                }
                // Ausgerichtet und Anker in der Nähe: selten nachprüfen. Nach einem Sprung (kein Anker in der Nähe): sofort
                // mit den dort neu gelesenen Einblendungen weiter ausrichten.
                delay(1_000)
                if (elasticTiming != null) {
                    var waited = 1_000L
                    while (waited < 30_000 && isActive && elasticCovers(player?.currentPosition ?: 0L)) {
                        delay(1_000)
                        waited += 1_000
                    }
                }
            }
        }
    }

    /**
     * Passt die geladene Datei? Klar daneben (unter [EARLY_MISS_PERCENT] bei den ersten Einblendungen) oder nach
     * [DECIDE_REFERENCES] Einblendungen unter [FIT_PERCENT]: erst weitere Dateien vergleichen, dann auf die Übersetzung
     * der Spur des Films wechseln (auf dem Gerät, langsamer, nur bei einer klar falschen Datei). true = Datei gewechselt.
     */
    private suspend fun decideSource(language: String, references: List<Long>, verdict: Boolean): Boolean {
        val percent = matchPercent ?: 0
        // Noch kein Urteil (zu wenige Einblendungen für einen sicheren Abgleich): weiter sammeln. Früher galt das als
        // „passt 0 %“ – schon nach 12 Einblendungen wurde jede Datei verworfen (der Zeilen-Abgleich braucht dann alle
        // 12 sicher zugeordnet) und auf die Übersetzung gewechselt. Erst nach doppelt so vielen ohne Urteil aufgeben.
        // Ohne Urteil erst nach doppelt so vielen wie [DECIDE_REFERENCES] (40) aufgeben. 0.61.41 versuchte 30: Der dazu
        // geschriebene SubtitleSyncTest zeigte, dass passende Dateien mit 30 Einblendungen nicht zuverlässig ein Urteil
        // haben – sie wären fälschlich verworfen worden. Deshalb bleibt es bei 40.
        if (!verdict && references.size < DECIDE_REFERENCES * 2) return false
        val clearMiss = percent < EARLY_MISS_PERCENT
        if (!clearMiss && references.size < DECIDE_REFERENCES) return false
        if (percent >= fitPercent(references.size)) {
            sourceDecided = true
            subLog("OpenSubtitles passt ($percent % nach ${references.size} Einblendungen) – bleibt")
            return false
        }
        if (language !in comparedLanguages) {
            comparedLanguages += language
            // Eine besser passende Datei beginnt die Prüfung von vorn.
            autoSwitchNext = true
            if (compareCandidates(language, references, percent)) return true
            autoSwitchNext = false
        }
        if (externalLanguage != language) return true
        sourceDecided = true
        val best = matchPercent ?: percent
        if (bestTranslationSource(allowForced = false) == null || !onlineTranslation(language) && best >= EARLY_MISS_PERCENT) {
            subLog("OpenSubtitles passt nur $best %, keine schnelle Übersetzung – bleibt")
            return false
        }
        subLog("OpenSubtitles passt nur $best % (${references.size} Einblendungen) – wechsle zur Übersetzung der Spur")
        lifecycleScope.launch { switchToTranslation(language, best) }
        return true
    }

    /** Statt der geladenen Datei die Spur des Films übersetzen; für diesen Film (diese Folge) gemerkt. */
    private fun switchToTranslation(language: String, percent: Int) {
        val source = bestTranslationSource(allowForced = false) ?: return
        vod?.let { container.playerMemory.setSubtitleSource(PlayerMemory.autoKey(it.key), PlayerMemory.SOURCE_TRANSLATE) }
        stopLiveTranslation()
        // Der Player ist schon 20–30 s voraus: Die Übersetzung ist fertig, bevor die Zeilen kommen, kein Vorlauf nötig.
        startLiveTranslation(language, source)
        autoSwitched = percent
        subtitleStatus = "OpenSubtitles passt nur $percent % – übersetze stattdessen die Spur des Films"
    }

    /** Übereinstimmung der Datei, gegen die automatisch zur Übersetzung gewechselt wurde (für das Menü). */
    var autoSwitched by mutableStateOf<Int?>(null); private set

    /**
     * Sprache, für die das Menü die Wahl der Quelle zeigt: OpenSubtitles (menschlich übersetzt) oder Übersetzung
     * (DeepL bzw. Gerät) – der Spur des Films oder, ohne eigene Spur, einer Datei in anderer Sprache (meist Englisch).
     */
    val sourceChoiceLanguage: String? get() {
        if (vod == null || !settings.translationEnabled) return null
        val language = externalLanguage ?: liveTranslateTarget ?: return null
        return language.takeIf { bestTranslationSource(allowForced = false) != null || settings.onlineSubtitlesEnabled }
    }

    /** Die eingeblendeten Untertitel sind eine Übersetzung (einer Datei in anderer Sprache). */
    var externalIsTranslation by mutableStateOf(false); private set

    /** Hat der Film eine eigene Untertitelspur, die sich übersetzen lässt? (Menü: wie die Übersetzung heißt.) */
    val hasTranslatableTrack: Boolean get() = bestTranslationSource(allowForced = false) != null

    /** Name des Übersetzers für das Menü („DeepL“, „DnA-Übersetzer“ …). */
    val translatorName: String get() {
        val translator = translator() ?: return "Übersetzer"
        // DeepL-Kontingent leer o. ä.: Es übersetzt das Gerät – so auch im Menü nennen.
        val target = liveTranslateTarget ?: externalLanguage ?: settings.lastTranslationTarget
        val deepl = translator as? de.ayutv.data.translate.DeepLTranslator ?: return translator.name
        return if (deepl.online(target)) deepl.name else deepl.fallbackName ?: deepl.name
    }

    /** Im Menü gewählt: OpenSubtitles ([translate] = false) oder Übersetzung der Spur; je Film bzw. Serie gemerkt. */
    fun chooseSubtitleSource(language: String, translate: Boolean) {
        autoSwitched = null
        loadSubtitles(language, if (translate) PlayerMemory.SOURCE_TRANSLATE else PlayerMemory.SOURCE_FILE)
    }

    /** Erst grob (Versatz und Bildrate), dann Zeile für Zeile. */
    private fun alignTo(references: List<Long>, starts: List<Long>): Pair<SubtitleTiming?, SubtitleAlign.Result?> {
        val estimated = SubtitleSync.estimate(references, starts)?.timing
        val global = estimated ?: subtitleTiming.takeIf { subtitleAutoSynced }
        return estimated to SubtitleAlign.align(references, starts, global?.ratio ?: 1.0, global?.offsetMs ?: 0L)
    }

    /**
     * Bis zu zwei weitere Dateien derselben Suche laden und an der Spur messen; true, wenn eine übernommen wurde.
     */
    private suspend fun compareCandidates(language: String, references: List<Long>, current: Int): Boolean {
        val request = vod ?: return false
        val wanted = de.ayutv.data.repo.OpenSubtitlesQuota.candidatesPerFilm - 1
        fun stillAsked() = externalLanguage == language
        if (wanted <= 0 || !stillAsked() || !container.subtitles.hasAlternatives(request.key, language)) return false
        speechSyncInfo = "Vergleiche weitere Untertitel-Dateien ${if (hasHashReference) "mit einer zeitgenauen Datei" else "mit der Spur des Films"} …"
        // Alle weiteren Treffer gleichzeitig laden und gleichzeitig vergleichen (früher eine nach der anderen).
        val alternatives = container.subtitles.downloadAlternatives(request.key, language, settings, filmInfo(), wanted)
        if (alternatives.isEmpty()) return false
        class Scored(val alternative: de.ayutv.data.repo.SubtitleRepository.Alternative, val cues: List<TimedCue>,
                     val global: SubtitleTiming?, val result: SubtitleAlign.Result?, val percent: Int)
        val scored = withContext(Dispatchers.Default) {
            alternatives.map { alt ->
                val cues = parseCues(alt.file)
                val (global, result) = alignTo(references, cues.map { it.start })
                // Ohne Zeilen-Abgleich (noch wenige Einblendungen) zählt die Gesamtlage – sonst stand jede Datei bei 0 %.
                val percent = result?.percent ?: global?.let { SubtitleSync.coverage(references, cues.map { c -> c.start }, it) } ?: 0
                Scored(alt, cues, global, result, percent)
            }
        }
        scored.forEach { subLog("Weitere Datei „${it.alternative.release}“ passt zu ${it.percent} % (bisher $current %)") }
        val needed = maxOf(ELASTIC_MIN_PERCENT, current + 10)
        val best = scored.filter { it.result != null && it.percent >= needed }.maxByOrNull { it.percent }
        scored.filter { it !== best }.forEach { container.subtitles.dropAlternative(it.alternative) }
        if (best == null || !stillAsked()) {
            best?.let { container.subtitles.dropAlternative(it.alternative) }
            return false
        }
        val file = container.subtitles.adoptAlternative(request.key, language, best.alternative)
        subtitleFiles[language] = file
        beginExternal(language, best.cues, null)
        elasticTiming = best.result!!.timing
        best.global?.let { subtitleTiming = it }
        matchPercent = best.percent
        syncedByReference = true
        subtitleAutoSynced = true
        saveTiming()
        subtitleStatus = "Andere Untertitel-Datei passt besser (${best.percent} % statt $current %) – übernommen und Zeile für Zeile ausgerichtet"
        return true
    }

    /** Untertitel früher (negativ) oder später (positiv) einblenden; wird pro Film gemerkt. */
    fun shiftSubtitles(deltaMs: Long) {
        subtitleDelayMs += deltaMs
        subtitleStatus = "Untertitel ${formatShift(subtitleDelayMs + subtitleTiming.offsetMs)}"
        saveTiming()
    }

    /** Fortschritt der vorausschauenden Übersetzung einer Untertitel-Datei (null = keine läuft). */
    var fileTranslationInfo by mutableStateOf<String?>(null); private set

    /** Gesamtverschiebung der geladenen Untertitel gegenüber der Datei, für die Anzeige. */
    val subtitleShiftLabel: String get() = formatShift(subtitleTiming.offsetMs + subtitleDelayMs) +
        if (subtitleTiming.ratio != 1.0) ", Bildrate korrigiert" else ""

    /**
     * Wie sicher die Untertitel gerade zum Bild passen, als kurze Zeile für die Info-Leiste (null: keine
     * Untertitel von außen und keine Übersetzung).
     */
    val syncBadge: String? get() {
        if (externalLanguage == null) return if (liveTranslateTarget != null) "✓ Untertitel zeitgenau (Spur des Films übersetzt)" else null
        val info = speechSyncInfo
        return when {
            manualSync -> "✓ Untertitel von Hand ausgerichtet ($subtitleShiftLabel)"
            elasticTiming != null -> "✓ Untertitel Zeile für Zeile ${if (syncedByReference) "$referenceName " else ""}ausgerichtet" + (matchPercent?.let { " · passt $it %" } ?: "")
            syncedByReference -> "✓ Untertitel $referenceName ausgerichtet"
            externalExact -> "✓ Untertitel passen genau zu dieser Datei"
            subtitleAutoSynced && syncedBySpeech -> "✓ Untertitel am Ton ausgerichtet ($subtitleShiftLabel)"
            subtitleAutoSynced && sparseTiming == subtitleTiming -> "✓ Untertitel an den wenigen Einblendungen des Films ausgerichtet ($subtitleShiftLabel)"
            subtitleAutoSynced -> "✓ Untertitel: gespeicherte Ausrichtung ($subtitleShiftLabel)"
            else -> "◌ Untertitel noch nicht geprüft" + (info?.let { " – $it" } ?: "") + ". Passt es nicht: ☰ → Untertitel-Zeit einstellen"
        }
    }

    /** Untertitel-Zeit von Hand einstellen (Feld im Menü, schließt nicht von selbst). */
    var syncPanel by mutableStateOf(false); private set

    /**
     * Ausrichten mit einem Druck: unten steht groß die Zeile, die als Nächstes kommt. Sobald man sie hört, OK.
     * ◀ ▶ nimmt die vorige/nächste Zeile, ▲ ▼ schiebt um eine halbe Sekunde. Kein Suchen in einer Liste.
     */
    var syncCandidate by mutableStateOf(-1); private set
    /** Rückmeldung nach dem Druck („✓ ausgerichtet …“), sonst null. */
    var syncConfirmed by mutableStateOf<String?>(null); private set
    private var syncCloseJob: Job? = null

    fun openSyncPanel() {
        closeOverlay()
        syncCandidate = nextCueIndex()
        syncConfirmed = null
        syncPanel = true
    }

    fun closeSyncPanel() {
        syncCloseJob?.cancel()
        syncPanel = false
        syncConfirmed = null
        overlayToken++
    }

    /** Die Zeile, die nach der jetzigen Ausrichtung als Nächstes beginnt. */
    private fun nextCueIndex(): Int {
        val at = subtitleTimeAt(player?.currentPosition ?: 0L)
        val index = externalCues.indexOfFirst { it.start >= at - 500 }
        return if (index < 0) externalCues.lastIndex else index
    }

    /** Beginn der angezeigten Zeile in der Datei (für Tests). */
    val syncCandidateStart: Long? get() = externalCues.getOrNull(syncCandidate)?.start

    fun syncCue(index: Int): String? = externalCues.getOrNull(index)?.let { cue ->
        (externalTexts?.get(index) ?: cue.text).replace('\n', ' ')
    }

    fun syncStep(delta: Int) {
        if (externalCues.isEmpty()) return
        syncCloseJob?.cancel()
        syncConfirmed = null
        syncCandidate = (syncCandidate + delta).coerceIn(0, externalCues.lastIndex)
    }

    /** Die angezeigte Zeile wird gerade gesprochen. */
    fun syncConfirm() {
        val cue = externalCues.getOrNull(syncCandidate) ?: return
        anchorSubtitle(cue.start)
        syncConfirmed = "✓ Ausgerichtet ($subtitleShiftLabel). Passt es noch nicht ganz: in ein paar Minuten einfach noch eine Zeile bestätigen."
        syncCandidate = nextCueIndex()
        syncCloseJob?.cancel()
        syncCloseJob = lifecycleScope.launch {
            delay(5_000)
            closeSyncPanel()
        }
    }

    /** Tasten, solange die Ausrichtungsleiste offen ist. OK wirkt schon beim Drücken (genauer). */
    private fun handleSyncKey(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return true
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> if (event.repeatCount == 0) syncConfirm()
            KeyEvent.KEYCODE_DPAD_LEFT -> syncStep(-1)
            KeyEvent.KEYCODE_DPAD_RIGHT -> syncStep(+1)
            KeyEvent.KEYCODE_DPAD_UP -> { syncCloseJob?.cancel(); shiftSubtitles(-500) }
            KeyEvent.KEYCODE_DPAD_DOWN -> { syncCloseJob?.cancel(); shiftSubtitles(500) }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> player?.let { it.playWhenReady = !it.playWhenReady }
            else -> return false
        }
        return true
    }

    class SyncLine(val start: Long, val text: String, val upcoming: Boolean)

    /** Zeilen der geladenen Datei rund um die jetzige Stelle, zum Antippen, sobald eine gesprochen wird. */
    fun syncLines(): List<SyncLine> {
        val at = subtitleTimeAt(player?.currentPosition ?: 0L)
        return externalCues.filter { it.start in at - SYNC_LINES_BACK_MS..at + SYNC_LINES_AHEAD_MS }
            .map { SyncLine(it.start, it.text.replace('\n', ' '), it.start >= at) }
    }

    /** Zuletzt von Hand festgelegte Zeile (Filmzeit, Zeit in der Datei), für die Bildraten-Korrektur aus zwei Punkten. */
    private var manualAnchor: Pair<Long, Long>? = null
    /** Von Hand an einer Zeile ausgerichtet: Die automatische Ausrichtung überschreibt das nicht mehr. */
    private var manualSync = false
    /** Position nach einem großen Sprung, ab der einmal neu am Ton geprüft wird (-1 = nichts zu prüfen). */
    private var seekRecheckFrom = -1L

    /**
     * Die Zeile mit Beginn [cueStart] wird gerade gesprochen: so verschieben, dass sie genau jetzt beginnt.
     * Ein Druck genügt, egal wie weit die Untertitel daneben lagen. Ein zweiter Druck mindestens drei
     * Minuten später erkennt auch eine falsche Bildrate (Untertitel laufen langsam auseinander).
     */
    fun anchorSubtitle(cueStart: Long) {
        val position = (player?.currentPosition ?: return) - REACTION_MS
        val previous = manualAnchor
        val ratio = previous?.takeIf { abs(cueStart - it.second) >= 3 * 60_000L }?.let { (video, subtitle) ->
            val raw = (position - video).toDouble() / (cueStart - subtitle)
            SYNC_RATIOS.minByOrNull { abs(it - raw) }?.takeIf { abs(it - raw) / it < 0.003 }
        }
        val elastic = elasticTiming
        if (elastic != null) {
            // Zeile für Zeile ausgerichtet: nur den Rest von Hand ausgleichen, die Ausrichtung bleibt.
            subtitleDelayMs = position - elastic.toVideo(cueStart)
        } else if (ratio != null && ratio != subtitleTiming.ratio) {
            subtitleTiming = SubtitleTiming(ratio, position - (cueStart * ratio).toLong())
            subtitleDelayMs = 0
        } else {
            subtitleDelayMs = position - subtitleTiming.toVideo(cueStart)
        }
        manualAnchor = position to cueStart
        manualSync = true
        subtitleAutoSynced = true
        speechSyncInfo = "Von Hand ausgerichtet"
        subtitleStatus = "Untertitel ausgerichtet ($subtitleShiftLabel)"
        saveTiming()
    }

    private fun saveTiming() {
        val request = vod ?: return
        val language = externalLanguage ?: return
        val elastic = elasticTiming
        val saved = SubtitleRepository.SavedTiming(elastic?.ratio ?: subtitleTiming.ratio, subtitleTiming.offsetMs, subtitleDelayMs, externalExact,
            elastic?.anchors.orEmpty(), externalCues.size)
        container.scope.launch(Dispatchers.IO) { container.subtitles.saveTiming(request.key, language, saved) }
    }

    /**
     * Eine eingebettete Spur unsichtbar mitlaufen lassen (Bild-Untertitel genügen): Ihre Einblendungen
     * zeigen, wann im Film gesprochen wird. Vollständige Spuren vor erzwungenen.
     */
    private fun selectSyncReference() {
        val p = player ?: return
        val candidates = textTracks().sortedBy { (g, i) -> if (g.getTrackFormat(i).isForcedSubtitle()) 1 else 0 }
        val (group, index) = candidates.firstOrNull() ?: return
        if (group.isTrackSelected(index)) return
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, index))
            .build()
    }

    private fun recordReference(cueGroup: CueGroup) {
        val showing = cueGroup.cues.isNotEmpty()
        val begins = showing && !referenceShowing
        referenceShowing = showing
        val p = player ?: return
        if (!begins || SystemClock.elapsedRealtime() < ignoreReferenceUntil) return
        // Nur fremdsprachige Stellen, Schilder oder Lieder: kein Takt, an dem eine Datei als falsch gelten könnte. Früher wurde nach 60
        // solchen Einblendungen die richtige verworfen. Sie zählen in [startSparseSync].
        if (textTracks().any { (g, i) -> g.isTrackSelected(i) && g.getTrackFormat(i).isForcedSubtitle() } ||
            isSideTrack(embedded?.referenceStarts().orEmpty().size, externalCues.size)
        ) return
        val position = p.currentPosition
        val time = (cueGroup.presentationTimeUs / 1000).takeIf { cueGroup.presentationTimeUs != C.TIME_UNSET && abs(it - position) < 3_000 } ?: position
        if (referenceStarts.isNotEmpty() && abs(referenceStarts.last() - time) < 300) return
        referenceStarts += time
        if (referenceStarts.size > 400) referenceStarts.removeAt(0)
        if (referenceStarts.size < SubtitleSync.MIN_REFERENCES || syncJob?.isActive == true) return
        // Schon Zeile für Zeile ausgerichtet: genauer als der eine Gesamtversatz hier.
        if (elasticTiming != null) return
        val references = referenceStarts.toList()
        val starts = externalCues.map { it.start }
        syncJob = lifecycleScope.launch {
            val fit = withContext(Dispatchers.Default) { SubtitleSync.estimate(references, starts) }
            if (externalLanguage == null) return@launch
            if (fit == null) {
                // Nach vielen Einblendungen immer noch kein gemeinsamer Takt: Die Datei gehört zu einem
                // anderen Film (oder einer ganz anderen Fassung). Verwerfen und den nächsten Treffer laden.
                // Der Zeilen-Abgleich hat noch nicht entschieden oder findet einen Teil wieder: nicht verwerfen.
                if (references.size >= WRONG_FILE_REFERENCES && !subtitleAutoSynced && externalTexts == null && (matchPercent ?: 0) < WRONG_FILE_PERCENT) replaceWrongSubtitles()
                return@launch
            }
            syncedByReference = true
            applyFit(fit.timing, bySpeech = false, toleranceMs = 150)
        }
    }

    /** Automatisch gefundene Lage übernehmen, wenn sie spürbar von der jetzigen abweicht. */
    private fun applyFit(timing: SubtitleTiming, bySpeech: Boolean, toleranceMs: Long, afterSeek: Boolean = false) {
        // Von Hand an einer Zeile ausgerichtet: Das ist genauer als jede Schätzung, nicht wieder verstellen –
        // außer nach einem großen Sprung, wenn der Ton dort sicher einen anderen Versatz zeigt (gekürzte Fassung).
        if (manualSync && !afterSeek) return
        if (afterSeek) {
            val here = subtitleTimeAt(player?.currentPosition ?: 0L)
            val jump = abs(timing.toVideo(here) - subtitleTiming.toVideo(here) - subtitleDelayMs)
            if (jump < 1_000) return
            subLog("Nach dem Spulen neu ausgerichtet: $timing (Abweichung $jump ms)")
            subtitleDelayMs = 0L
            subtitleTiming = timing
            subtitleAutoSynced = true
            syncedBySpeech = bySpeech
            subtitleStatus = "Nach dem Spulen am Ton nachgeprüft und neu ausgerichtet (${formatShift(timing.offsetMs)})"
            saveTiming()
            return
        }
        // Von Hand verschoben, bevor überhaupt automatisch ausgerichtet war: Das war der Versuch, denselben
        // Versatz auszugleichen, den die Ausrichtung jetzt genau kennt.
        if (!subtitleAutoSynced) subtitleDelayMs = 0L
        val here = subtitleTimeAt(player?.currentPosition ?: 0L)
        val jump = abs(timing.toVideo(here) - subtitleTiming.toVideo(here))
        if (jump < toleranceMs && subtitleAutoSynced) {
            // Der Ton bestätigt die gespeicherte Ausrichtung: Ab jetzt gilt sie als am Ton ausgerichtet. Vorher blieb
            // syncedBySpeech dabei aus, die Prüfung zählte nie als Bestätigung und lief die ganze Folge im 20-s-Takt weiter
            // (Kurzbericht 12.12., Shameless S11 E12 zum zweiten Mal: 30 Runden mit demselben Versatz von 10,4 s).
            if (bySpeech && !syncedBySpeech && elasticTiming == null && !manualSync) syncedBySpeech = true
            return
        }
        val first = !subtitleAutoSynced || syncedBySpeech != bySpeech
        if (!subtitleAutoSynced && subtitleSearchStartedAt > 0) {
            subLog("Erste Ausrichtung ${if (bySpeech) "am Ton" else "an der Spur des Films"} nach ${(SystemClock.elapsedRealtime() - subtitleSearchStartedAt) / 1000} s ab Suche")
        }
        subtitleTiming = timing
        subtitleAutoSynced = true
        syncedBySpeech = bySpeech
        if (first || jump >= 1_000) {
            subtitleStatus = (if (bySpeech) "Untertitel am Ton ausgerichtet (" else "Untertitel automatisch angepasst (") +
                formatShift(timing.offsetMs + subtitleDelayMs) + (if (timing.ratio != 1.0) ", Bildrate korrigiert" else "") + ")"
        }
        if (!onlyMarginal) saveTiming()
    }

    /**
     * Ohne eingebettete Untertitel als Taktgeber: die geladenen Untertitel am gesprochenen Ton ausrichten.
     * Alle 20 s mit den letzten 15 Minuten Ton (erstmals nach 2 Minuten); so folgt die Ausrichtung auch gekürzten Fassungen, in
     * denen der Versatz mitten im Film springt. Wird der Ton durchgereicht (Dolby an Soundbar), hört die
     * App nichts mit: dann einmal auf Dekodieren im Gerät umstellen.
     */
    private fun startSpeechSync() {
        speechJob?.cancel()
        speechStateLogged = false
        speechStable = 0
        if (vod == null) return
        speechJob = lifecycleScope.launch {
            var lastHeard = -1
            var playedMs = 0L
            var lastRoundPlayedMs = Long.MIN_VALUE / 2
            val doubt = SpeechRecheck.Doubt()
            // Gleich mit dem schon geladenen Ton anfangen. Einen Augenblick Vorsprung: An eigenen Untertiteln des Films steht die
            // Lage meist schon, dann braucht es den Ton nicht.
            delay(SPEECH_START_MS)
            updateAudioAhead()
            while (isActive && externalLanguage != null) {
                // Bis zum ersten Treffer alle 2 s prüfen (so früh wie möglich), danach alle 20 s nachprüfen – steht die Lage,
                // seltener (siehe SpeechRecheck).
                val step = if (subtitleSettled) SpeechRecheck.CHECK_MS else SPEECH_FIRST_CHECK_MS
                delay(step)
                updateAudioAhead()
                val p = player ?: continue
                if (!p.isPlaying) continue
                // Gerät heiß: Rechnen nebenbei ruht, bis es abgekühlt ist. Das Abspielen geht vor.
                if (heat.hot) continue
                playedMs += step
                if (hashUnproven) checkHashBySpeech(p.currentPosition, playedMs)
                if (syncedByReference) {
                    speechSyncInfo = if (hasHashReference) "An einer Datei ausgerichtet, die genau zu diesem Film gehört" else "An den eingebetteten Untertiteln des Films ausgerichtet"
                    continue
                }
                // Per Datei-Hash genau passend: nicht am Ton ausrichten (nur die Gegenprobe oben). Früher lief die Ausrichtung
                // trotzdem, fand keinen Takt und verwarf nach 8 Minuten Ton ausgerechnet die eine Datei, die genau passte.
                if (externalExact) {
                    speechSyncInfo = "Untertitel passen zur Datei (keine Ausrichtung nötig)"
                    continue
                }
                val heard = speechSeconds()
                // Für den Fehlerbericht einmal festhalten, ob überhaupt Ton zum Ausrichten ankommt.
                if (!speechStateLogged && playedMs >= 10_000) {
                    speechStateLogged = true
                    subLog("Ausrichtung: nach ${playedMs / 1000} s ${heardSpeech.seconds()} s Ton gehört, ${aheadSpeech.seconds()} s nebenbei ausgewertet" +
                        " (Ton ${if (dna?.audioPassthrough == true) "an Soundbar/Receiver durchgereicht" else "im Gerät"}, ${speechNetDetail()})")
                }
                if (heard < 5) {
                    // Ton geht an Soundbar/Receiver: Nur umstellen, wenn die Untertitel nicht schon passen
                    // (gespeicherte Ausrichtung) – sonst bliebe der Raumklang ohne Not weg.
                    val needed = !subtitleAutoSynced
                    // Erst wenn auch die Auswertung nebenbei nichts liefert (Tonformat ohne Decoder im Gerät).
                    if (playedMs >= SPEECH_PCM_FALLBACK_MS && needed && dna?.audioPassthrough == true && textTracks().isEmpty() && !forcePcmActive && !pcmForSpeechTried) {
                        pcmForSpeechTried = true
                        subLog("Ton wird durchgereicht, dekodiere im Gerät für die Ausrichtung am Ton")
                        subtitleStatus = "Ton wird im Gerät dekodiert, damit sich die Untertitel am Gespräch ausrichten …"
                        rebuildPlayer(forcePcm = true)
                    }
                    speechSyncInfo = if (playedMs < SPEECH_PCM_FALLBACK_MS) "Ausrichtung am Ton startet …" else
                        "Kein Ton zum Mithören (Ton geht direkt an Soundbar/Receiver)"
                    continue
                }
                if (heard < SpeechSync.MIN_SECONDS) {
                    if (!subtitleAutoSynced) speechSyncInfo = "Hört zu: ${heard} von ${SpeechSync.MIN_SECONDS} Sekunden Ton"
                    continue
                }
                if (heard == lastHeard) continue
                // Nach einem großen Sprung: einmal nur mit dem Ton ab der neuen Stelle prüfen (gekürzte Fassungen haben
                // dort oft einen anderen Versatz), sobald davon genug gehört ist.
                val position = p.currentPosition
                val seekFrom = seekRecheckFrom
                val afterSeek = seekFrom >= 0 && position - seekFrom >= SEEK_RECHECK_MS
                // Jede Runde rechnet mit 15 Minuten Ton: nicht öfter als nötig, auch nicht, während nach einem Sprung noch Ton fehlt.
                if (!afterSeek && playedMs - lastRoundPlayedMs < speechGapMs(playedMs)) continue
                lastRoundPlayedMs = playedMs
                lastHeard = heard
                speechRounds++
                val cues = externalCues.map { it.start to it.end }
                if (seekFrom >= 0 && !afterSeek && manualSync) continue
                val (local, window) = speechWork {
                    // Auch der schon geladene, nebenbei dekodierte Ton voraus zählt.
                    val heardNow = speechSignal(if (afterSeek) seekFrom else position - SPEECH_WINDOW_MS, position + SPEECH_AHEAD_MS)
                    SpeechSync.estimateAt(heardNow, cues, position) to heardNow.seconds
                }
                val estimated = local.fit
                val signal = local.signal
                // Fraglicher Treffer: wenig Übereinstimmung UND weit verschoben oder andere Bildrate. Kurzbericht 29.11.: Die
                // Datei eines anderen Films („Obi-Wan Kenobi“ zu „Harry Potter: Return to Hogwarts“) wurde mit Güte 6,6 bei
                // +499 s, Faktor 0,959 und „passt 33 %“ übernommen. Die richtige Datei erreicht in SpeechSyncTest ≥ 60 %.
                // Nicht messbare Übereinstimmung (Ton ohne Satzanfänge) bestätigt einen fraglichen Treffer nicht (Rundgang 02.12.).
                val suspect = estimated?.takeIf { SpeechSync.suspect(it.timing) }
                val suspectPercent = suspect?.let { candidate -> speechWork { SpeechSync.matchPercent(signal, cues, candidate.timing) } }
                val rejected = suspect != null && !SpeechSync.confirmed(suspectPercent)
                if (suspect != null && rejected) {
                    subLog("Am Ton fraglicher Takt verworfen: ${suspect.timing} (Güte ${suspect.votes / 10.0}, " +
                        (suspectPercent?.let { "passt nur $it %" } ?: "Übereinstimmung nicht messbar – zu wenige Satzanfänge im Ton") + ")")
                }
                val fit = if (rejected) null else estimated
                // Abschnittsweise am Ton (gekürzte Fassung, fehlende Szene, Werbepause): Sprach-Einsätze als Anker.
                if (!afterSeek && !syncedByReference && !manualSync && (elasticTiming == null || elasticFromSpeech)) {
                    if (alignBySpeechOnsets(signal, cues, fit)) {
                        speechStable = 0
                        continue
                    }
                }
                if (externalLanguage == null || syncedByReference) continue
                if (afterSeek) {
                    seekRecheckFrom = -1L
                    speechStable = 0
                }
                // Zeile für Zeile (gespeichert oder am Ton), und der Ton zeigt hier klar etwas anderes: Dann gilt der Ton.
                val here = subtitleTimeAt(position)
                val off = if (fit == null) 0L else abs(fit.timing.toVideo(here) - (elasticTiming?.toVideo(here) ?: subtitleTiming.toVideo(here)))
                if (fit != null && signal.voice && !SpeechSync.marginal(fit) && elasticTiming != null && !manualSync && off >= ELASTIC_OFF_MS) {
                    subLog("Gespeicherte Ausrichtung passt hier nicht zum Ton (${fit.timing}) – neu ausgerichtet")
                    elasticTiming = null
                    elasticFromSpeech = false
                    subtitleTiming = fit.timing
                    subtitleDelayMs = 0L
                    syncedBySpeech = true
                    saveTiming()
                }
                // Am erkannten Gespräch schwankt die Messung um bis zu 0,3 s: Dafür nicht nachstellen.
                val tolerance = if (signal.voice) VOICE_TOLERANCE_MS else SpeechRecheck.SAME_MS
                val sure = if (signal.voice) VOICE_SURE_VOTES else SEEK_RECHECK_VOTES
                if (afterSeek && fit != null && fit.votes >= sure && !SpeechSync.marginal(fit)) {
                    val confirmed = onlyMarginal
                    speechMarginal = false
                    applyFit(fit.timing, bySpeech = true, toleranceMs = 250, afterSeek = true)
                    if (confirmed) saveTiming()
                    speechSyncInfo = "Nach dem Spulen am Ton nachgeprüft (${clock(position)})"
                    continue
                }
                if (fit != null) {
                    // „passt X %“ auch ohne eingebettete Untertitel: Satzanfänge im Ton mit passender Zeile.
                    val percent = speechWork { SpeechSync.matchPercent(signal, cues, fit.timing) }
                    if (percent != null && !syncedByReference) matchPercent = percent
                    // Bestätigt die Runde die jetzige Lage (gleich wie beim Übernehmen gemessen)? Dann seltener nachprüfen.
                    speechStable = if (subtitleAutoSynced && (syncedBySpeech || elasticTiming != null) && !afterSeek && off < tolerance) speechStable + 1 else 0
                    subLog("Am Ton ausgerichtet: ${fit.timing} (Güte ${fit.votes / 10.0}, ${window} s Ton, passt ${percent ?: "?"} %" +
                        (if (SpeechSync.marginal(fit)) ", knapp" else "") + (if (speechStable > 1) ", unverändert seit $speechStable Prüfungen, nächste in ${speechGapMs(playedMs) / 1000} s" else "") + ")")
                    if (elasticTiming == null) {
                        // Ein knapper Treffer steht erst, wenn mehr Ton ihn klar bestätigt oder keine andere Datei besser passt.
                        val confirmed = onlyMarginal && !SpeechSync.marginal(fit)
                        if (!SpeechSync.marginal(fit)) speechMarginal = false else if (!subtitleAutoSynced || off >= tolerance) speechMarginal = true
                        applyFit(fit.timing, bySpeech = true, toleranceMs = tolerance)
                        if (confirmed) saveTiming()
                    }
                    val certainty = when {
                        onlyMarginal -> "vorläufig"
                        fit.votes >= sure + 20 -> "sehr sicher"
                        fit.votes >= sure -> "sicher"
                        else -> "ausreichend sicher"
                    }
                    speechSyncInfo = "Am Ton ausgerichtet ($certainty), zuletzt geprüft bei ${clock(position)}"
                } else {
                    speechStable = 0
                    speechSyncInfo = if (subtitleAutoSynced) {
                        "Ausgerichtet; an dieser Stelle (${clock(position)}) kein klarer Takt, prüft weiter"
                    } else {
                        "${window / 60} min Ton geprüft, noch kein eindeutiger Takt – prüft weiter"
                    }
                    // Für den Kurzbericht: warum es (noch) nicht passt – sonst stand dort nur, dass nichts passiert.
                    if (!subtitleAutoSynced && playedMs - lastNoFitLogMs >= NO_FIT_LOG_MS) {
                        lastNoFitLogMs = playedMs
                        val e = speechWork { SpeechSync.evaluate(signal, cues) }
                        subLog("Am Ton noch kein Takt: $window s Ton, ${cues.size} Zeilen, " + (e?.let {
                            "beste Lage ${formatShift(it.timing.offsetMs)} Güte ${"%.1f".format(it.z)} (nötig 6,0), zweitbeste ${"%.1f".format(it.runnerUpZ)}"
                        } ?: "zu wenig Gespräch im Ton oder zu wenige Zeilen") + ", ${speechNetDetail()}")
                    }
                }
                // Eine früher gefundene Lage, die mit mehr Ton nicht mehr passt: verwerfen und wieder suchen, auch unter den anderen Dateien.
                if (subtitleAutoSynced && elasticTiming == null && !manualSync && subtitleDelayMs == 0L && signal.voice && externalTexts == null) {
                    val percent = if (fit != null) null else speechWork { SpeechSync.matchPercent(signal, cues, subtitleTiming) }
                    if (doubt.judge(subtitleTiming, fit != null, percent, signal.seconds)) {
                        subLog("Lage $subtitleTiming passt mit mehr Ton nicht mehr (nur $percent %) – suche neu")
                        subtitleTiming = SubtitleTiming()
                        subtitleDelayMs = 0L
                        subtitleAutoSynced = false
                        syncedBySpeech = false
                        matchPercent = null
                        compareRounds = 0
                        lastComparePlayedMs = -COMPARE_ROUND_GAP_MS
                        wrongFileChecked = false
                        saveTiming()
                        subtitleStatus = "Untertitel passen doch nicht zum Ton – suche die richtige Lage"
                    }
                }
                // 1,5 Minuten Gespräch und kein Takt: weitere Treffer der Suche laden und vergleichen; ist noch keine klar
                // vorn, mit mehr Ton nach 3 und 5 Minuten noch einmal (ohne neue Downloads).
                // Runden auch nach gespielter Zeit verteilen: Mit dem weiten Vorauslesen liegen sonst nach 10 s schon über
                // 8 Minuten Ton vor, und alle Runden samt „falsche Datei“ fielen in derselben Sekunde (Kurzbericht 22.11.,
                // Undisputed IV: drei Vergleiche in 8 s, dann aufgegeben – die Datei lag nur 24 s daneben).
                val compareDue = COMPARE_ROUNDS_SECONDS.getOrNull(compareRounds)
                if ((fit == null || onlyMarginal) && compareDue != null && window >= compareDue && !subtitleSettled && externalTexts == null &&
                    !sameTimingFiles && playedMs - lastComparePlayedMs >= COMPARE_ROUND_GAP_MS
                ) {
                    compareRounds++
                    lastComparePlayedMs = playedMs
                    if (tryAlternative(position)) return@launch
                }
                if (fit == null && window >= SPEECH_WRONG_FILE_SECONDS && playedMs >= SPEECH_WRONG_FILE_PLAYED_MS &&
                    !subtitleAutoSynced && externalTexts == null && !sameTimingFiles && !wrongFileChecked
                ) {
                    // Acht Minuten Gespräch und kein gemeinsamer Takt, auch keine andere Datei: gehört wohl zu einem anderen
                    // Film. Gibt es keinen Ersatz mehr, wird nicht aufgegeben: weiter am Ton prüfen (Stellen mit Dialog).
                    wrongFileChecked = true
                    if (replaceWrongSubtitles()) return@launch
                    subLog("Ausrichtung am Ton läuft weiter (keine andere Datei)")
                }
            }
        }
    }

    /** Der Zeilen-Abgleich stammt aus dem Ton (nicht aus eingebetteten Untertiteln). */
    private var elasticFromSpeech = false

    /**
     * Ausrichtung Abschnitt für Abschnitt am Ton (Idee wie alass): Stellen, an denen nach einer Pause gesprochen wird,
     * sind Anker für den Zeilen-Abgleich. Übernommen nur, wenn die Datei damit gut passt und sie sich wirklich
     * abschnittsweise verschiebt (sonst genügt die einfache Ausrichtung) – oder wenn es gar keine eindeutige Gesamtlage
     * gibt, weil der Versatz mitten im Film springt. true = übernommen.
     */
    private suspend fun alignBySpeechOnsets(signal: SpeechSignal, cues: List<Pair<Long, Long>>, fit: SubtitleSync.Fit?): Boolean {
        // Mit erkannter Sprache folgt schon [SpeechSync.estimateAt] den Schnitten. Die Anker aus Satzanfängen griffen an echtem
        // Film nie (Zeilen beginnen bis 0,5 s neben dem Satz, verlangt sind 0,3 s) – nur gerechnet haben sie jedes Mal.
        if (signal.voice) return false
        val starts = cues.map { it.first }
        val result = speechWork {
            val onsets = SpeechSync.onsets(signal)
            if (onsets.size < SubtitleAlign.MIN_REFERENCES * 2) return@speechWork null
            val center = fit?.timing ?: SpeechSync.evaluate(signal, cues)?.takeIf { it.z >= SPEECH_ELASTIC_MIN_Z }?.timing ?: return@speechWork null
            SubtitleAlign.align(onsets, starts, center.ratio, center.offsetMs)?.let { it to center }
        } ?: return false
        val (aligned, center) = result
        if (aligned.percent < SPEECH_ELASTIC_PERCENT) return false
        // Springt der Versatz wirklich? Mindestens jede zehnte Zeile mehr als 1,5 s von der Gesamtlage entfernt.
        val moved = starts.count { abs(aligned.timing.toVideo(it) - center.toVideo(it)) > 1_500 }
        if (fit != null && moved < starts.size / 10) return false
        val first = elasticTiming == null
        elasticTiming = aligned.timing
        elasticFromSpeech = true
        subtitleTiming = center
        subtitleAutoSynced = true
        syncedBySpeech = true
        matchPercent = aligned.percent
        speechSyncInfo = "Abschnittsweise am Ton ausgerichtet (Fassung mit Schnitten, passt ${aligned.percent} %)"
        if (first) {
            subLog("Abschnittsweise am Ton ausgerichtet: ${aligned.matched} Anker, ${aligned.percent} %, $moved Zeilen verschoben")
            subtitleStatus = "Untertitel abschnittsweise am Ton ausgerichtet (gekürzte Fassung erkannt)"
        }
        saveTiming()
        return true
    }

    private var speechStateLogged = false
    /** Runden der Ausrichtung am Ton in Folge, die die Lage bestätigten (siehe [SpeechRecheck]). */
    private var speechStable = 0
    /** Für das Wiedergabe-Protokoll: Runden der Ausrichtung am Ton seit dem Start und ihre Rechenzeit (ms, Thread-CPU). */
    private var speechRounds = 0
    @Volatile private var speechCpuMs = 0L

    /** Gegenprobe zum Datei-Hash (siehe [SpeechRecheck.HashCheck]): Zeigt der Ton sicher eine andere Lage, gilt der Ton. */
    private suspend fun checkHashBySpeech(position: Long, playedMs: Long) {
        if (playedMs >= SpeechRecheck.HASH_GIVE_UP_MS || aheadSpeech.tooSlow) { hashProven = true; return }
        if (playedMs < hashNextCheckMs || aheadSpeech.seconds() < SpeechSync.MIN_SECONDS) return
        hashNextCheckMs = playedMs + SpeechRecheck.HASH_GAP_MS
        speechRounds++
        val language = externalLanguage
        val cues = externalCues.map { it.start to it.end }
        val local = speechWork { SpeechSync.estimateAt(speechSignal(position - SPEECH_WINDOW_MS, position + SPEECH_AHEAD_MS), cues, position) }
        if (externalLanguage != language || !hashUnproven) return
        val here = subtitleTimeAt(position)
        val off = local.fit?.let { it.timing.toVideo(here) - (elasticTiming?.toVideo(here) ?: subtitleTiming.toVideo(here)) } ?: 0L
        when (hashCheck.judge(local, off)) {
            SpeechRecheck.Verdict.OPEN -> return
            SpeechRecheck.Verdict.CONFIRMED -> {
                hashProven = true
                subLog("Lage laut Datei-Hash am Ton bestätigt (Abweichung $off ms)")
            }
            SpeechRecheck.Verdict.WRONG -> {
                val timing = local.fit?.timing ?: return
                subLog("Datei-Hash stimmt nicht: Der Ton liegt $off ms daneben – neu ausgerichtet ($timing)")
                if (hasHashReference) {
                    hashReference = emptyList()
                    vod?.let { film -> withContext(Dispatchers.IO) { container.subtitles.rejectTimingReference(film.key) } }
                }
                externalExact = false
                syncedByReference = false
                elasticTiming = null
                elasticFromSpeech = false
                matchPercent = null
                subtitleTiming = timing
                subtitleDelayMs = 0L
                subtitleAutoSynced = true
                syncedBySpeech = true
                subtitleStatus = "Untertitel am Ton ausgerichtet (${formatShift(timing.offsetMs)})"
                saveTiming()
            }
        }
    }

    /** Rechnung der Ausrichtung am Ton: auf dem Thread für Nebenarbeit, Rechenzeit fürs Wiedergabe-Protokoll mitzählen. */
    private suspend fun <T> speechWork(block: () -> T): T = withContext(SideWork.dispatcher) {
        val start = SystemClock.currentThreadTimeMillis()
        try {
            block()
        } finally {
            speechCpuMs += SystemClock.currentThreadTimeMillis() - start
        }
    }

    /** Für das Wiedergabe-Protokoll (nur bei verworfenen Bildern zu sehen): Wie viel rechnete die Ausrichtung am Ton nebenbei? */
    private fun speechWorkDetail(): String =
        if (speechRounds == 0) "" else "Untertitel am Ton geprüft ${speechRounds}× (Ø ${speechCpuMs / speechRounds} ms Rechenzeit), ${speechNetDetail()}"

    /** Für den Kurzbericht: Läuft die Spracherkennung, und was kostet sie auf diesem Gerät? */
    private fun speechNetDetail(): String = when {
        aheadSpeech.tooSlow -> "Spracherkennung aus: Gerät zu langsam (${aheadSpeech.voiceMillisPerSecond} ms je Sekunde Ton)"
        aheadSpeech.voiceMillisPerSecond > 0 -> "Spracherkennung ${aheadSpeech.voiceMillisPerSecond} ms je Sekunde Ton"
        else -> "ohne Spracherkennung"
    }

    /** Die Lage kam aus einem knappen Treffer am Ton ([SpeechSync.marginal]), und noch keiner hat sie klar bestätigt. */
    private var speechMarginal = false
    /** Sie steht nur darauf: weder Spur noch Hand noch Abgleich Zeile für Zeile. Sie wird gezeigt, aber nicht gemerkt, und die anderen Dateien bleiben im Rennen. */
    private val onlyMarginal: Boolean
        get() = speechMarginal && subtitleAutoSynced && syncedBySpeech && !syncedByReference && !manualSync && !externalExact && elasticTiming == null && subtitleDelayMs == 0L
    private val subtitleSettled: Boolean get() = subtitleAutoSynced && !onlyMarginal
    /** Abstand bis zur nächsten Runde. Eine vorläufige Lage wird anfangs so oft geprüft wie gar keine, dann im 20-s-Takt: Sie steht ja schon im Bild. */
    private fun speechGapMs(playedMs: Long): Long = when {
        subtitleSettled -> SpeechRecheck.gapMs(true, speechStable, playedMs)
        else -> SpeechRecheck.gapMs(subtitleAutoSynced && playedMs >= SpeechRecheck.EAGER_MS, 0, playedMs)
    }

    /** Gespielte Zeit beim letzten Eintrag „noch kein Takt“ (höchstens einmal je [NO_FIT_LOG_MS]). */
    private var lastNoFitLogMs = -NO_FIT_LOG_MS

    private var replacedSubtitles = 0
    /** Gespielte Zeit (ms, Ausrichtung am Ton) beim letzten Vergleich weiterer Dateien. */
    private var lastComparePlayedMs = -COMPARE_ROUND_GAP_MS
    /** Die weiteren Dateien haben dieselbe Zeitbasis wie die geladene: Austauschen bringt nichts. */
    private var sameTimingFiles = false
    /** „Falsche Datei“ für die geladene Datei schon einmal entschieden. */
    private var wrongFileChecked = false
    /** Für die geladene Datei schon so oft weitere Treffer am Ton verglichen ([COMPARE_ROUNDS_SECONDS]). */
    private var compareRounds = 0
    /** Zum Vergleich geladene weitere Dateien (bleiben für die nächste Runde, bis eine übernommen oder die Datei gewechselt wird). */
    private val comparedAlternatives = ArrayList<Pair<SubtitleRepository.Alternative, List<TimedCue>>>()

    private fun dropComparedAlternatives() {
        comparedAlternatives.forEach { container.subtitles.dropAlternative(it.first) }
        comparedAlternatives.clear()
    }

    /**
     * Die geladene Datei findet am Ton keinen Takt: weitere Treffer derselben Suche laden (so viele, wie das Kontingent
     * hergibt) und alle mit demselben Ton vergleichen. Die passende Datei liegt nach 1,5 Minuten Gespräch klar vor
     * Dateien anderer Fassungen oder Filme ([SpeechSync.pickBest]); sie wird übernommen und gleich ausgerichtet (true).
     * Liegt keine klar vorn, bleibt alles, wie es ist. Ersetzt den Griff zu „Andere Untertitel-Datei laden“.
     */
    private suspend fun tryAlternative(position: Long): Boolean {
        val request = vod ?: return false
        val language = externalLanguage ?: return false
        val alternatives = comparedAlternatives
        if (alternatives.isEmpty() && !container.subtitles.hasAlternatives(request.key, language)) return false
        speechSyncInfo = "Kein Takt gefunden, vergleiche weitere Untertitel-Dateien am Ton …"
        val signal = withContext(SideWork.dispatcher) { speechSignal(position - SPEECH_WINDOW_MS, position + SPEECH_AHEAD_MS) }
        val currentCues = externalCues.map { it.start to it.end }
        val current = withContext(SideWork.dispatcher) { SpeechSync.evaluate(signal, currentCues) }
        val evaluations = arrayListOf(current)
        // Schon geladene (aus der letzten Runde) mit dem jetzt längeren Ton neu bewerten.
        for ((_, cues) in alternatives) evaluations += withContext(SideWork.dispatcher) { SpeechSync.evaluate(signal, cues.map { it.start to it.end }) }
        val limit = (de.ayutv.data.repo.OpenSubtitlesQuota.candidatesPerFilm - 1).coerceAtLeast(1)
        // Bis hierhin schon verglichen: nur neue Werte ins Protokoll (sonst viermal dieselbe Zeile, Kurzbericht 22.12.).
        val comparedBefore = alternatives.size
        fun files() = listOf(currentCues) + alternatives.map { (_, cues) -> cues.map { it.start to it.end } }
        // Noch keine klar vorn: alle fehlenden weiteren Treffer gleichzeitig laden und bewerten (früher nacheinander).
        if (alternatives.size < limit && speechWork { SpeechSync.pickBest(signal, files(), evaluations) } == null && externalLanguage == language &&
            !subtitleSettled
        ) {
            val loaded = container.subtitles.downloadAlternatives(request.key, language, settings, filmInfo(), limit - alternatives.size)
            val parsed = withContext(Dispatchers.Default) {
                loaded.map { alt ->
                    val cues = parseCues(alt.file)
                    Triple(alt, cues, SpeechSync.evaluate(signal, cues.map { it.start to it.end }))
                }
            }
            for ((alternative, cues, evaluation) in parsed) {
                alternatives += alternative to cues
                evaluations += evaluation
                subLog("Vergleich: „${alternative.release}“ Güte ${evaluation?.z?.let { "%.1f".format(Locale.ROOT, it) } ?: "–"}" +
                    " (geladene Datei ${current?.z?.let { "%.1f".format(Locale.ROOT, it) } ?: "–"})")
            }
        }
        val clear = speechWork { SpeechSync.pickBest(signal, files(), evaluations) }
        // Keine vor allen anderen: Passt eine der weiteren für sich eindeutig, sie nehmen (zwei gleich gute Dateien desselben Films).
        val fitting = if (clear != null) null else {
            val files = alternatives.map { (_, cues) -> cues.map { it.start to it.end } }
            val others = evaluations.drop(1)
            if (files.size == others.size) speechWork { SpeechSync.pickFitting(signal, files, others) } else null
        }
        // Auch am Ton allein keine: Passt eine zu den wenigen Einblendungen des Films (fremdsprachige Stellen) und dem Ton zusammen?
        val sparse = if (clear != null || fitting != null || timingReferences().size >= SubtitleSync.MIN_REFERENCES) null else embedded?.let { store ->
            val files = alternatives.map { (_, cues) -> cues.map { it.start to it.end } }
            speechWork {
                val shown = store.sparseReferences()
                if (shown.size < SparseAlign.MIN_REFERENCES) null else files.mapIndexedNotNull { i, cues ->
                    SparseAlign(shown, cues).fit(position, SpeechSync.voiceScores(signal, cues, SPARSE_MIN_SECONDS))?.let { i to it }
                }.maxByOrNull { it.second.matched }
            }
        }
        val best = clear ?: (fitting?.first ?: sparse?.first)?.let { it + 1 }
        val compared = alternatives.size
        // Während des Vergleichs eine andere Datei gewählt (Liste geleert): nichts übernehmen.
        if (alternatives.size != evaluations.size - 1) return false
        if (externalLanguage != language || subtitleSettled || best == null || best == 0) {
            // Unklar: Die geladenen Dateien bleiben für die nächste Runde mit mehr Ton. Sonst verwerfen.
            if (best != null || externalLanguage != language || subtitleSettled) dropComparedAlternatives()
            if (best == 0 && current != null && externalLanguage == language && !subtitleSettled) {
                // Die geladene Datei liegt im Vergleich klar vorn: ihre Lage übernehmen.
                speechMarginal = false
                applyFit(current.timing, bySpeech = true, toleranceMs = 0)
                speechSyncInfo = "Am Ton ausgerichtet (im Vergleich mit $compared weiteren Dateien)"
                // false: Die Prüfung am Ton läuft für diese Datei weiter (nachprüfen, nach dem Spulen).
                return false
            }
            // Alle Dateien gleich gut (Kurzbericht 22.11.: viermal Güte 3,9): Sie haben dieselbe Zeitbasis (dieselbe Vorlage
            // neu hochgeladen). Dann ist nicht die Datei falsch, sondern der Ton reicht noch nicht – austauschen bringt
            // nichts, weiter am Ton prüfen.
            val others = evaluations.drop(1).filterNotNull()
            if (current != null && others.isNotEmpty() && others.all { abs(it.z - current.z) < SAME_TIMING_Z }) {
                if (!sameTimingFiles) subLog("Weitere Dateien haben dieselbe Zeitbasis – nicht die Datei ist falsch, prüfe weiter am Ton")
                sameTimingFiles = true
                dropComparedAlternatives()
                return false
            }
            fun quality(e: SpeechSync.Evaluation?) = e?.z?.let { "%.1f".format(Locale.ROOT, it) } ?: "–"
            subLog("Keine der $compared weiteren Dateien passt klar besser" + if (comparedBefore == 0) "" else
                " (jetzt Güte ${evaluations.drop(1).joinToString("/") { quality(it) }}, geladene Datei ${quality(current)})")
            return false
        }
        val (alternative, cues) = alternatives.removeAt(best - 1)
        val timing = fitting?.second?.timing ?: sparse?.second?.timing ?: evaluations[best]!!.timing
        val quality = fitting?.let { it.second.votes / 10.0 } ?: evaluations[best]?.z
        dropComparedAlternatives()
        subLog("Weitere Datei „${alternative.release}“ passt zum Ton: $timing (Güte ${quality?.let { "%.1f".format(Locale.ROOT, it) } ?: "–"}" +
            (sparse?.let { (_, fit) -> ", ${fit.matched} von ${fit.references} Einblendungen des Films" } ?: "") + ")")
        val file = container.subtitles.adoptAlternative(request.key, language, alternative)
        subtitleFiles[language] = file
        beginExternal(language, cues, null)
        applyFit(timing, bySpeech = true, toleranceMs = 0)
        subtitleStatus = "Eine andere Untertitel-Datei passt zum Ton: übernommen und ausgerichtet ($subtitleShiftLabel)"
        return true
    }

    /** Von Hand aus dem Menü: Die eingeblendeten Untertitel gehören nicht zu diesem Film. */
    fun reportWrongSubtitles() {
        closeOverlay()
        replaceWrongSubtitles()
    }

    /** Andere Datei suchen; false, wenn es keinen Versuch mehr gibt (die aktuelle bleibt, die Ausrichtung läuft weiter). */
    private fun replaceWrongSubtitles(): Boolean {
        val request = vod ?: return false
        val language = externalLanguage ?: return false
        if (replacedSubtitles >= 3) {
            subtitleStatus = "Keine besser passende Datei gefunden – richte weiter am Ton aus. Sonst ☰ → Untertitel-Zeit"
            return false
        }
        replacedSubtitles++
        subLog("Untertitel $language passen nicht zum Film, suche andere")
        container.subtitles.markWrong(request.key, language)
        subtitleFiles.remove(language)
        loadedLanguages = subtitleFiles.keys.toList()
        stopLiveTranslation()
        // „passen nicht zum Ton“ statt „gehören zu einem anderen Film“: Oft ist es nur eine andere Fassung (Kurzbericht 22.12.).
        subtitleStatus = SUBTITLES_REJECTED
        subtitleJob?.cancel()
        subtitleJob = lifecycleScope.launch {
            // Der Film hat eine eigene Untertitel-Spur (auch Bild-Untertitel zählen, nur ihre Zeiten): alle weiteren Treffer
            // gleichzeitig laden und in einem Schritt an ihr messen – die passende steht in Sekunden fest. Bisher wurde
            // die nächste Datei gesucht, geladen, geprüft und erst nach dem Verwerfen die übernächste (Kurzbericht 21.11.,
            // Aquaman: drei Dateien nacheinander, 30 s bis zur passenden, die dann 89 % traf).
            val references = timingReferences()
            if (references.size >= SubtitleAlign.MIN_REFERENCES && language !in comparedLanguages) {
                comparedLanguages += language
                subLog("Vergleiche alle weiteren Dateien gleichzeitig $referenceName (${references.size} Einblendungen)")
                if (compareCandidates(language, references, 0)) return@launch
            }
            var problem: String? = null
            val found = attempt { container.subtitles.find(request.key, request.url, request.title, language, settings, filmInfo()) }
                .onFailure { Log.w(SUBTITLE_TAG, "Suche fehlgeschlagen", it); problem = describeOnlineProblem(it) }.getOrNull()
            if (found != null) {
                attachLoaded(language, found)
                return@launch
            }
            // Die eigene vollständige Spur des Films übersetzen, sie ist immer zeitgenau.
            val own = if (settings.translationEnabled) bestTranslationSource(allowForced = false) else null
            if (own != null) {
                de.ayutv.data.repo.SubtitleJournal.add("Keine weitere Datei in $language – übersetze die Spur des Films")
                startLiveTranslation(language, own, preroll = true)
                return@launch
            }
            // Keine weitere Datei in der Sprache (bei Indonesisch & Co. gibt es oft nur eine): eine Datei in anderer
            // Sprache (meist Englisch, davon gibt es viele, sie passen oft zur Fassung) übersetzen – mit DeepL bzw. Gerät.
            if (settings.translationEnabled) {
                de.ayutv.data.repo.SubtitleJournal.add("Keine weitere Datei in $language – übersetze eine Vorlage")
                val template = attempt {
                    container.subtitles.findSource(request.key, request.url, request.title, language, settings, filmInfo()) { subtitleStatus = it }
                }.onFailure { problem = describeOnlineProblem(it) }.getOrNull()
                if (template != null) {
                    startFileTranslation(request, language, template.file, template.language)
                    return@launch
                }
            }
            subtitleStatus = problem ?: container.subtitles.mislabelledNote(request.key, language) ?: container.subtitles.lastProblem ?: "Keine passenden Untertitel in ${Languages.label(language)} gefunden" +
                if (!settings.translationEnabled) " (Übersetzung ist in den Einstellungen aus)" else ""
        }
        return true
    }

    /** Letzter Grund, warum Untertitel aus dem Internet nicht geladen werden konnten (steht im Untertitel-Menü). */
    var lastOnlineProblem by mutableStateOf<String?>(null); private set

    /** Untertitel-Ereignis ins Protokoll und in den Fehlerbericht. */
    private fun subLog(message: String, routine: Boolean = false) {
        Log.i(SUBTITLE_TAG, message)
        de.ayutv.data.repo.SubtitleJournal.add(message, routine)
    }

    /** Fehler von OpenSubtitles verständlich machen, vor allem das Tageslimit. */
    private fun describeOnlineProblem(error: Throwable): String {
        val text = error.message.orEmpty()
        Log.w(SUBTITLE_TAG, "OpenSubtitles: $text")
        return (if ("allowed" in text && ("subtitles" in text || "download" in text)) {
            "OpenSubtitles-Tageslimit erreicht (ohne Konto 5, mit kostenlosem Konto 20 Downloads pro Tag). " +
                "Konto eintragen: Einstellungen → Playlists → Einrichtung per Handy"
        } else {
            "OpenSubtitles: ${text.ifEmpty { error.javaClass.simpleName }}"
        }).also { lastOnlineProblem = "$it (Originalmeldung: ${text.take(160)})" }
    }

    private fun formatShift(ms: Long): String = String.format(Locale.GERMAN, "%+.1f s", ms / 1000f)


    /**
     * Passt die gefundene Datei zur Spur des Films, soweit deren Einblendungen schon bekannt sind (mit dem Verzeichnis der Datei:
     * alle)? Dann zeigen, gleich Zeile für Zeile ausgerichtet. false = zu wenige bekannt oder sie passt nicht klar.
     */
    private suspend fun adoptIfFitting(language: String, cues: List<TimedCue>): Boolean {
        val key = vod?.key
        val references = embedded?.referenceStarts().orEmpty()
        if (references.size < DECIDE_REFERENCES) return false
        val (global, result) = withContext(SideWork.dispatcher) { alignTo(references, cues.map { it.start }) }
        if (vod?.key != key) return false
        val percent = result?.percent ?: 0
        subLog("OpenSubtitles-Datei an den ${references.size} bekannten Einblendungen der Spur geprüft: passt $percent %")
        if (result == null || percent < fitPercent(references.size)) return false
        adoptAligned(language, cues, global, result, percent)
        return true
    }

    /** Datei zeigen, die nachweislich zur Spur des Films passt, mit ihrer Lage Zeile für Zeile; für diesen Film gemerkt. */
    private fun adoptAligned(language: String, cues: List<TimedCue>, global: SubtitleTiming?, result: SubtitleAlign.Result, percent: Int) {
        beginExternal(language, cues, null)
        elasticTiming = result.timing
        global?.let { subtitleTiming = it }
        matchPercent = percent
        syncedByReference = true
        subtitleAutoSynced = true
        sourceDecided = true
        subtitleStatus = "OpenSubtitles-Datei passt ($percent %) – menschlich übersetzte Untertitel übernommen"
        saveTiming()
        vod?.let { container.playerMemory.setSubtitleSource(PlayerMemory.autoKey(it.key), PlayerMemory.SOURCE_FILE) }
    }

    /**
     * Ab so viel Prozent zugeordneter Zeilen gilt eine Datei als passend. Bei wenigen Einblendungen streng, am ganzen Film gemessen
     * genügt weniger: Zufall scheidet dort aus (die Datei eines anderen Films erreicht keine 30 %), und die übrigen Zeilen sind nur
     * anders aufgeteilt, nicht falsch getaktet.
     */
    private fun fitPercent(references: Int): Int =
        if (references >= WHOLE_FILM_MIN && embedded?.knowsWholeFilm() == true || references >= MANY_REFERENCES) WHOLE_FILM_FIT_PERCENT else FIT_PERCENT

    private fun onCuesChanged(cueGroup: CueGroup) {
        if (externalLanguage != null) {
            recordReference(cueGroup)
            return
        }
        val target = liveTranslateTarget ?: return
        // Mitgelesene Spur: Anzeige und Übersetzung laufen mit Vorlauf (startAhead).
        if (aheadFormat?.let { embedded?.hasEntries(it) } == true) return
        val text = SubtitleLines.distinctLines(cueGroup.cues.mapNotNull { it.text?.toString()?.trim() })
        if (text.isEmpty()) {
            translatedCue = null
            return
        }
        cueTranslations[text]?.let {
            translatedCue = it
            return
        }
        // Bis die Übersetzung da ist (auf dem Gerät knapp eine Sekunde), das Original zeigen statt nichts.
        translatedCue = text
        cueJob?.cancel()
        cueJob = lifecycleScope.launch {
            val translator = translator() ?: return@launch
            val source = sourceFor(text)
            runCatching { translator.translate(listOf(text), target, source).first() }
                .onSuccess {
                    cueTranslations[text] = it
                    translatedCue = it
                }
                .onFailure {
                    if (it is kotlinx.coroutines.CancellationException) return@onFailure
                    Log.w(SUBTITLE_TAG, "Live-Übersetzung fehlgeschlagen", it)
                    if (it is de.ayutv.data.translate.RemoteTranslator.NoAnswer) Translators.remote.abort(it.message.orEmpty())
                    stopLiveTranslation()
                    subtitleStatus = "Übersetzung nicht möglich: ${de.ayutv.data.net.NetError.tell(it)}"
                }
        }
    }

    /**
     * Übersetzt eine Untertiteldatei vorausschauend: immer die Zeilen ab der aktuellen Stelle zuerst,
     * so dass sie fertig sind, bevor sie erscheinen (auch nach dem Spulen). Angezeigt wird nach der
     * Zeit der Datei. Ist alles übersetzt, wird die Datei gespeichert und steht beim nächsten Mal sofort bereit.
     *
     * Mit DeepL nur [ONLINE_FILE_AHEAD_MS] voraus (40 Sätze brauchen dort unter einer Sekunde): Früher ging gleich die
     * ganze Datei an DeepL – jeder kurz angespielte Film kostete 50.000–80.000 Zeichen des Monatskontingents. Rechnet
     * das Gerät (auch wenn DeepL eingestellt ist, aber gerade nicht übersetzt), geht es in kleinen Schritten.
     */
    private suspend fun startFileTranslation(request: VodRequest, target: String, file: java.io.File, sourceLanguage: String?) {
        stopLiveTranslation()
        val translator = translator() ?: return
        // Lesen und Zerlegen abseits des Hauptthreads (Kurzbericht 04.12.: Srt.parse 817 ms im Hauptthread).
        // Namen, die zugleich Wörter sind („Will“, „Hope“), aus der ganzen Datei lernen und je Serie merken.
        val seriesKey = de.ayutv.data.parse.Episodes.seriesKeyOf(request.key) ?: request.key
        val (cues, partial, names) = withContext(Dispatchers.IO) {
            val cues = parseCues(file)
            Triple(
                cues,
                // In der Ruhezeit oder beim letzten Schauen schon übersetzte Zeilen gleich übernehmen.
                container.subtitles.lineTranslations(request.key, de.ayutv.data.repo.Pretranslation.PARTIAL_TRACK, target),
                de.ayutv.data.translate.SeriesNames(this@PlayerActivity)
                    .add(seriesKey, de.ayutv.data.translate.TranslationNames.learn(cues.map { it.text })),
            )
        }
        if (cues.isEmpty()) {
            subtitleStatus = "Die gefundenen Untertitel sind leer"
            return
        }
        val translations = java.util.concurrent.atomic.AtomicReferenceArray<String>(cues.size)
        cues.forEachIndexed { i, cue -> partial[cue.start]?.let { translations.set(i, it) } }
        // Wie geladene Untertitel einblenden (verschiebbar, automatisch ausgerichtet); fertig
        // übersetzte Zeilen ersetzen nach und nach das Original.
        beginExternal(target, cues, translations)
        subtitleStatus = "Übersetze ${sourceLanguage?.let { Languages.label(it) + " " }.orEmpty()}→ ${Languages.label(target)} ${translatorLabel(translator, target)}"
        fun indexAt(position: Long): Int {
            val at = subtitleTimeAt(position)
            val i = cues.indexOfFirst { it.end > at }
            return if (i < 0) cues.size else i
        }
        // Sätze über mehrere Einblendungen als Ganzes übersetzen, dann wieder aufteilen.
        val sentenceCues = cues.map { de.ayutv.data.translate.SubtitleSentences.Cue(it.start, it.end, it.text) }
        val groups = de.ayutv.data.translate.SubtitleSentences.groups(sentenceCues)
        val groupOf = IntArray(cues.size).also { index -> groups.forEachIndexed { g, range -> range.forEach { index[it] = g } } }
        val smart = de.ayutv.data.translate.SubtitleTranslator(translator, names)
        // Große Blöcke nur über DeepL selbst (ohne Ausweichen aufs Gerät, siehe [startAhead]): Scheitert DeepL, geht es in
        // kleinen Schritten weiter, statt 40 Sätze auf einmal auf dem Gerät zu übersetzen.
        val onlineOnly = (translator as? de.ayutv.data.translate.DeepLTranslator)?.alone()?.let { de.ayutv.data.translate.SubtitleTranslator(it, names) }
        // Bisher Übersetztes für das nächste Mal aufheben (abseits des Hauptthreads).
        fun savePartial() {
            val lines = cues.indices.mapNotNull { i -> translations.get(i)?.let { cues[i].start to it } }.toMap()
            if (lines.isEmpty()) return
            container.scope.launch(Dispatchers.IO) {
                container.subtitles.saveLineTranslations(request.key, de.ayutv.data.repo.Pretranslation.PARTIAL_TRACK, target, lines)
            }
        }
        fileTranslationJob = lifecycleScope.launch {
            var done = 0
            var unsaved = 0
            var savedAt = SystemClock.elapsedRealtime()
            var blocksPausedUntil = 0L
            var failures = 0
            fileTranslationInfo = "Übersetzung startet …"
            try {
                while (true) {
                    val position = player?.currentPosition ?: 0L
                    val from = indexAt(position)
                    // Übersetzt gerade DeepL (kostet Kontingent)?
                    val online = translator.online(target)
                    val ahead = (from until cues.size).firstOrNull { translations.get(it) == null }
                    val next = when {
                        // DeepL: nur bis [ONLINE_FILE_AHEAD_MS] voraus, dann warten, bis der Film näher kommt.
                        ahead != null -> ahead.takeIf { !online || cues[it].start <= subtitleTimeAt(position) + ONLINE_FILE_AHEAD_MS }
                        // Auf dem Gerät (kostet nichts) danach auch den Anfang, damit die Datei einmal vollständig wird.
                        !online -> (0 until from).firstOrNull { translations.get(it) == null }
                        else -> null
                    }
                    if (next == null) {
                        if ((0 until cues.size).all { translations.get(it) != null }) break
                        if (unsaved > 0 && SystemClock.elapsedRealtime() - savedAt >= PARTIAL_SAVE_MS) {
                            unsaved = 0
                            savedAt = SystemClock.elapsedRealtime()
                            savePartial()
                        }
                        delay(1_000)
                        continue
                    }
                    // Viele Sätze je Aufruf nur, wenn nicht der Fernseher selbst rechnet (DeepL, Handy).
                    val block = online && onlineOnly != null && SystemClock.elapsedRealtime() >= blocksPausedUntil
                    val batch = if (block || de.ayutv.data.translate.PhoneHelper.usable) ONLINE_BATCH else 3
                    val chosen = (groupOf[next] until minOf(groups.size, groupOf[next] + batch)).map { groups[it] }
                        .filter { range -> range.any { translations.get(it) == null } }
                    // Der Satz davor (falls schon übersetzt) als Zusammenhang für eine kurze erste Zeile.
                    val before = groups.getOrNull(groups.indexOf(chosen.first()) - 1)?.let { range ->
                        val done = range.map { translations.get(it) }
                        if (done.any { it == null }) null
                        else de.ayutv.data.translate.SubtitleSentences.joined(sentenceCues, range) to done.joinToString(" ") { it!!.replace('\n', ' ') }
                    }
                    val texts = chosen.map { de.ayutv.data.translate.SubtitleSentences.joined(sentenceCues, it) }
                    val result = if (block) {
                        try {
                            onlineOnly.translate(texts, target, sourceLanguage, before)
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            // DeepL ging gerade nicht: eine Weile in kleinen Schritten (auf dem Gerät, solange DeepL nicht kann).
                            blocksPausedUntil = SystemClock.elapsedRealtime() + BLOCK_RETRY_MS
                            val why = translator.offlineReason(target) ?: de.ayutv.data.translate.DeepLTranslator.problem
                            subLog("DeepL-Block fehlgeschlagen (${why ?: e.message}) – in kleinen Schritten weiter")
                            if (!translator.online(target)) subtitleStatus = "${why ?: "DeepL nicht erreichbar"} – übersetze auf dem Gerät (langsamer)"
                            null
                        }
                    } else {
                        try {
                            smart.translate(texts, target, sourceLanguage, before)
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            // Ein einzelner Fehlschlag (Aussetzer im Netz, Übersetzer gerade beschäftigt) beendete bisher die
                            // Übersetzung des ganzen Films. Erst wenn es mehrmals hintereinander nicht geht, ist Schluss.
                            if (e is de.ayutv.data.translate.RemoteTranslator.NoAnswer || ++failures > FILE_TRANSLATION_RETRIES) throw e
                            subLog("Übersetzung stockt (${e.message ?: e.javaClass.simpleName}) – ${failures}. neuer Versuch")
                            delay(FILE_TRANSLATION_RETRY_MS)
                            null
                        }
                    }
                    if (result == null) continue
                    failures = 0
                    chosen.forEachIndexed { k, range ->
                        val sentence = result.getOrNull(k)
                        if (sentence == null) {
                            range.forEach { translations.set(it, cues[it].text) }
                            return@forEachIndexed
                        }
                        val parts = de.ayutv.data.translate.SubtitleSentences.split(sentence, range.map { cues[it].text.length })
                        range.forEachIndexed { j, index -> translations.set(index, de.ayutv.data.translate.SubtitleSentences.wrap(parts[j])) }
                    }
                    done += chosen.sumOf { it.count() }
                    unsaved++
                    if (SystemClock.elapsedRealtime() - savedAt >= PARTIAL_SAVE_MS) {
                        unsaved = 0
                        savedAt = SystemClock.elapsedRealtime()
                        savePartial()
                    }
                    // Wie weit die Übersetzung vor der aktuellen Stelle ist (im Untertitel-Menü zu sehen).
                    val readyAhead = (indexAt(player?.currentPosition ?: 0L) until cues.size).takeWhile { translations.get(it) != null }.count()
                    fileTranslationInfo = "Übersetzt: $done von ${cues.size} Zeilen · ab hier $readyAhead Zeilen fertig" +
                        if (online) " (DeepL übersetzt laufend ${ONLINE_FILE_AHEAD_MS / 60_000} min voraus)" else ""
                }
                fileTranslationInfo = null
                val finished = cues.mapIndexed { i, cue -> cue.original.copy(text = translations.get(i) ?: cue.text) }
                val saved = withContext(Dispatchers.IO) { container.subtitles.saveTranslation(request.key, target, finished) }
                subtitleFiles[target] = saved
                loadedLanguages = subtitleFiles.keys.toList()
                subLog("Übersetzung von ${cues.size} Zeilen fertig und gespeichert")
            } catch (e: kotlinx.coroutines.CancellationException) {
                // Abgebrochen (Film beendet, andere Untertitel): Bisheriges für das nächste Mal aufheben.
                savePartial()
                throw e
            } catch (e: Exception) {
                Log.w(SUBTITLE_TAG, "Übersetzung der Datei fehlgeschlagen", e)
                if (e is de.ayutv.data.translate.RemoteTranslator.NoAnswer) Translators.remote.abort(e.message.orEmpty())
                savePartial()
                subtitleStatus = "Übersetzung nicht möglich: ${de.ayutv.data.net.NetError.tell(e)}"
                stopLiveTranslation()
            }
        }
    }

    private class TimedCue(val start: Long, val end: Long, val text: String, val original: SrtCue)

    private fun srtMillis(value: String): Long? {
        val m = SRT_TIME.matchEntire(value.trim()) ?: return null
        val (h, min, sec, ms) = m.destructured
        return ((h.toLong() * 60 + min.toLong()) * 60 + sec.toLong()) * 1000 + ms.padEnd(3, '0').toLong()
    }

    // ---------------------------------------------------------------- Spuren (Audio/Untertitel)

    /** Spur wählen. [remember]: als Wahl für diesen Sender bzw. diese Serie merken (nicht, wenn die Spur nur Vorlage zum Übersetzen ist). */
    fun selectTrack(group: Tracks.Group, index: Int, remember: Boolean = true) {
        val p = player ?: return
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(group.type, false)
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, index))
            .apply {
                // Gewählte Tonsprache auch beim nächsten Sender bevorzugen.
                if (group.type == C.TRACK_TYPE_AUDIO) group.getTrackFormat(index).language?.takeIf { it != "und" }
                    ?.let { setPreferredAudioLanguages(it, Locale.getDefault().language) }
            }
            .build()
        if (group.type == C.TRACK_TYPE_TEXT) {
            textDisabled = false
            stopLiveTranslation()
        }
        if (!remember) return
        // Für diesen Sender / diese Serie merken.
        val language = group.getTrackFormat(index).language?.takeIf { it != "und" }
        if (language != null) memoryKey()?.let { key ->
            container.playerMemory.update(key) { if (group.type == C.TRACK_TYPE_AUDIO) it.copy(audio = language) else it.copy(text = language, load = null) }
        }
    }

    fun setTextEnabled(enabled: Boolean) {
        val p = player ?: return
        if (!enabled) memoryKey()?.let { key -> container.playerMemory.update(key) { it.copy(text = PlayerMemory.OFF, load = null) } }
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !enabled)
            .apply { if (!enabled) clearOverridesOfType(C.TRACK_TYPE_TEXT) }
            .build()
        textDisabled = !enabled
        if (!enabled) stopLiveTranslation()
        // Live-TV: „Aus“ gilt für alle Sender (wie bei Filmen bleibt es aus) – sonst schaltete der nächste Sender die
        // Untertitel automatisch wieder ein. Wieder an: eine Spur im Untertitel-Menü wählen oder in den Einstellungen.
        if (isLive) setLiveSubtitlesAuto(enabled)
    }

    /** Live-TV: Untertitel bei Sendern automatisch (gespeichert, gilt für alle Sender). */
    private val subtitleVariants by lazy { securePrefs("live_subtitle_variants") }

    /**
     * Viele Anbieter lassen den Videotext (und damit die Untertitel) nur in einer Variante eines Senders im Strom, meist der
     * SD-Variante (Rückmeldung 22.11.). Merken, welche Variante Untertitel hatte – unter dem Sendernamen ohne HD/SD/RAW/…
     */
    private fun noteSubtitleVariant() {
        val channel = playing ?: return
        if (textTracks().isEmpty()) return
        val base = SubtitleVariants.baseName(channel.name)
        if (base.isEmpty() || subtitleVariants.getString(base, null) == channel.key) return
        subtitleVariants.edit().putString(base, channel.key).apply()
        subLog("Live ${channel.name}: Variante mit Untertiteln gemerkt")
    }

    /** Live, Sender ohne Untertitel: eine Variante desselben Senders, die schon Untertitel mitgeschickt hat. */
    val subtitleVariant: ChannelEntity?
        get() {
            val channel = playing ?: return null
            if (!isLive || textTracks().isNotEmpty()) return null
            val key = subtitleVariants.getString(SubtitleVariants.baseName(channel.name), null) ?: return null
            if (key == channel.key) return null
            return channels.firstOrNull { it.key == key }
        }

    /** Untertitel-Sprache bei Sendern: im Live-Menü gewählt, sonst die allgemeine. */
    val liveSubtitleLanguage: String
        get() = if (::settings.isInitialized) settings.liveSubtitleLanguage.ifEmpty { settings.subtitleLanguage } else "de"

    /**
     * Live: Sprache gewählt (wie bei Filmen über „Sprache wählen“). Gilt für alle Sender: Spur in der Sprache, sonst die
     * Untertitel des Senders (Videotext, DVB) live übersetzen. Schickt der Sender gerade keine, sobald einer welche hat.
     */
    fun chooseLiveLanguage(language: String) {
        languagePicker = false
        closeOverlay()
        settings = settings.copy(liveSubtitleLanguage = language, liveSubtitlesAuto = true)
        container.scope.launch { container.settings.update { it.copy(liveSubtitleLanguage = language, liveSubtitlesAuto = true) } }
        stopLiveTranslation()
        val label = Languages.label(language)
        subLog("Live: Untertitel-Sprache $label gewählt")
        when {
            hasTextTrack(language) -> {
                selectTextLanguage(language)
                subtitleStatus = "Untertitel: $label (für alle Sender)"
            }
            !settings.translationEnabled ->
                subtitleStatus = "Kein Untertitel in $label – Übersetzung ist in den Einstellungen aus"
            else -> bestTranslationSource(allowForced = false)?.let {
                startLiveTranslation(language, it)
                subtitleStatus = "Übersetze live in $label (${translatorName}) – gilt für alle Sender"
            } ?: run {
                subtitleStatus = "Dieser Sender schickt gerade keine Untertitel. $label gilt für alle Sender, sobald einer welche schickt"
            }
        }
    }

    fun setLiveSubtitlesAuto(enabled: Boolean) {
        if (settings.liveSubtitlesAuto == enabled) return
        settings = settings.copy(liveSubtitlesAuto = enabled)
        container.scope.launch { container.settings.update { it.copy(liveSubtitlesAuto = enabled) } }
        if (!enabled) subtitleStatus = "Untertitel bei Sendern aus – wieder an über ☰ → Untertitel oder in den Einstellungen"
    }

    /** Player-Menü öffnen: Übersicht, oder gleich eine Unterseite (Untertitel-Taste → Untertitel). */
    fun openTracks(page: MenuPage? = null) {
        showOverlay(Overlay.TRACKS)
        menuReturn = null
        menuPage = page
    }

    /** Unterseite des Player-Menüs (null = Übersicht). */
    var menuPage by mutableStateOf<MenuPage?>(null); private set
    /** Von hier kam man zurück zur Übersicht: Dort steht der Fokus dann wieder auf dieser Zeile. */
    var menuReturn: MenuPage? = null; private set

    fun openMenuPage(page: MenuPage?) {
        if (page == null) menuReturn = menuPage
        menuPage = page
        overlayToken++
    }

    fun clearSubtitleStatus(shown: String) {
        if (subtitleStatus == shown) subtitleStatus = null
    }

    private fun saveProgress() {
        val request = vod ?: return
        // Archiv-Sendungen und der 4K-Test gehören nicht zu „Weiter schauen“.
        if (request.kind == HistoryKind.CATCHUP || UhdSelfTest.isTest(request.key)) return
        val p = player ?: return
        // Läuft der Film auf dem Fernseher, zählt die Stelle dort (das Handy steht noch, wo die Übertragung begann).
        val tv = castRemux?.takeIf { castTarget != null }
        if (tv == null && castingRemote && !playsHere) return
        val position = tv?.let { (it.position() * 1000).toLong() } ?: p.currentPosition
        if (position < 5_000) return
        val duration = tv?.let { (it.duration * 1000).toLong() } ?: p.duration.takeIf { it != C.TIME_UNSET } ?: 0L
        container.scope.launch {
            container.content.recordProgress(
                HistoryEntity(
                    key = request.key,
                    kind = request.kind,
                    title = request.title,
                    subtitle = request.subtitle,
                    image = request.image,
                    url = request.url,
                    groupTitle = null,
                    positionMs = position,
                    durationMs = duration,
                    watchedAt = System.currentTimeMillis(),
                )
            )
        }
    }

    /**
     * Spulen sammelt schnelle Tastendrücke und springt erst 300 ms nach dem letzten bzw. nach dem Loslassen ([awaitRelease]): Gedrückt
     * halten würde sonst 20 Sprünge pro Sekunde und je eine neue Server-Anfrage auslösen. Nie bis ganz ans
     * Ende, sonst wäre der Film sofort aus.
     */
    private fun seekBy(deltaMs: Long) {
        val p = player ?: return
        // Der Server liefert die Datei nur am Stück: sagen, statt ohne Wirkung zu spulen.
        if (p.playbackState == Player.STATE_READY && !p.isCurrentMediaItemSeekable) {
            showNotice("Diesen Film liefert der Anbieter nur am Stück – Spulen geht hier nicht")
            return
        }
        val max = p.duration.takeIf { it != C.TIME_UNSET }?.let { (it - 2_000).coerceAtLeast(0) } ?: Long.MAX_VALUE
        val base = if (pendingSeekMs != C.TIME_UNSET) pendingSeekMs else p.currentPosition
        pendingSeekMs = (base + deltaMs).coerceIn(0, max)
        positionMs = pendingSeekMs
        showOverlay(Overlay.CONTROLS)
        seekJob?.cancel()
        seekJob = lifecycleScope.launch {
            awaitRelease(SHIFT_COMMIT_MS)
            player?.seekTo(pendingSeekMs)
            pendingSeekMs = C.TIME_UNSET
        }
    }

    // ---------------------------------------------------------------- Anstoß-Hinweis

    /** Fällige Erinnerung im Bild (OK schaltet um, ⏩ als kleines Bild, Zurück blendet aus). */
    var dueReminder by mutableStateOf<de.ayutv.data.reminders.Reminder?>(null); private set
    private var reminderJob: Job? = null

    private fun showReminder(reminder: de.ayutv.data.reminders.Reminder) {
        dueReminder = reminder
        reminderJob?.cancel()
        reminderJob = lifecycleScope.launch {
            delay(REMINDER_VISIBLE_MS)
            dueReminder = null
        }
    }

    /** Taste, während der Hinweis zu sehen ist. true: verbraucht. */
    private fun handleReminderKey(code: Int): Boolean {
        val reminder = dueReminder ?: return false
        when (code) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                dueReminder = null
                lifecycleScope.launch {
                    val channel = container.content.channel(reminder.channelKey) ?: return@launch
                    if (isLive) playChannel(channel) else finishFor(liveIntent(this@PlayerActivity, channel.key, null))
                }
            }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                if (!isLive) return false
                dueReminder = null
                lifecycleScope.launch { container.content.channel(reminder.channelKey)?.let(::startPip) }
            }
            KeyEvent.KEYCODE_BACK -> dueReminder = null
            else -> return false
        }
        return true
    }

    // ---------------------------------------------------------------- Auf dem Fernseher abspielen (DLNA)

    /** Fernseher (DLNA), auf dem gerade abgespielt wird (das Handy spielt dann nicht selbst). */
    private var castTargetState by mutableStateOf<de.ayutv.data.net.DlnaCast.Renderer?>(null)
    var castTarget: de.ayutv.data.net.DlnaCast.Renderer?
        get() = castTargetState
        private set(value) {
            castTargetState = value
            // Über den Player hinaus merken: Wählt man den nächsten Sender in der Senderliste der App (neuer Player),
            // läuft er gleich auf dem Fernseher weiter statt auf dem Handy.
            activeTv = value
        }

    /** Fernseher im WLAN suchen, die DLNA können (LG webOS, Samsung, Sony …). */
    private suspend fun discoverDlna(): List<de.ayutv.data.net.DlnaCast.Renderer> {
        val wifi = applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)
        val lock = runCatching { wifi?.createMulticastLock("dna-dlna")?.apply { setReferenceCounted(false); acquire() } }.getOrNull()
        return try {
            runCatching { de.ayutv.data.net.DlnaCast.discover(container.http, 2_500) }.getOrDefault(emptyList())
        } finally {
            runCatching { lock?.release() }
        }
    }

    /** Weiterleitung über das Handy: gehört dem [CastService] (läuft weiter, auch wenn der Player zu ist). */
    private val castRelay: de.ayutv.data.net.DlnaRelay? get() = CastService.relay

    private fun releaseCastRelay() {
        endShadow()
        if (CastService.relay != null) CastService.stopCasting(this, stopTv = false)
    }

    /** Liest der Player hier gerade ohne Bild und Ton mit (Untertitel beim Übertragen anpassen)? */
    private var shadowing = false

    private fun endShadow() {
        if (!shadowing) return
        shadowing = false
        player?.let { p ->
            p.stop()
            p.volume = 1f
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_VIDEO, false).build()
        }
    }

    /**
     * Weiterleitung über das Handy (Proxy der App): Das Handy darf in den Standby (Bildschirm aus), die Weiterleitung
     * läuft als Dienst weiter. Manche Handys (Samsung, Xiaomi …) beenden Apps im Standby trotzdem, um Akku zu sparen –
     * einmal anbieten, DnA-TV davon auszunehmen.
     */
    private fun offerStandby() {
        val power = getSystemService(android.os.PowerManager::class.java) ?: return
        if (power.isIgnoringBatteryOptimizations(packageName)) {
            message = "Läuft auf dem Fernseher – du kannst das Handy jetzt sperren (Standby)"
            handler.postDelayed({ if (message?.startsWith("Läuft auf dem Fernseher") == true) message = null }, 6_000)
            return
        }
        val prefs = securePrefs("cast")
        if (prefs.getBoolean("standby_asked", false)) return
        prefs.edit().putBoolean("standby_asked", true).apply()
        android.app.AlertDialog.Builder(this)
            .setTitle("Handy in den Standby?")
            .setMessage(
                "Der Fernseher bekommt den Stream über das Handy (wegen des Proxys). Du kannst das Handy sperren – " +
                    "damit Android DnA-TV dabei nicht zum Akkusparen beendet, in der nächsten Einstellung DnA-TV auf " +
                    "„Nicht optimieren“ bzw. „Uneingeschränkt“ stellen.",
            )
            .setPositiveButton("Einstellung öffnen") { _, _ ->
                runCatching { startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
            }
            .setNegativeButton("Später", null)
            .show()
    }

    /**
     * Spielt das Handy selbst, darf keine Weiterleitung zu einem Fernseher mehr laufen (etwa von einem früheren Player
     * oder einem abgebrochenen Versuch): Sie hielte eine zweite Verbindung zum Anbieter offen, und bei Konten mit nur
     * einer Verbindung bräche das Bild ständig ab. Der Fernseher wird dabei angehalten.
     */
    private fun freeConnection() {
        if (CastService.relay == null) return
        Log.i(TAG, "Weiterleitung zum Fernseher beendet: das Handy spielt selbst (nur eine Verbindung)")
        CastService.stopCasting(this, stopTv = true)
        message = "Übertragung zum Fernseher beendet – nur eine Verbindung beim Anbieter"
        handler.postDelayed({ if (message?.startsWith("Übertragung zum Fernseher beendet") == true) message = null }, 5_000)
    }

    /** Gleich übertragen, ohne (noch einmal) auf die Anpassung zu warten. */
    private var castAfterSync = false

    /** Wartet gerade auf die Untertitel-Anpassung, bevor es auf den Fernseher geht? */
    private var syncBeforeCast: kotlinx.coroutines.Job? = null

    /** Sind geladene Untertitel schon an diesen Film angepasst (gemerkt, am Ton, an der Spur, Zeile für Zeile)? */
    private val subtitlesAligned: Boolean
        get() = externalCues.isEmpty() || externalExact || subtitleAutoSynced || syncedBySpeech || syncedByReference || elasticTiming != null

    /**
     * Den laufenden Sender bzw. Film auf [renderer] abspielen: immer über das Handy, das den Stream im WLAN weiterreicht. Selbst abholen
     * darf ihn der Fernseher nicht, sonst kennte er die Zugangsdaten und verbände sich an Proxy und VPN vorbei.
     */
    fun castTo(renderer: de.ayutv.data.net.DlnaCast.Renderer, switching: Boolean = false) {
        de.ayutv.data.net.ProviderTls.castStopped?.let { return showNotice(it, 10_000) }
        // Film mit geladenen Untertiteln, noch nicht angepasst: erst hier fertig anpassen (der Film läuft so lange
        // normal auf dem Handy weiter, höchstens 30 s), dann übertragen – mit der richtigen Zeitlage. So muss beim
        // Übertragen nichts parallel mitlaufen, und der Anbieter sieht nur die eine Verbindung des Fernsehers.
        if (!switching && vod != null && !subtitlesAligned && syncBeforeCast == null && !castAfterSync) {
            closeOverlay()
            syncBeforeCast = lifecycleScope.launch {
                try {
                    if (player?.isPlaying != true) player?.play()
                    for (second in 30 downTo 1) {
                        if (subtitlesAligned) break
                        message = "Untertitel werden angepasst … gleich auf ${renderer.name} ($second s)"
                        kotlinx.coroutines.delay(1_000)
                    }
                    message = if (subtitlesAligned) "Untertitel angepasst – starte auf ${renderer.name} …"
                    else "Untertitel noch nicht sicher angepasst – starte trotzdem auf ${renderer.name} …"
                } finally {
                    syncBeforeCast = null
                }
                castAfterSync = true
                try {
                    castTo(renderer, switching = false)
                } finally {
                    castAfterSync = false
                }
            }
            return
        }
        syncBeforeCast?.cancel()
        syncBeforeCast = null
        val channel = playing
        if (vod == null && channel == null) return
        if (!switching) {
            closeOverlay()
            message = "Starte auf ${renderer.name} …"
            castRelayed = false
            clearRemoteState()
        }
        castStatus = if (switching) "Schalte um auf ${channel?.name ?: vod?.title} …" else "Starte auf ${renderer.name} …"
        castJob?.cancel()
        castJob = lifecycleScope.launch {
            // LG (webOS), Live über HLS: im laufenden Strom den Sender wechseln, statt den Mediaplayer neu zu öffnen –
            // so bleiben seine Einstellungen (Vollbild) erhalten, und das Umschalten geht schneller.
            val running = CastService.relay
            if (switching && vod == null && channel != null && running != null && running.liveWindow && castRelayed &&
                de.ayutv.data.net.LgWebOs.isLg(renderer.name)
            ) {
                val target = attempt { container.content.bestForSport(channel) }.getOrDefault(channel)
                // Die eigene Liste nimmt HLS wie TS: immer im laufenden Mediaplayer umschalten (1–3 s statt Neustart).
                val switchUrl = if (running.isHlsSource) {
                    de.ayutv.data.net.DlnaCast.liveUrls(target.url).firstOrNull { it.substringBefore('?').endsWith(".m3u8") } ?: target.url
                } else target.url
                running.switchTo(switchUrl)
                castStatus = "📺 ${renderer.name}: ${target.name}"
                message = "Schalte auf ${renderer.name} um: ${target.name}"
                // Folgt der Mediaplayer des LG dem Wechsel wirklich? Manchmal bleibt er an der Bruchstelle einfach stehen
                // (holt nichts mehr ab) – dann den Mediaplayer frisch öffnen, statt dass nach dem Umschalten nichts passiert.
                var readySince = 0L
                var followed = false
                val waitStart = SystemClock.elapsedRealtime()
                while (!running.isClosed && SystemClock.elapsedRealtime() - waitStart < SWITCH_FOLLOW_MAX_MS) {
                    if (running.switchFollowed) {
                        followed = true
                        break
                    }
                    if (running.switchPartReady) {
                        if (readySince == 0L) readySince = SystemClock.elapsedRealtime()
                        else if (SystemClock.elapsedRealtime() - readySince > SWITCH_FOLLOW_MS) break
                    }
                    kotlinx.coroutines.delay(250)
                }
                if (followed) {
                    handler.postDelayed({ if (message?.startsWith("Schalte auf") == true) message = null }, 3_000)
                    return@launch
                }
                statusHistory += "LG folgt dem Umschalten nicht (${running.summary()}) – Mediaplayer neu"
                message = "Starte ${target.name} auf ${renderer.name} neu …"
            }
            de.ayutv.data.net.DlnaCast.clearTrace()
            releaseCastRelay()
            // Volle Bildqualität: beim Sender die beste Fassung (4K/UHD vor Full HD, auch wenn das Handy eine kleinere
            // spielt), als Original-Stream ohne Umwandlung; Filme in der Originaldatei.
            val best = channel?.takeIf { vod == null }?.let { attempt { container.content.bestForSport(it) }.getOrDefault(it) }
            val title = vod?.title ?: best?.name ?: "DnA-TV"
            val source = vod?.url ?: best!!.url
            val agent = best?.userAgent ?: settings.userAgent
            val live = isLive
            val urls = if (vod != null) listOf(source) else de.ayutv.data.net.DlnaCast.liveUrls(source)
            // Erst hier aufhören: Viele Konten erlauben nur eine Verbindung, die braucht jetzt der Fernseher.
            // Filme: hier stehen geblieben – dort geht es auf dem Fernseher weiter (beim Umschalten zwischen Fernsehern bleibt der Wert).
            if (!live && playsHere) {
                saveProgress()
                castStartPositionMs = player?.currentPosition ?: 0L
            }
            // Tonspur wie hier gewählt (für den umverpackten Film auf dem Fernseher).
            val audioLanguages = castAudioLanguages()
            // 4K-Sender (oder hier gerade 4K): dem Fernseher als 4K ankündigen, damit er in voller Auflösung spielt.
            val castUhd = (best != null && de.ayutv.data.parse.ChannelVariants.rank(best.name) == 2) ||
                (player?.videoFormat?.height ?: 0) >= 2000
            castPhoneTextLanguage = castTextLanguage()
            player?.stop()
            val http = container.http
            var error: String? = null
            var started = false
            // Der Fernseher holt nie selbst beim Anbieter ab: Dafür bräuchte er dessen Adresse samt Zugangsdaten (sie ginge unverschlüsselt
            // durchs Heimnetz), und er verbände sich an Proxy und VPN vorbei mit der eigenen IP. Das Handy holt den Stream und gibt ihn
            // im WLAN weiter, unverändert.
            // 1. LG: über die eigene webOS-Steuerung (wie die App „ThinQ“) – nimmt Befehle an, wo DLNA bei manchen LG
            // nicht antwortet. Beim ersten Mal fragt der Fernseher einmal „Zulassen?“.
            var webOsError: String? = null
            if (de.ayutv.data.net.LgWebOs.isLg(renderer.name)) {
                // Filme und Folgen: zuerst umverpackt (echte HLS-Stücke vom Handy). Der Mediaplayer des LG hat so Ton
                // (DTS/TrueHD → Dolby Digital), spult mit seiner Fernbedienung und zeigt die Untertitel; auf dem Handy
                // gibt es Spulen, Tonspur und Untertitel in der Fernbedienung.
                if (vod != null && de.ayutv.data.net.Remux.available) {
                    val problem = castRemuxed(renderer, source, agent, title, audioLanguages)
                    if (problem == null) {
                        started = true
                        castRelayed = true
                    } else statusHistory += "LG umverpackt: $problem"
                }
                // Live über die eigene Liste vom Handy: Es sieht, ob der LG wirklich abholt („geöffnet“ heißt nur, dass er den Befehl
                // annahm), und der Senderwechsel läuft im offenen Mediaplayer in 1–3 s.
                if (!started) {
                    val local = withContext(kotlinx.coroutines.Dispatchers.IO) { de.ayutv.data.net.DlnaCast.localAddressFor(renderer.host) }
                    // Zuerst als HLS (das spielt der LG-Mediaplayer, wie ohne Proxy), sonst als durchgehender TS-Strom.
                    val hlsSource = urls.firstOrNull { it.substringBefore('?').endsWith(".m3u8") }
                        ?: vod?.let { de.ayutv.data.net.DlnaCast.vodHlsUrl(source) }
                    // Gewählte Untertitel (geladen oder übersetzt) gehen als Spur mit (nur über HLS möglich).
                    val subs = if (vod != null) castSubtitles() else null
                    // Film: auf dem Fernseher dort weiter, wo er hier stand (über HLS: die Stücke davor fallen weg).
                    val resumeSeconds = if (vod != null) (castStartPositionMs / 1000.0).coerceAtLeast(0.0) else 0.0
                    // Filme und Serien (MKV, MP4, AVI): Der Mediaplayer des LG öffnet eine Adresse nur, wenn ihm Typ und
                    // Endung zusagen – zuerst als MP4 ausgeben (das nimmt er an, der Inhalt wird trotzdem erkannt), dann
                    // mit dem echten Typ.
                    data class Attempt(val from: String, val asHls: Boolean, val label: String, val mime: String? = null, val ext: String? = null, val wrap: Boolean = false, val pause: Long = 0)
                    val sourceIsHls = source.substringBefore('?').lowercase().endsWith(".m3u8")
                    val attempts = buildList {
                        // Live-TS: zuerst der Strom selbst als eigene Liste (eine Verbindung, startet schnell, derselbe
                        // Strom wie auf dem Handy), dann die HLS-Fassung des Anbieters.
                        if (live && !sourceIsHls) add(Attempt(source, false, "TS-Liste"))
                        hlsSource?.let { add(Attempt(it, true, "HLS")) }
                        if (!live) {
                            // Lehnt der Anbieter kurz nach dem Handy ab (eine Verbindung, die alte zählt noch): nach einer Pause noch einmal.
                            hlsSource?.let { add(Attempt(it, true, "HLS 2", pause = 5_000)) }
                            // Der LG öffnet vom Handy nur HLS: die Film-Datei in eine HLS-Liste verpacken.
                            add(Attempt(source, false, "HLS-Hülle", wrap = true))
                            add(Attempt(source, false, "MP4", "video/mp4", "mp4"))
                        }
                    }
                    val problems = ArrayList<String>()
                    for (attempt in attempts) {
                        if (started) break
                        // „HLS 2“ nur, wenn der erste HLS-Versuch am Anbieter scheiterte (nicht am Fernseher).
                        if (attempt.pause > 0) {
                            if (problems.lastOrNull()?.contains("Anbieter antwortet") != true) continue
                            message = "Anbieter lehnt kurz ab – neuer Versuch …"
                            kotlinx.coroutines.delay(attempt.pause)
                        }
                        val (from, asHls) = attempt
                        val relay = local?.let {
                            runCatching {
                                de.ayutv.data.net.DlnaRelay(
                                    http, from, agent, live, it, hlsToTv = asHls, subtitles = subs.takeIf { asHls || attempt.wrap },
                                    startSeconds = if (asHls) resumeSeconds else 0.0,
                                    wrapSeconds = if (attempt.wrap) ((player?.duration?.takeIf { d -> d > 0 } ?: 3 * 3_600_000L) / 1000) else 0,
                                    uhd = castUhd,
                                    liveTsWindow = live && !asHls,
                                )
                            }.getOrNull()
                        } ?: continue
                        message = "Leite über das Handy zu ${renderer.name} weiter (webOS, ${attempt.label}) …"
                        if (relay.liveWindow) {
                            // Erst das erste Stück holen, dann den Fernseher öffnen: Er bekommt so gleich eine spielbare Liste.
                            relay.prepareWindow()
                            for (second in 1..WINDOW_FIRST_PART_SECONDS) {
                                if (relay.windowReady || relay.isClosed) break
                                if (second > 12 && relay.fetched.get() == 0L) break
                                // Anbieter lehnt ab (etwa keine HLS-Fassung): gleich den nächsten Weg, nicht 12 s warten.
                                if (second >= 3 && relay.fetched.get() == 0L && relay.lastError != null) break
                                if (second % 2 == 0) message = "Lade das erste Stück für ${renderer.name} … ${relay.summary()}"
                                kotlinx.coroutines.delay(1_000)
                            }
                            if (!relay.windowReady) {
                                problems += attempt.label + ": erstes Stück nicht geladen (${relay.lastError ?: relay.summary()})"
                                relay.close()
                                continue
                            }
                        }
                        val url = attempt.ext?.let { relay.url.substringBeforeLast('.') + "." + it } ?: relay.url
                        val opened = playOnWebOs(renderer, url, title, attempt.mime ?: relay.mime)
                        if (opened == null) {
                            // Holt der Fernseher wirklich ab? Sonst nicht als gestartet melden. Fragt er nach 6 s noch
                            // nicht einmal an, gleich den nächsten Weg versuchen.
                            // Live über die eigene Liste: Das erste Stück muss erst ganz vom Anbieter geholt sein (über den
                            // Proxy bei HD/4K gut 10–30 s). So lange warten, solange der Fernseher fragt und Daten kommen.
                            val maxWait = if (relay.liveWindow) 45 else 12
                            for (second in 1..maxWait) {
                                if (relay.bytes.get() > 0L) break
                                if (second > 12 && relay.fetched.get() == 0L) break
                                if (second % 3 == 0 && relay.liveWindow) message = "Lade das erste Stück für ${renderer.name} … ${relay.summary()}"
                                if (second >= 6 && relay.contacts.get() == 0) break
                                // Anbieter kennt die Fassung nicht (etwa kein HLS für Filme): gleich weiter.
                                if (second >= 3 && relay.lastError != null) break
                                kotlinx.coroutines.delay(1_000)
                            }
                            if (relay.bytes.get() > 0) {
                                started = true
                                castRelayed = true
                                CastService.start(this@PlayerActivity, relay, renderer, "$title auf ${renderer.name}")
                                offerStandby()
                            } else problems += attempt.label + ": geöffnet, nichts abgeholt (${relay.summary()})"
                        } else problems += attempt.label + ": $opened"
                        if (!started) relay.close()
                    }
                    if (!started) webOsError = problems.joinToString(" · ").ifEmpty { "Handy ist nicht im selben WLAN" }
                }
                if (webOsError != null) statusHistory += "LG webOS: $webOsError"
            }
            // 2. Andere Fernseher (und LG, wenn webOS nicht antwortet): über DLNA.
            if (!started) {
                runCatching { de.ayutv.data.net.DlnaCast.stop(http, renderer) }
                val local = withContext(kotlinx.coroutines.Dispatchers.IO) { de.ayutv.data.net.DlnaCast.localAddressFor(renderer.host) }
                if (local == null) {
                    error = error ?: "Handy ist nicht im selben WLAN wie ${renderer.name}"
                } else {
                    message = "Leite über das Handy zu ${renderer.name} weiter …"
                    val relay = runCatching { de.ayutv.data.net.DlnaRelay(http, source, agent, live, local) }.getOrNull()
                    if (relay != null) {
                        val relayError = de.ayutv.data.net.DlnaCast.play(http, renderer, relay.url, title, live, relay.mime)
                        val result = if (relayError == null) de.ayutv.data.net.DlnaCast.awaitPlaying(http, renderer, 18_000) else null
                        if (result == de.ayutv.data.net.DlnaCast.Playback.PLAYING ||
                            (result == de.ayutv.data.net.DlnaCast.Playback.UNKNOWN && relay.bytes.get() > 0)
                        ) {
                            started = true
                            castRelayed = true
                            // Im Hintergrunddienst: läuft weiter, auch bei gesperrtem Bildschirm oder wenn der Player zu ist.
                            CastService.start(this@PlayerActivity, relay, renderer, "$title auf ${renderer.name}")
                        } else {
                            error = relayError ?: relay.lastError?.let { "Weiterleiten: $it" } ?: error ?: "${renderer.name} spielt den Stream nicht ab"
                            relay.close()
                        }
                    }
                }
            }
            if (!started) {
                runCatching { de.ayutv.data.net.DlnaCast.stop(http, renderer) }
                if (switching) {
                    // Beim Umschalten bleibt das Handy die Fernbedienung: einfach einen anderen Sender wählen.
                    castStatus = "${title}: ${error ?: "startet nicht"}"
                    return@launch
                }
                // Mit den Antworten des Fernsehers je Schritt: zeigt, wo es hängt (Foto davon hilft bei der Fehlersuche).
                val steps = listOfNotNull(webOsError?.let { "webOS: $it" }, de.ayutv.data.net.DlnaCast.traceSummary().ifEmpty { null })
                    .joinToString(" · ")
                message = "${renderer.name}: ${error ?: "startet nicht"}" + if (steps.isNotEmpty()) "\n$steps" else ""
                statusHistory += "Fernseher ${renderer.name} (${renderer.controlUrl}): ${error ?: "startet nicht"} – $steps"
                de.ayutv.data.Diagnostics.saveCast(
                    this@PlayerActivity, "${renderer.name} · $title · gescheitert",
                    listOf("Fehler: ${error ?: "startet nicht"}", "Schritte: $steps", "Weg: ${routeText()}") + statusHistory.takeLast(15),
                )
                castStatus = null
                val shown = message
                handler.postDelayed({ if (message == shown) message = null }, 20_000)
                restartStream()
                return@launch
            }
            castTarget = renderer
            castingTo = renderer.name
            lastTv = tvId(renderer)
            CastService.onStopped = castStoppedCallback
            castStatus = "über das Handy weitergeleitet – läuft auch bei gesperrtem Handy"
            // Weiterleitung: laufend zeigen, ob der Fernseher wirklich abruft und der Anbieter liefert (Fehlersuche bei
            // schwarzem Bild: holt er nichts, ist es der Fernseher; liefert der Anbieter nichts, Konto/Proxy).
            castRelay?.let { relay ->
                lifecycleScope.launch {
                    val started = SystemClock.elapsedRealtime()
                    var lastSaved = 0L
                    while (castRelay === relay && castTarget != null) {
                        relay.remux?.let { castPosition = it.position() }
                        // Für den Fehlerbericht: alle 15 s den Stand der Weiterleitung festhalten.
                        if (SystemClock.elapsedRealtime() - lastSaved > 15_000) {
                            lastSaved = SystemClock.elapsedRealtime()
                            saveProgress()
                            de.ayutv.data.Diagnostics.saveCast(
                                this@PlayerActivity, "${renderer.name} · $title · läuft seit ${(lastSaved - started) / 1000} s",
                                listOf("Art: ${if (relay.remux != null) "Film umverpackt" else if (relay.liveWindow) "Live (eigene Liste)" else "Weiterleitung"}",
                                    "Stand: ${relay.summary()}", "Weg: ${routeText()}") + statusHistory.takeLast(10),
                            )
                        }
                        if (relay.remux == null || SystemClock.elapsedRealtime() - started < 30_000) castStatus = "über das Handy weitergeleitet · ${relay.summary()}"
                        // Die ersten 30 Sekunden gut sichtbar mitten im Bild (für ein Foto, wenn der Fernseher schwarz bleibt).
                        if (SystemClock.elapsedRealtime() - started < 30_000) message = "📺 ${castTarget?.name}: ${relay.summary()}"
                        else if (message?.startsWith("📺 ${castTarget?.name}:") == true) message = null
                        delay(2_000)
                    }
                }
            }
            if (!switching) closeOverlay()
        }
    }

    /** „Beenden“ in der Benachrichtigung: zurück aufs Handy. */
    private val castStoppedCallback: () -> Unit = {
        runOnUiThread {
            if (castTarget != null) {
                // Die Weiterleitung ist schon zu; die Stelle des Fernsehers steht noch in der Fernbedienung.
                val tvPosition = castPosition
                castJob?.cancel()
                castTarget = null
                castingTo = null
                castStatus = null
                castRelayed = false
                clearRemoteState()
                message = "Fernseher beendet – läuft wieder hier"
                handler.postDelayed({ if (message?.startsWith("Fernseher beendet") == true) message = null }, 4_000)
                resumeHere(tvPosition)
            }
        }
    }

    /** Der Fernseher spielt, was das Handy weiterleitet. */
    private var castRelayed = false
    private var castJob: kotlinx.coroutines.Job? = null
    /** Zeile in der Fernbedienung: was gerade passiert („Schalte um auf …“). */
    var castStatus by mutableStateOf<String?>(null); private set
    /** Läuft gerade auf einem Fernseher (DLNA, DnA-TV oder Chromecast): Das Handy ist dann die Fernbedienung. */
    val castingRemote: Boolean get() = castTarget != null || castingTo != null
    /** Fernseher mit DnA-TV, an den gerade übertragen wird (zum Weiterschalten). */
    private var dnaClient: de.ayutv.data.remote.RemoteClient? = null

    /** Neuen Sender an den Fernseher mit DnA-TV schicken. */
    private fun forwardToDnaTv(channel: ChannelEntity) {
        val client = dnaClient ?: return
        castJob?.cancel()
        castStatus = "Schalte um auf ${channel.name} …"
        castJob = lifecycleScope.launch {
            // Schnell weitergeschaltet: Der abgelöste Auftrag hört hier auf, statt „nicht erreichbar“ zu melden.
            val best = attempt { container.content.bestForSport(channel) }.getOrDefault(channel)
            attempt {
                client.play(de.ayutv.data.remote.RemotePlay(live = true, url = best.url, title = best.name, image = best.logo, userAgent = best.userAgent ?: settings.userAgent))
            }.onSuccess { castStatus = "${channel.name} läuft" }
                .onFailure { castStatus = "Fernseher: ${it.message ?: "nicht erreichbar"}" }
        }
    }

    // ---------------------------------------------------------------- Fernbedienung (Handy, während der Fernseher spielt)

    fun remoteZap(step: Int) = zap(step)

    fun remoteLastChannel() {
        previousChannel?.takeIf { it.key != playing?.key }?.let { playChannel(it) }
    }

    /** Pause/Weiter auf dem Fernseher (Filme und Folgen; bei Live hält der Fernseher an, falls er kann). */
    fun remotePlayPause() {
        castTarget?.let { tv ->
            // LG mit eigenem Mediaplayer (webOS): Befehl dorthin, DLNA erreicht ihn nicht.
            if (de.ayutv.data.net.LgWebOs.isLg(tv.name) && castRelayed) {
                val pause = !castPaused
                lifecycleScope.launch {
                    val error = de.ayutv.data.net.LgWebOs.control(container.http, tv.host, lgKeys, if (pause) "ssap://media.controls/pause" else "ssap://media.controls/play")
                    if (error == null) {
                        castPaused = pause
                        castRemux?.paused(pause)
                        castStatus = if (pause) "⏸ angehalten" else "▶ läuft"
                    } else castStatus = "${tv.name}: $error"
                }
                return
            }
            lifecycleScope.launch {
                val state = de.ayutv.data.net.DlnaCast.state(container.http, tv)?.uppercase()
                if (state == "PLAYING") de.ayutv.data.net.DlnaCast.pause(container.http, tv) else de.ayutv.data.net.DlnaCast.resume(container.http, tv)
            }
            return
        }
        dnaClient?.takeIf { castingToDnaTv }?.let { client -> lifecycleScope.launch { runCatching { client.key("play") } } }
    }

    /** Lautstärke des Fernsehers (DLNA); Ergebnis steht in der Fernbedienung. */
    var castVolume by mutableStateOf<Int?>(null); private set

    fun remoteVolume(delta: Int) {
        val tv = castTarget ?: return
        lifecycleScope.launch {
            de.ayutv.data.net.DlnaCast.changeVolume(container.http, tv, delta)?.let { castVolume = it }
        }
    }

    /** Die Fernbedienung kann die Lautstärke ändern (Fernseher mit DLNA-Lautstärke). */
    val remoteHasVolume: Boolean get() = castTarget?.renderingUrl != null

    /** Fernseher anhalten und wieder auf dem Handy abspielen. */
    fun stopCast() {
        val renderer = castTarget ?: return
        // Umverpackter Film: hier dort weiter, wo der Fernseher gerade ist.
        val tvPosition = castRemux?.position()
        endShadow()
        castJob?.cancel()
        castTarget = null
        castingTo = null
        castStatus = null
        castRelayed = false
        castVolume = null
        clearRemoteState()
        releaseCastRelay()
        closeOverlay()
        message = "Läuft wieder hier"
        handler.postDelayed({ if (message == "Läuft wieder hier") message = null }, 4_000)
        // Erst den Fernseher anhalten (gibt die Verbindung beim Anbieter frei), dann hier weiter.
        lifecycleScope.launch {
            // LG: den eigenen Mediaplayer des Fernsehers schließen (DLNA-Stop erreicht ihn nicht).
            if (de.ayutv.data.net.LgWebOs.isLg(renderer.name)) {
                runCatching { de.ayutv.data.net.LgWebOs.stop(container.http, renderer.host, lgKeys) }
            }
            de.ayutv.data.net.DlnaCast.stop(container.http, renderer)
            resumeHere(tvPosition)
        }
    }

    /** Anzeige der Fernbedienung für den umverpackten Film zurücksetzen. */
    private fun clearRemoteState() {
        castSeekJob?.cancel()
        castSubsJob?.cancel()
        castSeekTarget = null
        castPosition = null
        castDuration = null
        castAudioTracks = emptyList()
        castHasSubtitles = false
    }

    /** Zurück aufs Handy: den Sender, der zuletzt auf dem Fernseher lief (beim Umschalten blieb das Handy still). */
    private fun resumeHere(tvPosition: Double? = null) {
        val channel = playing
        val request = vod
        val positionMs = tvPosition?.takeIf { it > 1 }?.let { (it * 1000).toLong() } ?: castStartPositionMs
        when {
            isLive && channel != null -> playChannel(channel)
            // Film gleich auf dem Fernseher gestartet: Hier ist er noch gar nicht geladen (das Bild blieb schwarz).
            request != null && player?.mediaItemCount == 0 -> startVod(request, positionMs)
            else -> {
                if (request != null) player?.seekTo(positionMs)
                restartStream()
            }
        }
    }

    /** Hat das Handy den Film selbst geladen (sonst gilt [castStartPositionMs], etwa beim Wechsel zwischen Fernsehern)? */
    private val playsHere: Boolean
        get() = player?.let { it.mediaItemCount > 0 && it.playbackState != Player.STATE_IDLE } == true

    /** Stelle im Film für den nächsten Fernseher: wo das Handy steht, sonst wo der vorige Fernseher war. */
    private fun handOverMs(): Long = if (playsHere) player?.currentPosition ?: 0L else castStartPositionMs

    /** Stelle im Film beim Start der Übertragung (für den Fernseher). */
    private var castStartPositionMs = 0L

    // ---------------------------------------------------------------- Film umverpackt zum LG (Spulen, Ton, Untertitel)

    /** Sprachen für die Tonspur auf dem Fernseher: die hier gewählte Spur, dann die Sprache des Geräts. */
    private fun castAudioLanguages(): List<String> {
        val chosen = player?.currentTracks?.groups
            ?.firstOrNull { it.type == androidx.media3.common.C.TRACK_TYPE_AUDIO && it.isSelected }
            ?.let { g -> (0 until g.length).firstOrNull { g.isTrackSelected(it) }?.let { g.getTrackFormat(it).language } }
        return listOfNotNull(chosen, java.util.Locale.getDefault().language).distinct()
    }

    /** Sprache der eingebetteten Untertitel, die hier gerade laufen (null = keine). */
    private fun castTextLanguage(): Pair<String, Boolean>? {
        val group = player?.currentTracks?.groups?.firstOrNull { it.type == androidx.media3.common.C.TRACK_TYPE_TEXT && it.isSelected } ?: return null
        val format = (0 until group.length).firstOrNull { group.isTrackSelected(it) }?.let { group.getTrackFormat(it) } ?: return null
        val language = format.language ?: return null
        return language to (format.selectionFlags and androidx.media3.common.C.SELECTION_FLAG_FORCED != 0)
    }

    /** Beim Übertragen festgehalten: eingebettete Untertitel des Handys (Sprache, erzwungen). */
    private var castPhoneTextLanguage: Pair<String, Boolean>? = null

    /** Umverpackter Film auf dem Fernseher (sonst null). */
    private val castRemux: de.ayutv.data.net.RemuxSession? get() = castRelay?.remux

    /** Titel auf dem Fernseher (zum Neu-Öffnen nach Spulen, Tonspur, Untertiteln). */
    private var castTitle = ""

    /**
     * Untertitel auf dem Fernseher: [SUBS_OFF], [SUBS_PHONE] (wie hier: geladene Datei oder Übersetzung) oder eine
     * eingebettete Spur des Films (ihr Index). Dazu die Verschiebung (ms, + = später). Beides wird bei jedem Abruf des
     * Fernsehers gelesen: Ein Wechsel gilt nach wenigen Sekunden, ohne den Film neu zu öffnen.
     */
    @Volatile private var castSubsChoice = SUBS_OFF
    @Volatile private var castSubsShiftMs = 0L
    /** Untertitel wie auf dem Handy (beim Start der Übertragung festgehalten). */
    private var castPhoneSubs: de.ayutv.data.net.DlnaRelay.HlsSubtitles? = null
    var castHasSubtitles by mutableStateOf(false); private set
    var castSubtitleState by mutableStateOf(""); private set

    /** Stelle und Länge auf dem Fernseher (s), für die Fernbedienung; null, wenn nicht bekannt. */
    var castPosition by mutableStateOf<Double?>(null); private set
    var castDuration by mutableStateOf<Double?>(null); private set
    /** Ziel beim Spulen per Handy (gesammelt, bis kurz nicht mehr getippt wird). */
    var castSeekTarget by mutableStateOf<Double?>(null); private set
    var castAudioTracks by mutableStateOf<List<de.ayutv.data.net.Remux.Track>>(emptyList()); private set
    var castAudioIndex by mutableStateOf(-1); private set
    private var castPaused = false

    /**
     * Untertitelspur für den Fernseher: immer vorhanden (auch wenn gerade aus), damit sie sich während des Films
     * einschalten und wechseln lässt. Inhalt je nach [castSubsChoice], laufend abgefragt.
     */
    private fun tvSubtitles(session: de.ayutv.data.net.RemuxSession): de.ayutv.data.net.DlnaRelay.HlsSubtitles {
        val phone = castPhoneSubs
        val language = phone?.language ?: settings.subtitleLanguage.ifBlank { "de" }
        return de.ayutv.data.net.DlnaRelay.HlsSubtitles(
            {
                val choice = castSubsChoice
                val lines = when {
                    choice == SUBS_PHONE -> phone?.cues?.invoke().orEmpty()
                    choice >= 0 -> session.embeddedCues(choice)
                    else -> emptyList()
                }
                val shift = castSubsShiftMs
                if (shift == 0L) lines else lines.map { (a, b, t) -> Triple(a + shift, b + shift, t) }
            },
            language, "Untertitel (DnA-TV)", session.duration.toLong(),
        )
    }

    /** Name der gewählten Untertitel für die Fernbedienung. */
    private fun castSubsLabel(session: de.ayutv.data.net.RemuxSession?): String {
        val choice = castSubsChoice
        val name = when {
            choice == SUBS_PHONE -> castPhoneSubs?.name ?: "wie auf dem Handy"
            choice >= 0 -> session?.subtitleTracks?.firstOrNull { it.index == choice }?.label() ?: "Spur ${choice + 1}"
            else -> return "aus"
        }
        val shift = castSubsShiftMs
        return name + if (shift != 0L) String.format(java.util.Locale.GERMANY, " (%+.1f s)", shift / 1000.0) else ""
    }

    /**
     * Untertitel beim Start der Übertragung: wie auf dem Handy, wenn hier welche laufen; sonst die eingebettete Spur in
     * der Untertitelsprache der Einstellungen (wenn Untertitel automatisch an sind), sonst aus.
     */
    private fun initialCastSubs(session: de.ayutv.data.net.RemuxSession): Int {
        if (castPhoneSubs != null) return SUBS_PHONE
        fun track(language: String, forced: Boolean): Int? {
            val wanted = de.ayutv.data.net.Remux.isoLanguage(language)
            return session.subtitleTracks
                .filter { t -> t.language?.let { de.ayutv.data.net.Remux.isoLanguage(it) } == wanted }
                .minByOrNull { if (it.forced == forced) 0 else 1 }?.index
        }
        // Hier läuft gerade eine eingebettete Spur: dieselbe auf dem Fernseher.
        castPhoneTextLanguage?.let { (language, forced) -> track(language, forced)?.let { return it } }
        if (!settings.subtitlesAutoOn) return SUBS_OFF
        return track(settings.subtitleLanguage.ifBlank { "de" }, forced = false) ?: SUBS_OFF
    }

    /**
     * Film umverpackt an den LG: Datei beim Anbieter öffnen (über den Proxy der App), Stückliste anlegen, im
     * Mediaplayer des LG öffnen und warten, bis er wirklich abholt. null = läuft, sonst Grund.
     */
    private suspend fun castRemuxed(
        renderer: de.ayutv.data.net.DlnaCast.Renderer, source: String, agent: String?, title: String, languages: List<String>,
    ): String? {
        val local = withContext(kotlinx.coroutines.Dispatchers.IO) { de.ayutv.data.net.DlnaCast.localAddressFor(renderer.host) }
            ?: return "Handy ist nicht im selben WLAN"
        message = "Bereite den Film für ${renderer.name} vor …"
        val session = withContext(kotlinx.coroutines.Dispatchers.IO) {
            de.ayutv.data.net.RemuxSession.open(container.http, source, agent, languages)
        }.getOrElse { return it.message ?: "Datei nicht lesbar" }
        castSubsShiftMs = 0L
        castPhoneSubs = castSubtitles()
        castSubsChoice = initialCastSubs(session)
        val subs = tvSubtitles(session)
        val relay = runCatching {
            de.ayutv.data.net.DlnaRelay(container.http, source, agent, false, local, subtitles = subs, remux = session)
        }.getOrElse {
            session.close()
            return "Weiterleitung nicht möglich (${it.javaClass.simpleName})"
        }
        val url = relay.reopenUrl((castStartPositionMs / 1000.0).coerceAtLeast(0.0))
        message = "Starte auf ${renderer.name} (umverpackt" + (if (session.tracks.any { it.index == session.audio && it.codec.lowercase() !in TV_AUDIO }) ", Ton → Dolby Digital" else "") + ") …"
        val opened = playOnWebOs(renderer, url, title, relay.mime)
        if (opened != null) {
            relay.close()
            return opened
        }
        for (second in 1..20) {
            if (relay.bytes.get() > 0L) break
            if (second >= 8 && relay.contacts.get() == 0) break
            if (second >= 4 && relay.lastError != null) break
            delay(1_000)
        }
        if (relay.bytes.get() == 0L) {
            val reason = "geöffnet, nichts abgeholt (${relay.summary()})"
            relay.close()
            return reason
        }
        castTitle = title
        castPaused = false
        castHasSubtitles = castPhoneSubs != null || session.subtitleTracks.isNotEmpty()
        castSubtitleState = castSubsLabel(session)
        castAudioTracks = session.tracks
        castAudioIndex = session.audio
        castDuration = session.duration
        castPosition = session.firstSeconds
        CastService.start(this, relay, renderer, "$title auf ${renderer.name}")
        offerStandby()
        return null
    }

    /** Liste neu auf dem LG öffnen, ab [seconds] (nach Spulen, Tonspur, Untertiteln). */
    private fun reopenOnTv(seconds: Double, what: String) {
        val tv = castTarget ?: return
        val relay = castRelay?.takeIf { it.remux != null } ?: return
        val session = relay.remux ?: return
        val at = seconds.coerceIn(0.0, (session.duration - 5).coerceAtLeast(0.0))
        relay.subtitles = tvSubtitles(session)
        val url = relay.reopenUrl(at)
        castPosition = session.firstSeconds
        castPaused = false
        session.paused(false)
        castStatus = "$what – ${formatClock(at)}"
        lifecycleScope.launch {
            val error = playOnWebOs(tv, url, castTitle.ifEmpty { vod?.title ?: "DnA-TV" }, relay.mime)
            castStatus = if (error == null) "📺 ${tv.name}: $what" else "${tv.name}: $error"
        }
    }

    private var castSeekJob: kotlinx.coroutines.Job? = null

    /** Spulen per Handy: mehrere Tipper werden gesammelt, dann öffnet der Fernseher an der neuen Stelle. */
    fun remoteSeek(deltaSeconds: Int) {
        val session = castRemux ?: return
        val from = castSeekTarget ?: session.position()
        val target = (from + deltaSeconds).coerceIn(0.0, (session.duration - 5).coerceAtLeast(0.0))
        castSeekTarget = target
        castSeekJob?.cancel()
        castSeekJob = lifecycleScope.launch {
            delay(1_200)
            castSeekTarget = null
            reopenOnTv(target, if (deltaSeconds > 0) "Vor" else "Zurück")
        }
    }

    /** Springen an eine Stelle (Schieberegler). */
    fun remoteSeekTo(seconds: Double) {
        castSeekJob?.cancel()
        castSeekTarget = null
        reopenOnTv(seconds, "Gesprungen")
    }

    /** Andere Tonspur auf dem Fernseher. */
    fun remoteAudio(index: Int) {
        val session = castRemux ?: return
        if (index == session.audio) return
        val at = session.position()
        session.selectAudio(index)
        castAudioIndex = index
        reopenOnTv(at, "Tonspur: " + (session.tracks.firstOrNull { it.index == index }?.label() ?: "Spur ${index + 1}"))
    }

    private var castSubsJob: kotlinx.coroutines.Job? = null

    /**
     * Untertitel wechseln ([choice]: aus, wie auf dem Handy, eingebettete Spur) oder verschieben (ms, + = später). Der
     * Fernseher holt die Untertitel Stück für Stück kurz vor dem Bild: Die Änderung erscheint nach wenigen Sekunden,
     * der Film läuft dabei weiter.
     */
    fun remoteSubtitles(choice: Int? = null, shiftDeltaMs: Long = 0) {
        val session = castRemux ?: return
        choice?.let { castSubsChoice = it }
        castSubsShiftMs += shiftDeltaMs
        castSubtitleState = castSubsLabel(session)
        castStatus = "Untertitel: $castSubtitleState – auf dem Fernseher in wenigen Sekunden"
    }

    /** Untertitel auf dem Fernseher wählen: aus, wie auf dem Handy, jede Text-Spur des Films; früher/später; neu laden. */
    fun chooseCastSubtitles() {
        val session = castRemux
        if (session == null) {
            castStatus = "Untertitel gehen nur bei Filmen, die das Handy umverpackt an den Fernseher gibt"
            return
        }
        fun mark(choice: Int) = if (castSubsChoice == choice) "✓ " else ""
        val labels = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()
        if (castHasSubtitles) {
            labels += mark(SUBS_OFF) + "Aus"
            actions += { remoteSubtitles(choice = SUBS_OFF) }
        }
        // Film ohne Text-Untertitel (oder andere gewünscht): hier laden (OpenSubtitles bzw. Übersetzung) und an den
        // Fernseher geben. Vorher ging der Hinweis unter der Fernbedienung unter – es schien nichts zu passieren.
        val languages = listOf(settings.subtitleLanguage.ifBlank { "de" }, "de", "en").distinct()
        for (language in languages) {
            labels += "⬇ ${Languages.label(language)} laden"
            actions += { loadSubtitlesForTv(language) }
        }
        castPhoneSubs?.let { phone ->
            labels += mark(SUBS_PHONE) + "Wie auf dem Handy: ${phone.name}"
            actions += { remoteSubtitles(choice = SUBS_PHONE) }
        }
        for (track in session.subtitleTracks) {
            labels += mark(track.index) + track.label() + " (im Film)"
            actions += { remoteSubtitles(choice = track.index) }
        }
        if (castSubsChoice != SUBS_OFF) {
            labels += "0,5 s früher"
            actions += { remoteSubtitles(shiftDeltaMs = -500) }
            labels += "0,5 s später"
            actions += { remoteSubtitles(shiftDeltaMs = 500) }
            if (castSubsShiftMs != 0L) {
                labels += String.format(java.util.Locale.GERMANY, "Verschiebung zurücksetzen (jetzt %+.1f s)", castSubsShiftMs / 1000.0)
                actions += { remoteSubtitles(shiftDeltaMs = -castSubsShiftMs) }
            }
        }
        android.app.AlertDialog.Builder(this)
            .setTitle(if (castHasSubtitles) "Untertitel auf dem Fernseher" else "Dieser Film hat keine Text-Untertitel")
            .setItems(labels.toTypedArray()) { _, which -> actions.getOrNull(which)?.invoke() }
            .show()
    }

    private var castSubsLoadJob: kotlinx.coroutines.Job? = null

    /** Untertitel hier laden wie im Player-Menü und, sobald sie da sind, auf dem Fernseher einschalten. */
    private fun loadSubtitlesForTv(language: String) {
        val session = castRemux ?: return
        // Im Film gibt es die Sprache als Text-Spur: die nehmen.
        val wanted = de.ayutv.data.net.Remux.isoLanguage(language)
        session.subtitleTracks.firstOrNull { t -> t.language?.let { de.ayutv.data.net.Remux.isoLanguage(it) } == wanted }?.let {
            remoteSubtitles(choice = it.index)
            return
        }
        castStatus = "Suche Untertitel (${Languages.label(language)}) …"
        val before = externalCues
        loadSubtitles(language)
        castSubsLoadJob?.cancel()
        castSubsLoadJob = lifecycleScope.launch {
            repeat(180) {
                delay(500)
                if (castRemux !== session) return@launch
                val cues = externalCues
                if (cues.isNotEmpty() && cues !== before && externalLanguage == language) {
                    val phone = castSubtitles() ?: return@repeat
                    castPhoneSubs = phone
                    castSubsChoice = SUBS_PHONE
                    castSubsShiftMs = 0L
                    castHasSubtitles = true
                    castRelay?.subtitles = tvSubtitles(session)
                    castSubtitleState = castSubsLabel(session)
                    castStatus = "Untertitel: $castSubtitleState – auf dem Fernseher in wenigen Sekunden"
                    return@launch
                }
                // Stand der Suche (oder warum nichts gefunden wurde) zeigen.
                subtitleStatus?.let { castStatus = it }
            }
        }
    }

    /** Tonspur auf dem Fernseher wählen. */
    fun chooseCastAudio() {
        val tracks = castAudioTracks.takeIf { it.size > 1 } ?: return
        val labels = tracks.map { (if (it.index == castAudioIndex) "✓ " else "") + it.label() }.toTypedArray()
        android.app.AlertDialog.Builder(this)
            .setTitle("Tonspur auf dem Fernseher")
            .setItems(labels) { _, which -> remoteAudio(tracks[which].index) }
            .show()
    }

    /** Uhrzeit-Format für Stellen im Film (1:02:03 bzw. 12:34). */
    fun formatClock(seconds: Double): String {
        val t = seconds.toLong().coerceAtLeast(0)
        return if (t >= 3600) String.format(java.util.Locale.ROOT, "%d:%02d:%02d", t / 3600, t / 60 % 60, t % 60)
        else String.format(java.util.Locale.ROOT, "%d:%02d", t / 60, t % 60)
    }

    /**
     * Untertitel für den Fernseher, wie sie hier zu sehen wären: geladene Datei (mit Übersetzung und Zeitlage) oder die
     * Übersetzung der eingebetteten Spur (schon übersetzte und vorbereitete Zeilen). Laufend abgefragt, so kommen auch
     * Zeilen an, die während der Übertragung fertig übersetzt werden. Sonst null.
     */
    private fun castSubtitles(): de.ayutv.data.net.DlnaRelay.HlsSubtitles? {
        val request = vod ?: return null
        val duration = (player?.duration?.takeIf { it > 0 } ?: 4 * 3_600_000L) / 1000
        fun label(language: String) =
            runCatching { java.util.Locale.forLanguageTag(language).getDisplayLanguage(java.util.Locale.GERMAN) }.getOrNull()?.ifBlank { null } ?: language
        // 1. Geladene Untertitel (auch übersetzt): Dateizeit → Filmzeit wie bei der Anzeige hier.
        if (externalCues.isNotEmpty()) {
            val language = externalLanguage ?: "de"
            val provider: () -> List<Triple<Long, Long, String>> = {
                val cues = externalCues
                val texts = externalTexts
                val elastic = elasticTiming
                val timing = subtitleTiming
                val delayMs = subtitleDelayMs
                fun video(ms: Long) = (elastic?.toVideo(ms) ?: timing.toVideo(ms)) + delayMs
                cues.mapIndexed { i, c -> Triple(video(c.start), video(c.end), runCatching { texts?.get(i) }.getOrNull() ?: c.text) }
            }
            return de.ayutv.data.net.DlnaRelay.HlsSubtitles(provider, language, label(language), duration)
        }
        // 2. Übersetzung der eingebetteten Spur: was schon übersetzt ist (beim Schauen, gespeichert, nachts vorbereitet).
        val target = liveTranslateTarget ?: return null
        val known = HashMap<Long, String>(aheadTranslations)
        runCatching { de.ayutv.data.repo.EmbeddedPrep(this, container).translations(request.key, target) }.getOrNull()?.forEach { (start, text) -> known.putIfAbsent(start, text) }
        if (known.isEmpty()) return null
        val starts = known.keys.sorted()
        val lines = starts.mapIndexed { i, start ->
            // Ende: bis zur nächsten Zeile, höchstens 6 s.
            val next = starts.getOrNull(i + 1) ?: (start + 6_000)
            Triple(start, minOf(next - 50, start + 6_000).coerceAtLeast(start + 500), known.getValue(start))
        }
        return de.ayutv.data.net.DlnaRelay.HlsSubtitles({ lines }, target, label(target), duration)
    }

    /** Kopplungsschlüssel der LG-Fernseher (webOS), je Adresse: Nach dem ersten „Zulassen“ fragt der LG nicht mehr. */
    private val lgKeys = object : de.ayutv.data.net.LgWebOs.Keys {
        private val prefs get() = securePrefs("lg_webos")
        // Kopplungsschlüssel verschlüsselt (Keystore), wie Passwörter; alte Klartext-Werte werden weiter gelesen.
        override fun get(host: String): String? = de.ayutv.data.security.Credentials.reveal(prefs.getString(host, null))
        override fun put(host: String, key: String) = prefs.edit().putString(host, de.ayutv.data.security.Credentials.protect(key)).apply()
    }

    /** Live (Umschalten): Mediaplayer des LG jedes Mal frisch starten, sonst hängt er oder läuft immer später. */
    private suspend fun playOnWebOs(
        renderer: de.ayutv.data.net.DlnaCast.Renderer, url: String, title: String, mime: String, fresh: Boolean = vod == null,
    ): String? =
        de.ayutv.data.net.LgWebOs.play(container.http, renderer.host, lgKeys, url, title, mime, fresh) {
            handler.post { message = "Am Fernseher „Zulassen“ wählen (nur beim ersten Mal) …" }
        }

    // ---------------------------------------------------------------- Bildschirm spiegeln (Smart View, Miracast)

    /**
     * Fernseher, auf den der Bildschirm gerade gespiegelt wird (Smart View, „Bildschirm teilen“, Miracast), sonst null.
     * Dann läuft das Video als eigene Anzeige direkt auf dem Fernseher (Android-Präsentation): in dessen Auflösung, 16:9,
     * ohne die Ränder des gespiegelten Handybildschirms. Das Handy zeigt die Bedienung.
     */
    var mirrorDisplay by mutableStateOf<android.view.Display?>(null); private set

    private val mirrorListener = object : android.hardware.display.DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = updateMirroring()
        override fun onDisplayRemoved(displayId: Int) = updateMirroring()
        override fun onDisplayChanged(displayId: Int) = Unit
    }

    /** Auswahl beim Spiegeln: beenden, Video wieder aufs Handy, anderer Fernseher oder weiter. */
    fun mirrorMenu(name: String) {
        android.app.AlertDialog.Builder(this)
            .setTitle("Gespiegelt auf $name")
            .setItems(arrayOf("⏹ Spiegeln beenden", "📺 Anderer Fernseher …", "Weiter auf $name")) { _, which ->
                when (which) {
                    0 -> stopMirroring()
                    1 -> toggleCast(choose = true)
                }
            }
            .show()
    }

    /**
     * Spiegeln beenden. Android erlaubt jeder App, die Verbindung zu einem drahtlosen Bildschirm zu trennen (Standard-
     * Ausgabe wählen). Klappt das nicht (manche Handys spiegeln anders), die Einstellung zum Spiegeln öffnen.
     */
    fun stopMirroring() {
        val router = runCatching { getSystemService(android.media.MediaRouter::class.java) }.getOrNull()
        runCatching {
            router?.let { r -> r.getDefaultRoute()?.let { r.selectRoute(android.media.MediaRouter.ROUTE_TYPE_LIVE_VIDEO, it) } }
        }
        message = "Spiegeln wird beendet …"
        handler.postDelayed({
            updateMirroring()
            if (mirrorDisplay != null) {
                // Noch verbunden: zur Einstellung, dort „Trennen“ wählen.
                openMirroring(stop = true)
            } else {
                message = "Spiegeln beendet – läuft wieder hier"
                handler.postDelayed({ if (message?.startsWith("Spiegeln beendet") == true) message = null }, 2_500)
            }
        }, 800)
    }

    /** Die Anzeige auf dem Fernseher ließ sich nicht öffnen: Video wieder auf dem Handy (bis sich die Anzeigen ändern). */
    fun presentationFailed() {
        mirrorDisplay = null
    }

    private fun watchMirroring() {
        if (!hasTouchscreen()) return
        runCatching { getSystemService(android.hardware.display.DisplayManager::class.java)?.registerDisplayListener(mirrorListener, handler) }
        updateMirroring()
    }

    private fun updateMirroring() {
        val display = runCatching {
            getSystemService(android.hardware.display.DisplayManager::class.java)
                ?.getDisplays(android.hardware.display.DisplayManager.DISPLAY_CATEGORY_PRESENTATION)?.firstOrNull()
        }.getOrNull()
        if (display?.displayId == mirrorDisplay?.displayId) return
        mirrorDisplay = display
        if (display != null) {
            // Spiegeln: das Handy spielt selbst. Lief noch eine Übertragung zum LG/DLNA, belegte sie die (einzige)
            // Verbindung beim Anbieter – dann bräche das Bild alle paar Sekunden ab. Also beenden.
            if (castTarget != null) stopCast() else freeConnection()
            message = "Läuft auf ${display.name} im Vollbild – das Handy ist jetzt die Fernbedienung"
            handler.postDelayed({ if (message?.startsWith("Läuft auf ${display.name}") == true) message = null }, 6_000)
        }
    }

    // ---------------------------------------------------------------- Konferenz (zweites, kleines Bild)

    /** Zweiter Sender als kleines Bild unten rechts (ohne Ton). ⏩ tauscht die Bilder. */
    var pipPlayer by mutableStateOf<de.ayutv.player.dna.engine.DnaEnginePlayer?>(null); private set
    @Volatile private var pipAgent: String? = null
    var pipChannel by mutableStateOf<ChannelEntity?>(null); private set
    /** Auswahl für das kleine Bild: laufende Spiele und der vorige Sender (Sender, Beschriftung). */
    var pipChoices by mutableStateOf<List<Pair<ChannelEntity, String>>?>(null); private set
    private var pipRetries = 0
    /** Multiview: zweiter Sender gleich groß neben dem Hauptbild statt klein unten rechts (gemerkt). */
    var pipSplit by mutableStateOf(false); private set

    fun togglePipSplit() {
        pipSplit = !pipSplit
        securePrefs(PIP_PREFS).edit().putBoolean(PIP_SPLIT, pipSplit).apply()
        closeOverlay()
    }

    fun openPipPicker() {
        lifecycleScope.launch {
            val now = System.currentTimeMillis()
            val games = runCatching { container.content.sportEvents(hours = 1) }.getOrDefault(emptyList())
                .filter { it.programme.start <= now && it.programme.stop > now && it.channel.key != playing?.key }
                .map { it.channel to "⚽ ${it.programme.sportHeadline()} · ${it.channel.name}" }
            val previous = previousChannel?.takeIf { p -> p.key != playing?.key && games.none { it.first.key == p.key } }
                ?.let { listOf(it to "↩ Voriger Sender: ${it.name}") }.orEmpty()
            val favorites = runCatching { container.content.zapList(null, favoritesOnly = true, merge = settings.mergeVariants) }.getOrDefault(emptyList())
                .filter { f -> f.key != playing?.key && games.none { it.first.key == f.key } && previous.none { it.first.key == f.key } }
                .take(12).map { it to "★ ${it.name}" }
            // Jeder Sender nur einmal: Überschneiden sich im TV-Guide zwei Spiele auf einem Sender, stürzte die Auswahl ab.
            pipChoices = (games + previous + favorites).distinctBy { it.first.key }
            overlayToken++
        }
    }

    fun closePipPicker() {
        pipChoices = null
        overlayToken++
    }

    fun startPip(channel: ChannelEntity) {
        pipChoices = null
        closeOverlay()
        val main = playing
        // Konto mit nur einer Verbindung: Zwei Sender desselben Anbieters gleichzeitig gehen nicht.
        if (main != null && main.playlistId == channel.playlistId && container.accountLimits.maxConnections(channel.playlistId) == 1) {
            showNotice("Dein Konto erlaubt nur 1 Verbindung: zwei Sender gleichzeitig gehen bei diesem Anbieter nicht.", 8_000)
            return
        }
        pipAgent = channel.userAgent ?: settings.userAgent
        val preview = pipPlayer ?: de.ayutv.player.dna.engine.DnaEnginePlayer.preview(container.http) { pipAgent }.also { created ->
            created.addListener(object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) {
                    Log.w(TAG, "Kleines Bild: ${error.errorCodeName}", error)
                    val reason = de.ayutv.player.dna.engine.LiveStart.reasonOf(error.message)
                    if (reason != de.ayutv.player.dna.engine.LiveStart.FULL && pipRetries++ < 3) {
                        handler.postDelayed({ pipPlayer?.let { it.prepare(); it.play() } }, 1_500)
                        return
                    }
                    val limit = Regex("HTTP (\\d+)").find(error.message.orEmpty())?.groupValues?.get(1)?.toIntOrNull()
                    closePip()
                    showNotice(if (limit != null && limit in 400..499) {
                        "Zweiter Sender abgelehnt (HTTP $limit) – vermutlich erlaubt das Konto nur eine Verbindung."
                    } else "Zweites Bild nicht möglich: ${reason ?: error.errorCodeName}", 8_000)
                }
                override fun onPlaybackStateChanged(state: Int) {
                    if (state == Player.STATE_READY) pipRetries = 0
                }
            })
        }
        pipRetries = 0
        pipSplit = securePrefs(PIP_PREFS).getBoolean(PIP_SPLIT, false)
        val url = adaptLiveUrl(channel.url)
        preview.setMediaItem(mediaItem(url, guessMime(url)))
        preview.repeatMode = Player.REPEAT_MODE_ONE
        preview.prepare()
        preview.play()
        pipPlayer = preview
        pipChannel = channel
        message = "Kleines Bild: ${channel.name} · ⏩ tauschen · ☰ schließen"
        handler.postDelayed({ if (message?.startsWith("Kleines Bild") == true) message = null }, 5_000)
    }

    /** Hauptbild und kleines Bild tauschen (der Ton folgt dem Hauptbild). */
    fun swapPip() {
        val small = pipChannel ?: return
        val main = playing ?: return
        playChannel(small)
        startPip(main)
    }

    fun closePip() {
        pipPlayer?.release()
        pipPlayer = null
        pipChannel = null
    }

    // ---------------------------------------------------------------- Gemeinsam

    private fun mediaItem(url: String, mime: String?): MediaItem =
        MediaItem.Builder().setUri(url).apply { if (mime != null) setMimeType(mime) }.build()

    private fun vodItem(request: VodRequest): MediaItem = mediaItem(request.url, guessMime(request.url))

    private fun guessMime(url: String): String? {
        val path = url.substringBefore('?').lowercase(Locale.ROOT)
        return when {
            path.endsWith(".m3u8") || path.endsWith(".m3u") -> MimeTypes.APPLICATION_M3U8
            path.endsWith(".mpd") -> MimeTypes.APPLICATION_MPD
            else -> null
        }
    }

    // ---------------------------------------------------------------- Touch (Handy, Tablet)

    /** Kurze Rückmeldung zu einer Wischgeste (Lautstärke, Helligkeit, Spulen), mittig im Bild. */
    var gestureInfo by mutableStateOf<String?>(null); private set
    private var gestureInfoJob: Job? = null
    /** Bildformat: ganz, füllen (Ränder abgeschnitten) oder gestreckt; gemerkt je Sender/Serie/Film. */
    var aspect by mutableStateOf(AspectMode.FIT); private set
    /** Läuft als kleines Fenster über anderen Apps (Bild-in-Bild). */
    var inPip by mutableStateOf(false); private set
    private var volumeLevel = -1f
    private var brightnessLevel = -1f

    private fun showGestureInfo(text: String) {
        gestureInfo = text
        gestureInfoJob?.cancel()
        gestureInfoJob = lifecycleScope.launch {
            delay(1_200)
            gestureInfo = null
        }
    }

    /** Rechts hoch/runter wischen: [delta] ist der Anteil der Bildschirmhöhe (hoch = positiv). */
    fun adjustVolume(delta: Float) {
        val audio = getSystemService(android.media.AudioManager::class.java) ?: return
        val max = audio.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        if (volumeLevel < 0) volumeLevel = audio.getStreamVolume(android.media.AudioManager.STREAM_MUSIC).toFloat() / max
        volumeLevel = (volumeLevel + delta).coerceIn(0f, 1f)
        audio.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, Math.round(volumeLevel * max), 0)
        showGestureInfo("🔊 ${Math.round(volumeLevel * 100)} %")
    }

    /** Links hoch/runter wischen: Helligkeit nur für den Player (nicht für das ganze Gerät). */
    fun adjustBrightness(delta: Float) {
        val attributes = window.attributes
        if (brightnessLevel < 0) brightnessLevel = attributes.screenBrightness.takeIf { it >= 0 } ?: 0.5f
        brightnessLevel = (brightnessLevel + delta).coerceIn(0.02f, 1f)
        attributes.screenBrightness = brightnessLevel
        window.attributes = attributes
        showGestureInfo("☀ ${Math.round(brightnessLevel * 100)} %")
    }

    /** Waagerecht wischen: [fraction] der Bildschirmbreite entspricht bis zu zwei Minuten. Erst beim Loslassen springen. */
    fun seekGesture(fraction: Float, done: Boolean) {
        val deltaMs = (fraction * SWIPE_SEEK_MS / 5_000).toLong() * 5_000
        if (!done) {
            showGestureInfo((if (deltaMs >= 0) "⏩ +" else "⏪ −") + clock(kotlin.math.abs(deltaMs)))
            return
        }
        if (deltaMs == 0L) return
        if (isLive) shiftLive(deltaMs) else seekBy(deltaMs)
    }

    /** Live: senkrecht in der Bildmitte wischen schaltet um (hoch = nächster Sender). */
    fun zapGesture(up: Boolean) {
        if (isLive) zap(if (up) +1 else -1)
    }

    /** Zwei Finger auseinander: Bild füllt den Bildschirm; zusammen: wieder ganz. */
    fun zoomGesture(fill: Boolean) {
        if ((aspect == AspectMode.ZOOM) == fill) return
        chooseAspect(if (fill) AspectMode.ZOOM else AspectMode.FIT)
        showGestureInfo(if (fill) "Bild füllt den Bildschirm" else "Ganzes Bild")
    }

    fun chooseAspect(mode: AspectMode) {
        aspect = mode
        memoryKey()?.let { key -> container.playerMemory.update(key) { it.copy(aspect = mode) } }
    }

    // ---------------------------------------------------------------- Merken, Ton-Modus, Schlaf-Timer

    /** Wofür Spuren und Bildformat gemerkt werden: Sender, Serie (alle Folgen gleich) oder Film. */
    private fun memoryKey(): String? = vod?.let { Episodes.seriesKeyOf(it.key) ?: it.key } ?: playing?.key

    /**
     * Gemerkte Ton- und Untertitelsprache schon vor dem Laden einstellen: Der Player wählt dann gleich die richtige Spur
     * und muss nach dem Start nicht umschalten. Umschalten mitten im Abspielen setzt alle Decoder zurück (Flush) – genau
     * danach fiel der MediaTek-Decoder im Xiaomi 11T bei 4K HDR aus. [applyMemory] greift nur noch, wenn es nicht passt.
     */
    private fun presetFromMemory(p: Player) {
        val choice = memoryKey()?.let { container.playerMemory.get(it) } ?: PlayerMemory.Choice()
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
            .setPreferredAudioLanguage(choice.audio ?: Locale.getDefault().language)
            .apply {
                if (vod == null) return@apply
                val text = choice.text
                clearOverridesOfType(C.TRACK_TYPE_TEXT)
                when {
                    choice.textOff -> setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    text != null -> setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).setPreferredTextLanguage(text)
                    else -> setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !settings.subtitlesAutoOn).setPreferredTextLanguage(settings.subtitleLanguage)
                }
            }
            .build()
        if (vod != null) textDisabled = choice.textOff || choice.text == null && !settings.subtitlesAutoOn
    }

    /** Beim ersten Mal, wenn die Spuren des Streams bekannt sind: zuletzt gewählten Ton und Untertitel einstellen. */
    private fun applyMemory(tracks: Tracks) {
        if (memoryApplied || tracks.isEmpty) return
        val key = memoryKey() ?: return
        memoryApplied = true
        val choice = container.playerMemory.get(key)
        val p = player ?: return
        choice.audio?.let { language ->
            val match = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
                .flatMap { g -> (0 until g.length).filter { g.isTrackSupported(it) }.map { g to it } }
                .firstOrNull { (g, i) -> Languages.normalize(g.getTrackFormat(i).language) == Languages.normalize(language) }
            if (match != null && !match.first.isTrackSelected(match.second)) {
                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                    .setOverrideForType(TrackSelectionOverride(match.first.mediaTrackGroup, match.second))
                    .build()
            }
        }
        val text = choice.text
        when {
            choice.textOff -> if (!textDisabled) {
                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).clearOverridesOfType(C.TRACK_TYPE_TEXT).build()
                textDisabled = true
            }
            // „Aus“ gilt bei Sendern für alle: auch für den, bei dem früher einmal eine Spur gewählt wurde.
            text != null && externalLanguage == null && (!isLive || settings.liveSubtitlesAuto) && hasTextTrack(text) -> selectTextLanguage(text)
        }
    }

    // ---------------------------------------------------------------- Chromecast (Handy)

    /** Nur auf Handy/Tablet: Ein Fernseher spielt nicht auf einem anderen Fernseher ab (auch wenn er einen Touchscreen meldet). */
    val castAvailable: Boolean by lazy { hasTouchscreen() && !de.ayutv.ui.apps.AppLauncher.isTv(this) }
    /** Name des Fernsehers, auf dem gerade gespielt wird. */
    var castingTo by mutableStateOf<String?>(null); private set
    /** Läuft gerade auf einem Fernseher mit DnA-TV (statt Chromecast). */
    private var castingToDnaTv = false

    /** Zuletzt benutzter Fernseher („dlna:<IP>|<Name>“ bzw. „dna:<Adresse>“): beim nächsten Mal ohne Auswahl. */
    private var lastTv: String?
        get() = securePrefs("cast").getString("last_tv", null)
        set(value) { securePrefs("cast").edit().putString("last_tv", value).apply() }

    private fun tvId(renderer: de.ayutv.data.net.DlnaCast.Renderer) = "dlna:${renderer.host}|${renderer.name}"

    /** Laufende Übertragung still beenden, um auf einen anderen Fernseher zu wechseln (ohne zurück aufs Handy). */
    private fun endCastQuietly() {
        // Der nächste Fernseher macht dort weiter, wo dieser gerade ist.
        castRemux?.position()?.takeIf { it > 1 }?.let { castStartPositionMs = (it * 1000).toLong() }
        castTarget?.let { old -> container.scope.launch { runCatching { de.ayutv.data.net.DlnaCast.stop(container.http, old) } } }
        castJob?.cancel()
        releaseCastRelay()
        castTarget = null
        castingTo = null
        castingToDnaTv = false
        dnaClient = null
        castStatus = null
        castRelayed = false
        clearRemoteState()
    }

    /** Fernbedienung: auf einen anderen Fernseher wechseln (Auswahl, auch wenn einer zuletzt benutzt wurde). */
    fun chooseOtherTv() = toggleCast(choose = true)

    /**
     * 📺 auf dem Handy: auf einen Fernseher übertragen – einen Fire TV (oder anderen Fernseher) mit DnA-TV im selben
     * WLAN, oder einen Chromecast / Google-TV (nur mit Google-Play-Diensten). Fire TV kann kein Chromecast.
     */
    fun toggleCast(choose: Boolean = false) {
        // Bildschirm wird gespiegelt: zuerst anbieten, das Spiegeln zu beenden (sonst gab es dafür keine Option).
        if (!choose && castingTo == null && castTarget == null) mirrorDisplay?.let { display ->
            mirrorMenu(display.name)
            return
        }
        // Läuft schon auf einem Fernseher: nicht einfach beenden, sondern fragen (hier weiterschauen, anderer Fernseher).
        // Die Übertragung läuft so lange weiter, bis man hier etwas wählt.
        if (!choose && castingTo != null) {
            val name = castingTo
            android.app.AlertDialog.Builder(this)
                .setTitle("Läuft auf $name")
                .setItems(arrayOf("📱 Hier auf dem Handy weiterschauen", "📺 Anderer Fernseher …", "Weiter auf $name")) { _, which ->
                    when (which) {
                        0 -> stopCastingHere()
                        1 -> toggleCast(choose = true)
                    }
                }
                .show()
            return
        }
        lifecycleScope.launch { searchAndChooseTv(choose) }
    }

    /** Übertragung beenden und wieder auf dem Handy abspielen (DLNA/webOS, DnA-TV oder Chromecast). */
    fun stopCastingHere() {
        if (castTarget != null) {
            stopCast()
            return
        }
        if (castingTo != null) {
            if (castingToDnaTv) {
                castJob?.cancel()
                castingTo = null
                castingToDnaTv = false
                castStatus = null
                dnaClient = null
                message = "Läuft wieder hier (auf dem Fernseher läuft es weiter)"
                resumeHere()
            } else {
                de.ayutv.player.cast.Cast.stop(this)
            }
        }
    }

    /** Fernseher im WLAN suchen und immer zur Auswahl zeigen (der zuletzt benutzte steht oben). */
    private suspend fun searchAndChooseTv(choose: Boolean) {
        kotlinx.coroutines.coroutineScope {
            message = "Suche Fernseher im WLAN …"
            val client = de.ayutv.data.remote.RemoteClient(applicationContext, container)
            var found = emptyList<de.ayutv.data.remote.RemoteClient.Tv>()
            // Gleichzeitig: Fernseher mit DnA-TV und Fernseher mit DLNA (LG webOS, Samsung, Sony …).
            val dlnaSearch = async { discoverDlna() }
            kotlinx.coroutines.withTimeoutOrNull(2_500) { client.discover().collect { found = it } }
            val dlnaFound = dlnaSearch.await()
            // Schon gekoppelter Fernseher, auch wenn ihn die Suche (Router blockt Ankündigungen) nicht findet.
            val paired = client.address?.takeIf { client.paired && found.none { tv -> tv.address == it } }
                ?.let { de.ayutv.data.remote.RemoteClient.Tv("Gekoppelter Fernseher", it) }
            val tvsFound = found + listOfNotNull(paired)
            val chromecast = de.ayutv.player.cast.Cast.available(this@PlayerActivity)
            message = null
            // Nichts gefunden: trotzdem die Auswahl zeigen – Spiegeln geht auch ohne gefundenes Gerät (Beamer).
            if (tvsFound.isEmpty() && dlnaFound.isEmpty() && !chromecast) {
                message = "Kein Fernseher im WLAN gefunden – Spiegeln geht trotzdem"
                handler.postDelayed({ if (message?.startsWith("Kein Fernseher") == true) message = null }, 6_000)
            }
            // Immer zur Auswahl (früher ging es ohne Frage auf den letzten Fernseher – blieb der schwarz, kam man nicht
            // an die anderen). Der zuletzt benutzte steht oben und ist markiert.
            val last = lastTv
            val tvs = tvsFound.sortedByDescending { "dna:${it.address}" == last }
            val dlna = dlnaFound.sortedByDescending { tvId(it) == last }
            fun mark(isLast: Boolean) = if (isLast) " · zuletzt" else ""
            // Einträge mit Aktion; der zuletzt benutzte Fernseher steht ganz oben (ein Tipp, und es läuft dort).
            fun entry(label: String, isLast: Boolean, action: () -> Unit) = Triple(label, isLast, action)
            val entries = (tvs.map { tv -> entry("📺 ${tv.name}${mark("dna:${tv.address}" == last)}", "dna:${tv.address}" == last) { sendToTv(client, tv) } } +
                dlna.map { r -> entry("📺 ${r.name} (volle Qualität)${mark(tvId(r) == last)}", tvId(r) == last) { castTo(r) } })
                .sortedByDescending { it.second } +
                listOfNotNull(if (chromecast) entry("Chromecast / Google TV", false) { chooseChromecast() } else null) +
                // Spiegeln (Smart View/Miracast): für Fernseher und Beamer ohne DLNA; das Video läuft dann im Vollbild.
                entry("🪞 Bildschirm spiegeln (Beamer, andere Fernseher) …", false) { openMirroring() }
            android.app.AlertDialog.Builder(this@PlayerActivity)
                .setTitle(if (choose) "Anderer Fernseher" else "Auf Fernseher abspielen")
                .setItems(entries.map { it.first }.toTypedArray()) { _, which ->
                    if (choose) endCastQuietly()
                    entries[which].third()
                }
                .setNegativeButton("Abbrechen", null)
                .show()
        }
    }

    /** Android-Einstellung zum Spiegeln öffnen (je nach Handy „Smart View“, „Bildschirm übertragen“, „Cast“). */
    private fun openMirroring(stop: Boolean = false) {
        val intents = listOf(
            Intent("android.settings.CAST_SETTINGS"),
            Intent("android.settings.WIFI_DISPLAY_SETTINGS"),
            Intent(android.provider.Settings.ACTION_SETTINGS),
        )
        val opened = intents.any { runCatching { startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess }
        message = when {
            stop && opened -> "Zum Beenden dort den Fernseher antippen und „Trennen“ wählen"
            stop -> "Spiegeln über die Schnelleinstellungen des Handys beenden (Smart View antippen)"
            opened -> "Fernseher oder Beamer wählen – das Video läuft dann dort im Vollbild"
            else -> "Spiegeln über die Schnelleinstellungen des Handys starten"
        }
        val shown = message
        handler.postDelayed({ if (message == shown) message = null }, 8_000)
    }

    private fun chooseChromecast() {
        de.ayutv.data.net.ProviderTls.castStopped?.let { return showNotice(it, 10_000) }
        de.ayutv.player.cast.Cast.choose(
            this,
            onConnected = { name -> startCasting(name) },
            onEnded = {
                castJob?.cancel()
                releaseCastRelay()
                castingTo = null
                castStatus = null
                message = "Chromecast beendet – läuft wieder hier"
                resumeHere()
            },
        )
    }

    /** An einen Fernseher mit DnA-TV übergeben; beim ersten Mal nach der PIN fragen (steht dort in den Einstellungen). */
    private fun sendToTv(client: de.ayutv.data.remote.RemoteClient, tv: de.ayutv.data.remote.RemoteClient.Tv) {
        val p = player ?: return
        val request = if (isLive) {
            playing?.let { de.ayutv.data.remote.RemotePlay(live = true, url = it.url, title = it.name, image = it.logo, userAgent = it.userAgent ?: settings.userAgent) }
        } else {
            vod?.let { de.ayutv.data.remote.RemotePlay(false, it.url, it.title, it.key, it.kind, it.subtitle, it.image, handOverMs(), settings.userAgent) }
        }
        if (request == null || request.url.startsWith("file:")) {
            showNotice("Aufnahmen und Downloads lassen sich nicht übertragen")
            return
        }
        fun send(pin: String?) {
            lifecycleScope.launch {
                var released = false
                runCatching {
                    val name = if (pin != null) client.pair(tv.address, pin) else client.check()
                    // Erst hier loslassen: Viele Konten erlauben nur eine Verbindung, der Fernseher braucht sie.
                    if (!request.live) castStartPositionMs = request.positionMs
                    p.stop()
                    released = true
                    client.play(request)
                    name
                }.onSuccess { name ->
                    castingTo = name
                    castingToDnaTv = true
                    dnaClient = client
                    lastTv = "dna:${tv.address}"
                    castStatus = "${request.title} läuft"
                    message = "📺 Läuft auf $name – das Handy kannst du jetzt sperren oder weglegen. (📺 nochmal: hier weiterschauen)"
                    handler.postDelayed({ if (message?.startsWith("📺 Läuft") == true) message = null }, 8_000)
                }.onFailure { e ->
                    if (released) restartStream()
                    if (e is de.ayutv.data.setup.LocalLink.WrongSecret || e is de.ayutv.data.setup.LocalLink.NotPaired) askPin(tv) { send(it) }
                    else showNotice("Fernseher: ${e.message ?: "nicht erreichbar"}", 8_000)
                }
            }
        }
        if (client.paired && client.address == tv.address) send(null) else askPin(tv) { send(it) }
    }

    private fun askPin(tv: de.ayutv.data.remote.RemoteClient.Tv, onPin: (String) -> Unit) {
        val input = android.widget.EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            imeOptions = imeOptions or android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            hint = "PIN"
        }
        android.app.AlertDialog.Builder(this)
            .setTitle(tv.name)
            .setMessage("PIN vom Fernseher eingeben: dort Einstellungen → Netz & Daten → Handy als Fernbedienung.")
            .setView(input)
            .setPositiveButton("Verbinden") { _, _ -> input.text.toString().trim().takeIf { it.isNotEmpty() }?.let(onPin) }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    /**
     * Chromecast: Er bekommt wie jeder Fernseher nur die Adresse des Handys (siehe [castTo]), auch keine Bilder von außen; sonst holte er
     * sie selbst, an Proxy und VPN vorbei.
     */
    private fun startCasting(name: String) {
        val p = player ?: return
        val media = if (isLive) {
            playing?.let { c ->
                val title = nowNext.firstOrNull()?.headline()?.ifEmpty { null }
                de.ayutv.player.cast.Cast.Media(c.url, c.name, title, live = true, positionMs = 0)
            }
        } else {
            vod?.let { de.ayutv.player.cast.Cast.Media(it.url, it.title, it.subtitle, live = false, positionMs = handOverMs()) }
        }
        if (media == null || media.url.startsWith("file:")) {
            showNotice("Aufnahmen und Downloads lassen sich nicht übertragen")
            return
        }
        val agent = playing?.takeIf { media.live }?.userAgent ?: settings.userAgent
        castJob?.cancel()
        castJob = lifecycleScope.launch {
            val relay = withContext(kotlinx.coroutines.Dispatchers.IO) { de.ayutv.player.cast.Cast.relay(this@PlayerActivity, container.http, media, agent) }
            if (relay == null) {
                showNotice("Handy ist nicht im selben WLAN wie $name")
                return@launch
            }
            // Erst hier aufhören: Viele Konten erlauben nur eine Verbindung, die braucht jetzt die Weiterleitung.
            if (!media.live) castStartPositionMs = media.positionMs
            p.stop()
            CastService.start(this@PlayerActivity, relay, null, "${media.title} auf $name")
            if (de.ayutv.player.cast.Cast.play(this@PlayerActivity, media, relay)) {
                castingTo = name
                showNotice("📺 Läuft auf $name (📺 nochmal: zurück aufs Handy)")
            } else {
                releaseCastRelay()
                showNotice("$name nimmt den Stream nicht an")
                resumeHere()
            }
        }
    }

    /** Laufende Sendung aufnehmen (ohne Programmdaten: die nächste Stunde); nochmal = Aufnahme beenden. */
    fun recordCurrent() {
        val channel = playing ?: return
        val now = System.currentTimeMillis()
        val programme = nowNext.firstOrNull { it.start <= now && it.stop > now }
        val start = programme?.start ?: (now / 60_000 * 60_000)
        val stop = programme?.stop ?: (start + 60 * 60_000)
        val title = programme?.headline()?.ifEmpty { null } ?: channel.name
        lifecycleScope.launch {
            // Läuft von diesem Sender schon eine: beenden. Ohne Programmdaten (Beginn = jetzt) käme sonst eine zweite dazu.
            container.recordings.runningOn(channel.key)?.takeIf { it.bytes > 0 }?.let {
                container.recordings.end(it)
                showNotice(de.ayutv.data.record.Recordings.Toggled.ENDED.text)
                return@launch
            }
            val done = container.recordings.toggleRecording(
                channel.key, channel.name, title, channel.url, channel.userAgent ?: settings.userAgent, start, stop, programme?.icon ?: channel.logo,
            )
            val added = done == de.ayutv.data.record.Recordings.Toggled.ADDED
            val warning = if (added) de.ayutv.data.AccountLimits.recordingWarning(container.accountLimits.maxConnections(channel.playlistId)) else null
            showNotice(
                (if (added) "⏺ Wird aufgenommen bis ${java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(stop))}: $title" else done.text) +
                    warning?.let { "\n$it" }.orEmpty(),
                if (warning != null) 10_000 else 5_000,
            )
        }
    }

    /** Erster Sender dieses Players. */
    private var initialChannelKey: String? = null

    /** Erster Stream dieses Players (Film oder Sender): nur für ihn gilt eine beim Start ausdrücklich gewählte Engine. */
    private val initialStreamKey: String? get() = vod?.key ?: initialChannelKey

    /** Startposition eines Films wie beim normalen Start (vom Handy übergeben, von vorn, sonst „Weiter schauen“). */
    private suspend fun vodResumeMs(request: VodRequest): Long {
        val handedOver = intent.getLongExtra(EXTRA_START_AT, 0L)
        return when {
            handedOver > 0 -> handedOver
            intent.getBooleanExtra(EXTRA_FROM_START, false) -> 0L
            else -> container.content.resumePosition(request.key)
        }
    }

    /** Sender, bei dem zuletzt der Video-Decoder abbrach (für den Decoder-Test, auch nach dem Wechsel auf eine andere Fassung). */
    var decoderFailedChannel by mutableStateOf<ChannelEntity?>(null); private set

    /**
     * Decoder-Test: Player anhalten (viele Konten erlauben nur eine Verbindung), einige Sekunden des Senders
     * laden und ohne Media3 direkt mit dem Android-Decoder in mehreren Varianten dekodieren ([DecoderProbe]). Ergebnis
     * auf dem Schirm und im Fehlerbericht; danach läuft der Sender weiter.
     */
    fun runDecoderTest() {
        val channel = decoderFailedChannel ?: playing ?: return
        closeOverlay()
        if (de.ayutv.player.dna.engine.DnaEngineCore.let { it.hardwareBlocked() || it.decoderHangs }) {
            return showNotice("Kein Decoder-Test: Der Bild-Decoder hängt gerade. Bitte erst das Gerät neu starten.", 15_000)
        }
        // Angehalten statt nur gestoppt: Die Störungserkennung (Watchdog) verbindet sonst während des Tests neu – das
        // bräuchte eine zweite Verbindung, die viele Konten nicht haben.
        player?.playWhenReady = false
        player?.stop()
        streamGeneration++
        message = "Decoder-Test für ${channel.name} …"
        lifecycleScope.launch {
            val client = container.http.newBuilder()
                .apply { if (!settings.proxyStreams) proxy(java.net.Proxy.NO_PROXY) }
                .readTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                .build()
            val report = DecoderProbe.run(client, adaptLiveUrl(channel.url), channel.userAgent ?: settings.userAgent, cacheDir) { text ->
                runOnUiThread { message = text }
            }
            statusHistory += "Decoder-Test ${channel.name}:\n$report"
            Log.i(TAG, "Decoder-Test ${channel.name}: $report")
            showNotice("Decoder-Test ${channel.name}\n$report", 45_000)
            restartStream()
        }
    }

    var loudnessLevel by mutableStateOf(false); private set

    /** Lautstärke angleichen an/aus (gilt für alle Sender und Filme). */
    fun toggleLoudness() {
        val on = !enhance.leveling
        enhance.leveling = on
        loudnessLevel = on
        container.scope.launch { container.settings.update { it.copy(loudnessLevel = on) } }
    }

    /** „Fest 50 Hz“: Der Fernseher bleibt immer bei 50 Hz, die Bildrate von Sender oder Film spielt keine Rolle. */
    private val afrFixed: Boolean get() = settings.matchFrameRate && settings.frameRateFixed50 && !settings.frameRateFilmsOnly

    /**
     * Bildwiederholrate richtet sich nach dem laufenden Sender/Film (schonend, siehe FrameRatePolicy). Bei „nur Filme“ nicht im Live-TV
     * (Beamer: kein Schwarzbild beim Umschalten).
     */
    private val afrActive: Boolean get() = settings.matchFrameRate && !afrFixed && !(isLive && settings.frameRateFilmsOnly)

    /**
     * Deutscher Sender (25/50 Bilder/s), aber der Fernseher läuft mit 60 Hz: warum (sonst leer). Für die Stream-Info und den
     * Kurzbericht (29.11.: 29 min DAZN auf 59,9 Hz, ohne Grund).
     */
    fun frameRateReason(): String {
        if (!::settings.isInitialized) return ""
        val hz = stats.displayHz.takeIf { it > 0f } ?: frameRateMatcher.currentRefreshRate()
        val fps = stats.frameRate
        val pal = fps in 24.5f..25.5f || fps in 49.5f..50.5f
        return when {
            !pal || hz !in 59f..61f -> ""
            afrFixed -> "fest 50 Hz: ${frameRateMatcher.lastEvent.ifEmpty { "nicht versucht" }}"
            // „Nur Filme und Serien“ ist nicht „aus“.
            settings.matchFrameRate && isLive && settings.frameRateFilmsOnly -> "nur für Filme und Serien an"
            !afrActive -> "in den Einstellungen aus"
            else -> frameRateMatcher.lastEvent.ifEmpty { "nicht versucht" }
        }
    }

    /** Ton-Bild-Abgleich für das Gerät in ms (positiv: Ton später), aus den Einstellungen – gilt für alle Sender. */
    var avSyncMs by mutableStateOf(0); private set

    /** Zusätzlicher Abgleich nur für diesen Sender bzw. Film/Serie (gemerkt, beim nächsten Mal automatisch). */
    var sourceAvSyncMs by mutableStateOf(0); private set

    /** Was gerade wirkt: Gerät + dieser Sender. */
    val effectiveAvSyncMs: Int get() = (avSyncMs + sourceAvSyncMs).coerceIn(de.ayutv.data.AV_SYNC_MIN_MS, de.ayutv.data.AV_SYNC_MAX_MS)

    /** Im Player: Abgleich für diesen Sender/Film verschieben (wird gemerkt). */
    fun shiftAvSync(deltaMs: Int) = setSourceAvSync(sourceAvSyncMs + deltaMs)

    fun setSourceAvSync(ms: Int) {
        val value = ms.coerceIn(de.ayutv.data.AV_SYNC_MIN_MS - avSyncMs, de.ayutv.data.AV_SYNC_MAX_MS - avSyncMs)
        sourceAvSyncMs = value
        memoryKey()?.let { container.playerMemory.setAvSync(it, value) }
        applyAvSync()
    }

    /** Abgleich für das ganze Gerät (Einstellungen). */
    fun setAvSync(ms: Int) {
        val value = ms.coerceIn(de.ayutv.data.AV_SYNC_MIN_MS, de.ayutv.data.AV_SYNC_MAX_MS)
        avSyncMs = value
        applyAvSync()
        container.scope.launch { container.settings.update { it.copy(avSyncMs = value) } }
    }

    /** Beim Start jedes Senders/Films: gemerkten Abgleich dieses Senders laden und zusammen mit dem des Geräts anwenden. */
    private fun loadSourceAvSync() {
        sourceAvSyncMs = memoryKey()?.let { container.playerMemory.avSync(it) } ?: 0
        applyAvSync()
        if (effectiveAvSyncMs != 0) de.ayutv.player.dna.engine.DnaLog.i(TAG, "Ton-Bild-Abgleich: ${de.ayutv.data.avSyncLabel(effectiveAvSyncMs)} (Gerät ${avSyncMs} ms, dieser Sender ${sourceAvSyncMs} ms)")
    }

    private fun applyAvSync() {
        de.ayutv.player.dna.engine.DnaEngineCore.avSyncUs = effectiveAvSyncMs * 1000L
    }

    /**
     * Einmal mit 0.61.38: von Hand eingestellten Ton-Bild-Abgleich (Gerät und je Sender) zurücksetzen. Er glich fast
     * immer aus, dass der gedrosselte Bild-Decoder das Bild bis ~180 ms hinter den Ton fallen ließ (Kurzbericht 22.11.,
     * 25-Bilder-Sender). Das hält die Engine jetzt selbst pünktlich; mit dem alten Wert lägen die Lippen nun daneben.
     * Am Fernseher-Lautsprecher gleicht der Fernseher seine Bildverarbeitung selbst aus – dort ist 0 richtig.
     */
    private suspend fun resetManualAvSyncOnce() {
        val migrations = securePrefs("migrations")
        if (migrations.getBoolean(AV_SYNC_AUTO_KEY, false)) return
        val sources = container.playerMemory.avSyncCount
        if (settings.avSyncMs != 0 || sources > 0) {
            de.ayutv.player.dna.engine.DnaLog.i(TAG, "Ton-Bild-Abgleich auf automatisch zurückgesetzt (war: Gerät ${settings.avSyncMs} ms, eigener bei $sources Sendern/Filmen)")
            container.playerMemory.clearAvSync()
            settings = settings.copy(avSyncMs = 0)
            container.settings.update { it.copy(avSyncMs = 0) }
        }
        migrations.edit().putBoolean(AV_SYNC_AUTO_KEY, true).apply()
    }

    fun chooseAudioMode(mode: AudioMode) {
        audioMode = mode
        enhance.mode = mode
        container.scope.launch { container.settings.update { it.copy(audioMode = mode) } }
    }

    // ---------------------------------------------------------------- Fernseher aus / niemand schaut mehr

    /**
     * Ein Stick weiß nicht, dass der Fernseher aus ist: Der Sender lief weiter, über Nacht 13 Stunden lang (Kurzbericht
     * Fire TV 15.11.: 799 min, 2348 Hänger – die Tonausgabe nahm ohne Fernseher nichts mehr ab), belegte die einzige
     * Verbindung beim Anbieter und verfälschte die Statistik. Zwei Wege, das zu merken:
     * - das Gerät meldet „HDMI getrennt“ bzw. „Bildschirm aus“ (viele Fernseher trennen HDMI beim Ausschalten):
     *   Live anhalten, beim Einschalten oder ersten Tastendruck weiter;
     * - sonst: nach [IDLE_ASK_MS] Live ohne einen Tastendruck nachfragen, ohne Antwort nach [IDLE_GRACE_S] beenden.
     */
    private var stoppedForTvOff = false
    private var hdmiPlugged: Boolean? = null
    private var tvOffJob: Job? = null
    private var idleJob: Job? = null
    private var presenceReceiver: android.content.BroadcastReceiver? = null
    private var lastKeyAt = SystemClock.elapsedRealtime()
    private var idlePrompt = false
    private var idleSwallowKey = 0

    private fun presenceNote(text: String) {
        statusHistory += "${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.GERMANY).format(java.util.Date())} $text"
    }

    private fun watchPresence() {
        if (isPhoneDevice) return
        lastKeyAt = SystemClock.elapsedRealtime()
        if (presenceReceiver == null) {
            val receiver = object : android.content.BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    when (intent.action) {
                        android.media.AudioManager.ACTION_HDMI_AUDIO_PLUG -> {
                            val channels = intent.getIntExtra(android.media.AudioManager.EXTRA_MAX_CHANNEL_COUNT, -1)
                            onHdmiPlug(
                                intent.getIntExtra(android.media.AudioManager.EXTRA_AUDIO_PLUG_STATE, 1) != 0,
                                if (channels > 0) " (Ton bis $channels Kanäle)" else "",
                            )
                        }
                        Intent.ACTION_SCREEN_OFF -> tvOff("Bildschirm aus")
                        Intent.ACTION_SCREEN_ON -> tvOn("Bildschirm an")
                    }
                }
            }
            val filter = android.content.IntentFilter().apply {
                addAction(android.media.AudioManager.ACTION_HDMI_AUDIO_PLUG)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            }
            // Erster Aufruf kommt sofort mit dem jetzigen Stand (gemerkte Meldung): nur als Ausgangswert, ohne Folgen.
            hdmiPlugged = null
            watchDisplay()
            runCatching {
                androidx.core.content.ContextCompat.registerReceiver(this, receiver, filter, androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
                presenceReceiver = receiver
            }
        }
        idleJob?.cancel()
        idleJob = lifecycleScope.launch {
            while (true) {
                delay(60_000)
                val watching = isLive && !castingRemote && !stoppedForTvOff && !inPip && player?.playWhenReady == true
                if (!watching || SystemClock.elapsedRealtime() - lastKeyAt < IDLE_ASK_MS) continue
                idlePrompt = true
                var left = IDLE_GRACE_S
                while (idlePrompt && left > 0) {
                    message = "Schaust du noch? Eine Taste drücken – sonst endet die Wiedergabe in ${left / 60}:${"%02d".format(left % 60)}"
                    delay(1_000)
                    left--
                }
                if (!idlePrompt) continue
                idlePrompt = false
                message = null
                presenceNote("${IDLE_ASK_MS / 3_600_000} h ohne Tastendruck, keine Antwort – Wiedergabe beendet")
                player?.pause()
                finish()
                return@launch
            }
        }
    }

    private fun unwatchPresence() {
        idleJob?.cancel()
        idleJob = null
        tvOffJob?.cancel()
        tvOffJob = null
        if (idlePrompt) {
            idlePrompt = false
            message = null
        }
        presenceReceiver?.let { runCatching { unregisterReceiver(it) } }
        presenceReceiver = null
        displayWatch?.let { l -> runCatching { getSystemService(android.hardware.display.DisplayManager::class.java)?.unregisterDisplayListener(l) } }
        displayWatch = null
        // Im Hintergrund hält onStop ohnehin an; onStart setzt neu an.
        stoppedForTvOff = false
    }

    /** Jeder Tastendruck: jemand ist da. true = Taste verbraucht (sie hat nur die Nachfrage beantwortet bzw. geweckt). */
    private fun notePresence(event: KeyEvent): Boolean {
        lastKeyAt = SystemClock.elapsedRealtime()
        val code = event.keyCode
        if (event.action == KeyEvent.ACTION_DOWN && (idlePrompt || stoppedForTvOff)) {
            idleSwallowKey = code
            if (idlePrompt) {
                idlePrompt = false
                message = null
            }
            tvOn("Tastendruck")
        }
        if (idleSwallowKey != 0 && idleSwallowKey == code) {
            if (event.action == KeyEvent.ACTION_UP) idleSwallowKey = 0
            return true
        }
        return false
    }

    private fun onHdmiPlug(plugged: Boolean, detail: String = "") {
        val before = hdmiPlugged
        hdmiPlugged = plugged
        // Ausgangswert „verbunden“ auch an die Bildraten-Regeln: Kam das „wieder da“ nach einer Trennung nicht mehr an
        // (Player war schon zu), gilt die Trennung damit als beendet.
        if (before == null && plugged) FrameRateMatcher.onHdmi(plugged = true, switching = false)
        // Ins Engine-Protokoll: jede beobachtete Änderung (nicht der Ausgangswert). Kurzbericht 12.12.: Bild und Ton standen
        // gleichzeitig (Decoder 1 s ohne Bild, Tonausgabe nahm nichts mehr an), der Fernseher zeigte nur Lila – ob HDMI
        // dabei neu verhandelt hatte, stand nirgends.
        if (before != null && before != plugged) {
            val during = if (displaySwitching()) " – während eines Moduswechsels" else ""
            de.ayutv.player.dna.engine.DnaLog.w(TAG, if (plugged) "HDMI: Fernseher wieder verbunden$detail$during"
                else "HDMI: getrennt (Fernseher aus, Eingang gewechselt oder HDMI verhandelt neu)$during")
            // Schutz des Fernsehers: War er kurz nach einem Wechsel der Bildwiederholrate lange weg (Absturz, Neustart),
            // geht die Anpassung dauerhaft aus (Einstellung „Aus“, wieder an nur von Hand). Nach jeder Unterbrechung Ruhe.
            FrameRateMatcher.onHdmi(plugged, frameRateMatcher.switching)?.let {
                subtitleStatus = FrameRateMatcher.PROTECT_HINT
                if (::settings.isInitialized) settings = settings.copy(matchFrameRate = false)
            }
        }
        if (plugged) {
            tvOffJob?.cancel()
            tvOffJob = null
            // Vielleicht ein anderer Fernseher: dessen Modi im Hintergrund neu holen (nicht beim nächsten Sender im Hauptthread).
            if (before == false) {
                FrameRateMatcher.forgetModes()
                FrameRateMatcher.prefetchModes(this)
            }
            if (before == false) tvOn("HDMI wieder da")
            return
        }
        // Nur ein beobachteter Wechsel zählt (nie der Ausgangswert), und nur ohne andere Tonausgabe: Ein Fernseher mit
        // eingebautem Fire TV meldet so auch eine abgezogene Soundbar, und mit Kopfhörern läuft der Ton ohnehin woanders.
        if (before != true || hasOtherAudioOutput()) return
        tvOffJob?.cancel()
        tvOffJob = lifecycleScope.launch {
            // Ein Wechsel der Bildwiederholrate lässt HDMI kurz neu verbinden: abwarten und erneut prüfen.
            delay(TV_OFF_GRACE_MS)
            while (displaySwitching()) delay(1_000)
            if (hdmiPlugged == false) tvOff("HDMI getrennt")
        }
    }

    /**
     * Jede Änderung der Anzeige (Auflösung, Bildwiederholrate, an/aus) ins Engine-Protokoll – auch die, die nicht von der
     * App kommen (Fernseher, HDMI, System). Die eigenen Wechsel der Bildwiederholrate protokolliert [FrameRateMatcher].
     */
    private var displayWatch: android.hardware.display.DisplayManager.DisplayListener? = null
    private var displaySeen = ""

    @Suppress("DEPRECATION")
    private fun displayLine(): String? {
        val d = runCatching { windowManager.defaultDisplay }.getOrNull() ?: return null
        return runCatching {
            val m = d.mode
            val state = when (d.state) {
                android.view.Display.STATE_ON -> "an"
                android.view.Display.STATE_OFF -> "aus"
                android.view.Display.STATE_DOZE, android.view.Display.STATE_DOZE_SUSPEND -> "Ruhezustand"
                else -> "Zustand ${d.state}"
            }
            "${m.physicalWidth}×${m.physicalHeight} ${"%.2f".format(java.util.Locale.GERMANY, m.refreshRate)} Hz, $state"
        }.getOrNull()
    }

    private fun watchDisplay() {
        if (displayWatch != null) return
        val manager = getSystemService(android.hardware.display.DisplayManager::class.java) ?: return
        @Suppress("DEPRECATION")
        val id = runCatching { windowManager.defaultDisplay.displayId }.getOrDefault(android.view.Display.DEFAULT_DISPLAY)
        displaySeen = displayLine().orEmpty()
        val listener = object : android.hardware.display.DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                if (displayId != id) return
                val line = displayLine() ?: return
                if (line == displaySeen) return
                de.ayutv.player.dna.engine.DnaLog.i(TAG, "Anzeige meldet: ${displaySeen.ifEmpty { "?" }} → $line" +
                    if (frameRateMatcher.switching) " (Wechsel der App)" else " (nicht von der App)")
                displaySeen = line
                // Stream-Info und Bericht: Stellten die Menüs um, stand hier weiter die Rate vom Öffnen des Senders.
                frameRateMatcher.currentRefreshRate().takeIf { it > 0f }?.let { stats = stats.copy(displayHz = it) }
            }
        }
        runCatching {
            manager.registerDisplayListener(listener, handler)
            displayWatch = listener
        }
    }

    private fun hasOtherAudioOutput(): Boolean {
        // Im Zweifel (Abfrage scheitert): andere Ausgabe annehmen, also nicht anhalten.
        val audio = getSystemService(android.media.AudioManager::class.java) ?: return true
        return runCatching {
            audio.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS).any {
                it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER || it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    it.type == android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES || it.type == android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET
            }
        }.getOrDefault(true)
    }

    private fun tvOff(reason: String) {
        if (stoppedForTvOff || castingRemote || inPip) return
        val p = player ?: return
        stoppedForTvOff = true
        // Geplante neue Versuche verfallen: Sonst lief der Sender kurz darauf wieder, obwohl niemand zusieht.
        streamGeneration++
        presenceNote("Fernseher aus ($reason) – Wiedergabe angehalten")
        if (isLive) {
            closeOpening()
            recordWatch()
            p.stop()
        } else p.pause()
    }

    private fun tvOn(reason: String) {
        if (!stoppedForTvOff) return
        stoppedForTvOff = false
        tvOffJob?.cancel()
        tvOffJob = null
        presenceNote("Fernseher wieder an ($reason)")
        val p = player ?: return
        // Filme bleiben angehalten (nichts verpassen); Live läuft wieder.
        if (!isLive) {
            // Brach er währenddessen ab, wieder laden – sonst täte „Weiter“ nichts.
            if (p.playbackState == Player.STATE_IDLE && !fatalError) restartStream(keepPaused = true)
            return
        }
        watchStartedAt = SystemClock.elapsedRealtime()
        watchErrorsAtStart = playerErrors
        resetWatchStats()
        streamGeneration++
        restartStream()
    }

    /**
     * Schlaf-Timer: nach [minutes] anhalten und den Player schließen. 0 = aus, [SLEEP_END] = am Ende der
     * laufenden Sendung bzw. des Films.
     */
    fun setSleepTimer(minutes: Int) {
        sleepJob?.cancel()
        sleepJob = null
        val now = System.currentTimeMillis()
        sleepAt = when {
            minutes == 0 -> 0L
            minutes == SLEEP_END && isLive -> nowNext.firstOrNull()?.stop?.takeIf { it > now } ?: 0L
            minutes == SLEEP_END -> player?.let { p -> (p.duration - p.currentPosition).takeIf { p.duration > 0 && it > 0 }?.let { now + it } } ?: 0L
            else -> now + minutes * 60_000L
        }
        if (sleepAt == 0L) {
            if (minutes != 0) showNotice("Ende unbekannt – bitte eine feste Zeit wählen")
            return
        }
        showNotice("Schlaf-Timer: Ende um ${java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(sleepAt))}")
        sleepJob = lifecycleScope.launch {
            var warned = false
            while (true) {
                val left = sleepAt - System.currentTimeMillis()
                if (left <= 0) break
                if (!warned && left <= 60_000) {
                    warned = true
                    showNotice("Schlaf-Timer: noch 1 Minute (☰ → Schlaf-Timer zum Verlängern)", 15_000)
                }
                delay(minOf(left, 5_000))
            }
            sleepAt = 0L
            player?.pause()
            finish()
        }
    }

    /** Home-Taste während der Wiedergabe: als kleines Fenster weiterlaufen (Handy, Tablet). */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        enterPipIfPossible()
    }

    private fun enterPipIfPossible() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || !hasTouchscreen() || isFinishing) return
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) return
        val p = player ?: return
        if (!p.playWhenReady) return
        val size = p.videoSize
        val ratio = if (size.width > 0 && size.height > 0) {
            val r = size.width.toFloat() * size.pixelWidthHeightRatio / size.height
            android.util.Rational((r.coerceIn(0.42f, 2.38f) * 1000).toInt(), 1000)
        } else {
            android.util.Rational(16, 9)
        }
        closeOverlay()
        runCatching { enterPictureInPictureMode(android.app.PictureInPictureParams.Builder().setAspectRatio(ratio).build()) }
            .onFailure { Log.w(TAG, "Bild-in-Bild nicht möglich", it) }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: android.content.res.Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPip = isInPictureInPictureMode
        if (isInPictureInPictureMode) closeOverlay()
    }

    /** Mobile Daten (oder anderes Netz mit Volumen): Hinweis und auf Wunsch sparsamere Fassung. */
    private fun onMeteredNetwork(): Boolean {
        val connectivity = getSystemService(android.net.ConnectivityManager::class.java) ?: return false
        return runCatching { connectivity.isActiveNetworkMetered }.getOrDefault(false) && hasTouchscreen()
    }

    private var meteredHintShown = false

    private fun checkMobileData() {
        if (!onMeteredNetwork()) return
        if (!meteredHintShown) {
            meteredHintShown = true
            subtitleStatus = if (settings.dataSaver) "Mobile Daten: Datensparmodus an (kleinere Fassung, höchstens 720p)"
                else "Mobile Daten: HD braucht etwa 2–3 GB pro Stunde"
        }
    }

    /** Datensparmodus: auf die SD-Fassung eines Senders wechseln, wenn es eine gibt. */
    private fun preferSmallVariant(channel: ChannelEntity) {
        if (!settings.dataSaver || !settings.mergeVariants || switchingVariant || !onMeteredNetwork()) return
        lifecycleScope.launch {
            val small = container.content.variantsOf(channel).firstOrNull { de.ayutv.data.parse.ChannelVariants.rank(it.name) == 4 }
            if (small == null || playing?.key != channel.key) return@launch
            switchingVariant = true
            try { playChannel(small) } finally { switchingVariant = false }
            chosenChannel = small
        }
    }

    /** Knopf auf dem Bildschirm: wirkt wie dieselbe Taste der Fernbedienung. */
    fun pressKey(code: Int) {
        if (player == null) return
        overlayToken++
        if (isLive) handleLiveKey(code, 0) else handleVodKey(code, 0)
    }

    /** Tippen ins Bild blendet die Leiste ein oder aus. */
    fun onScreenTap() {
        if (overlay == Overlay.NONE) showOverlay(if (isLive) Overlay.INFO else Overlay.CONTROLS) else closeOverlay()
    }

    /** Tippen auf den Fortschrittsbalken: dorthin springen. */
    fun seekToFraction(fraction: Float) {
        val p = player ?: return
        val duration = p.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: return
        val base = if (pendingSeekMs != C.TIME_UNSET) pendingSeekMs else p.currentPosition
        seekBy((duration * fraction.coerceIn(0f, 1f)).toLong() - base)
    }

    /**
     * Die Zeit von [shown] ist abgelaufen. Kam in genau diesem Augenblick eine Taste, bleibt stehen, was sie geöffnet hat: Der Zeitgeber
     * wird erst mit dem nächsten Bild neu gestellt, und bis dahin schloss er das eben geöffnete Menü wieder (Kontrolllauf 25.12.: OK
     * hielt danach den Film an, und das zweite Zurück verließ den Player).
     */
    fun hideOverlay(shown: Overlay, token: Int) {
        if (overlay == shown && overlayToken == token) closeOverlay()
    }

    fun showOverlay(target: Overlay) {
        overlay = target
        overlayToken++
    }

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            buffering = state == Player.STATE_BUFFERING || state == Player.STATE_IDLE
            if (state == Player.STATE_READY || state == Player.STATE_IDLE || state == Player.STATE_ENDED) seekWaiting = false
            if (state == Player.STATE_READY) {
                retries = 0
                slowRetries = 0
                if (timeshifted && player?.isPlaying == true) timeshiftErrors = 0
                if (message != notice) message = null
                everReady = true
                opening?.ready(SystemClock.elapsedRealtime())
                fatalError = false
                encryptOffer = null
                proxyOffer = null
                if (isLive && !timeshifted) playing?.let { channel ->
                    failedChannels.works(channel.key, SystemClock.elapsedRealtime()).forEach { de.ayutv.data.parse.ChannelQuality.recordFailure(it) }
                }
                if (!isLive) maybeAutoSubtitles()
            }
            if (state == Player.STATE_ENDED && !isLive && shadowing) {
                // Mitlesen beim Übertragen ist durch: nicht die nächste Folge hier starten, der Fernseher läuft weiter.
                endShadow()
            } else if (state == Player.STATE_ENDED && !isLive && UhdSelfTest.isTest(vod?.key)) {
                // 4K-Test: Ergebnis zeigen und merken, dann zurück.
                val d = dna
                val (_, text) = UhdSelfTest.result(stats.height, d?.videoDecoderName.orEmpty(), d?.renderedFrames ?: 0, d?.droppedFrames ?: 0)
                UhdSelfTest.save(this@PlayerActivity, text)
                statusHistory += "4K-Test: $text"
                message = text
                handler.postDelayed({ if (!isFinishing) finish() }, 8_000)
            } else if (state == Player.STATE_ENDED && !isLive) {
                if (vod?.kind != HistoryKind.EPISODE || !episodes.onEnded()) finish()
            }
            // Live-Streams enden nie wirklich: Schließt der Server die Verbindung „sauber“, hält der
            // Player das für das Ende und bliebe stehen. Sofort und ohne Meldung neu verbinden.
            if (state == Player.STATE_ENDED && isLive) {
                // Zwischenspeicher zu Ende (z. B. Speicher voll): live weiter.
                if (timeshifted) handler.post { goLive() } else onLiveStreamEnded()
            }
            if (state == Player.STATE_BUFFERING && everReady) onRebuffer()
        }

        override fun onRenderedFirstFrame() {
            watchPictureSeen = true
            closeOpening()
            if (zapStartedAt > 0) {
                stats = stats.copy(startupMs = SystemClock.elapsedRealtime() - zapStartedAt)
                zapStartedAt = 0
            }
        }

        override fun onCues(cueGroup: CueGroup) = onCuesChanged(cueGroup)

        override fun onTracksChanged(tracks: Tracks) {
            this@PlayerActivity.tracks = tracks
            applyMemory(tracks)
            checkAudioSupport(tracks)
            updateFormats()
            if (externalLanguage != null) selectSyncReference()
            // Spuren und Länge des Films stehen fest: Untertitel schon jetzt holen, nicht erst, wenn der Puffer voll ist
            // (bei 4K einige Sekunden später). Ob eine eingebettete Spur in der Sprache da ist, ist jetzt schon bekannt.
            if (!isLive && !tracks.isEmpty && (player?.duration ?: C.TIME_UNSET) != C.TIME_UNSET) maybeAutoSubtitles()
            if (isLive && !tracks.isEmpty) maybeAutoLiveSubtitles()
        }

        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
            // Nach einem Sprung zeigt der Taktgeber eine schon laufende Zeile: deren Beginn ist unbekannt.
            if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                // Bis der Player wieder bereit ist, ist Laden die Folge des Spulens, kein Ruckler (siehe Wiedergabe-Protokoll).
                seekWaiting = true
                ignoreReferenceUntil = SystemClock.elapsedRealtime() + 1_500
                referenceShowing = false
                // Großer Sprung mit geladenen Untertiteln: dort einmal still am Ton nachprüfen.
                if (vod != null && externalLanguage != null && abs(newPosition.positionMs - oldPosition.positionMs) >= SEEK_RECHECK_JUMP_MS) {
                    seekRecheckFrom = newPosition.positionMs
                    speechStable = 0
                }
                // Mitten im Vorlauf der Übersetzung gespult: Er wartete weiter auf die Zeilen der alten Stelle, die nach einem Sprung
                // zurück nie mehr geladen werden – der Film stand bis zu 40 s (Rundgang 24.12., „Film hängt nach dem Spulen“). Wer
                // spult, will an der neuen Stelle schauen: weiterlaufen lassen, DeepL holt dort gleich seinen eigenen kurzen Vorlauf.
                if (prerollJob != null && abs(newPosition.positionMs - oldPosition.positionMs) >= PREROLL_SEEK_JUMP_MS) {
                    subLog("Gespult – Vorlauf der Übersetzung beendet, der Film läuft weiter")
                    endPreroll()
                }
                // Übersetzung mit DeepL: An der neuen Stelle sind die Zeilen noch nicht gelesen. Kurz anhalten, bis
                // sie übersetzt sind, statt erst Englisch und dann Deutsch zu zeigen.
                val format = aheadFormat
                if (vod != null && !isLive && format != null && liveTranslateTarget?.let(::onlineTranslation) == true && player?.playWhenReady == true &&
                    abs(newPosition.positionMs - oldPosition.positionMs) >= ONLINE_SEEK_JUMP_MS
                ) {
                    // Zurück an eine schon übersetzte Stelle: kein Halt nötig.
                    val at = newPosition.positionMs
                    val known = embedded?.upcoming(format, at, 50, untilMs = at + ONLINE_LEAD_MS) { true }.orEmpty()
                    if (known.isEmpty() || known.any { it.startMs !in aheadTranslations }) startPreroll(format, thorough = true)
                }
            }
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            updateFormats()
            // Gemessene Auflösung merken: bestimmt, welche Fassung doppelter Sender die beste ist, und den Qualitätsfilter.
            if (isLive && videoSize.height > 0) playing?.let { de.ayutv.data.parse.ChannelQuality.recordPlayback(it.key, videoSize.height, stats.startupMs) }
        }

        override fun onPlayerError(error: PlaybackException) {
            val p = player ?: return
            // Mitlesen beim Übertragen: kein Neustart hier (sonst liefe der Film auf dem Handy los) – nur aufhören.
            if (shadowing) {
                Log.w(SUBTITLE_TAG, "Mitlesen beim Übertragen beendet: ${error.errorCodeName}")
                shadowing = false
                p.volume = 1f
                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_VIDEO, false).build()
                return
            }
            Log.w(TAG, "Wiedergabefehler ${error.errorCodeName}", error)
            // 4K-Test: Ein Fehler ist auch ein Ergebnis („kann hier kein 4K“) – sonst wartete der Test ewig auf das Ende.
            if (!isLive && UhdSelfTest.isTest(vod?.key)) {
                val text = "✗ 4K läuft hier nicht (${error.message ?: error.errorCodeName})"
                UhdSelfTest.save(this@PlayerActivity, text)
                statusHistory += "4K-Test: $text"
                message = text
                handler.postDelayed({ if (!isFinishing) finish() }, 8_000)
                return
            }
            playerErrors++
            if (isLive && error.isVideoDecoderError()) playing?.let { decoderFailedChannel = it }
            // Für den Fehlerbericht: welcher Fehler, mit der eigentlichen Ursache.
            statusHistory += "Fehler ${error.errorCodeName}: ${de.ayutv.data.Redaction.apply((error.cause?.message ?: error.message).orEmpty()).take(140)}"
            // Ursache genauer (Decoder-Diagnose von Android) und was der Video-Decoder bis dahin geschafft hat.
            generateSequence(error.cause) { it.cause }.filterIsInstance<android.media.MediaCodec.CodecException>().firstOrNull()?.let {
                statusHistory += "Decoder-Diagnose: ${it.diagnosticInfo} (Code ${it.errorCode}, wiederholbar ${it.isTransient}/${it.isRecoverable})"
            }
            dna?.let { statusHistory += "DNA Engine: Decoder ${it.videoDecoderName ?: "?"}, ${it.renderedFrames} Bilder gezeigt, ${it.droppedFrames} verworfen" + it.lastInfo.takeIf { i -> i.isNotEmpty() }?.let { i -> ", zuletzt: $i" }.orEmpty() }
            watchLastError = error.errorCodeName.removePrefix("ERROR_CODE_") +
                ((error.cause?.message ?: error.message)?.takeIf { it.isNotBlank() }?.let { ": ${de.ayutv.data.Redaction.apply(it).take(180)}" } ?: "")
            if (watchFirstError.isEmpty()) watchFirstError = watchLastError
            // Die Gründe, die der Leser selbst nennt, stehen schon dort.
            if (de.ayutv.player.dna.engine.LiveStart.reasonOf(error.message) == null) opening?.note(watchLastError)
            // Der Decoder des Geräts ist blockiert: nicht weiter versuchen (jeder neue Decoder daneben verschlimmert es).
            if (error.message == de.ayutv.player.dna.engine.DnaEngineCore.DECODER_HUNG) {
                handler.post { if (!isFinishing) onDecoderHung("hängt in der Freigabe") }
                return
            }
            if (timeshifted) {
                if (++timeshiftErrors <= 2) {
                    handler.postDelayed({ if (timeshifted) dna?.let { dnaReopenAt(it, dnaShownRealtime(it)) } }, 500)
                } else {
                    message = "Zeitversatz gestört – zurück zu Live"
                    goLive()
                }
                return
            }
            if (de.ayutv.data.net.AppProxy.stoppedByGate(originalUrl())) {
                resumeWhenGateOpens()
                return
            }
            if (decoderStorm(error)) return
            val blocked = de.ayutv.data.net.ProviderTls.blocked(error.message)
            val blockedForGood = blocked != null && de.ayutv.data.net.ProviderTls.blockedForGood(blocked)
            // Schon beim ersten Mal sagen, was hilft. Der zweite Versuch läuft trotzdem, und findet er einen verschlüsselten Weg, spielt es von selbst.
            if (blockedForGood) encryptOffer = blockedUrl()?.let(de.ayutv.data.net.ProviderTls::wouldPlayOn)
            // Die Leser der Engine melden es erst, wenn es feststeht. Was sie sonst durchreichen (HLS), zählt ab dem zweiten Mal.
            val refused = if (everReady) null else de.ayutv.player.dna.engine.VpnRefusal.code(error.message, originalUrl())
                ?.takeIf { de.ayutv.player.dna.engine.VpnRefusal.certain(error.message, originalUrl(), if (retries >= 1) MAX_RETRIES else 1) }
            when {
                refused != null -> vpnRefused(refused)
                // Fehler während des HDMI-Moduswechsels: einfach weiterspielen, nichts umbauen.
                displaySwitching() && displaySwitchErrors < 3 -> {
                    displaySwitchErrors++
                    val generation = streamGeneration
                    handler.postDelayed({
                        player?.takeIf { generation == streamGeneration && !hidden && !stoppedForTvOff }?.let {
                            if (isLive) it.seekToDefaultPosition()
                            it.prepare()
                            if (!frameRateMatcher.switching) it.playWhenReady = true
                        }
                    }, 1_000)
                }
                error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW -> {
                    p.seekToDefaultPosition()
                    p.prepare()
                }
                // Live-Format HLS eingestellt, der Anbieter liefert diesen Sender aber nicht als HLS (404, kaputte
                // Liste …): sofort über MPEG-TS, und für diesen Anbieter bis zum App-Neustart gleich so (kein
                // dreimaliges Wiederholen einer Adresse, die es nicht gibt, und kein „Sender läuft nicht“).
                isLive && !everReady && playingAdaptedHls(p) && (if (blocked == null) error.errorCode in HLS_MISSING else blockedForGood) -> {
                    val channel = playing ?: return
                    de.ayutv.data.net.AppProxy.hostOf(channel.url)?.let { noHlsHosts += it }
                    de.ayutv.data.net.ProviderTls.noHls(channel.url)
                    statusHistory += "HLS beim Anbieter nicht ${if (blocked == null) "verfügbar (${error.errorCodeName})" else "verschlüsselt"}, weiter über MPEG-TS"
                    val text = "Dein Anbieter liefert diesen Sender nicht ${if (blocked == null) "" else "verschlüsselt "}als HLS – er läuft über MPEG-TS."
                    handler.post {
                        playChannel(channel)
                        showNotice(text, 6_000)
                    }
                }
                // Einmal neu verbinden: Vielleicht schickt der Anbieter dann zu einem Server, der HTTPS kann. Der Zeitversatz hat das schon getan.
                blocked != null && blockedForGood && (retries >= 1 || isLive && dnaTimeshift != null) -> onlyEncryptedStops(blocked)
                // Der Leser hat es selbst schon mehrmals versucht: nicht noch dreimal dasselbe von vorn, sondern gleich eine andere Fassung.
                isLive && blocked == null && de.ayutv.player.dna.engine.LiveStart.reasonOf(error.message) != null ->
                    startFailed(de.ayutv.player.dna.engine.LiveStart.reasonOf(error.message).orEmpty(), error.errorCode)
                // Viele Playlists liefern HLS ohne .m3u8-Endung. Dann einmal explizit als HLS versuchen,
                // aber nur vor dem ersten Bild: Später ist ein Lesefehler kaputte Daten, kein falsches Format.
                !triedHls && !everReady && error.isContainerError() -> {
                    triedHls = true
                    val uri = p.currentMediaItem?.localConfiguration?.uri?.toString() ?: return
                    p.setMediaItem(mediaItem(uri, MimeTypes.APPLICATION_M3U8))
                    p.prepare()
                }
                // Auch als HLS nichts: zurück zur ursprünglichen Adresse und normal weiter versuchen.
                triedHls && !everReady && error.isContainerError() &&
                    p.currentMediaItem?.localConfiguration?.mimeType == MimeTypes.APPLICATION_M3U8 &&
                    originalUrl()?.let { guessMime(it) != MimeTypes.APPLICATION_M3U8 } == true -> {
                    val request = vod
                    if (request != null) {
                        p.setMediaItem(vodItem(request), p.currentPosition)
                    } else {
                        val url = originalUrl() ?: return
                        p.setMediaItem(mediaItem(url, guessMime(url)))
                    }
                    retries++
                    retryLater()
                }
                // Format lehnt der Decoder auch ohne Sonderwege ab. Einmal wiederholen (der 4K-Decoder ist beim Zappen
                // oft noch belegt und meldet dann „zu hohe Anforderungen“), dann klar sagen, woran es liegt.
                !everReady && error.isUnsupportedFormat() && retries >= 1 -> {
                    val reason = unsupportedFormatMessage()
                    if (!tryNextVariant(reason, countFailure = false)) {
                        fatalError = true
                        message = reason
                    }
                }
                // Decoder-Start gescheitert: oft nur kurz belegt (4K-Decoder beim Zappen). Einmal neu versuchen.
                error.isFormatError() && !everReady && retries >= 1 -> {
                    val reason = unsupportedFormatMessage()
                    if (!tryNextVariant(reason, countFailure = false)) {
                        fatalError = true
                        message = reason
                    }
                }
                // Startet gar nicht und dasselbe Spiel läuft auf einem anderen Sender: nach einem Versuch dorthin, statt
                // über eine Minute zu warten.
                !everReady && isLive && hasAlternative() && retries >= 1 && tryNextVariant("Sender startet nicht") -> Unit
                // Film, bei dem Wiederholen nichts ändert (Datei fehlt beim Anbieter, Datei ohne brauchbares Bild): gleich sagen,
                // woran es liegt, statt dreimal bis zu 25 s zu warten.
                !isLive && FilmError.isFinal(error.message, retries) -> {
                    fatalError = true
                    message = FilmError.text(error.message, streamViaProxy()) + if ("403" in error.message.orEmpty()) de.ayutv.data.net.AppProxy.restHint else ""
                }
                retries < MAX_RETRIES -> {
                    retries++
                    // Erst Bescheid sagen, wenn nach 3 s noch kein Bild da ist: Meist läuft es nach dem Neustart gleich weiter.
                    val generation = streamGeneration
                    val attempt = retries
                    handler.postDelayed({
                        if (generation == streamGeneration && player?.playbackState != Player.STATE_READY) {
                            // Liegt es am Proxy, das sagen: sonst sucht man den Fehler beim Anbieter.
                            val proxy = de.ayutv.data.net.AppProxy.recentFailure()
                            message = (proxy?.let { "$it – " } ?: "") + "Verbindung wird wiederhergestellt … ($attempt/$MAX_RETRIES)"
                        }
                    }, 3_000)
                    retryLater()
                }
                else -> {
                    val reason = blocked ?: when (error.errorCode) {
                        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> "Der Anbieter lehnt den Stream ab (z. B. zu viele Verbindungen oder Konto abgelaufen)"
                        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> "Keine Verbindung zum Server"
                        // Allgemeiner Lesefehler: Der Sender lieferte (über Proxy oder direkt) eine Weile nichts Brauchbares.
                        PlaybackException.ERROR_CODE_IO_UNSPECIFIED -> if (!isLive) FilmError.text(error.message, streamViaProxy())
                        else "Sender liefert gerade nichts" +
                            (if (streamViaProxy()) " (Anbieter oder Proxy-Weg)" else " (Anbieter)")
                        else -> "Stream nicht verfügbar (${error.errorCodeName})"
                    }.let { base -> de.ayutv.data.net.AppProxy.recentFailure()?.let { if ("Einstellungen" in it) it else "$it (Einstellungen → Netz & Daten → Proxy)" } ?: base } +
                        if (blocked == null && !everReady) de.ayutv.data.net.AppProxy.restHint else ""
                    if (!tryNextVariant(reason) { retrySlowly(reason, error.errorCode) }) retrySlowly(reason, error.errorCode)
                }
            }
        }
    }

    /** Decoder-Namen und verworfene Bilder der DNA Engine in die Anzeige (Stream-Info, Fehlerbericht). */
    private var netRateBytes = -1L
    private var netRateAt = 0L
    private var netRateBps = 0L

    /**
     * Ankommende Datenrate (bit/s, über ~4 s geglättet) aus [de.ayutv.player.dna.engine.NetRate]. Mit der DNA Engine wurde
     * sie vorher nie gesetzt: „Datenrate“ fehlte im Kurzbericht, und bei doppelten Sendern zählte die Datenrate nie.
     */
    private fun sampleNetRate() {
        val total = de.ayutv.player.dna.engine.NetRate.total()
        val now = SystemClock.elapsedRealtime()
        val lastBytes = netRateBytes
        val lastAt = netRateAt
        netRateBytes = total
        netRateAt = now
        if (lastBytes < 0 || now <= lastAt) return
        val bps = (total - lastBytes) * 8_000 / (now - lastAt)
        netRateBps = if (netRateBps == 0L) bps else (netRateBps * 3 + bps) / 4
        // Nur bei merklicher Änderung neu setzen: stats ist Zustand der Oberfläche.
        if (abs(netRateBps - stats.bandwidth) > stats.bandwidth / 20) stats = stats.copy(bandwidth = netRateBps)
    }

    private fun refreshEngineStats() {
        dna?.let { d ->
            val decoder = d.videoDecoderName.orEmpty()
            val audioDecoder = d.audioDecoderName.orEmpty()
            // Nach einem Hänger setzt die Engine neu an und hat kurz keinen Decoder: Wer genau dann wegschaltete, bekam „Ton
            // nicht gestartet“ ins Protokoll, obwohl der Ton vorher lief (Kurzbericht 23.12., RTL UHD 17:55).
            if (audioDecoder.isNotBlank()) watchAudioDecoder = audioDecoder
            // Live-TV nennt die Kanäle erst im Ton selbst: In der Stream-Info stand „-1ch“, bei Dolby fehlte „5.1“.
            val channels = d.audioChannels.takeIf { it > 0 } ?: stats.audioChannels
            if (decoder != stats.decoder || audioDecoder != stats.audioDecoder || d.droppedFrames != stats.droppedFrames || channels != stats.audioChannels) {
                stats = stats.copy(decoder = decoder, audioDecoder = audioDecoder, droppedFrames = d.droppedFrames, audioChannels = channels)
            }
        }
    }

    private fun updateFormats() {
        val p = player ?: return
        refreshEngineStats()
        updateAudioAhead()
        val video = p.videoFormat
        val audio = p.audioFormat
        stats = stats.copy(
            width = video?.width ?: 0,
            height = video?.height ?: 0,
            // Gemessene Bildrate behalten, wenn der Stream selbst keine angibt.
            frameRate = video?.frameRate?.takeIf { it > 0f } ?: stats.frameRate.takeIf { stats.frameRateMeasured } ?: 0f,
            videoCodec = video?.sampleMimeType?.substringAfter('/') ?: "",
            videoBitrate = video?.bitrate ?: 0,
            audioCodec = audio?.sampleMimeType?.substringAfter('/') ?: "",
            audioChannels = audio?.channelCount?.takeIf { it > 0 } ?: dna?.audioChannels ?: 0,
            displayHz = frameRateMatcher.currentRefreshRate(),
            hdr = when {
                video == null -> ""
                video.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION -> "Dolby Vision"
                video.colorInfo?.colorTransfer == C.COLOR_TRANSFER_ST2084 -> "HDR10"
                video.colorInfo?.colorTransfer == C.COLOR_TRANSFER_HLG -> "HLG"
                else -> ""
            },
        )
        video?.frameRate?.takeIf { it > 1f }?.let { fps -> memoryKey()?.let { container.playerMemory.rememberFrameRate(it, fps, isLive) } }
        if (afrActive) video?.frameRate?.let { frameRateMatcher.match(it, isLive) }
        suggestFrameRateMatching()
        checkDynamicRange(video)
    }

    /**
     * Bild-Check (einmal je App-Start): Ein HLG-Stream (4K-Sport, Sender/Sender UHD) auf einem Fernseher, der HLG nicht
     * meldet, läuft nur in SDR. Ob der Fire TV gerade HDR *ausgibt*, kann eine App nicht erfahren: `Display.isHdr`
     * sagt nur, dass der Fernseher HDR *kann*. Der frühere Hinweis „Fire TV gibt gerade HDR aus“ erschien deshalb
     * bei jedem SDR-Sender auf jedem HDR-Fernseher und ist entfernt.
     */
    private fun checkDynamicRange(video: androidx.media3.common.Format?) {
        if (dynamicRangeHintShown || video == null || video.height <= 0 || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        @Suppress("DEPRECATION")
        val display = windowManager.defaultDisplay ?: return
        val transfer = video.colorInfo?.colorTransfer
        @Suppress("DEPRECATION")
        val shown = display.hdrCapabilities?.supportedHdrTypes
        val hint = when {
            transfer == C.COLOR_TRANSFER_HLG && shown?.contains(android.view.Display.HdrCapabilities.HDR_TYPE_HLG) == false ->
                "Dieser Sender sendet HLG (HDR), dein Fernseher meldet aber kein HLG – das Bild läuft deshalb nur in SDR. " +
                    "Am Fernseher für diesen HDMI-Eingang „HDMI Ultra HD Deep Colour“ / „Erweitertes Format“ einschalten"
            else -> null
        } ?: return
        dynamicRangeHintShown = true
        subtitleStatus = hint
    }

    /**
     * 50-Bilder-Sender auf einem 60-Hz-Bild: Jedes fünfte Bild bleibt doppelt so lange stehen, das
     * Bild läuft sichtbar ungleichmäßig. Einmal pro App-Start darauf hinweisen, wie man es abstellt.
     */
    private fun suggestFrameRateMatching() {
        if (afrHintShown || !isLive || settings.matchFrameRate) return
        val fps = stats.frameRate
        val hz = stats.displayHz
        val pal = fps in 24.5f..25.5f || fps in 49.5f..50.5f
        if (!pal || hz !in 59f..61f) return
        afrHintShown = true
        subtitleStatus = "Bild nicht ganz flüssig? Sender hat 50 Bilder/s, der Fernseher läuft mit 60 Hz. " +
            "Einstellungen → Wiedergabe → „Bildwiederholrate anpassen“ einschalten"
    }

    // ---------------------------------------------------------------- Tasten

    override fun onUserInteraction() {
        super.onUserInteraction()
        de.ayutv.data.UserFirst.touched()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        de.ayutv.data.UserFirst.touched()
        val code = event.keyCode
        if (code in HOLD_KEYS) {
            keyHeld = event.action == KeyEvent.ACTION_DOWN && event.repeatCount > 0
            heldSeenAt = SystemClock.elapsedRealtime()
        }
        // Schon verlassen, wartet nur noch auf die Menüs dahinter.
        if (handover.leaving) return true
        if (notePresence(event)) return true
        // Fernbedienung: Lautstärketasten des Handys regeln den Fernseher (DLNA).
        if (castTarget != null && remoteHasVolume && (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            if (event.action == KeyEvent.ACTION_DOWN) remoteVolume(if (code == KeyEvent.KEYCODE_VOLUME_UP) 2 else -2)
            return true
        }
        // Vorlauf der Übersetzung: OK oder Zurück schaut sofort weiter (Zeilen ohne Übersetzung bleiben im Original).
        if (prerollProgress != null && (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_BACK ||
                code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || code == KeyEvent.KEYCODE_MEDIA_PLAY)
        ) {
            if (event.action == KeyEvent.ACTION_UP) endPreroll()
            return true
        }
        if (dueReminder != null && overlay != Overlay.CHANNELS && overlay != Overlay.TRACKS &&
            (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_BACK ||
                (code == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD && isLive))
        ) {
            if (event.action == KeyEvent.ACTION_UP) handleReminderKey(code)
            return true
        }
        if (variantOffer != null && dueReminder == null && overlay != Overlay.CHANNELS && overlay != Overlay.TRACKS &&
            (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_BACK)
        ) {
            if (event.action == KeyEvent.ACTION_UP) {
                if (code == KeyEvent.KEYCODE_BACK) dismissVariantOffer() else acceptVariantOffer()
            }
            return true
        }
        if ((encryptOffer != null || proxyOffer != null) && variantOffer == null && dueReminder == null && overlay != Overlay.CHANNELS && overlay != Overlay.TRACKS &&
            (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_BACK)
        ) {
            if (event.action == KeyEvent.ACTION_UP) {
                if (encryptOffer != null) { if (code == KeyEvent.KEYCODE_BACK) dismissEncryptOffer() else acceptEncryptOffer() }
                else if (code == KeyEvent.KEYCODE_BACK) dismissProxyOffer() else acceptProxyOffer()
            }
            return true
        }
        if (quickZap != null && handleQuickKey(event)) return true
        // OK hat gerade die Senderliste geöffnet: das Loslassen derselben Taste gehört noch dazu. Sonst landete es schon
        // in der Liste und „drückte“ den markierten Sender – die Liste ging sofort wieder zu oder es lief ein anderer Sender.
        if ((code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER) && swallowOkUp) {
            // Neuer Druck (das Loslassen kam nicht an): ab hier wieder normal.
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) swallowOkUp = false
            else {
                if (event.action == KeyEvent.ACTION_UP) swallowOkUp = false
                return true
            }
        }
        if (code == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP) {
                when {
                    syncPanel && overlay == Overlay.NONE -> closeSyncPanel()
                    overlay == Overlay.CHANNELS && groupMode -> hideGroups()
                    languagePicker -> closeLanguagePicker()
                    epgPicker -> closeEpgPicker()
                    pipChoices != null -> closePipPicker()
                    // Im Player-Menü geht Zurück erst von der Unterseite zur Übersicht.
                    overlay == Overlay.TRACKS && menuPage != null -> openMenuPage(null)
                    // Senderliste mit kleinem Bild: noch einmal Zurück verlässt den Player.
                    overlay == Overlay.CHANNELS && miniVideo -> finish()
                    // Spiegeln: Senderliste nur auf dem Handy, der Fernseher zeigt weiter das Bild; noch einmal Zurück
                    // verlässt den Player (dann zeigt der Fernseher wieder den gespiegelten Handybildschirm).
                    overlay == Overlay.CHANNELS && mirrorDisplay != null -> finish()
                    overlay != Overlay.NONE -> closeOverlay()
                    // Aus dem TV-Guide gekommen: Zurück führt wieder in den TV-Guide (dort steht der Fokus noch auf der Sendung).
                    isLive && intent.getBooleanExtra(EXTRA_FROM_GUIDE, false) -> finish()
                    isLive && channels.isNotEmpty() && mirrorDisplay != null -> openChannelList()
                    // Live-TV: erst Senderliste mit kleinem Bild, statt sofort zu den Menüs.
                    // (Nur mit genug Breite für Liste und Bild daneben, nicht auf dem Handy im Hochformat.)
                    isLive && channels.isNotEmpty() && pipPlayer == null && resources.configuration.screenWidthDp >= 900 -> openMiniChannelList()
                    else -> finish()
                }
            }
            return true
        }
        // Noch nicht bereit (Einstellungen/Player werden geladen).
        if (player == null) return super.dispatchKeyEvent(event)
        if (syncPanel && overlay == Overlay.NONE && handleSyncKey(event)) return true
        // In Senderliste und Spurmenü übernimmt Compose die Navigation.
        if (overlay == Overlay.CHANNELS || overlay == Overlay.TRACKS) {
            if (event.action == KeyEvent.ACTION_DOWN) overlayToken++
            return super.dispatchKeyEvent(event)
        }
        // ◀ kurz: zum letzten Sender (beim Loslassen, damit Halten die Schnellwahl öffnen kann).
        if (isLive && !timeshifted && code == KeyEvent.KEYCODE_DPAD_LEFT && event.action == KeyEvent.ACTION_UP) {
            if (!quickOpenedThisPress) backZap() ?: openChannelList()
            quickOpenedThisPress = false
            return true
        }
        if (event.action != KeyEvent.ACTION_DOWN) return isHandledKey(code) || super.dispatchKeyEvent(event)
        return if (isLive) handleLiveKey(code, event.repeatCount) else handleVodKey(code, event.repeatCount)
    }

    private fun isHandledKey(code: Int) = code in HANDLED_KEYS || code in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9

    private fun handleLiveKey(code: Int, repeat: Int): Boolean {
        val p = player
        // Gedrückt halten spult immer schneller (wie bei Filmen).
        val step = when {
            repeat > 20 -> 120_000L
            repeat > 5 -> 60_000L
            else -> 0L
        }
        // Zeitversetzt: OK hält an, ◀ ▶ spulen. Umschalten und Menü bleiben wie gewohnt.
        if (timeshifted) when (code) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                toggleLivePause(code)
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                shiftLive(-(if (step > 0) step else 10_000L))
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                shiftLive(if (step > 0) step else 30_000L)
                return true
            }
        }
        when (code) {
            KeyEvent.KEYCODE_DPAD_UP -> if (settings.zapWithUpDown) zap(+1) else openChannelList()
            KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> zap(+1)
            KeyEvent.KEYCODE_DPAD_DOWN -> if (settings.zapWithUpDown) zap(-1) else openChannelList()
            KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> zap(-1)
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                openChannelList()
                swallowOkUp = true
            }
            // ◀ springt zum vorherigen Sender (und von dort wieder zurück); ohne vorherigen öffnet es die Liste.
            // ◀ halten (etwa eine halbe Sekunde): Schnellwahl mit zuletzt gesehenen Sendern und Favoriten.
            KeyEvent.KEYCODE_DPAD_LEFT -> if (repeat == 3 && !quickOpenedThisPress) {
                quickOpenedThisPress = true
                openQuickZap()
            }
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_INFO -> {
                if (overlay == Overlay.INFO) showTech = !showTech
                showOverlay(Overlay.INFO)
            }
            // "Zurück zum letzten Sender", wie beim Fernseher.
            KeyEvent.KEYCODE_LAST_CHANNEL, KeyEvent.KEYCODE_PROG_BLUE -> backZap()
            KeyEvent.KEYCODE_MENU -> openTracks()
            KeyEvent.KEYCODE_PROG_RED -> {
                toggleFavorite()
                showOverlay(Overlay.INFO)
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> toggleLivePause(code)
            KeyEvent.KEYCODE_MEDIA_REWIND -> shiftLive(-(if (step > 0) step else 10_000L))
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> if (pipPlayer != null && !timeshifted && repeat == 0) swapPip() else shiftLive(if (step > 0) step else 30_000L)
            in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> onDigit(code - KeyEvent.KEYCODE_0)
            else -> return false
        }
        return true
    }

    private fun handleVodKey(code: Int, repeat: Int): Boolean {
        val p = player ?: return false
        // Film nach mehreren Versuchen aufgegeben: OK bzw. „Weiter“ versucht es noch einmal (bisher tat sich nichts mehr).
        if (fatalError && p.playbackState == Player.STATE_IDLE && repeat == 0 && (code == KeyEvent.KEYCODE_DPAD_CENTER ||
                code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || code == KeyEvent.KEYCODE_MEDIA_PLAY)
        ) {
            fatalError = false
            message = null
            retries = 0
            streamGeneration++
            restartStream()
            return true
        }
        // Gedrückt halten spult immer schneller.
        val step = when {
            repeat > 20 -> 120_000L
            repeat > 5 -> 60_000L
            else -> 0L
        }
        // Nach dem Ende einer Folge: OK startet die nächste sofort, alles andere hält den Countdown an.
        if (p.playbackState == Player.STATE_ENDED && nextCardVisible) {
            if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER) playNextEpisode() else episodes.cancelCountdown()
            return true
        }
        // Letzte Minute mit Countdown: Jede andere Taste hält ihn an (die Taste wirkt trotzdem, z. B. Spulen).
        if (nextCountdown >= 0 && code != KeyEvent.KEYCODE_DPAD_CENTER && code != KeyEvent.KEYCODE_ENTER) episodes.cancelCountdown()
        if (overlay != Overlay.CONTROLS && (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER)) {
            if (nextCardVisible) {
                playNextEpisode()
                return true
            }
        }
        when (code) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                if (overlay == Overlay.CONTROLS || !p.playWhenReady) p.playWhenReady = !p.playWhenReady
                showOverlay(Overlay.CONTROLS)
            }
            KeyEvent.KEYCODE_MENU -> openTracks()
            KeyEvent.KEYCODE_CAPTIONS -> openTracks(MenuPage.SUBTITLES)
            KeyEvent.KEYCODE_MEDIA_PLAY -> p.playWhenReady = true
            KeyEvent.KEYCODE_MEDIA_PAUSE -> p.playWhenReady = false
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> seekBy(-(if (step > 0) step else 10_000L))
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> seekBy(if (step > 0) step else 30_000L)
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_INFO -> {
                if (code == KeyEvent.KEYCODE_INFO || overlay == Overlay.CONTROLS) showTech = !showTech
                showOverlay(Overlay.CONTROLS)
            }
            else -> return false
        }
        return true
    }

    // ---------------------------------------------------------------- Lebenszyklus

    override fun onStart() {
        super.onStart()
        hidden = false
        // Fürs Engine-Protokoll: wann der Player vorn war bzw. verlassen wurde (Kurzbericht 12.12.: Endete die Wiedergabe
        // durch Zurück, durch das System oder weil das Gerät schlafen ging? Das Protokoll hörte einfach auf).
        de.ayutv.player.dna.engine.DnaLog.i(TAG, "Player im Vordergrund")
        heat.start(this) { level, text ->
            de.ayutv.player.dna.engine.DnaLog.i(TAG, "Wärme des Geräts: $text")
            if (level >= de.ayutv.data.DeviceHeat.HOT) {
                val notice = "Das Gerät ist heiß ($text). Bitte kurz Pause machen und für Luft sorgen."
                statusHistory += notice
                showNotice(notice, 15_000)
            }
        }
        de.ayutv.data.PlaybackBeacon.start(this)
        de.ayutv.data.net.ProviderTls.viewerCame(this)
        watchPresence()
        // Läuft es auf dem Fernseher, bleibt das Handy die Fernbedienung (kein Neustart hier).
        if (castingRemote) return
        player?.let { p ->
            if (p.playbackState == Player.STATE_IDLE) {
                streamGeneration++
                restartStream()
            } else {
                p.playWhenReady = true
            }
        }
    }

    /**
     * Mit Zurück verlassen: Ton und Bild sofort anhalten, nicht erst, wenn die Startseite schon zu sehen ist. Bisher lief
     * die Wiedergabe bis onStop weiter – über den ganzen Seitenwechsel, für den das System im Mittel 387 ms brauchte
     * (Kurzbericht 12.12.: „Player onPause … activityPaused“). Der Ton lief nach, und Bild, Ton-Entschlüsselung und Empfang
     * belegten die Kerne, die der Wechsel und die ersten Bilder der Startseite gebraucht hätten. Beenden (Live) bzw.
     * Position merken (Filme) weiter in onStop, der Bericht sieht den Zustand der Engine wie bisher.
     */
    override fun onPause() {
        super.onPause()
        if (isFinishing) quietForLeaving()
    }

    private fun quietForLeaving() {
        if (inPip || castingRemote) return
        // Wie in onStop: Ab hier beginnt nichts mehr von selbst.
        hidden = true
        streamGeneration++
        val p = player ?: return
        if (p.playWhenReady) {
            de.ayutv.player.dna.engine.DnaLog.i(TAG, "Player wird verlassen – Wiedergabe sofort angehalten")
            p.playWhenReady = false
        }
        // Noch kein Bild: gleich beenden. Sonst legte er während des Schließens noch einen Decoder an und hielte die (oft einzige)
        // Verbindung zum Anbieter. Ist schon ein Bild da, bleibt es stehen, bis die Menüs zu sehen sind.
        if (isLive && dna?.renderedFrames == 0) p.stop()
    }

    // ---------------------------------------------------------------- Seitenwechsel ohne Sprung auf 59,94 Hz

    /** Eigener Handler: [playChannel] verwirft alles, was in [handler] wartet – sonst schlösse ein gleich wieder verlassener Player nie. */
    private val handoverHandler = Handler(Looper.getMainLooper())

    private val handover = ScreenHandover(object : ScreenHandover.Screen {
        override fun seeThrough(on: Boolean): Boolean =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && runCatching { setTranslucent(on) }.getOrDefault(false)

        override fun after(ms: Long, block: () -> Unit) { handoverHandler.postDelayed(block, ms) }

        override fun menusNextPicture(drawn: () -> Unit) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
            val menus = FrameRateMatcher.menusBehind(this@PlayerActivity)?.window?.decorView ?: return
            menus.viewTreeObserver.registerFrameCommitCallback { handoverHandler.post(drawn) }
            menus.invalidate()
        }

        override fun hold(ready: () -> Unit): Boolean {
            val wanted = window.attributes
            @Suppress("DEPRECATION")
            val mode = if (handoverForTest && wanted.preferredDisplayModeId == 0) windowManager.defaultDisplay.mode else null
            return rateHolder.show(mode?.modeId ?: wanted.preferredDisplayModeId, mode?.refreshRate ?: wanted.preferredRefreshRate, ready)
        }

        override fun showMenus() {
            // Folgt gleich der nächste Player, bleibt das letzte Bild stehen, bis er da ist.
            if (openingNext) return
            window.attributes = window.attributes.apply { alpha = 0f }
            dna?.letGoOfPicture()
        }
    })
    private val rateHolder by lazy { RateHolder(this) }
    private var openingNext = false

    /** Wird gerade verlassen (wartet nur noch auf die Menüs dahinter). */
    internal val leaving: Boolean get() = handover.leaving

    /** Nur wenn die App dem Fernseher einen Modus vorgibt, muss immer eines ihrer Fenster sichtbar sein. */
    private val overMenus: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            (handoverForTest || !hasTouchscreen() && window.attributes.preferredDisplayModeId != 0) &&
            FrameRateMatcher.menusBehind(this) != null

    /** In onCreate nach dem Aufbau der Oberfläche: Sobald das erste Bild steht, dürfen die Menüs dahinter anhalten. */
    private fun watchFirstPicture() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        if (!overMenus) return handover.nothingBehind()
        window.decorView.viewTreeObserver.registerFrameCommitCallback { handoverHandler.post(handover::drawn) }
        // Kommt eine Meldung nicht, halten die Menüs trotzdem bald an. Gezählt ab dem ersten Zeichnen: Stockt das Öffnen länger als
        // die Frist, verschwänden die Menüs sonst, bevor der Player etwas zeigt.
        val tree = window.decorView
        tree.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                tree.viewTreeObserver.removeOnPreDrawListener(this)
                handoverHandler.postDelayed(handover::waitedLongEnough, ScreenHandover.GIVE_UP_MS)
                return true
            }
        })
    }

    override fun onEnterAnimationComplete() {
        super.onEnterAnimationComplete()
        handover.entered()
    }

    /**
     * Verlassen. Liegen die Menüs dahinter, wartet der Player, bis sie gezeichnet sind (meist 0,2–0,4 s): Schlösse er sofort, wäre
     * so lange kein Fenster der App zu sehen, und der Fernseher spränge auf seinen Standard (siehe [ScreenHandover]). Dann blendet er
     * sich aus und schließt kurz darauf.
     */
    override fun finish() {
        val from = SystemClock.elapsedRealtime()
        handover.leave(menusBehind = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && overMenus) {
            holdLastPicture()
            super.finish()
            if (SystemClock.elapsedRealtime() - from > 50) de.ayutv.player.dna.engine.DnaLog.i(TAG,
                "Seitenwechsel: Player schließt nach ${SystemClock.elapsedRealtime() - from} ms, Bildwiederholrate dabei " +
                    if (rateHolder.counted) "gehalten" else "nicht eigens gehalten")
            rateHolder.release()
        }
        if (!isFinishing) quietForLeaving()
    }

    /**
     * Weiter mit einem anderen Player (nächste Folge, Sender aus einer Erinnerung). Er öffnet erst, wenn die Menüs dahinter stehen:
     * Sie überbrücken dann auch diesen Wechsel (siehe [ScreenHandover]). Zu sehen sind sie dabei nicht.
     */
    private fun finishFor(next: Intent) {
        val visible = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        openingNext = true
        handover.leave(menusBehind = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && overMenus) {
            holdLastPicture()
            // Inzwischen die Home-Taste gedrückt: nichts mehr öffnen.
            if (!visible || lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) startActivity(next)
            super.finish()
            rateHolder.release()
        }
        if (!isFinishing) quietForLeaving()
    }

    /** Sofort schließen: Die App startet neu. */
    private fun finishNow() = handover.leave(menusBehind = false) { holdLastPicture(); super.finish() }

    /**
     * Ab hier zeichnet das Fenster nichts mehr, sein letztes Bild bleibt stehen, bis es weg ist. Vor jedem [super.finish] aufrufen.
     *
     * Ursache des seltenen Hängers beim Schließen (4–5 s, zuletzt 25.12.): Sobald ein Player, der schließt, angehalten hat, trennt
     * Android bis Version 11 seine Bildfläche vom Fenster (ActivityRecord.setState(STOPPING) → detachChildren), obwohl er noch zu sehen
     * ist, bis die Menüs gezeichnet haben. Änderte sich danach noch etwas am Fenster oder an der Lage des Bildes, sollte das mit dem
     * nächsten Bild des Fensters zusammen erscheinen (deferTransactionUntil) – die abgetrennte Fläche antwortet aber nicht mehr. Dieses
     * Bild und alle danach blieben liegen, das dritte fand keinen freien Puffer, und die ganze App wartete darauf: auch die Menüs, auf
     * die Android wartete, um den Player auszublenden. Erst nach 5 s brach das System den Wechsel ab.
     */
    private fun holdLastPicture() {
        window.peekDecorView()?.viewTreeObserver?.addOnPreDrawListener { false }
    }

    override fun onStop() {
        super.onStop()
        // Ab hier beginnt nichts mehr von selbst: Geplante neue Versuche (nach Fehlern bis zu 45 s später) verfallen.
        hidden = true
        streamGeneration++
        // Vorlauf der Übersetzung beenden: Er ließ den Film sonst nach seinem Ende im Hintergrund weiterlaufen.
        endPreroll()
        de.ayutv.player.dna.engine.DnaLog.i(TAG, "Player nicht mehr sichtbar (verlassen, Startseite oder Gerät schläft)")
        de.ayutv.data.net.ProviderTls.viewerLeft(this)
        heat.stop()
        val stopped: Any = this
        val stopContext = applicationContext
        container.scope.launch(Dispatchers.IO) { de.ayutv.data.PlaybackBeacon.stop(stopContext, stopped) }
        unwatchPresence()
        // Fire-TV-Startseite: Weiterschauen mit dem neuen Stand.
        container.scope.launch {
            delay(1_000)
            runCatching { de.ayutv.data.FireTvHome.update(applicationContext, container) }
        }
        saveAheadTranslations()
        closeOpening()
        recordWatch()
        container.scope.launch(Dispatchers.IO) { de.ayutv.data.parse.ChannelQuality.saveIfChanged(container.qualityFile) }
        // Für den Fehlerbericht: was zuletzt lief und was der Player gemeldet hat.
        // Zusammenstellen hier, Schreiben abseits der Oberfläche (die Datei schreiben kostete beim Schließen Zeit).
        val sessionTitle = if (isLive) playing?.name.orEmpty() else vodTitle
        // Bildrate: Hat die Anzeige sie noch nicht übernommen (Sender lief nur Sekunden), die der Engine nehmen – sonst stand
        // „frameRate=0.0“ im Bericht, obwohl das Protokoll darunter „Bildrate des Stroms … 25 fps“ zeigte.
        // Display: die Rate während der Wiedergabe, nicht die beim Schließen (Kurzbericht 21.11.: „Display 59.94 Hz“ neben
        // „Display 50,0 Hz“ im Protokoll – der Fernseher hatte beim Verlassen schon zurückgeschaltet).
        val reportStats = stats.let { s ->
            val engineFps = dna?.streamFrameRate ?: 0f
            if (s.frameRate <= 0f && engineFps > 0f) s.copy(frameRate = engineFps, frameRateMeasured = true) else s
        }
        val playbackHz = stats.displayHz.takeIf { it > 0f } ?: frameRateMatcher.currentRefreshRate()
        val sessionLines = statusHistory.toList() + listOf("Engine: $engineLabel" + ((player as? de.ayutv.player.dna.engine.DnaEnginePlayer)?.lastInfo?.takeIf { it.isNotEmpty() }?.let { " (zuletzt: $it)" } ?: ""), "Technik: $reportStats", "Abbrüche: ${dropInfo.ifEmpty { "keine" }}") +
                listOfNotNull(streamSiLabel().takeIf { it.isNotEmpty() && isLive }) +
                // Decoder, Zähler und Zustand ausdrücklich: Im Protokoll darunter stehen sie nur am Anfang der Wiedergabe.
                listOfNotNull((player as? de.ayutv.player.dna.engine.DnaEnginePlayer)?.let {
                    (if (it.displayPace != 1f) "Film an 50 Hz angepasst: Tempo ${"%.1f".format(java.util.Locale.GERMANY, it.displayPace * 100)} % · " else "") +
                        "Bild: Decoder ${it.videoDecoderName ?: "?"}, gezeigt ${it.renderedFrames}, verworfen ${it.droppedFrames}, Decoder ${it.decoderSpeedPercent} % Echtzeit, ${if (it.displaySpeedPercent < 100) "Anzeige schafft ${it.displaySpeedPercent} %, " else ""}" +
                        "Display $playbackHz Hz · ${runCatching { it.engineState() }.getOrDefault("")}" +
                        (if (probeSummary.isNotEmpty()) " · Bild-Probe: $probeSummary" else "")
                }) +
                // Was die Engine selbst gemacht hat (Decoder, HEVC-Kopf, erstes Bild, Fehler, Neuverbinden).
                listOf("Engine-Protokoll:") + de.ayutv.player.dna.engine.DnaEngineCore.journal(190).map { "  $it" }
        val appContext = applicationContext
        container.scope.launch(Dispatchers.IO) { de.ayutv.data.Diagnostics.savePlayerSession(appContext, sessionTitle, sessionLines) }
        // Bild-in-Bild-Fenster geschlossen: Player beenden statt unsichtbar im Hintergrund zu bleiben.
        if (inPip) {
            inPip = false
            finish()
        }
        // Noch nicht ausgeführtes Schnell-Zappen verwerfen: im Hintergrund keinen neuen Stream öffnen.
        waitingZap = 0
        if (zapJob != null) {
            zapJob?.cancel()
            zapJob = null
            zapTarget = null
            current = playing
            playing?.let(::loadChannelInfo)
        }
        saveProgress()
        // Zeitversatz endet im Hintergrund (keine Aufnahme ohne Bild); beim Zurückkommen läuft wieder live.
        if (isLive && timeshifted) {
            leaveTimeshift()
            player?.let { p -> playing?.let { setLiveItem(p, it) } }
        }
        // Live-Streams im Hintergrund nicht weiterladen: spart Bandbreite und eine Verbindung beim Anbieter.
        player?.let { p -> if (isLive) p.stop() else p.pause() }
        closePip()
    }

    /**
     * Fürs Engine-Protokoll: Etwas liegt über dem Player (Einblendung des Systems, Alexa, Benachrichtigung). Nur während
     * der Wiedergabe ohne eigenes Menü – eigene Dialoge nehmen den Fokus auch.
     */
    private var focusLossLogged = false

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            if (focusLossLogged) de.ayutv.player.dna.engine.DnaLog.i(TAG, "Player-Fenster hat wieder den Fokus")
            focusLossLogged = false
            return
        }
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) || overlay != Overlay.NONE || player?.isPlaying != true) return
        focusLossLogged = true
        de.ayutv.player.dna.engine.DnaLog.i(TAG, "Player-Fenster ohne Fokus – etwas liegt darüber (System, Alexa, Hinweis)")
    }

    override fun onDestroy() {
        super.onDestroy()
        runCatching { getSystemService(android.hardware.display.DisplayManager::class.java)?.unregisterDisplayListener(mirrorListener) }
        // Die Weiterleitung zum Fernseher läuft im Dienst weiter (beenden über die Benachrichtigung); nur der Rückruf
        // in diesen Player fällt weg.
        if (CastService.onStopped === castStoppedCallback) CastService.onStopped = null
        watchdogJob?.cancel()
        handler.removeCallbacksAndMessages(null)
        handoverHandler.removeCallbacksAndMessages(null)
        frameRateMatcher.reset()
        audioAhead.release()
        frameProbe?.release()
        frameProbe = null
        closePip()
        player?.release()
        player = null
        closeDnaTimeshift()
        // Keinen Verweis auf diese Activity im App-weiten Übersetzer behalten und den Übersetzer-Prozess
        // beenden: Seine Modelle (gut 200 MB) brauchen außerhalb des Players keinen Speicher.
        Translators.remote.onProgress = {}
        Translators.remote.release()
    }

    companion object {
        /** Meldung, wenn eine Untertitel-Datei verworfen wird (auch für den Gerätetest). */
        const val SUBTITLES_REJECTED = "Diese Untertitel passen nicht zum Film. Suche andere …"
        /** Fernseher, auf dem gerade abgespielt wird – gilt für jeden Player, bis man „hier weiterschauen“ wählt. */
        @Volatile var activeTv: de.ayutv.data.net.DlnaCast.Renderer? = null
        /** Hinweis auf 50 Hz nur einmal pro App-Start, nicht bei jedem Sender. */
        private var afrHintShown = false
        private var dynamicRangeHintShown = false
        /** Anbieter (Host), die kein HLS liefern: bis zum App-Neustart MPEG-TS (nur im Speicher). */
        private val noHlsHosts = java.util.Collections.synchronizedSet(HashSet<String>())
        /** Fehler, an denen man erkennt, dass es die HLS-Fassung nicht gibt (nicht: Netz weg, Zeitüberschreitung). */
        private val HLS_MISSING = setOf(
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
            PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
        )
        private const val MAX_RETRIES = 3
        internal const val GATE_CLOSED_TEXT = "Dein VPN ist gerade aus. Sobald es wieder läuft, geht es hier von selbst weiter."
        private const val DECODER_STORM_WINDOW_MS = 120_000L
        /** Lebenszeichen der Wiedergabe: so oft (s) und so viele Zeilen der Engine. */
        private const val BEACON_EVERY_S = 10
        private const val BEACON_LINES = 14
        /** So lange vor dem Ende einer Folge die Untertitel der nächsten suchen. */
        private const val NEXT_SUBTITLE_PREFETCH_MS = 150_000L
        private const val ZAP_BURST_MS = 600L
        /** So lange läuft ein Sender, bevor sein TV-Guide mit der Sendung im Strom verglichen wird. */
        private const val GUIDE_CHECK_DELAY_MS = 12_000L
        /** So lange steht das Angebot einer anderen Fassung im Bild. */
        private const val VARIANT_OFFER_VISIBLE_MS = 30_000L
        /** Dienstnamen, die Umverpacker statt des Sendernamens eintragen. */
        private val PLACEHOLDER_SERVICE = Regex("""(?i)(service\s*0*\d+|ffmpeg|mpeg ?ts|unknown|no ?name|-+)""")
        private const val ZAP_COMMIT_MS = 400L
        private const val SHIFT_COMMIT_MS = 300L
        private const val HOLD_LOST_MS = 3_000L
        private val HOLD_KEYS = setOf(
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_CHANNEL_DOWN,
            KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_PAGE_DOWN,
        )
        private const val TAG = "AyuPlayer"
        private const val REMINDER_VISIBLE_MS = 40_000L
        private val SRT_TIME = Regex("""(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})""")
        private const val DISPLAY_SWITCH_GRACE_MS = 6_000L
        const val SUBTITLE_TAG = "AyuSubtitles"
        private val STANDARD_FRAME_RATES = listOf(23.976f, 24f, 25f, 29.97f, 30f, 48f, 50f, 59.94f, 60f)
        /** So lange ist der Zugang belegt, bis der Player es sagt. */
        private const val BUSY_NOTE_MS = 12_000L
        private const val LIVE_STALL_SECONDS = 8
        /** LG, Umschalten im laufenden Mediaplayer: so lange darf er nach dem ersten neuen Stück brauchen, es abzuholen. */
        private const val SWITCH_FOLLOW_MS = 8_000L
        /** … und so lange höchstens insgesamt (das erste Stück über den Proxy kann dauern). */
        private const val SWITCH_FOLLOW_MAX_MS = 40_000L
        /** So viel später drückt man OK, nachdem man die Zeile gehört hat. */
        private const val REACTION_MS = 400L
        private const val SYNC_LINES_BACK_MS = 2 * 60_000L
        private const val SYNC_LINES_AHEAD_MS = 3 * 60_000L
        /** Übliche Bildraten-Unterschiede zwischen Untertitel-Datei und Film. */
        private val SYNC_RATIOS = listOf(1.0, 25.0 / 23.976, 23.976 / 25.0, 24.0 / 23.976, 23.976 / 24.0, 25.0 / 24.0, 24.0 / 25.0)
        private const val DROP_WINDOW_MS = 10 * 60_000L
        /** Angenommene Dauer einer Einblendung ohne bekanntes Ende (Live-Übersetzung, Zeilen überspringen). */
        private const val ASSUMED_LINE_MS = 3_000L
        /** Größe des Player-Vorrats beim letzten Start (MB), für den Kurzbericht. */
        @Volatile @JvmStatic var lastBufferBudgetMb = 0
        /** Vorlauf der Übersetzung: so viel Film wird vorab übersetzt, höchstens so lange angehalten. */
        private const val PREROLL_WINDOW_MS = 60_000L
        private const val PREROLL_MAX_MS = 40_000L
        /** Ab so einem Sprung gilt der Vorlauf nicht mehr (kleinere: dieselbe Stelle neu geladen). */
        private const val PREROLL_SEEK_JUMP_MS = 1_000L
        /** So oft wird ein hängender Übersetzer neu gestartet, bevor die Spur im Original bleibt. */
        private const val MAX_TRANSLATOR_RESTARTS = 2
        /** So viele Zeilen gehen höchstens in eine Anfrage an einen Übersetzer im Internet (DeepL erlaubt 50). */
        private const val ONLINE_BATCH = 40

        /**
         * Übersetzung einer Datei mit DeepL: so weit voraus (Film-Zeit). Reicht, falls DeepL kurz ausfällt, und kostet bei
         * kurz angespielten Filmen nicht das halbe Monatskontingent.
         */
        private const val ONLINE_FILE_AHEAD_MS = 10 * 60_000L

        /** Halb übersetzte Dateien so oft zwischenspeichern (Absturz, Speichermangel: nichts geht verloren). */
        private const val PARTIAL_SAVE_MS = 60_000L

        /** Nach einem gescheiterten DeepL-Block so lange nur in kleinen Schritten übersetzen. */
        private const val BLOCK_RETRY_MS = 60_000L
        /** So oft hintereinander darf ein Stück der Datei-Übersetzung scheitern, bevor sie aufgibt, und die Pause dazwischen. */
        private const val FILE_TRANSLATION_RETRIES = 3
        private const val FILE_TRANSLATION_RETRY_MS = 3_000L
        /** Nur in den ersten Sekunden entscheidet sich, ob angehalten wird. */
        private const val PREROLL_DECIDE_MS = 3_000L
        /** DeepL: Vorlauf beim Start und nach dem Spulen, mindestens und höchstens. */
        // Früher 8–10 s: DeepL übersetzt eine Zeile in 0,15–0,4 s und 40 Zeilen in einer Anfrage in unter 1 s
        // (Kurzbericht 28.11.: Vorlauf 79 s, Übersetzung im Mittel 53 ms nach der Einblendung). Der Halt wartet jetzt nur,
        // bis die nächsten 20 s geladen und übersetzt sind.
        private const val ONLINE_PAUSE_MIN_MS = 1_500L
        private const val ONLINE_PAUSE_MAX_MS = 8_000L
        /** DeepL: So viel Film muss nach dem Vorlauf geladen und übersetzt sein. */
        private const val ONLINE_LEAD_MS = 20_000L
        /** Schon übersetzt gilt eine Stelle mit so vielen Zeilen in den nächsten zwei Minuten. */
        private const val PREPARED_WINDOW_MS = 120_000L
        private const val PREPARED_MIN_LINES = 10
        /** DeepL: So lange bleibt eine noch nicht übersetzte Zeile leer, bevor das Original erscheint. */
        private const val ONLINE_HOLD_MS = 1_500L
        /** So lange höchstens auf die ersten Zeilen einer Spur ohne Sprachangabe warten (der Player liest 30–60 s voraus). */
        private const val RECOGNIZE_WAIT_MS = 3_000L
        private const val RECOGNIZE_LATE_MS = 10 * 60_000L
        /** DeepL: Ab so einem Sprung gibt es an der neuen Stelle einen kurzen Vorlauf. */
        private const val ONLINE_SEEK_JUMP_MS = 5_000L
        private const val DROP_WARN_COUNT = 3
        private const val RATE_WINDOW_MS = 30_000L
        private const val FIRST_CONNECT_STALL_SECONDS = 15
        /** Sender, dessen Leser noch auf das erste Datenstück wartet: Er meldet sich selbst ([startFailed]), das hier ist nur das letzte Netz. */
        private const val START_STALL_SECONDS = 45
        /** So viele eingebettete Einblendungen (gut 4 Minuten Dialog) ohne gemeinsamen Takt: falsche Datei. */
        private const val WRONG_FILE_REFERENCES = 60
        /** Ausrichten an wenigen Einblendungen ([startSparseSync]): so oft nachsehen … */
        private const val SPARSE_CHECK_MS = 1_000L
        /** … mit mindestens so viel Ton dazu und neu, wenn so viel mehr da ist (Sekunden). */
        private const val SPARSE_MIN_SECONDS = 15
        private const val SPARSE_MORE_SECONDS = 10
        /** OpenSubtitles bleibt ab so viel Prozent Übereinstimmung, darunter wird zur Übersetzung der Spur gewechselt. */
        private const val FIT_PERCENT = 90
        /** Darunter hat die Datei keinen gemeinsamen Takt mit dem Film. */
        private const val WRONG_FILE_PERCENT = 30
        /** Am ganzen Film (mindestens so viele Einblendungen) oder an sehr vielen gemessen, siehe [fitPercent]. */
        private const val WHOLE_FILM_MIN = 100
        private const val MANY_REFERENCES = 200
        private const val WHOLE_FILM_FIT_PERCENT = 75
        /** So viele Einblendungen, bevor endgültig entschieden wird (meist die ersten 20–30 s Dialog, vorausgelesen). */
        private const val DECIDE_REFERENCES = 20
        /** Spätestens so lange nach der Suche sollen geladene Untertitel zeitgenau stehen (sonst Grund ins Protokoll). */
        private const val SUBTITLE_DEADLINE_MS = 20_000L
        /** Darunter ist die Datei schon bei den ersten Einblendungen klar daneben. */
        private const val EARLY_MISS_PERCENT = 40
        /** Zeilen-Abgleich: ab so viel Prozent übernehmen, darunter vergleichen. */
        private const val ELASTIC_MIN_PERCENT = 50
        /** Abschnittsweise am Ton: so gut muss die Datei mit den Sprach-Einsätzen passen (fremde Filme: unter 40 %). */
        private const val SPEECH_ELASTIC_PERCENT = 45
        /** … und so deutlich muss ihre beste Gesamtlage über dem Rauschen liegen, wenn sie nicht eindeutig ist. */
        private const val SPEECH_ELASTIC_MIN_Z = 4.0
        private const val PIP_PREFS = "multiview"
        /** So lange darf das erste Stück eines Senders über den Proxy dauern, bevor der Fernseher geöffnet wird. */
        private const val WINDOW_FIRST_PART_SECONDS = 45
        private const val DECODER_PREFS = "decoder"
        /** Neuer Name ab 0.50.2: Die Markierung aus 0.50.1 (nach nur einem Fehler gesetzt) gilt nicht mehr. */
        private const val PHONE_ASYNC_BROKEN = "phone_async_broken_v2"
        private const val PHONE_ASYNC_FAILURES = "phone_async_failures"
        private const val PIP_SPLIT = "split"
        /** Weiter als so weit vom nächsten Anker weg gilt der Zeilen-Abgleich dort als ungeklärt. */
        private const val ELASTIC_COVER_MS = 90_000L
        /** So viele Einblendungen des Films, bevor weitere Dateien verglichen werden (Downloads sind begrenzt). */
        private const val COMPARE_REFERENCES = 20
        private const val AV_SYNC_AUTO_KEY = "av_sync_auto_0_61_38"
        private const val NO_FIT_LOG_MS = 60_000L
        private const val SPEECH_FIRST_CHECK_MS = 2_000L
        private const val SPEECH_START_MS = 600L
        /** So lange zählt ein weiteres OK in den Menüs als derselbe Start (auf dem Stick dauert das Öffnen teils über eine Sekunde). */
        private const val OPEN_HOLD_MS = 5_000L
        /** So weit lädt der Player voraus, solange geladene Untertitel am Ton ausgerichtet werden (µs). */
        private const val SUBTITLE_READ_AHEAD_US = 240_000_000L
        /** Zeitvorlage mit weniger Zeilen (nur einzelne Stellen, kaputte Datei) taugt nicht als Taktgeber. */
        private const val HASH_REFERENCE_MIN_LINES = 100
        /** Film bis auf so viel (ms) geladen: der Rest liegt im Puffer, ein kleiner Vorrat ist dann kein Engpass. */
        private const val END_LOADED_SLACK_MS = 3_000L
        /**
         * So lange auf Ton aus der Auswertung nebenbei warten, bevor der Ton im Gerät dekodiert wird (Soundbar). Die
         * Auswertung liefert, wenn sie geht, schon nach wenigen Sekunden Ton (weites Vorausladen); kommt nach 15 s nichts,
         * kommt auch später nichts. Bisher 45 s – so lange standen die Untertitel unausgerichtet.
         */
        private const val SPEECH_PCM_FALLBACK_MS = 15_000L
        // Bis so weit voraus liegt nebenbei ausgewerteter Ton (weites Vorausladen während der Ausrichtung).
        private const val SPEECH_AHEAD_MS = 250_000L

        private fun clock(ms: Long): String {
            val s = (ms / 1000).coerceAtLeast(0)
            return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
        }
        private const val SPEECH_WINDOW_MS = 15 * 60_000L
        /** Liegt die vorherige Zeile höchstens so weit zurück, gehört sie zum Gespräch (Zusammenhang). */
        private const val CONTEXT_GAP_MS = 3_000L
        /** Ab diesem Sprung wird an der neuen Stelle nachgeprüft … */
        private const val SEEK_RECHECK_JUMP_MS = 3 * 60_000L
        /** … sobald so viel ab dort gelaufen ist … */
        private const val SEEK_RECHECK_MS = 90_000L
        /** … und nur ein sicherer Takt (wie „sicher“ in der Anzeige) ändert eine Ausrichtung von Hand. */
        private const val SEEK_RECHECK_VOTES = 80
        /** Dasselbe mit erkannter Sprache; fragliche Lagen brauchen mehr ([SpeechSync.marginal]). */
        private const val VOICE_SURE_VOTES = 70
        /** So weit darf eine gespeicherte Ausrichtung Zeile für Zeile neben dem Ton liegen. */
        private const val ELASTIC_OFF_MS = 1_500L
        private const val VOICE_TOLERANCE_MS = 400L
        /** So viel Ton im Fenster ohne Übereinstimmung: falsche Datei. */
        private const val SPEECH_WRONG_FILE_SECONDS = 8 * 60
        /** … und so lange gespielt (vorausgelesener Ton zählt sonst nach Sekunden schon für Minuten). */
        private const val SPEECH_WRONG_FILE_PLAYED_MS = 3 * 60_000L
        /** Vergleichsrunden mindestens so weit auseinander (gespielte Zeit). */
        private const val COMPARE_ROUND_GAP_MS = 30_000L
        /** Güte so nah beieinander: Dateien mit derselben Zeitbasis. */
        private const val SAME_TIMING_Z = 0.3
        /**
         * Nach so viel Gespräch ohne Takt werden weitere Treffer der Suche verglichen (erste Runde lädt, die weiteren bewerten
         * neu). Früher erst nach 90 s – die richtige Datei kam so oft erst nach Minuten; der Vergleich übernimmt nur eine
         * Datei, die klar vorn liegt, früher anzufangen kostet nur Downloads (Kontingent reicht).
         */
        private val COMPARE_ROUNDS_SECONDS = listOf(45, 90, 180, 300)
        private const val VIDEO_FREEZE_SECONDS = 6
        /** Bild-Probe: so oft (s) die Bildfläche ansehen (siehe [probeFrame]). */
        private const val PROBE_EVERY_S = 5
        /** Höchstens so viele Einträge im Verlauf für den Fehlerbericht (die ältesten fallen weg). */
        private const val STATUS_HISTORY_MAX = 300
        /** Bild-Probe, wenn das Bild seit [PROBE_FAST_MS] in Ordnung ist: alle so viele Sekunden. */
        private const val PROBE_CALM_EVERY_S = 30
        private const val PROBE_FAST_MS = 60_000L
        /** Kopie länger unterwegs: einmal ins Protokoll (Grafik des Geräts hängt). */
        private const val PROBE_STUCK_MS = 15_000L
        private const val PROBE_TAG = "AyuProbe"
        private const val CUSHION_LOW_MS = 2_500L
        private const val CUSHION_HIGH_MS = 5_000L
        // Bei 50 Hz bringt 0,985 nur alle ~1,3 s ein doppeltes Bild (0,97 ruckelte bei Schwenks sichtbar).
        private const val CUSHION_SPEED = 0.985f
        private const val VOD_STALL_SECONDS = 20
        /** So viele Sekunden Messung braucht die gemerkte Datenrate eines Senders. */
        private const val RATE_MIN_SECONDS = 20
        /** Über die ganze Bildschirmbreite wischen spult so weit. */
        private const val SWIPE_SEEK_MS = 120_000f
        /** Schlaf-Timer bis zum Ende der Sendung / des Films. */
        const val SLEEP_END = -1
        /** Live so lange ohne Tastendruck: nachfragen, ob noch jemand schaut. */
        private const val IDLE_ASK_MS = 4 * 3_600_000L
        /** So lange (s) bleibt Zeit, die Nachfrage mit einer Taste zu beantworten. */
        private const val IDLE_GRACE_S = 300
        /** HDMI getrennt: so lange warten, bevor Live anhält (HDMI verbindet beim Moduswechsel kurz neu). */
        private const val TV_OFF_GRACE_MS = 20_000L
        /** Näher als das am Live-Bild gilt als live. */
        private const val LIVE_EDGE_MS = 4_000L
        /** Zeitversatz „erst beim Anhalten“: so lange nach dem Schließen der direkten Verbindung beginnt die Aufzeichnung. */
        private const val SHIFT_HANDOVER_MS = 300L
        /** Mindestens so viel freier Speicher, sonst kein Zeitversatz. */
        private const val EXTRA_CHANNEL_KEY = "channel_key"
        private const val EXTRA_GROUP = "group"
        /** Kategorie „Favoriten“ in der Auswahl der Senderliste. */
        private const val FAVORITES_GROUP = "\u0000favoriten"
        private const val EXTRA_FAVORITES = "favorites"
        /** Aus dem TV-Guide gestartet: Zurück führt direkt wieder dorthin (statt erst zur Senderliste). */
        private const val EXTRA_FROM_GUIDE = "from_guide"
        private const val EXTRA_CAST_ON_START = "cast_on_start"
        /** Andere Sender mit derselben Übertragung (Sport-Guide): Ausweichen, wenn alle Fassungen ausfallen. */
        private const val EXTRA_ALTERNATIVES = "alternatives"
        private const val EXTRA_FROM_START = "from_start"
        /** Nach dem Neustart der App wegen eines hängenden Decoders: was der Decoder tat (siehe [onDecoderHung]). */
        private const val EXTRA_RESTARTED = "restarted_because"
        private const val EMPTY_PICTURES = "liefert nur leere Bilder"
        internal const val QUARANTINE_TEXT = "Der Bild-Decoder dieses Geräts hängt. DnA-TV dekodiert deshalb selbst (bis Full HD), bis " +
            "das Gerät neu gestartet ist. Beim Fire TV bei Gelegenheit den Stecker kurz ziehen."
        /** Startposition in ms (vom Handy übergeben). */
        const val EXTRA_START_AT = "start_at"
        private const val EXTRA_LIVE_URL = "live_url"
        private const val EXTRA_LIVE_NAME = "live_name"
        private const val EXTRA_LIVE_LOGO = "live_logo"
        private const val EXTRA_LIVE_AGENT = "live_agent"

        /** Sender, den es hier nicht gibt (vom Handy übergeben), direkt über seine Adresse spielen. */
        fun liveUrlIntent(context: Context, url: String, name: String, logo: String?, userAgent: String?): Intent =
            Intent(context, PlayerActivity::class.java)
                .putExtra(EXTRA_LIVE_URL, url)
                .putExtra(EXTRA_LIVE_NAME, name)
                .putExtra(EXTRA_LIVE_LOGO, logo)
                .putExtra(EXTRA_LIVE_AGENT, userAgent)
        private const val EXTRA_VOD_KEY = "vod_key"
        private const val EXTRA_VOD_KIND = "vod_kind"
        private const val EXTRA_VOD_TITLE = "vod_title"
        private const val EXTRA_VOD_SUBTITLE = "vod_subtitle"
        private const val EXTRA_VOD_IMAGE = "vod_image"
        private const val EXTRA_VOD_URL = "vod_url"

        private val HANDLED_KEYS = setOf(
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_CHANNEL_DOWN,
            KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_INFO, KeyEvent.KEYCODE_MENU,
            KeyEvent.KEYCODE_PROG_RED, KeyEvent.KEYCODE_PROG_BLUE, KeyEvent.KEYCODE_LAST_CHANNEL,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY,
            KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
            KeyEvent.KEYCODE_CAPTIONS,
        )

        fun liveIntent(
            context: Context, channelKey: String, group: String?, favoritesOnly: Boolean = false, alternatives: List<String> = emptyList(),
            fromGuide: Boolean = false,
        ): Intent =
            Intent(context, PlayerActivity::class.java)
                .putExtra(EXTRA_FROM_GUIDE, fromGuide)
                .putExtra(EXTRA_CHANNEL_KEY, channelKey)
                .putExtra(EXTRA_GROUP, group)
                .putExtra(EXTRA_FAVORITES, favoritesOnly)
                .putStringArrayListExtra(EXTRA_ALTERNATIVES, ArrayList(alternatives))

        fun vodIntent(context: Context, request: VodRequest): Intent =
            Intent(context, PlayerActivity::class.java)
                .putExtra(EXTRA_VOD_KEY, request.key)
                .putExtra(EXTRA_VOD_KIND, request.kind.name)
                .putExtra(EXTRA_VOD_TITLE, request.title)
                .putExtra(EXTRA_VOD_SUBTITLE, request.subtitle)
                .putExtra(EXTRA_VOD_IMAGE, request.image)
                .putExtra(EXTRA_VOD_URL, request.url)

        /** Rundgang (Emulator mit Touchscreen): Seitenwechsel wie auf dem Fernseher ([ScreenHandover]). */
        @androidx.annotation.VisibleForTesting
        internal var handoverForTest = false

        private val openOnce = OpenOnce(OPEN_HOLD_MS) { SystemClock.elapsedRealtime() }

        /** Aus den Menüs heraus öffnen (siehe [OpenOnce]). */
        private fun open(context: Context, intent: Intent) {
            if (!openOnce.begin()) {
                Log.i(TAG, "Player öffnet sich schon – weiteres OK übergangen")
                return
            }
            runCatching { context.startActivity(intent) }.onFailure { openOnce.done(); throw it }
        }

        /** Die Menüs sind vorn: Das nächste OK öffnet wieder einen Player. */
        fun menusInFront() = openOnce.done()

        fun startLive(
            context: Context, channelKey: String, group: String?, favoritesOnly: Boolean = false, alternatives: List<String> = emptyList(),
            fromGuide: Boolean = false,
        ) = open(context, liveIntent(context, channelKey, group, favoritesOnly, alternatives, fromGuide))

        fun startVod(context: Context, request: VodRequest, fromStart: Boolean = false) =
            open(context, vodIntent(context, request).putExtra(EXTRA_FROM_START, fromStart))

        /** Vergangene Sendung aus dem Archiv des Anbieters: läuft wie ein Film (spulbar). */
        fun startCatchup(context: Context, channel: ChannelEntity, programme: ProgrammeEntity, url: String) = startVod(
            context,
            VodRequest(
                key = "catchup:${channel.key}:${programme.start}",
                kind = HistoryKind.CATCHUP,
                title = programme.headline().ifEmpty { channel.name },
                subtitle = "${channel.name} · Archiv · ${java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT).format(java.util.Date(programme.start))}",
                image = channel.logo,
                url = url,
            ),
        )

        private fun Intent.getVodRequest(): VodRequest? {
            val key = getStringExtra(EXTRA_VOD_KEY) ?: return null
            val url = getStringExtra(EXTRA_VOD_URL) ?: return null
            return VodRequest(
                key = key,
                kind = runCatching { HistoryKind.valueOf(getStringExtra(EXTRA_VOD_KIND).orEmpty()) }.getOrDefault(HistoryKind.VOD),
                title = getStringExtra(EXTRA_VOD_TITLE).orEmpty(),
                subtitle = getStringExtra(EXTRA_VOD_SUBTITLE),
                image = getStringExtra(EXTRA_VOD_IMAGE),
                url = url,
            )
        }
    }
}

/** Untertitel auf dem Fernseher: aus bzw. wie auf dem Handy (sonst Index der eingebetteten Spur). */
private const val SUBS_OFF = -2
private const val SUBS_PHONE = -1

/** Tonformate, die Fernseher selbst können (alles andere wird beim Umverpacken in Dolby Digital umgerechnet). */
private val TV_AUDIO = setOf("aac", "ac3", "eac3", "mp3", "mp2")
