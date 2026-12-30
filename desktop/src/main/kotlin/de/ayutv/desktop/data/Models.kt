package de.ayutv.desktop.data

import de.ayutv.data.MinQuality
import de.ayutv.data.net.OnlyEncrypted
import de.ayutv.data.net.VpnGuard
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

/** Art einer Playlist: M3U-Adresse oder Xtream-Codes-Zugang. */
enum class PlaylistType { M3U, XTREAM }

@Serializable
data class Playlist(
    val id: Long,
    val name: String,
    val type: PlaylistType,
    val url: String,
    val username: String? = null,
    val password: String? = null,
    val epgUrl: String? = null,
    val enabled: Boolean = true,
    val lastSync: Long = 0,
    /** Zeitzone des Xtream-Servers (für Archiv-Adressen). */
    val timezone: String? = null,
)

/**
 * Sender. Die Schlüssel sind dieselben wie in der Fire-TV-App („<Playlist>:c:<Stream>“ bzw. bei M3U
 * „<Playlist>:c:<Kennung oder Name>:<Adresse>“), damit Favoriten und Gruppen aus einer Sicherung passen.
 */
@Serializable
data class Channel(
    val key: String,
    val playlistId: Long,
    val name: String,
    val group: String,
    val logo: String? = null,
    val url: String,
    val epgId: String? = null,
    val number: Int = 0,
    val catchupDays: Int = 0,
    /** Archiv-Art aus der M3U (catchup="append|shift|flussonic|…") und Vorlage (catchup-source). */
    val catchupType: String? = null,
    val catchupSource: String? = null,
)

@Serializable
data class Movie(
    val key: String,
    val playlistId: Long,
    val name: String,
    val category: String,
    val poster: String? = null,
    val rating: String? = null,
    val url: String,
    val added: Long = 0,
)

@Serializable
data class Series(
    val key: String,
    val playlistId: Long,
    val seriesId: String,
    val name: String,
    val category: String,
    val cover: String? = null,
    val plot: String? = null,
    val rating: String? = null,
    val added: Long = 0,
)

@Serializable
data class Programme(
    val start: Long,
    val stop: Long,
    val title: String,
    val subtitle: String? = null,
    val description: String? = null,
    val category: String? = null,
    /** Wiederholung (1), live (2), Erstausstrahlung (4) laut TV-Guide. */
    val flags: Int = 0,
)

/** Titel für TV-Guide, Senderliste und Vorschau; bei Sport mit der Partie vorn (wie auf dem Fire TV). */
fun Programme.display(): String = de.ayutv.data.parse.ProgrammeText.display(title, subtitle, description, category, start, stop)

/**
 * Proxy: [mode] OFF/ALL/SELECTED, [type] HTTP/SOCKS5, [playlists] = Playlists bei SELECTED. [chain]: zweiter Proxy
 * dahinter (DnA-TV → Proxy 1 → Proxy 2 → Anbieter) mit den Angaben `…2`.
 */
@Serializable
data class ProxySettings(
    val mode: String = "OFF",
    val type: String = "HTTP",
    val host: String = "",
    val port: Int = 0,
    val user: String = "",
    val password: String = "",
    val playlists: Set<Long> = emptySet(),
    /** Weg: „FIRST“ (nur Proxy 1), „SECOND“ (nur Proxy 2) oder „CHAIN“ (Proxy 1 → Proxy 2), wie [de.ayutv.data.net.ProxyRoute]. */
    val route: String = "FIRST",
    val type2: String = "HTTP",
    val host2: String = "",
    val port2: Int = 0,
    val user2: String = "",
    val password2: String = "",
    /** Auch OpenSubtitles und DeepL über den Proxy (bei „Alle Verbindungen“). */
    val subtitles: Boolean = true,
    /** „Nur verschlüsselt“ mit VPN: Proxys, die nur offen übertragen, trotzdem benutzen (sonst ruhen sie). */
    val evenOpen: Boolean = true,
    /** „Gilt für“ (ALL oder SELECTED), auch solange der Proxy aus ist; leer = wie [mode], sonst alle Verbindungen. */
    val scope: String = "",
) {
    /** Mit den Zugängen, die „Proxy testen“ fand. */
    fun secured(found: de.ayutv.data.net.ProxyCheck.Result): ProxySettings = copy(
        type = if (found.securePort(1) != null) "HTTPS" else type, port = found.securePort(1) ?: port,
        type2 = if (found.securePort(2) != null) "HTTPS" else type2, port2 = found.securePort(2) ?: port2,
    )

    /** Nächste Wahl wie auf dem Fire TV: Aus → Nur Proxy 1 → Nur Proxy 2 → Proxy 1 + Proxy 2 → Aus. */
    fun nextChoice(): ProxySettings = when {
        mode == "OFF" -> copy(mode = scope.ifEmpty { "ALL" }, route = "FIRST")
        route == "FIRST" -> copy(route = "SECOND")
        route == "SECOND" -> copy(route = "CHAIN")
        else -> copy(mode = "OFF", scope = mode)
    }

    /** „Gilt für“ umschalten: alle Verbindungen ↔ nur ausgewählte Playlists. */
    fun nextScope(): ProxySettings = (if (mode == "SELECTED") "ALL" else "SELECTED").let { copy(mode = it, scope = it) }
}

