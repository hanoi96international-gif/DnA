package de.ayutv.data

import de.ayutv.data.security.Credentials
import de.ayutv.data.net.ProxyConfig
import de.ayutv.data.net.ProxyMode
import de.ayutv.data.net.ProxyRoute
import de.ayutv.data.net.ProxyType
import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/** Pufferprofile: kurz = schnelles Umschalten, lang = stabil bei 4K und wackeliger Leitung. */
enum class BufferProfile(val label: String) {
    FAST("Schnell umschalten"),
    BALANCED("Ausgewogen"),
    STABLE("Stabil (4K)"),
}

enum class LiveFormat(val label: String, val extension: String) {
    TS("MPEG-TS (schneller Start)", "ts"),
    HLS("HLS (m3u8)", "m3u8"),
}

/** Tonausgabe: Formate an den AV-Receiver durchreichen oder immer im Gerät dekodieren (Stereo/PCM). */
enum class AudioOutput(val label: String) {
    AUTO("Automatisch (Durchreichen an Receiver)"),
    PCM("Immer im Gerät dekodieren"),
}

/**
 * Übersetzung von Untertiteln, falls es keine in der Wunschsprache gibt: direkt auf dem Gerät
 * (OPUS-MT, offen lizenziert, ohne Konto und ohne Grenze).
 */
enum class TranslationProvider(val label: String) {
    ON_DEVICE("An (auf dem Gerät, unbegrenzt)"),
    /** Über das Internet (eigener DeepL-Schlüssel): schnell, ohne Rechenlast auf dem Fire TV. */
    DEEPL("DeepL (Internet, schnell)"),
    NONE("Aus"),
}

enum class SubtitleSize(val label: String, val scale: Float) {
    NORMAL("Normal", 1.0f),
    LARGE("Groß", 1.3f),
    XL("Sehr groß", 1.6f),
}

/** Schriftfarbe der Untertitel (ARGB). */
enum class SubtitleColor(val label: String, val argb: Int) {
    WHITE("Weiß", 0xFFFFFFFF.toInt()),
    YELLOW("Gelb", 0xFFFFE14D.toInt()),
    CYAN("Hellblau", 0xFF8FE3FF.toInt()),
}

/** Wie sich die Untertitel vom Bild abheben. */
enum class SubtitleBackground(val label: String) {
    OUTLINE("Schwarzer Rand"),
    SHADOW("Schatten"),
    BOX("Dunkler Kasten"),
}

/** Abstand der Untertitel vom unteren Bildrand (Anteil der Bildhöhe). */
enum class SubtitlePosition(val label: String, val bottomFraction: Float) {
    LOW("Ganz unten", 0.04f),
    NORMAL("Unten", 0.07f),
    HIGH("Etwas höher", 0.15f),
    /**
     * 21:9-Leinwand (Beamer so gezoomt, dass Kinoformat die Leinwand füllt): oben und unten fällt ein Streifen von je
     * ~12,8 % neben die Leinwand. Untertitel daher im sichtbaren 2,39:1-Bereich, knapp über dessen Unterkante.
     */
    CINEMA("Im Kinoformat (21:9-Leinwand)", 0.18f),
}

/**
 * Bildrand ausgleichen: Fernseher mit Overscan und Beamer (Trapezkorrektur, Leinwand-Maske) schneiden den Rand ab.
 * Die ganze App samt Video rückt um diesen Anteil je Seite nach innen, damit Menüs, Uhr und Untertitel sichtbar bleiben.
 */
enum class ScreenMargin(val label: String, val fraction: Float) {
    NONE("Aus", 0f),
    SMALL("2,5 %", 0.025f),
    MEDIUM("5 %", 0.05f),
    LARGE("7,5 %", 0.075f),
    XLARGE("10 %", 0.10f),
}

/** Ton-Bild-Abgleich: Grenzen und Schritt (ms). Mehr als 0,3 s Bildverzögerung hat kein Gerät. */
const val AV_SYNC_MIN_MS = -200
const val AV_SYNC_MAX_MS = 300
const val AV_SYNC_STEP_MS = 20

/** Lesbar: „Aus“, „Ton 40 ms später“, „Ton 20 ms früher“. */
fun avSyncLabel(ms: Int): String = when {
    ms == 0 -> "Aus"
    ms > 0 -> "Ton $ms ms später"
    else -> "Ton ${-ms} ms früher"
}

/** Ton: normal, Nachtmodus (leise Stellen lauter, laute leiser) oder Dialoge hervorheben. */
enum class AudioMode(val label: String) {
    NORMAL("Normal"),
    NIGHT("Nachtmodus"),
    DIALOG("Dialoge verstärken"),
}

