package de.ayutv.desktop.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import de.ayutv.data.Languages
import de.ayutv.desktop.data.AudioMode
import de.ayutv.desktop.data.Choice
import de.ayutv.desktop.data.PictureFit
import de.ayutv.desktop.data.SubtitleBackground
import de.ayutv.desktop.data.SubtitleColor
import de.ayutv.desktop.data.SubtitlePosition
import de.ayutv.desktop.data.SubtitleSize
import de.ayutv.desktop.data.SubtitleTranslation
import de.ayutv.desktop.data.liveLanguage
import de.ayutv.desktop.data.openSubtitles
import de.ayutv.desktop.player.DisplayRate
import java.util.Locale

private val MenuGood = Color(0xFF7FD69B)

/** Schritt des Ton-Bild-Abgleichs im Menü (ms), wie auf dem Fire TV. */
private const val SYNC_STEP_MS = 20L

/** Verschiebung als Text: „+1,5 s“. */
fun shiftLabel(ms: Long): String = "%+.1f s".format(Locale.GERMAN, ms / 1000.0)

/** Unterseiten des Player-Menüs. */
enum class MenuSection(val title: String) {
    SUBTITLES("Untertitel"),
    AUDIO("Tonspur"),
    SOUND("Klang"),
    PICTURE("Bild"),
    LOOK("Untertitel-Aussehen"),
    SLEEP("Schlaf-Timer"),
}

/** Was das Menü für Dinge braucht, die nur der Player kennt (Stream-Info, Vollbild, Fenster …). */
class MenuActions(
    /** Nächste Folge: Beschriftung („S1 E5“) und was sie startet. */
    val nextEpisode: Pair<String, () -> Unit>?,
    val tech: Boolean,
    val toggleTech: () -> Unit,
    val fullscreen: Boolean,
    val toggleFullscreen: () -> Unit,
    val openSync: () -> Unit,
    val openLanguages: () -> Unit,
    val openGuideChoice: (de.ayutv.desktop.data.Channel) -> Unit,
    val close: () -> Unit,
)

/**
 * Menü rechts im Bild (☰, Menütaste, CC, Rechtsklick), in zwei Stufen wie auf dem Fire TV: Übersicht mit dem, was
 * gerade eingestellt ist („Untertitel · Deutsch ›“), dahinter je eine Unterseite. [page] = offene Unterseite
 * (null = Übersicht); Zurück führt von dort zur Übersicht (PlayerScreen). Alles gilt sofort.
 */
@Composable
fun PlayerMenuPanel(
    app: AppState,
    playback: Playback,
    actions: MenuActions,
    page: MenuSection?,
    onPage: (MenuSection?) -> Unit,
    modifier: Modifier = Modifier,
) {
    var lastPage by remember { mutableStateOf<MenuSection?>(null) }
    LaunchedEffect(page) { if (page != null) lastPage = page }
    MenuPanel(modifier) {
        AnimatedContent(
            targetState = page,
            transitionSpec = {
                // Vor: die Unterseite kommt von rechts, die Übersicht weicht leicht nach links; zurück umgekehrt.
                val forward = targetState != null
                (slideInHorizontally(tween(240, easing = FastOutSlowInEasing)) { if (forward) it / 4 else -it / 4 } + fadeIn(tween(200, delayMillis = 40))) togetherWith
                    (slideOutHorizontally(tween(200, easing = FastOutSlowInEasing)) { if (forward) -it / 6 else it / 6 } + fadeOut(tween(140)))
            },
        ) { shownPage ->
            Column {
                if (shownPage == null) Overview(app, playback, actions, lastPage, onPage)
                else {
                    MenuTitle(shownPage.title) { onPage(null) }
                    SubPage(app, playback, actions, shownPage)
                }
            }
        }
    }
}