/** Ausrichtung der Untertitel eines Films: gilt für die Datei Nr. [variant] in [language] (null = vor 0.74.8 gemerkt, unbekannt). */
@Serializable
data class TimingMark(val ratio: Double, val offsetMs: Long, val language: String? = null, val variant: Int = 0)

@Serializable
data class IntroMark(val startMs: Long, val lengthMs: Long)

/** Erinnerung an eine Sendung: kurz vor [start] fragt DnA-TV, ob es umschalten soll. */
@Serializable
data class Reminder(val channelKey: String, val channelName: String, val title: String, val start: Long, val team: Boolean = false)

/** Aufnahme: geplant, läuft, fertig oder fehlgeschlagen. [file] = Ziel (TS). */
@Serializable
data class Recording(
    val id: Long,
    val channelKey: String,
    val channelName: String,
    val title: String,
    val start: Long,
    val stop: Long,
    val file: String,
    val state: String = PLANNED,
) {
    companion object {
        const val PLANNED = "PLANNED"
        const val RUNNING = "RUNNING"
        const val DONE = "DONE"
        const val FAILED = "FAILED"
    }
}

/** Profil: eigene Favoriten, Gruppen, Verlauf, Erinnerungen. [pin] schützt das Profil (leer = offen). */
@Serializable
data class Profile(val id: Long, val name: String, val pin: String = "", val tries: String = "")

/** Eigene Sendergruppe (Sender aus allen Playlists, in eigener Reihenfolge). */
@Serializable
data class CustomGroup(val id: Long, val name: String, val keys: List<String> = emptyList())