data class AppSettings(
    val bufferProfile: BufferProfile = BufferProfile.BALANCED,
    /**
     * Filme zusätzlich auf dem Gerätespeicher vorladen (128–512 MB je nach Puffer). Hilft bei 4K auf Sticks mit wenig RAM,
     * schreibt aber den ganzen Film beim Schauen durch den Speicher – darum Standard aus.
     */
    val filmDiskBuffer: Boolean = false,
    val tunneling: Boolean = false,
    /** Halbbilder (1080i der HD-Sender) auf 50 Bilder/s umrechnen (wie Kodi/mpv). */
    val deinterlace: Boolean = true,
    /** Ton minimal an die Bildwechsel des Displays angleichen (wie Kodi „Wiedergabe mit Anzeige synchronisieren“). */
    val displaySync: Boolean = true,
    /** Live: bei knappem Vorrat kurz mit 97 % Tempo statt anzuhalten. */
    val liveCatchUp: Boolean = true,
    /** Standard an (seit 0.45.4): Deutsches TV hat 25/50 Bilder, der Fire TV gibt sonst 60 Hz aus und das Bild läuft ungleichmäßig. */
    val matchFrameRate: Boolean = true,
    /**
     * Bildrate nur bei Filmen und Serien anpassen, Live-TV bleibt bei der Rate der Menüs: Beamer brauchen für jeden
     * Wechsel der Bildfrequenz oft mehrere Sekunden Schwarzbild.
     */
    val frameRateFilmsOnly: Boolean = false,
    /**
     * Fest 50 Hz (Standard seit 0.72.0): Die App stellt den Fernseher beim Öffnen einmal auf 50 Hz und spielt dann alles
     * damit ab – kein weiterer Wechsel, weder bei Sendern noch bei Filmen. Rückmeldung 17.12.: Fernseher ist durch
     * häufiges Umschalten mehrfach abgestürzt. Gilt nur mit [matchFrameRate] und ohne [frameRateFilmsOnly].
     */
    val frameRateFixed50: Boolean = true,
    /** Filme mit 24 Bildern/s an einem Display mit 50 Hz mit 25 abspielen, siehe [de.ayutv.player.dna.engine.FilmPace]. */
    val filmPace: Boolean = true,
    val liveFormat: LiveFormat = LiveFormat.TS,
    val userAgent: String = DEFAULT_USER_AGENT,
    val zapWithUpDown: Boolean = true,
    /**
     * Hardware-Decoder asynchron ansteuern. Auf Fire OS (Android 9–11) nicht Standard und mit manchen
     * Decodern instabil, daher aus; ab Android 12 nutzt Media3 es ohnehin automatisch.
     */
    val asyncDecoding: Boolean = false,
    val audioOutput: AudioOutput = AudioOutput.AUTO,
    /** Raster-TV-Guide im Menü. Die EPG-Daten werden unabhängig davon für "Jetzt läuft" genutzt. */
    val showGuide: Boolean = true,
    /** Mini-Vorschau: In der Live-TV-Liste läuft der ausgewählte Sender nach kurzer Zeit stumm in der Detailspalte. */
    val livePreview: Boolean = false,
    /** Namensauflösung verschlüsselt (DNS über HTTPS), mit Rückfall auf die normale. */
    val secureDns: Boolean = true,
    /** Flüssige Bedienung: ohne Überblendungen und mit sparsamem Hintergrund (wie auf schwachen Sticks automatisch). */
    val smoothUi: Boolean = false,
    /** Reiter „Apps“: Reihenfolge und ausgeblendete Apps (Kennungen, mit Komma getrennt). */
    val appsOrder: String = "",
    val appsHidden: String = "",
    /** Korrektur für EPGs mit falscher Zeitzone, in Stunden. */
    val epgShiftHours: Int = 0,
    /** Sender ohne Programm beim Anbieter aus einem freien EPG (Deutschland, Österreich, Schweiz) ergänzen. */
    val internetGuide: Boolean = true,
    /** Freies EPG zuerst, der Anbieter füllt nur noch auf (bei Sport oft genauere Angaben, z. B. die Paarung). */
    val preferInternetGuide: Boolean = false,
    /** Nur der eigene TV-Guide (freies EPG); der des Anbieters wird nicht geladen (oft falsche Zeiten). */
    val ownGuideOnly: Boolean = true,
    /** Vereine, deren Spiele automatisch eine Erinnerung bekommen. */
    val followedTeams: Set<String> = emptySet(),
    /** Gleiche Sender in mehreren Qualitäten (SD, HD, 4K, RAW, Backup) als einen Eintrag zeigen. */
    val mergeVariants: Boolean = true,
    /** Länderauswahl wurde schon angeboten (nur einmal von selbst). */
    val countryChoiceDone: Boolean = false,
    /** Sprache, die beim Einschalten der Untertitel gewählt wird (ISO 639-1). */
    val subtitleLanguage: String = "en",
    /** Untertitel sind optional: standardmäßig aus, einschalten im Player über die Menütaste. */
    val subtitlesAutoOn: Boolean = false,
    /**
     * Live-TV: Untertitel der Sender (Videotext, DVB) automatisch zeigen bzw. übersetzen – nur zusammen mit
     * [subtitlesAutoOn]. „Aus“ im Untertitel-Menü eines Senders schaltet das ab (gilt dann für alle Sender).
     */
    val liveSubtitlesAuto: Boolean = true,
    /** Untertitel-Sprache bei Sendern (leer = wie [subtitleLanguage]); im Player über ☰ → Untertitel gewählt. */
    val liveSubtitleLanguage: String = "",
    val subtitleSize: SubtitleSize = SubtitleSize.LARGE,
    val subtitleColor: SubtitleColor = SubtitleColor.WHITE,
    val subtitleBackground: SubtitleBackground = SubtitleBackground.OUTLINE,
    val subtitlePosition: SubtitlePosition = SubtitlePosition.NORMAL,
    val screenMargin: ScreenMargin = ScreenMargin.NONE,
    /** Menüs ohne Hintergrundbild, nur in der Grundfarbe des Designs (schwache Sticks, Beamer). */
    val calmBackground: Boolean = false,
    /** Ton-Bild-Abgleich in ms (positiv: Bild früher / Ton später), je Gerät – Beamer und Fernseher verzögern das Bild. */
    val avSyncMs: Int = 0,
    /** HDR10 im eigenen Software-Decoder (Handy): im HDR-Testbild gewählte Ausgabe, leer = nach SDR umrechnen. */
    val hdrVariant: String = "",
    val audioMode: AudioMode = AudioMode.NORMAL,
    /** Untertitel bei OpenSubtitles suchen, wenn der Film selbst keine passenden hat. */
    val onlineSubtitles: Boolean = true,
    val openSubtitlesKey: String = "",
    val openSubtitlesUser: String = "",
    val openSubtitlesPassword: String = "",
    val translationProvider: TranslationProvider = TranslationProvider.ON_DEVICE,
    /** Live-TV anhalten und zurückspulen: der laufende Sender wird auf dem Gerät zwischengespeichert. */
    val liveTimeshift: Boolean = true,
    /** So viele Minuten Live-TV bleiben zum Zurückspulen gespeichert. */
    val timeshiftMinutes: Int = 30,
    /**
     * Zeitversatz erst beim Anhalten: Live läuft direkt vom Anbieter, zwischengespeichert wird erst ab der Pause (schont
     * Speicher und Gerät; Zurückspulen geht dann nur bis zur Pause). Aus = immer zwischenspeichern.
     */
    val timeshiftOnPause: Boolean = false,
    /** Serien: nach einer Folge startet die nächste nach einem kurzen Countdown. */
    val autoNextEpisode: Boolean = true,
    /** Handy mit mobilen Daten: kleinere Fassung der Sender, adaptive Streams höchstens 720p. */
    val dataSaver: Boolean = true,
    /** Stichwort-Alarm: Sendungen mit diesen Begriffen bekommen automatisch eine Erinnerung. */
    val alertKeywords: Set<String> = emptySet(),
    /** Fernseher nimmt im Heimnetz Befehle vom Handy an (Fernbedienung, Abgleich), nur mit PIN. */
    val phoneRemote: Boolean = true,
    /** Zuletzt gewählte Sprache der Live-Übersetzung: deren Modell wird vorab geladen ("" = noch keine). */
    val lastTranslationTarget: String = "",
    /** In der Ruhezeit Untertitel für „Weiter schauen“ und die nächste Folge vorab holen und übersetzen. */
    val pretranslate: Boolean = false,
    /** Mindestqualität der Sender (bekannt niedrigere werden ausgeblendet). */
    val minQuality: MinQuality = MinQuality.ALL,
    /** Bei doppelt geführten Sendern 4K statt Full HD bevorzugen. */
    val preferUhd: Boolean = false,
    /** Sender, die im Hintergrund-Check wiederholt nicht laufen, ausblenden. */
    val hideBrokenChannels: Boolean = false,
    /** In der Ruhezeit prüfen, welche Fassung doppelter Sender läuft und wie gut. */
    val channelCheck: Boolean = true,
    /** Ruhebildschirm (Uhr, Poster) nach einigen Minuten ohne Bedienung im Menü. */
    val ambient: Boolean = true,
    /** Lautstärke zwischen Sendern und Sendungen angleichen. */
    val loudnessLevel: Boolean = false,
    /** Weiterschauen und Lieblingssender auf der Fire-TV-Startseite. */
    val fireTvHome: Boolean = true,
    /** Protokolle, Suchen und Reste bei jedem Schließen löschen (siehe [Traces]). */
    val wipeOnClose: Boolean = true,
    /** Aussehen der Menüs. */
    val uiTheme: de.ayutv.ui.theme.UiTheme = de.ayutv.ui.theme.UiTheme.PRESTIGE,
    val accent: de.ayutv.ui.theme.AccentChoice = de.ayutv.ui.theme.AccentChoice.DESIGN,
    /** Proxy nur für DnA-TV: aus, für alles oder nur für ausgewählte Playlists. */
    val proxyMode: ProxyMode = ProxyMode.OFF,
    val proxyType: ProxyType = ProxyType.HTTP,
    val proxyHost: String = "",
    val proxyPort: Int = 0,
    val proxyUser: String = "",
    val proxyPassword: String = "",
    /** IDs der Playlists, die über den Proxy laufen (bei [ProxyMode.SELECTED]). */
    val proxyPlaylists: Set<String> = emptySet(),
    /**
     * Videostreams über den Proxy (Standard). Aus: nur Anmeldung, Listen und TV-Guide laufen über den Proxy, die Videos
     * direkt. Viele Proxys liefern nur 10–20 Mbit/s, zu wenig für 4K.
     */
    val proxyStreams: Boolean = true,
    /** Auch OpenSubtitles und DeepL über den Proxy (Standard, bei „Alle Verbindungen“). Aus: diese beiden direkt. */
    val proxySubtitles: Boolean = true,
    /** Welche Proxys: nur Proxy 1, nur Proxy 2 oder beide als Kette (DnA-TV → Proxy 1 → Proxy 2 → Anbieter). */
    val proxyRoute: ProxyRoute = ProxyRoute.FIRST,
    /** „Nur verschlüsselt“ mit VPN: Proxys, die nur offen übertragen, trotzdem benutzen (sonst ruhen sie). */
    val proxyEvenOpen: Boolean = true,
    /** „Gilt für“: alle Verbindungen oder nur ausgewählte Playlists (bleibt gemerkt, solange der Proxy aus ist). */
    val proxyScope: ProxyMode = ProxyMode.ALL,
    val proxy2Type: ProxyType = ProxyType.HTTP,
    val proxy2Host: String = "",
    val proxy2Port: Int = 0,
    val proxy2User: String = "",
    val proxy2Password: String = "",
    /** VPN-Tunnel (WireGuard) für alles, was DnA-TV ins Internet schickt; [tunnelConfig] = Datei des VPN-Anbieters. */
    val tunnelOn: Boolean = false,
    val tunnelConfig: String = "",
    /** Läuft auf dem Gerät ein VPN (NordVPN, CyberGhost …): ohne es nichts senden. */
    val vpnGuard: de.ayutv.data.net.VpnGuard = de.ayutv.data.net.VpnGuard.AUTO,
    /** Unverschlüsselte Verbindungen ganz verbieten (außer durch den Tunnel). */
    val onlyEncrypted: Boolean = false,
    /** „Durchgehend“: auch durch ein VPN nichts ohne HTTPS, siehe [encryption]. */
    val encryptedThroughout: Boolean = false,
    /** Eigener DeepL-API-Schlüssel (Free endet auf „:fx“). */
    val deeplKey: String = "",
) {
    /** Auf der Startseite des Fire TV stünde offen, was man schaut: nicht, solange Spuren gelöscht werden. */
    val homeRow: Boolean get() = fireTvHome && !wipeOnClose

    val proxyConfig: ProxyConfig
        get() = ProxyConfig(
            proxyMode, proxyType, proxyHost.trim(), proxyPort, proxyUser.trim(), proxyPassword,
            proxyPlaylists.mapNotNull { it.toLongOrNull() }.toSet(),
            route = proxyRoute,
            second = de.ayutv.data.net.ProxyHop(proxy2Type, proxy2Host.trim(), proxy2Port, proxy2User.trim(), proxy2Password),
            subtitles = proxySubtitles,
            streams = proxyStreams,
            evenOpen = proxyEvenOpen,
        )

    /** Einstellung „Proxy“: „Aus“, „Nur Proxy 1“, „Nur Proxy 2“ oder „Proxy 1 + Proxy 2“. */
    val proxyChoiceLabel: String get() = if (proxyMode == ProxyMode.OFF) ProxyMode.OFF.label else proxyRoute.label

    /** Nächste Wahl: Aus → Nur Proxy 1 → Nur Proxy 2 → Proxy 1 + Proxy 2 → Aus. */
    fun nextProxyChoice(): AppSettings = when {
        proxyMode == ProxyMode.OFF -> copy(proxyMode = proxyScope.takeIf { it != ProxyMode.OFF } ?: ProxyMode.ALL, proxyRoute = ProxyRoute.FIRST)
        proxyRoute == ProxyRoute.FIRST -> copy(proxyRoute = ProxyRoute.SECOND)
        proxyRoute == ProxyRoute.SECOND -> copy(proxyRoute = ProxyRoute.CHAIN)
        else -> copy(proxyMode = ProxyMode.OFF)
    }

    /** „Gilt für“ umschalten: alle Verbindungen ↔ nur ausgewählte Playlists (ändert nichts, solange der Proxy aus ist). */
    fun nextProxyScope(): AppSettings {
        val scope = if (proxyScope == ProxyMode.SELECTED) ProxyMode.ALL else ProxyMode.SELECTED
        return copy(proxyScope = scope, proxyMode = if (proxyMode == ProxyMode.OFF) ProxyMode.OFF else scope)
    }

    /** Nur der eigene Schlüssel des Nutzers (die App bringt keinen mit). */
    val openSubtitlesApiKey: String get() = openSubtitlesKey.trim()
    val encryption: de.ayutv.data.net.OnlyEncrypted get() = de.ayutv.data.net.OnlyEncrypted.of(onlyEncrypted, encryptedThroughout)
    fun withEncryption(next: de.ayutv.data.net.OnlyEncrypted): AppSettings =
        copy(onlyEncrypted = next != de.ayutv.data.net.OnlyEncrypted.OFF, encryptedThroughout = next == de.ayutv.data.net.OnlyEncrypted.THROUGHOUT)

    /** Was davon das Schutzschild betrifft ([de.ayutv.data.net.Shield]). */
    val shield: de.ayutv.data.net.Shield.Choice get() = de.ayutv.data.net.Shield.Choice(
        encryption, secureDns, vpnGuard, wipeOnClose, proxyMode != ProxyMode.OFF, proxyMode == ProxyMode.ALL, proxyStreams, proxySubtitles,
    )
    fun withShield(next: de.ayutv.data.net.Shield.Choice): AppSettings = withEncryption(next.encryption).copy(
        secureDns = next.secureDns, vpnGuard = next.vpnGuard, wipeOnClose = next.wipe, proxyStreams = next.proxyStreams, proxySubtitles = next.proxySubtitles,
        proxyMode = if (next.proxy && next.proxyAll) ProxyMode.ALL else proxyMode, proxyScope = if (next.proxy && next.proxyAll) ProxyMode.ALL else proxyScope,
    )
    val onlineSubtitlesEnabled: Boolean get() = onlineSubtitles && openSubtitlesApiKey.isNotBlank()
    val translationEnabled: Boolean get() = translationProvider != TranslationProvider.NONE

    companion object {
        const val DEFAULT_USER_AGENT = USUAL_USER_AGENT
    }
}