@Composable
private fun Overview(app: AppState, playback: Playback, actions: MenuActions, returnTo: MenuSection?, onPage: (MenuSection?) -> Unit) {
    val player = app.player
    val user by app.store.user.collectAsState()
    val guide by app.store.guide.collectAsState()
    val live = playback as? Playback.Live
    val rows = remember { MenuSection.entries.associateWith { FocusRequester() } }
    val values = mapOf(
        MenuSection.SUBTITLES to (app.translating?.let { "${Languages.label(it)} · übersetzt" }
            ?: app.shownSubtitle?.let { "${Languages.label(it)} · geladen" }
            ?: player.subtitleTracks.firstOrNull { (id, _) -> id == player.subtitleTrack }?.second ?: "Aus"),
        MenuSection.AUDIO to (player.audioTracks.firstOrNull { (id, _) -> id == player.audioTrack }?.second ?: if (player.audioTracks.isEmpty()) "keine" else "–"),
        MenuSection.SOUND to user.audioMode.label + if (user.normalizeVolume) " · angeglichen" else "",
        MenuSection.PICTURE to user.pictureFit.label + if (actions.fullscreen) " · Vollbild" else "",
        MenuSection.LOOK to "${user.subtitleSize.label} · ${user.subtitleColor.label} · ${user.subtitleBackground.label}",
        MenuSection.SLEEP to if (app.sleepAt > 0) "endet ${clockText(app.sleepAt)}" else "Aus",
    )
    MenuTitle(if (live != null) "Optionen" else "Wiedergabe")
    MenuList {
        actions.nextEpisode?.let { (name, next) -> item { ActionRow("⏭", "Nächste Folge: $name") { actions.close(); next() } } }
        MenuSection.entries.forEach { section ->
            item { PageRow(section, values.getValue(section), rows.getValue(section)) { onPage(section) } }
        }
        // Auf einen Fernseher übertragen: LG/Samsung (DLNA) oder Fire TV mit DnA-TV.
        item {
            val tv = app.castTarget
            ActionRow("📺", if (tv != null) "Hier weiterschauen (läuft auf ${tv.name})" else "Auf Fernseher abspielen (LG, Fire TV …)") {
                actions.close()
                if (tv != null) app.stopCast() else app.openCastPicker()
            }
        }
        item {
            ActionRow("📊", if (actions.tech) "Technik-Zeile ausblenden (Puffer, Datenrate)" else "Technik-Zeile anzeigen (Puffer, Datenrate)") { actions.close(); actions.toggleTech() }
        }
        if (live != null) {
            item { MenuHeader("Sender") }
            val favorite = live.channel.key in user.favorites
            item {
                ActionRow(if (favorite) "★" else "☆", if (favorite) "Aus Favoriten entfernen" else "Zu Favoriten hinzufügen") {
                    app.toast(if (app.store.toggleFavorite(live.channel.key)) "★ ${live.channel.name} zu Favoriten hinzugefügt" else "${live.channel.name} aus Favoriten entfernt")
                }
            }
            guide[live.channel.key]?.let { nowOf(it) }?.let { current ->
                item { ActionRow("⏺", "Diese Sendung aufnehmen") { app.record(live.channel, current) } }
                if (app.store.archiveUrl(live.channel, current.start, current.stop) != null) {
                    item { ActionRow("⏮", "Sendung von Anfang") { actions.close(); app.playArchive(live.channel, current) } }
                }
            }
            item { ActionRow("⧉", "Multiview (bis zu 4 Sender gleichzeitig) …") { actions.close(); app.openMultiview() } }
            item { ActionRow("📺", "Programm falsch? TV-Guide zuordnen …") { actions.close(); actions.openGuideChoice(live.channel) } }
        }
    }
    // Einmal beim Aufbau festgelegt: Während die Übersicht hinausgleitet, ändert sich [returnTo] schon, und sie nähme der neuen Seite den Fokus weg.
    val start = remember { returnTo ?: MenuSection.SUBTITLES }
    FocusOnOpen(rows.getValue(start))
}

/** Zeilen einer Unterseite; die erste auswählbare bekommt [first], damit die Fernbedienung dort landet. */
private class MenuRows(private val list: LazyListScope, private val first: FocusRequester) {
    private var used = false
    private fun take(): FocusRequester? = if (used) null else first.also { used = true }

    fun option(label: String, selected: Boolean, check: Boolean = false, action: () -> Unit) {
        val requester = take()
        list.item { OptionRow(label, selected, requester, check, action) }
    }

    fun action(icon: String, label: String, action: () -> Unit) {
        val requester = take()
        list.item { ActionRow(icon, label, requester, action) }
    }

    fun header(text: String) = list.item { MenuHeader(text) }
    fun hint(text: String) = list.item { MenuHint(text) }

    fun <T : Choice> choices(title: String, all: List<T>, current: T, set: (T) -> Unit) {
        header(title)
        all.forEach { choice -> option(choice.label, choice == current) { set(choice) } }
    }
}