/** Was der Nutzer festlegt: Favoriten, eigene Gruppen, Reihenfolgen, ausgeblendete Gruppen, Einstellungen. */
@Serializable
data class UserData(
    val favorites: List<String> = emptyList(),
    /** Eigene Sendernummern: Senderschlüssel → Nummer (jede Nummer nur einmal). */
    val channelNumbers: Map<String, Int> = emptyMap(),
    val customGroups: List<CustomGroup> = emptyList(),
    /** Eigene Reihenfolge in Gruppen des Anbieters: Gruppenname → Senderschlüssel. */
    val groupOrder: Map<String, List<String>> = emptyMap(),
    /** Ausgeblendete Gruppen des Anbieters (Live), je Playlist: "<Playlist>|<Gruppe>". */
    val hiddenGroups: Set<String> = emptySet(),
    /** Zuletzt geschaute Sender (neuester zuerst). */
    val recent: List<String> = emptyList(),
    /** Wiedergabestand von Filmen und Folgen: Schlüssel → Position (ms). */
    val positions: Map<String, Long> = emptyMap(),
    /** Länge von Filmen und Folgen (ms), für „gesehen“ und Fortschrittsbalken. */
    val durations: Map<String, Long> = emptyMap(),
    val openSubtitlesKey: String = "",
    /** OpenSubtitles-Konto (z. B. VIP): höheres Tageskontingent. Kommt auch mit der Sicherung vom Fire TV. */
    val openSubtitlesUser: String = "",
    val openSubtitlesPassword: String = "",
    val deeplKey: String = "",
    val subtitleLanguage: String = "de",
    /** Fehlen Untertitel in [subtitleLanguage], vorhandene übersetzen. */
    val subtitleTranslation: SubtitleTranslation = SubtitleTranslation.AUTO,
    /** Untertitel starten von selbst mit, in [subtitleLanguage] (wie auf dem Fire TV standardmäßig aus). */
    val subtitlesAutoOn: Boolean = false,
    /** Dasselbe bei Sendern (Videotext, DVB), nur zusammen mit [subtitlesAutoOn]. „Aus“ im Untertitel-Menü eines Senders schaltet es ab. */
    val liveSubtitlesAuto: Boolean = true,
    /** Untertitel-Sprache bei Sendern (leer = wie bei Filmen). */
    val liveSubtitleLanguage: String = "",
    /** Handy als Fernbedienung eingeschaltet, und die PIN in der Adresse. */
    val phoneRemote: Boolean = false,
    /** Proxy wie in der Fire-TV-App (aus der Sicherung übernehmbar). */
    val proxy: ProxySettings = ProxySettings(),
    /** Am Ton gefundene Ausrichtung der Untertitel je Film/Folge (Schlüssel → Faktor und Versatz). */
    val subtitleTimings: Map<String, TimingMark> = emptyMap(),
    /** Gelerntes Intro je Serie (Serienschlüssel → Beginn und Länge in ms). */
    val intros: Map<String, IntroMark> = emptyMap(),
    val remotePin: String = "",
    /** Ausgeblendete Kategorien bei Filmen und Serien, je Playlist: "<Playlist>|<Kategorie>". */
    val hiddenMovieGroups: Set<String> = emptySet(),
    val hiddenSeriesGroups: Set<String> = emptySet(),
    /** Doppelte Sender („Sendername“, „Sendername“, „Sendername“) einmal zeigen, in der besten Fassung. */
    val mergeVariants: Boolean = true,
    /** Fehlendes Programm aus dem freien EPG (epgshare01, DE/AT/CH) ergänzen. */
    val publicEpg: Boolean = true,
    /** Woher der TV-Guide kommt; null = noch nie gewählt (dann nach [publicEpg]). */
    val guideSource: GuideSource? = null,
    /** Von Hand zugeordnet: Sender → Sender, dessen Programm er zeigt. */
    val guideChoices: Map<String, String> = emptyMap(),
    /** Aus dem Strom gelernt ([StreamGuide]): Sender → [de.ayutv.data.parse.StreamEvidence] in Textform. */
    val guideLearned: Map<String, String> = emptyMap(),
    /** Mindestqualität der Sender (bekannt schlechtere erscheinen nicht). */
    val minQuality: MinQuality = MinQuality.ALL,
    /** Bei doppelt geführten Sendern 4K statt Full HD bevorzugen. */
    val preferUhd: Boolean = false,
    /** Fassungen, die wiederholt nicht liefen, ausblenden. */
    val hideBrokenChannels: Boolean = false,
    /** Stichwort-Alarm: Sendungen mit diesen Begriffen bekommen von selbst eine Erinnerung. */
    val alertKeywords: Set<String> = emptySet(),
    /** Name, mit dem sich DnA-TV beim Anbieter meldet (leer = der übliche); manche Anbieter verlangen einen bestimmten. */
    val userAgent: String = "",
    /** Xtream-Sender als HLS (m3u8) statt MPEG-TS holen. */
    val liveHls: Boolean = false,
    /** Länderauswahl nach dem ersten Laden schon gezeigt. */
    val countriesAsked: Boolean = false,
    /** Fenster zuletzt im Vollbild (beim nächsten Start wieder). */
    val fullscreen: Boolean = false,
    /** Im Bild schalten ↑/↓ um (wie auf dem Fire TV); aus = ↑/↓ öffnen die Senderliste. */
    val zapWithUpDown: Boolean = true,
    /** Aufnahmen (geplant, laufend, fertig). */
    val recordings: List<Recording> = emptyList(),
    /** Kindersicherung: PIN und gesperrte Gruppen ("LIVE|<Playlist>|<Gruppe>", ebenso VOD und SERIES). */
    val parentalPin: String = "",
    /** Falsche PIN-Eingaben, siehe [de.ayutv.data.parental.PinLock.Tries]. */
    val parentalTries: String = "",
    val lockedGroups: Set<String> = emptySet(),
    /** Mit der PIN entsperrt (nur bis zum Beenden, wird nicht gespeichert). */
    @Transient val parentalUnlocked: Boolean = false,
    /** Wann zuletzt geschaut (Sender, Filme, Folgen): für den Abgleich mit dem Fire TV. */
    val watchedAt: Map<String, Long> = emptyMap(),
    /**
     * Fire TV für den Abgleich: Adresse (http://…:8096) und der eigene Schlüssel aus der Kopplung; automatisch alle 30 Minuten.
     * Die PIN steht hier nur, bis damit gekoppelt ist.
     */
    val syncAddress: String = "",
    val syncPin: String = "",
    val syncDevice: String = "",
    /** Zuletzt benutzter Fernseher für „Auf Fernseher abspielen“ („dlna:<IP>|<Name>“ oder „firetv“). */
    val lastCastTv: String = "",
    val autoSync: Boolean = false,
    /** Erinnerungen an Sendungen (aus TV-Guide und Sport) und gefolgte Vereine. */
    val reminders: List<Reminder> = emptyList(),
    val followedTeams: Set<String> = emptySet(),
    /** Von Hand gelöschte Erinnerungen: kommen nicht von selbst wieder ([de.ayutv.data.reminders.Declined]). */
    val declinedReminders: Set<String> = emptySet(),
    /** HDR-Anpassung: AUTO (HEVC/AV1 10 Bit in 4K = HDR10), PQ (HDR10), HLG, OFF. */
    val hdrMode: String = "AUTO",
    /** Videoweg: AUTO (NV12, bei 10 Bit P010) oder I420 (kompatibel wie bis 0.42). */
    val videoLayout: String = "AUTO",
    /** Direktausgabe (VLC zeigt das Bild selbst über die Grafikkarte): OFF, AUTO (bei 4K), ALWAYS. */
    val directMode: String = "AUTO",
    /** Mini-Vorschau des ausgewählten Senders in der Senderliste (stumm). */
    val livePreview: Boolean = true,
    /** Reiter „Apps“: Reihenfolge und ausgeblendete Apps (Kennungen). */
    val appsOrder: List<String> = emptyList(),
    val appsHidden: Set<String> = emptySet(),
    /** TV-Modus (Mini-PC am Fernseher): mit Windows starten, immer Vollbild, Mauszeiger ausblenden. */
    val tvMode: Boolean = false,
    /** Namensauflösung verschlüsselt (DNS über HTTPS), mit Rückfall auf die normale. */
    val secureDns: Boolean = true,
    /** Unverschlüsselte Verbindungen ganz verbieten (außer über einen HTTPS-Proxy). */
    val onlyEncrypted: Boolean = false,
    /** „Durchgehend“: auch durch ein VPN nichts ohne HTTPS ([encryption]). */
    val encryptedThroughout: Boolean = false,
    /** Läuft auf dem PC ein VPN: ohne es nichts senden ([VpnSwitch]). */
    val vpnGuard: VpnGuard = VpnGuard.AUTO,
    /** Protokoll und Absturzberichte bei jedem Schließen löschen. */
    val wipeOnClose: Boolean = true,
    /** Design (STANDARD, OLED) und Akzentfarbe (Palette.ACCENTS). */
    val uiTheme: String = "PRESTIGE",
    /** 1 = neues Standard-Design Prestige (0.47) einmal für alle eingeschaltet; danach gilt die eigene Wahl. */
    val designVersion: Int = 0,
    val accent: String = "BLAU",
    /** Pufferprofil (FAST, BALANCED, STABLE). */
    val bufferProfile: String = "BALANCED",
    /** Zuletzt den TV-Guide geladen (für das Nachladen alle 8 Stunden). */
    val guideSyncedAt: Long = 0,
    /** TV-Guide um Stunden verschieben (Anbieter mit falscher Zeitzone), −12 … +12. */
    val epgShiftHours: Int = 0,
    /** Bildwiederholrate des Bildschirms an Sender und Film anpassen (50 Hz, 24 Hz …). */
    val matchFrameRate: Boolean = false,
    /** Gemessene Bildrate je Sender/Film: Beim nächsten Mal schaltet der Bildschirm schon beim Laden um. */
    val frameRates: Map<String, Double> = emptyMap(),
    /** Wie das Bild ins Fenster passt (Original, füllen, strecken). */
    val pictureFit: PictureFit = PictureFit.FIT,
    /** Klang wie auf dem Fire TV: normal, Nachtmodus, Dialoge verstärken. */
    val audioMode: AudioMode = AudioMode.NORMAL,
    /** Laute Werbung und leise Sender auf ähnliche Lautstärke bringen. */
    val normalizeVolume: Boolean = false,
    /** Ton später (+) oder früher (−), z. B. für eine Soundbar mit Verzögerung. */
    val audioDelayMs: Long = 0,
    /** Dazu je Sender bzw. Film ([de.ayutv.desktop.ui.keyOf]), im Player-Menü unter „Klang“. */
    val sourceSync: Map<String, Long> = emptyMap(),
    /** Aussehen der Untertitel. */
    val subtitleSize: SubtitleSize = SubtitleSize.NORMAL,
    val subtitleColor: SubtitleColor = SubtitleColor.WHITE,
    val subtitleBackground: SubtitleBackground = SubtitleBackground.OUTLINE,
    val subtitlePosition: SubtitlePosition = SubtitlePosition.NORMAL,
    /** Halbbilder (1080i) in 50 Bilder je Sekunde umrechnen. */
    val deinterlace: Boolean = true,
    /** Serien: am Ende startet die nächste Folge von selbst. */
    val autoNextEpisode: Boolean = true,
    /** TV-Guide als eigener Bereich im Menü. */
    val showGuide: Boolean = true,
    /** Sender-Check in der Ruhezeit ([de.ayutv.desktop.player.ChannelCheck]). */
    val channelCheck: Boolean = true,
    /** Untertitel bei OpenSubtitles suchen (mit [openSubtitlesKey]). */
    val onlineSubtitles: Boolean = true,
    /** Menüs ohne Lichtflecken und Verlauf, nur in der Grundfarbe des Designs. */
    val calmBackground: Boolean = false,
    /** Ohne Überblendungen zwischen den Bereichen. */
    val smoothUi: Boolean = false,
    /** Nach 3 Minuten ohne Bedienung im Menü: große Uhr und Poster. */
    val ambient: Boolean = true,
    /** Menüs und Bild um diesen Anteil nach innen (Fernseher, Beamer). */
    val screenMargin: ScreenMargin = ScreenMargin.NONE,
    /** Videos starten im Vollbild; danach ist das Fenster wieder wie vorher. */
    val playFullscreen: Boolean = false,
    /** Fenster zuletzt: Lage und Größe in Punkten der Oberfläche, maximiert ([de.ayutv.desktop.WindowControl]). */
    val windowBounds: List<Int> = emptyList(),
    val windowMaximized: Boolean = false,
)