/** Die Einstellungen der App (verschlüsselt, siehe [SealedSettings]). */
val Context.settingsDataStore: androidx.datastore.core.DataStore<Preferences> get() = SealedSettings.of(this)

private const val SEARCH_HISTORY_SIZE = 12

/** Wählbare Länge des Zwischenspeichers für Live-TV. */
val TIMESHIFT_MINUTES = listOf(15, 30, 60, 90)

class SettingsStore(private val context: Context) {
    private object Keys {
        val buffer = stringPreferencesKey("buffer_profile")
        val filmDiskBuffer = booleanPreferencesKey("film_disk_buffer")
        val tunneling = booleanPreferencesKey("tunneling")
        val deinterlace = booleanPreferencesKey("deinterlace")
        val displaySync = booleanPreferencesKey("display_sync")
        val liveCatchUp = booleanPreferencesKey("live_catch_up")
        val afr = booleanPreferencesKey("match_frame_rate_v2")
        val afrFilmsOnly = booleanPreferencesKey("match_frame_rate_films_only")
        val afrFixed50 = booleanPreferencesKey("match_frame_rate_fixed_50")
        val filmPace = booleanPreferencesKey("film_pace_50")
        val liveFormat = stringPreferencesKey("live_format")
        val userAgent = stringPreferencesKey("user_agent")
        val zap = booleanPreferencesKey("zap_up_down")
        val epgShift = intPreferencesKey("epg_shift_hours")
        val internetGuide = booleanPreferencesKey("internet_guide")
        val preferInternetGuide = booleanPreferencesKey("prefer_internet_guide")
        val ownGuideOnly = booleanPreferencesKey("own_guide_only")
        val followedTeams = stringSetPreferencesKey("followed_teams")
        val mergeVariants = booleanPreferencesKey("merge_variants")
        val countryChoiceDone = booleanPreferencesKey("country_choice_done")
        val asyncDecoding = booleanPreferencesKey("async_decoding_v2")
        val audioOutput = stringPreferencesKey("audio_output")
        val showGuide = booleanPreferencesKey("show_guide")
        val livePreview = booleanPreferencesKey("live_preview")
        val secureDns = booleanPreferencesKey("secure_dns")
        val smoothUi = booleanPreferencesKey("smooth_ui")
        val appsOrder = stringPreferencesKey("apps_order")
        val appsHidden = stringPreferencesKey("apps_hidden")
        val subLang = stringPreferencesKey("subtitle_language_code")
        val subAuto = booleanPreferencesKey("subtitles_auto_on")
        val liveSubAuto = booleanPreferencesKey("live_subtitles_auto")
        val liveSubLang = stringPreferencesKey("live_subtitle_language")
        val provider = stringPreferencesKey("translation_provider")
        val subSize = stringPreferencesKey("subtitle_size")
        val subColor = stringPreferencesKey("subtitle_color")
        val subBackground = stringPreferencesKey("subtitle_background")
        val subPosition = stringPreferencesKey("subtitle_position")
        val screenMargin = stringPreferencesKey("screen_margin")
        val calmBackground = booleanPreferencesKey("calm_background")
        val avSyncMs = intPreferencesKey("av_sync_ms")
        val hdrVariant = stringPreferencesKey("hdr_variant")
        val audioMode = stringPreferencesKey("audio_mode")
        val osKey = stringPreferencesKey("opensubtitles_key")
        val osOn = booleanPreferencesKey("opensubtitles_on")
        val osUser = stringPreferencesKey("opensubtitles_user")
        val osPassword = stringPreferencesKey("opensubtitles_password")
        val timeshift = booleanPreferencesKey("live_timeshift")
        val timeshiftMinutes = intPreferencesKey("timeshift_minutes")
        val timeshiftOnPause = booleanPreferencesKey("timeshift_on_pause")
        val autoNext = booleanPreferencesKey("auto_next_episode")
        val dataSaver = booleanPreferencesKey("data_saver")
        val alertKeywords = stringSetPreferencesKey("alert_keywords")
        val phoneRemote = booleanPreferencesKey("phone_remote")
        // Neuer Schlüssel (0.36): Vorbereiten im Hintergrund ist für alle erst einmal aus, auch wer es nie umgestellt hat.
        val pretranslate = booleanPreferencesKey("pretranslate_on")
        val uiTheme = stringPreferencesKey("ui_theme")
        /** 1 = neues Standard-Design Prestige (0.47) einmal für alle eingeschaltet; danach gilt wieder die eigene Wahl. */
        val designVersion = intPreferencesKey("design_version")
        val accent = stringPreferencesKey("accent")
        val minQuality = stringPreferencesKey("min_quality")
        val preferUhd = booleanPreferencesKey("prefer_uhd")
        val hideBroken = booleanPreferencesKey("hide_broken_channels")
        val channelCheck = booleanPreferencesKey("channel_check")
        val ambient = booleanPreferencesKey("ambient_screen")
        val loudnessLevel = booleanPreferencesKey("loudness_level")
        val fireTvHome = booleanPreferencesKey("fire_tv_home")
        val wipeOnClose = booleanPreferencesKey("wipe_on_close")
        val lastTranslationTarget = stringPreferencesKey("last_translation_target")
        val proxyMode = stringPreferencesKey("proxy_mode")
        val proxyType = stringPreferencesKey("proxy_type")
        val proxyHost = stringPreferencesKey("proxy_host")
        val proxyPort = intPreferencesKey("proxy_port")
        val proxyUser = stringPreferencesKey("proxy_user")
        val proxyPassword = stringPreferencesKey("proxy_password")
        val proxyPlaylists = stringSetPreferencesKey("proxy_playlists")
        val proxyStreams = booleanPreferencesKey("proxy_streams")
        val proxySubtitles = booleanPreferencesKey("proxy_subtitles")
        /** Bis 0.80.4 „proxy_even_open“: Dort stand nach jeder Änderung irgendeiner Einstellung „Ruhen“, ohne dass es jemand gewählt hatte. Das zählt nicht. */
        val proxyEvenOpen = booleanPreferencesKey("proxy_use_open")
        /** Nur noch zum Lesen älterer Stände (Kette ein/aus), ersetzt durch [proxyRoute]. */
        val proxyChain = booleanPreferencesKey("proxy_chain")
        val proxyRoute = stringPreferencesKey("proxy_route")
        val proxyScope = stringPreferencesKey("proxy_scope")
        val proxy2Type = stringPreferencesKey("proxy2_type")
        val proxy2Host = stringPreferencesKey("proxy2_host")
        val proxy2Port = intPreferencesKey("proxy2_port")
        val proxy2User = stringPreferencesKey("proxy2_user")
        val proxy2Password = stringPreferencesKey("proxy2_password")
        val deeplKey = stringPreferencesKey("deepl_key")
        val tunnelOn = booleanPreferencesKey("tunnel_on")
        val tunnelConfig = stringPreferencesKey("tunnel_config")
        val vpnGuard = stringPreferencesKey("vpn_guard")
        val onlyEncrypted = booleanPreferencesKey("only_encrypted")
        val encryptedThroughout = booleanPreferencesKey("encrypted_throughout")