@Composable
private fun SubPage(app: AppState, playback: Playback, actions: MenuActions, section: MenuSection) {
    val player = app.player
    val user by app.store.user.collectAsState()
    val guide by app.store.guide.collectAsState()
    val first = remember { FocusRequester() }
    val live = playback as? Playback.Live
    MenuList {
        val rows = MenuRows(this, first)
        when (section) {
            MenuSection.SUBTITLES -> rows.subtitles(app, playback, actions)
            MenuSection.LOOK -> {
                item { SubtitlePreview(user, Modifier.fillMaxWidth()) }
                rows.choices("Größe", SubtitleSize.entries, user.subtitleSize) { v -> app.updateSettings { it.copy(subtitleSize = v) } }
                rows.choices("Farbe", SubtitleColor.entries, user.subtitleColor) { v -> app.updateSettings { it.copy(subtitleColor = v) } }
                rows.choices("Hintergrund", SubtitleBackground.entries, user.subtitleBackground) { v -> app.updateSettings { it.copy(subtitleBackground = v) } }
                rows.choices("Position", SubtitlePosition.entries, user.subtitlePosition) { v -> app.updateSettings { it.copy(subtitlePosition = v) } }
            }
            MenuSection.AUDIO -> {
                if (player.audioTracks.isEmpty()) rows.action("‹", "Dieser Stream hat keine Tonspur") { actions.close() }
                player.audioTracks.forEach { (id, name) -> rows.option(name, player.audioTrack == id) { player.selectAudio(id) } }
            }
            MenuSection.SOUND -> {
                AudioMode.entries.forEach { mode -> rows.option(mode.label, user.audioMode == mode) { app.updateSettings { it.copy(audioMode = mode) } } }
                rows.header("Lautstärke")
                rows.option("Lautstärke angleichen (alle Sender)", user.normalizeVolume, check = true) { app.updateSettings { it.copy(normalizeVolume = !it.normalizeVolume) } }
                rows.hint("Wirkt, wenn Windows den Ton ausgibt – nicht bei Dolby/DTS, das an Soundbar oder Receiver durchgereicht wird.")
                val what = if (live != null) "diesen Sender" else "diesen Film"
                val shift = app.sourceSyncMs
                rows.header("Ton-Bild-Abgleich für $what: ${syncLabel(shift)}")
                rows.action("⏩", "Ton später (+$SYNC_STEP_MS ms) – Ton kommt vor den Lippen") { app.setSourceSync(shift + SYNC_STEP_MS) }
                rows.action("⏪", "Ton früher (−$SYNC_STEP_MS ms) – Ton kommt nach den Lippen") { app.setSourceSync(shift - SYNC_STEP_MS) }
                if (shift != 0L) rows.action("↺", "Zurücksetzen") { app.setSourceSync(0) }
                rows.hint(
                    "Wird für $what gemerkt und ab dann automatisch angewendet – andere bleiben, wie sie sind. Für alle Sender (Beamer, Soundbar): " +
                        "Einstellungen → Wiedergabe → Ton-Bild-Abgleich" + (if (user.audioDelayMs != 0L) " (dort jetzt: ${syncLabel(user.audioDelayMs)})" else "") + ".",
                )
            }
            MenuSection.PICTURE -> {
                PictureFit.entries.forEach { fit -> rows.option(fit.label, user.pictureFit == fit) { app.updateSettings { it.copy(pictureFit = fit) } } }
                rows.header("Anzeige")
                rows.option("Vollbild", actions.fullscreen, check = true) { actions.toggleFullscreen() }
                if (DisplayRate.supported) rows.option("Bildwiederholrate anpassen (50 Hz, 24 Hz …)", user.matchFrameRate, check = true) {
                    app.updateSettings { it.copy(matchFrameRate = !it.matchFrameRate) }
                    if (app.store.user.value.matchFrameRate) app.toast("Bildwiederholrate passt sich ab dem nächsten Sender bzw. Film an")
                }
                if (player.gpuVideo) {
                    val next = HDR_MODES[(HDR_MODES.indexOfFirst { it.first == user.hdrMode } + 1).mod(HDR_MODES.size)]
                    rows.action("◐", "HDR-Anpassung: ${hdrLabel(user.hdrMode)}") {
                        app.store.updateUser { it.copy(hdrMode = next.first) }
                        app.applyBuffer()
                        app.toast("HDR-Anpassung: ${next.second}")
                    }
                }
            }
            MenuSection.SLEEP -> {
                val now = System.currentTimeMillis()
                rows.option("Aus", app.sleepAt <= 0) { app.setSleepTimer(0) }
                if (app.sleepAt > 0) rows.hint("Endet um ${clockText(app.sleepAt)}" + if (app.sleepPc) ", danach schläft der PC" else "")
                listOf(15, 30, 45, 60, 90, 120).forEach { minutes -> rows.option("In $minutes Minuten", false) { app.setSleepTimer(now + minutes * 60_000L) } }
                val end = if (live != null) guide[live.channel.key]?.let { nowOf(it) }?.stop?.takeIf { it > now }
                else (player.durationMs - player.positionMs).takeIf { player.durationMs > 0 && it > 0 }?.let { now + it }
                if (end != null) rows.option((if (live != null) "Am Ende der Sendung" else "Am Ende des Films / der Folge") + " (${clockText(end)})", false) { app.setSleepTimer(end) }
                if (user.tvMode && de.ayutv.desktop.TvMode.isWindows) {
                    rows.option("In 60 Minuten, danach PC schlafen legen", false) { app.setSleepTimer(now + 60 * 60_000L, pc = true) }
                }
            }
        }
    }
    FocusOnOpen(first)
}