/** OpenSubtitles-Schlüssel, solange „Untertitel aus dem Internet“ an ist. */
val UserData.openSubtitles: String get() = if (onlineSubtitles) openSubtitlesKey else ""

/** Untertitel-Sprache bei Sendern. */
val UserData.liveLanguage: String get() = liveSubtitleLanguage.ifBlank { subtitleLanguage.ifBlank { "de" } }

/** Nummer eines Senders: eigene Nummer, sonst die der Playlist, sonst die Position in der Liste ([fallback]). */
fun UserData.numberOf(channel: Channel, fallback: Int): Int =
    channelNumbers[channel.key] ?: channel.number.takeIf { it > 0 } ?: fallback

val UserData.encryption: OnlyEncrypted get() = OnlyEncrypted.of(onlyEncrypted, encryptedThroughout)
fun UserData.withEncryption(next: OnlyEncrypted): UserData = copy(onlyEncrypted = next != OnlyEncrypted.OFF, encryptedThroughout = next == OnlyEncrypted.THROUGHOUT)

/** Was davon das Schutzschild betrifft. Videos laufen unter Windows immer über den Proxy, wenn einer an ist. */
val UserData.shield: de.ayutv.data.net.Shield.Choice get() = de.ayutv.data.net.Shield.Choice(
    encryption, secureDns, vpnGuard, wipeOnClose, proxy.mode != "OFF", proxy.mode == "ALL", proxyStreams = true, proxySubtitles = proxy.subtitles,
)
fun UserData.withShield(next: de.ayutv.data.net.Shield.Choice): UserData = withEncryption(next.encryption).copy(
    secureDns = next.secureDns, vpnGuard = next.vpnGuard, wipeOnClose = next.wipe,
    proxy = if (next.proxy && next.proxyAll) proxy.copy(mode = "ALL", scope = "ALL", subtitles = next.proxySubtitles) else proxy,
)

/** Die gewählte Quelle des TV-Guides. */
val UserData.guideFrom: GuideSource get() = guideSource ?: if (publicEpg) GuideSource.PROVIDER_FIRST else GuideSource.PROVIDER