        /** Verschlüsselt gespeicherte Werte (in Sicherungen im Klartext, der Schlüssel gilt nur auf diesem Gerät). */
        val secrets = setOf(osPassword, proxyPassword, proxy2Password, deeplKey, tunnelConfig)
    }

    // Nicht im Hauptthread: Passwörter entschlüsselt der Keystore des Geräts, und der antwortet langsam, wenn das Gerät zu tun hat
    // (Kurzbericht 24.12.: 77 ms, in denen die Menüs standen).
    val settings: Flow<AppSettings> = context.settingsDataStore.data.map { it.toSettings() }
        .flowOn(kotlinx.coroutines.Dispatchers.Default)

    private val searchHistoryKey = stringPreferencesKey("search_history")

    /** Letzte Suchbegriffe, neueste zuerst. */
    val searchHistory: Flow<List<String>> = context.settingsDataStore.data.map { prefs ->
        prefs[searchHistoryKey].orEmpty().split('\n').filter { it.isNotBlank() }
    }

    suspend fun rememberSearch(query: String) {
        val q = query.trim().takeIf { it.length >= 2 } ?: return
        context.settingsDataStore.edit { prefs ->
            val old = prefs[searchHistoryKey].orEmpty().split('\n').filter { it.isNotBlank() }
            prefs[searchHistoryKey] = (listOf(q) + old.filterNot { it.equals(q, ignoreCase = true) })
                .take(SEARCH_HISTORY_SIZE).joinToString("\n")
        }
    }