/** Seite „Untertitel“: Spuren, geladene Dateien, Übersetzung und weitere Sprachen, in derselben Reihenfolge wie auf dem Fire TV. */
private fun MenuRows.subtitles(app: AppState, playback: Playback, actions: MenuActions) {
    val player = app.player
    val user = app.store.user.value
    // Aus dem Archiv eines Senders: wie beim Sender selbst.
    val vod = playback.film
    val shown = app.shownSubtitle
    val translating = app.translating
    val preferred = user.subtitleLanguage.ifBlank { "de" }
    val translates = user.subtitleTranslation != SubtitleTranslation.OFF
    fun translatable(language: String) = translates && player.translationSource(language) != null

    option("Aus", shown == null && player.subtitleTrack < 0) { app.subtitlesOff() }
    // Die geladene Datei führt der Player selbst als Spur; sie steht darunter mit ihrer Sprache.
    player.subtitleTracks.filter { (id, _) -> id != de.ayutv.desktop.player.VideoPlayer.EXTERNAL }.forEach { (id, name) ->
        option(name, shown == null && translating == null && player.subtitleTrack == id) { app.selectSubtitleTrack(id) }
    }
    app.loadedSubtitles.keys.toList().forEach { language ->
        option("${Languages.label(language)} (geladen)", shown == language && translating == null) { app.showLoaded(language) }
    }
    // Immer die Wahl: Datei von OpenSubtitles oder die Spur des Films übersetzen.
    val chosen = translating ?: shown
    if (vod != null && chosen != null && user.openSubtitles.isNotBlank() && translatable(chosen)) {
        header("${Languages.label(chosen)}: Quelle")
        option("OpenSubtitles", shown == chosen && translating == null) { if (chosen in app.loadedSubtitles) app.showLoaded(chosen) else app.loadSubtitles(vod, chosen) }
        option("Übersetzung der Film-Spur (${app.translatorName})", translating == chosen) { app.translateSubtitles(chosen) }
    }
    if (shown != null && vod != null) {
        header("Untertitel-Zeit")
        action("⏱", "Untertitel-Zeit einstellen … (${shiftLabel(app.subtitleDelayMs)})") { actions.openSync() }
        action("↻", "Andere Untertitel-Datei laden") { actions.close(); app.otherSubtitleFile(vod) }
        hint(
            app.subtitleSync?.let { "Ausrichtung: $it" + if (app.subtitleDelayMs != 0L) ", von Hand nachgestellt: ${shiftLabel(app.subtitleDelayMs)}." else "." }
                ?: "Verschiebung: ${shiftLabel(app.subtitleDelayMs)}. DnA-TV richtet die Zeiten nach rund einer Minute Gespräch automatisch am Ton aus.",
        )
    }
    if (vod == null) {
        val target = user.liveLanguage
        val label = Languages.label(target)
        header("Sprache")
        if (translating != target && player.subtitleIn(target) == null && translatable(target)) action("文", "In $label übersetzen (${app.translatorName})") { app.chooseLiveLanguage(target) }
        action("🌐", "Untertitel-Sprache: $label – andere wählen …") { actions.openLanguages() }
        if (player.subtitleTracks.isEmpty()) {
            hint("Dieser Sender schickt gerade keine Untertitel (kein Videotext, keine DVB-Untertitel). $label gilt automatisch, sobald ein Sender welche schickt.")
        }
    } else {
        header("Weitere Sprachen")
        if (preferred !in app.loadedSubtitles && chosen != preferred) {
            if (user.openSubtitles.isNotBlank()) action("⬇", "${Languages.label(preferred)} von OpenSubtitles") { actions.close(); app.loadSubtitles(vod, preferred) }
            if (translatable(preferred)) action("文", "In ${Languages.label(preferred)} übersetzen (${app.translatorName})") { app.translateSubtitles(preferred) }
        }
        action("🌐", "Andere Sprache laden / übersetzen …") { actions.openLanguages() }
    }
    if (translating != null) option("Live-Übersetzung (${Languages.label(translating)}) beenden", true) { app.endTranslation() }
    app.translationNote?.let { hint(it) }
    if (vod != null && user.openSubtitles.isBlank() && !translatable(preferred)) {
        hint("Für Filme ganz ohne Untertitel: OpenSubtitles verbinden (Einstellungen → Untertitel & Übersetzung → Untertitel aus dem Internet).")
    }
}