    suspend fun clearSearchHistory(): Unit = toTheEnd {
        context.settingsDataStore.edit { it.remove(searchHistoryKey) }
    }

    suspend fun current(): AppSettings = settings.first()

    /** Zuletzt gelesener Stand, für das erste Bild einer Seite; null, solange noch keiner da ist (hält [de.ayutv.AppContainer] aktuell). */
    @Volatile var latest: AppSettings? = null

    /** Jede Änderung in die zweite Fassung übernehmen (läuft dauernd, siehe [SettingsBackup]). */
    suspend fun keepBackup() = context.settingsDataStore.data.collectLatest { prefs ->
        // Mehrere Änderungen hintereinander nur einmal schreiben.
        delay(2_000)
        attempt { withContext(Dispatchers.IO) { SettingsBackup.save(prefs, SettingsBackup.file(context)) } }
            .onFailure { de.ayutv.Log.w("AyuSettings", "Zweite Fassung", it) }
    }

    /** Die Einstellungen aus der zweiten Fassung (falls sich die eigentlichen gar nicht lesen lassen). */
    suspend fun fromBackup(): AppSettings? = SettingsBackup.read(SettingsBackup.file(context))?.toSettings()

    /** Alle gespeicherten Einstellungen nach Typ (für die Sicherung). */
    suspend fun export(): Map<String, Map<String, Any>> {
        val prefs = context.settingsDataStore.data.first().asMap()
        val out = linkedMapOf<String, MutableMap<String, Any>>()
        for ((key, value) in prefs) {
            // Kindersicherung bleibt auf dem Gerät: Eine Sicherung soll sie nicht aushebeln.
            if (key.name.startsWith("parental_")) continue
            val type = when (value) {
                is Boolean -> "booleans"
                is Int -> "ints"
                is Long -> "longs"
                is String -> "strings"
                is Set<*> -> "stringSets"
                else -> continue
            }
            // Passwörter im Klartext: Der Schlüssel des Keystores gilt nur auf diesem Gerät.
            val portable = if (Keys.secrets.any { it.name == key.name }) Credentials.reveal(value as? String).orEmpty() else value
            out.getOrPut(type) { linkedMapOf() }[key.name] = portable
        }
        return out
    }

    /** Einstellungen aus einer Sicherung übernehmen (unbekannte Einträge bleiben, wie sie sind). */
    suspend fun import(values: Map<String, Map<String, Any>>) {
        fun <T> Map<String, T>.allowed() = filterKeys { !it.startsWith("parental_") }
        context.settingsDataStore.edit { prefs ->
            values["booleans"]?.allowed()?.forEach { (k, v) -> (v as? Boolean)?.let { prefs[booleanPreferencesKey(k)] = it } }
            values["ints"]?.allowed()?.forEach { (k, v) -> (v as? Number)?.let { prefs[intPreferencesKey(k)] = it.toInt() } }
            values["longs"]?.allowed()?.forEach { (k, v) -> (v as? Number)?.let { prefs[longPreferencesKey(k)] = it.toLong() } }
            values["strings"]?.allowed()?.forEach { (k, v) ->
                (v as? String)?.let { prefs[stringPreferencesKey(k)] = if (Keys.secrets.any { s -> s.name == k }) Credentials.protect(it).orEmpty() else it }
            }
            values["stringSets"]?.allowed()?.forEach { (k, v) ->
                (v as? Collection<*>)?.let { prefs[stringSetPreferencesKey(k)] = it.filterIsInstance<String>().toSet() }
            }
        }
    }

    /** Einmalig: ein unverschlüsselt gespeichertes Passwort (ältere Versionen) verschlüsseln. */
    suspend fun protectStoredSecrets() {
        context.settingsDataStore.edit { prefs ->
            for (key in Keys.secrets) {
                val stored = prefs[key]
                if (!stored.isNullOrEmpty() && !Credentials.isProtected(stored)) prefs[key] = Credentials.protect(stored).orEmpty()
            }
        }
    }