/** Alle Sprachen. Filme: passende Spur, Datei von OpenSubtitles oder Übersetzung. Sender: gilt für alle. */
@Composable
fun SubtitleLanguagePanel(app: AppState, live: Boolean, modifier: Modifier = Modifier, onPick: (String) -> Unit) {
    val user by app.store.user.collectAsState()
    val first = remember { FocusRequester() }
    MenuPanel(modifier) {
        MenuList {
            item { MenuHeader(if (live) "Untertitel-Sprache für Sender" else "Sprache wählen") }
            item {
                MenuHint(
                    if (live) "Gilt für alle Sender: DnA-TV nimmt die Untertitel des Senders in dieser Sprache. Gibt es keine, werden Videotext- bzw. DVB-Untertitel " +
                        "live übersetzt (${app.translatorName})."
                    else "DnA-TV nimmt eine passende Spur oder lädt Untertitel. Gibt es keine, werden vorhandene Untertitel automatisch übersetzt (${app.translatorName}).",
                )
            }
            Languages.all.forEachIndexed { index, language ->
                item {
                    val selected = if (live) language.code == user.liveLanguage else language.code == (app.translating ?: app.shownSubtitle)
                    OptionRow(language.label + if (language.code in app.loadedSubtitles) " (geladen)" else "", selected, if (index == 0) first else null) { onPick(language.code) }
                }
            }
        }
    }
    FocusOnOpen(first)
}

/** Untertitel-Zeit einstellen: Zeile abwarten, OK drücken, sobald sie gesprochen wird (wie auf dem Fire TV). */
@Composable
fun SubtitleSyncBar(app: AppState, index: Int, confirmed: String?, modifier: Modifier = Modifier) {
    val cues = app.subtitleCues
    Column(
        modifier.fillMaxWidth().padding(horizontal = 48.dp, vertical = 28.dp)
            .background(Color.Black.copy(alpha = 0.88f), RoundedCornerShape(14.dp))
            .border(2.dp, Palette.accent, RoundedCornerShape(14.dp))
            .padding(horizontal = 24.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Label("Untertitel ausrichten", Type.body.copy(color = Palette.accent), Modifier.weight(1f))
            Label("jetzt ${shiftLabel(app.subtitleDelayMs)}", Type.body.copy(color = Palette.secondary, fontSize = 14.sp))
        }
        cues.getOrNull(index - 1)?.let { Label(it.second, Type.body.copy(color = Palette.secondary), Modifier.padding(top = 8.dp)) }
        Label(
            cues.getOrNull(index)?.let { "„${it.second}“" } ?: "Keine Zeilen geladen",
            Type.title.copy(color = Color.White, textAlign = TextAlign.Center),
            Modifier.padding(vertical = 6.dp), maxLines = 3,
        )
        cues.getOrNull(index + 1)?.let { Label(it.second, Type.body.copy(color = Palette.secondary)) }
        Label(
            confirmed ?: "OK drücken, sobald diese Zeile gesprochen wird",
            Type.body.copy(color = if (confirmed != null) MenuGood else Color.White, fontSize = 17.sp, textAlign = TextAlign.Center),
            Modifier.padding(top = 10.dp), maxLines = 2,
        )
        Label(
            "◀ ▶ andere Zeile   ·   ▲ früher  ▼ später (½ s)   ·   ⏯ Pause   ·   Zurück: fertig",
            Type.small.copy(color = Palette.secondary), Modifier.padding(top = 6.dp),
        )
    }
}