    suspend fun update(transform: (AppSettings) -> AppSettings): Unit = toTheEnd {
        context.settingsDataStore.edit { prefs ->
            val before = prefs.toSettings()
            val next = transform(before)
            // Unveränderte Geheimnisse nicht anfassen: Antwortet der Keystore gerade nicht (kurz nach dem Einschalten kommt das
            // vor), liest sich das Passwort als leer – und jede andere Änderung hätte es damit endgültig gelöscht.
            fun secret(key: Preferences.Key<String>, old: String, new: String) {
                if (new != old) prefs[key] = Credentials.protect(new).orEmpty()
            }
            prefs[Keys.buffer] = next.bufferProfile.name
            prefs[Keys.filmDiskBuffer] = next.filmDiskBuffer
            prefs[Keys.tunneling] = next.tunneling
            prefs[Keys.deinterlace] = next.deinterlace
            prefs[Keys.displaySync] = next.displaySync
            prefs[Keys.liveCatchUp] = next.liveCatchUp
            prefs[Keys.afr] = next.matchFrameRate
            prefs[Keys.afrFilmsOnly] = next.frameRateFilmsOnly
            prefs[Keys.afrFixed50] = next.frameRateFixed50
            prefs[Keys.filmPace] = next.filmPace
            prefs[Keys.liveFormat] = next.liveFormat.name
            prefs[Keys.userAgent] = next.userAgent
            prefs[Keys.zap] = next.zapWithUpDown
            prefs[Keys.epgShift] = next.epgShiftHours
            prefs[Keys.internetGuide] = next.internetGuide
            prefs[Keys.preferInternetGuide] = next.preferInternetGuide
            prefs[Keys.ownGuideOnly] = next.ownGuideOnly
            prefs[Keys.followedTeams] = next.followedTeams
            prefs[Keys.mergeVariants] = next.mergeVariants
            prefs[Keys.countryChoiceDone] = next.countryChoiceDone
            prefs[Keys.asyncDecoding] = next.asyncDecoding
            prefs[Keys.audioOutput] = next.audioOutput.name
            prefs[Keys.showGuide] = next.showGuide
            prefs[Keys.livePreview] = next.livePreview
            prefs[Keys.secureDns] = next.secureDns
            prefs[Keys.smoothUi] = next.smoothUi
            prefs[Keys.appsOrder] = next.appsOrder
            prefs[Keys.appsHidden] = next.appsHidden
            prefs[Keys.subLang] = next.subtitleLanguage
            prefs[Keys.subAuto] = next.subtitlesAutoOn
            prefs[Keys.liveSubAuto] = next.liveSubtitlesAuto
            prefs[Keys.liveSubLang] = next.liveSubtitleLanguage
            prefs[Keys.provider] = next.translationProvider.name
            prefs[Keys.subSize] = next.subtitleSize.name
            prefs[Keys.subColor] = next.subtitleColor.name
            prefs[Keys.subBackground] = next.subtitleBackground.name
            prefs[Keys.subPosition] = next.subtitlePosition.name
            prefs[Keys.screenMargin] = next.screenMargin.name
            prefs[Keys.calmBackground] = next.calmBackground
            prefs[Keys.avSyncMs] = next.avSyncMs.coerceIn(AV_SYNC_MIN_MS, AV_SYNC_MAX_MS)
            prefs[Keys.hdrVariant] = next.hdrVariant
            prefs[Keys.audioMode] = next.audioMode.name
            prefs[Keys.osKey] = next.openSubtitlesKey.trim()
            prefs[Keys.osOn] = next.onlineSubtitles
            prefs[Keys.osUser] = next.openSubtitlesUser.trim()
            secret(Keys.osPassword, before.openSubtitlesPassword, next.openSubtitlesPassword)
            prefs[Keys.timeshift] = next.liveTimeshift
            prefs[Keys.timeshiftMinutes] = next.timeshiftMinutes
            prefs[Keys.timeshiftOnPause] = next.timeshiftOnPause
            prefs[Keys.autoNext] = next.autoNextEpisode
            prefs[Keys.dataSaver] = next.dataSaver
            prefs[Keys.alertKeywords] = next.alertKeywords
            prefs[Keys.phoneRemote] = next.phoneRemote
            prefs[Keys.lastTranslationTarget] = next.lastTranslationTarget
            prefs[Keys.pretranslate] = next.pretranslate
            prefs[Keys.uiTheme] = next.uiTheme.name
            prefs[Keys.designVersion] = DESIGN_VERSION
            prefs[Keys.accent] = next.accent.name
            prefs[Keys.minQuality] = next.minQuality.name
            prefs[Keys.preferUhd] = next.preferUhd
            prefs[Keys.hideBroken] = next.hideBrokenChannels
            prefs[Keys.channelCheck] = next.channelCheck
            prefs[Keys.ambient] = next.ambient
            prefs[Keys.loudnessLevel] = next.loudnessLevel
            prefs[Keys.fireTvHome] = next.fireTvHome
            prefs[Keys.wipeOnClose] = next.wipeOnClose
            prefs[Keys.proxyMode] = next.proxyMode.name
            prefs[Keys.proxyType] = next.proxyType.name
            prefs[Keys.proxyHost] = next.proxyHost.trim()
            prefs[Keys.proxyPort] = next.proxyPort
            prefs[Keys.proxyUser] = next.proxyUser.trim()
            secret(Keys.proxyPassword, before.proxyPassword, next.proxyPassword)
            prefs[Keys.proxyPlaylists] = next.proxyPlaylists
            prefs[Keys.proxyStreams] = next.proxyStreams
            prefs[Keys.proxySubtitles] = next.proxySubtitles
            prefs[Keys.proxyEvenOpen] = next.proxyEvenOpen
            prefs[Keys.proxyRoute] = next.proxyRoute.name
            // Bei eingeschaltetem Proxy ist „Gilt für“ der Modus selbst (auch wenn er von woanders kam, z. B. Handy-Einrichtung).
            prefs[Keys.proxyScope] = (if (next.proxyMode != ProxyMode.OFF) next.proxyMode else next.proxyScope).name
            prefs.remove(Keys.proxyChain)
            prefs[Keys.proxy2Type] = next.proxy2Type.name
            prefs[Keys.proxy2Host] = next.proxy2Host.trim()
            prefs[Keys.proxy2Port] = next.proxy2Port
            prefs[Keys.proxy2User] = next.proxy2User.trim()
            secret(Keys.proxy2Password, before.proxy2Password, next.proxy2Password)
            prefs[Keys.tunnelOn] = next.tunnelOn
            secret(Keys.tunnelConfig, before.tunnelConfig, next.tunnelConfig)
            prefs[Keys.vpnGuard] = next.vpnGuard.name
            prefs[Keys.onlyEncrypted] = next.onlyEncrypted
            prefs[Keys.encryptedThroughout] = next.encryptedThroughout
            secret(Keys.deeplKey, before.deeplKey, next.deeplKey.trim())
        }
    }

    private fun Preferences.toSettings() = AppSettings(
        bufferProfile = enumOrDefault(this[Keys.buffer], BufferProfile.BALANCED),
        filmDiskBuffer = this[Keys.filmDiskBuffer] ?: false,
        // Ohne Schalter mehr (Einstellungen verschlankt, 0.61.36): immer die empfohlene Voreinstellung.
        tunneling = false,
        deinterlace = this[Keys.deinterlace] ?: true,
        displaySync = true,
        liveCatchUp = true,
        matchFrameRate = this[Keys.afr] ?: true,
        frameRateFilmsOnly = this[Keys.afrFilmsOnly] ?: false,
        frameRateFixed50 = this[Keys.afrFixed50] ?: true,
        filmPace = this[Keys.filmPace] ?: true,
        liveFormat = enumOrDefault(this[Keys.liveFormat], LiveFormat.TS),
        userAgent = this[Keys.userAgent]?.takeIf { it.isNotBlank() } ?: AppSettings.DEFAULT_USER_AGENT,
        zapWithUpDown = this[Keys.zap] ?: true,
        epgShiftHours = this[Keys.epgShift] ?: 0,
        internetGuide = this[Keys.internetGuide] ?: true,
        preferInternetGuide = this[Keys.preferInternetGuide] ?: false,
        ownGuideOnly = this[Keys.ownGuideOnly] ?: true,
        followedTeams = this[Keys.followedTeams] ?: emptySet(),
        mergeVariants = this[Keys.mergeVariants] ?: true,
        countryChoiceDone = this[Keys.countryChoiceDone] ?: false,
        asyncDecoding = this[Keys.asyncDecoding] ?: false,
        audioOutput = enumOrDefault(this[Keys.audioOutput], AudioOutput.AUTO),
        showGuide = this[Keys.showGuide] ?: true,
        livePreview = this[Keys.livePreview] ?: false,
        secureDns = this[Keys.secureDns] ?: true,
        smoothUi = this[Keys.smoothUi] ?: false,
        appsOrder = this[Keys.appsOrder] ?: "",
        appsHidden = this[Keys.appsHidden] ?: "",
        subtitleLanguage = this[Keys.subLang]?.takeIf { Languages.of(it) != null } ?: "en",
        subtitlesAutoOn = this[Keys.subAuto] ?: false,
        liveSubtitlesAuto = this[Keys.liveSubAuto] ?: true,
        liveSubtitleLanguage = this[Keys.liveSubLang]?.takeIf { Languages.of(it) != null } ?: "",
        translationProvider = enumOrDefault(this[Keys.provider], TranslationProvider.ON_DEVICE),
        subtitleSize = enumOrDefault(this[Keys.subSize], SubtitleSize.LARGE),
        subtitleColor = enumOrDefault(this[Keys.subColor], SubtitleColor.WHITE),
        subtitleBackground = enumOrDefault(this[Keys.subBackground], SubtitleBackground.OUTLINE),
        subtitlePosition = enumOrDefault(this[Keys.subPosition], SubtitlePosition.NORMAL),
        screenMargin = enumOrDefault(this[Keys.screenMargin], ScreenMargin.NONE),
        calmBackground = this[Keys.calmBackground] ?: false,
        avSyncMs = (this[Keys.avSyncMs] ?: 0).coerceIn(AV_SYNC_MIN_MS, AV_SYNC_MAX_MS),
        hdrVariant = this[Keys.hdrVariant].orEmpty(),
        audioMode = enumOrDefault(this[Keys.audioMode], AudioMode.NORMAL),
        openSubtitlesKey = this[Keys.osKey].orEmpty(),
        onlineSubtitles = this[Keys.osOn] ?: true,
        openSubtitlesUser = this[Keys.osUser].orEmpty(),
        openSubtitlesPassword = Credentials.reveal(this[Keys.osPassword]).orEmpty(),
        liveTimeshift = this[Keys.timeshift] ?: true,
        timeshiftMinutes = this[Keys.timeshiftMinutes]?.takeIf { it in TIMESHIFT_MINUTES } ?: 30,
        timeshiftOnPause = this[Keys.timeshiftOnPause] ?: false,
        autoNextEpisode = this[Keys.autoNext] ?: true,
        dataSaver = this[Keys.dataSaver] ?: true,
        alertKeywords = this[Keys.alertKeywords] ?: emptySet(),
        phoneRemote = this[Keys.phoneRemote] ?: true,
        lastTranslationTarget = this[Keys.lastTranslationTarget].orEmpty(),
        pretranslate = this[Keys.pretranslate] ?: false,
        // Mit 0.47 einmal für alle das neue Design Prestige; wer danach ein anderes wählt, behält es.
        uiTheme = if ((this[Keys.designVersion] ?: 0) < DESIGN_VERSION) de.ayutv.ui.theme.UiTheme.PRESTIGE
            else enumOrDefault(this[Keys.uiTheme], de.ayutv.ui.theme.UiTheme.PRESTIGE),
        accent = enumOrDefault(this[Keys.accent], de.ayutv.ui.theme.AccentChoice.DESIGN),
        minQuality = enumOrDefault(this[Keys.minQuality], MinQuality.ALL),
        // Ab Werk 4K, wenn das Gerät 4K dekodieren kann (4K bleibt 4K); wer umstellt, behält seine Wahl.
        preferUhd = this[Keys.preferUhd] ?: DeviceInfo.decodes4k,
        hideBrokenChannels = this[Keys.hideBroken] ?: false,
        channelCheck = this[Keys.channelCheck] ?: true,
        ambient = this[Keys.ambient] ?: true,
        loudnessLevel = this[Keys.loudnessLevel] ?: false,
        fireTvHome = this[Keys.fireTvHome] ?: true,
        wipeOnClose = this[Keys.wipeOnClose] ?: true,
        proxyMode = enumOrDefault(this[Keys.proxyMode], ProxyMode.OFF),
        proxyStreams = this[Keys.proxyStreams] ?: true,
        proxySubtitles = this[Keys.proxySubtitles] ?: true,
        proxyEvenOpen = this[Keys.proxyEvenOpen] ?: true,
        proxyType = enumOrDefault(this[Keys.proxyType], ProxyType.HTTP),
        proxyHost = this[Keys.proxyHost].orEmpty(),
        proxyPort = this[Keys.proxyPort] ?: 0,
        proxyUser = this[Keys.proxyUser].orEmpty(),
        proxyPassword = Credentials.reveal(this[Keys.proxyPassword]).orEmpty(),
        proxyPlaylists = this[Keys.proxyPlaylists] ?: emptySet(),
        proxyRoute = enumOrDefault(this[Keys.proxyRoute], if (this[Keys.proxyChain] == true) ProxyRoute.CHAIN else ProxyRoute.FIRST),
        // Ältere Stände ohne „Gilt für“: aus dem Modus (nur ausgewählte Playlists bleibt so).
        proxyScope = enumOrDefault(this[Keys.proxyScope], ProxyMode.OFF).takeIf { it != ProxyMode.OFF }
            ?: if (enumOrDefault(this[Keys.proxyMode], ProxyMode.OFF) == ProxyMode.SELECTED) ProxyMode.SELECTED else ProxyMode.ALL,
        proxy2Type = enumOrDefault(this[Keys.proxy2Type], ProxyType.HTTP),
        proxy2Host = this[Keys.proxy2Host].orEmpty(),
        proxy2Port = this[Keys.proxy2Port] ?: 0,
        proxy2User = this[Keys.proxy2User].orEmpty(),
        proxy2Password = Credentials.reveal(this[Keys.proxy2Password]).orEmpty(),
        tunnelOn = this[Keys.tunnelOn] ?: false,
        tunnelConfig = Credentials.reveal(this[Keys.tunnelConfig]).orEmpty(),
        vpnGuard = enumOrDefault(this[Keys.vpnGuard], de.ayutv.data.net.VpnGuard.AUTO),
        onlyEncrypted = this[Keys.onlyEncrypted] ?: false,
        encryptedThroughout = this[Keys.encryptedThroughout] ?: false,
        deeplKey = Credentials.reveal(this[Keys.deeplKey]).orEmpty(),
    )

    private inline fun <reified T : Enum<T>> enumOrDefault(name: String?, default: T): T =
        enumValues<T>().firstOrNull { it.name == name } ?: default
}

/** Version des Standard-Designs: Steigt sie, bekommen alle einmal das neue Standard-Design. */
private const val DESIGN_VERSION = 1
