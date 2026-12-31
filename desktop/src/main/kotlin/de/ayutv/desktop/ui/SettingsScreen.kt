package de.ayutv.desktop.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import de.ayutv.data.net.ProxyCheck
import de.ayutv.desktop.data.Choice
import de.ayutv.desktop.data.Network
import de.ayutv.desktop.data.Playlist
import de.ayutv.desktop.data.UserData
import de.ayutv.desktop.data.encryption
import de.ayutv.desktop.data.config
import de.ayutv.ui.components.Sections
import de.ayutv.ui.components.section
import kotlinx.coroutines.delay

/** Was eine Seite der Einstellungen braucht: Einstellungen, aufgeklappter Abschnitt und die Dialoge darüber. */
internal class SettingsContext(
    val app: AppState,
    val user: UserData,
    val playlists: List<Playlist>,
    val sections: Sections,
    /** Oberste Zeile der Seite: Dorthin führt ▶ oder OK aus der linken Spalte. */
    val first: FocusRequester,
    private val dialog: MutableState<(@Composable () -> Unit)?>,
    val state: SettingsState,
    /** Wie die Sender jeder Playlist ankommen, für das Schutzschild. */
    val ways: List<de.ayutv.data.net.Shield.Way>,
) {
    fun update(transform: (UserData) -> UserData) = app.store.updateUser(transform)
    fun show(content: @Composable () -> Unit) { dialog.value = content }
    fun close() { dialog.value = null }
    fun menu(title: String, entries: List<MenuItem>) = show { MenuDialog(app, title, entries, onDismiss = ::close) }
    fun confirm(question: String, yes: String, action: () -> Unit) = show { ConfirmDialog(app, question, yes, action, ::close) }
}

/** Offene Unterseiten und Dialoge. */
internal class SettingsState {
    var editing by mutableStateOf<Playlist?>(null)
    var importing by mutableStateOf(false)
    var groupsOf by mutableStateOf<Playlist?>(null)
    var guideOf by mutableStateOf<Playlist?>(null)
    var countries by mutableStateOf(false)
    var pickingLanguage by mutableStateOf(false)
    /** Zählt jede Änderung am Proxy: Danach prüft die Seite von selbst, ob er so geht. */
    var proxyEdits by mutableIntStateOf(0)
    var proxyVerdict by mutableStateOf<Pair<Boolean, String>?>(null)
}

/**
 * Einstellungen, aufgebaut wie in der Android-App: links fünf Bereiche, rechts die Zeilen dazu, seltene Dinge in aufklappbaren Abschnitten.
 * Mit Tastatur und Fernbedienung verschwindet die linke Spalte, sobald man hineingeht ([DrillDown]); mit der Maus bleibt sie stehen.
 */
@Composable
fun SettingsScreen(app: AppState) {
    val playlists by app.store.playlists.collectAsState()
    val user by app.store.user.collectAsState()
    val state = remember { SettingsState() }
    val dialog = remember { mutableStateOf<(@Composable () -> Unit)?>(null) }
    val page = app.settingsPage
    val drill = rememberDrillDown()
    val pageFocus = remember { SettingsPage.entries.associateWith { FocusRequester() } }

    // Bereich erst nach kurzem Verweilen wechseln: Beim schnellen Durchscrollen wird nicht jede Seite aufgebaut.
    var pending by remember { mutableStateOf<SettingsPage?>(null) }
    LaunchedEffect(pending) {
        val target = pending ?: return@LaunchedEffect
        delay(200)
        app.settingsPage = target
    }
    CheckProxyAfterEdit(user, state)
    // Nur nachgesehen, was schon bekannt ist. Geprüft wird in den Zeilen „Verbindung zu …“, das Ergebnis steht dann auch hier.
    var ways by remember { mutableStateOf(emptyList<de.ayutv.data.net.Shield.Way>()) }
    LaunchedEffect(page, playlists, user.proxy, user.encryption) {
        while (page == SettingsPage.DATA) {
            ways = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                playlists.map { de.ayutv.data.net.Shield.way(it.name, it.url, app.encryptionSource.streams(it.id)) }
            }
            delay(5_000)
        }
    }

    if (state.pickingLanguage) {
        LanguageList(app, user.subtitleLanguage, onClose = { state.pickingLanguage = false; drill.close() }) { code ->
            app.store.updateUser { it.copy(subtitleLanguage = code) }
        }
        return
    }

    // Zurück aus dem Inhalt: Der Fokus steht wieder auf dem Bereich, aus dem man kam.
    LaunchedEffect(drill.backTick) {
        if (drill.backTick == 0) return@LaunchedEffect
        repeat(10) {
            if (pageFocus.getValue(app.settingsPage).focusNow()) return@LaunchedEffect
            delay(16)
        }
    }
    Row(Modifier.fillMaxSize()) {
        if (!drill.isOpen) PageColumn(page, drill, pageFocus, { pending }, { pending = it }) { app.settingsPage = it }
        // Jeder Bereich mit eigenem Listenzustand: beginnt oben statt an der Scrollposition des vorigen.
        key(page) {
            val appear = remember { Animatable(1f) }
            LaunchedEffect(Unit) { appear.animateTo(0f, tween(170, easing = FastOutSlowInEasing)) }
            val list = rememberLazyListState(app.settingsStart)
            val sections = remember(list) { Sections(list, { app.settingsGroup }) { app.settingsGroup = it } }
            val first = remember { FocusRequester() }
            val context = SettingsContext(app, user, playlists, sections, first, dialog, state, ways)
            LazyColumn(
                state = list,
                modifier = Modifier.weight(1f).fillMaxHeight().drillContent(app, drill).keepVerticalFocus()
                    .restoresFocus(first).focusGroup()
                    .graphicsLayer { translationX = appear.value * 40.dp.toPx() },
                contentPadding = PaddingValues(32.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item(key = "title-${page.name}") { PageTitle(app, page, drill) }
                when (page) {
                    SettingsPage.PLAYLISTS -> playlistsPage(context)
                    SettingsPage.PLAYBACK -> playbackPage(context)
                    SettingsPage.SUBTITLES -> subtitlesPage(context)
                    SettingsPage.DISPLAY -> displayPage(context)
                    SettingsPage.DATA -> dataPage(context)
                }
            }
        }
    }

    state.editing?.let { p -> PlaylistDialog(app, p, onDismiss = { state.editing = null }) }
    state.groupsOf?.let { p -> GroupsDialog(app, p, onDismiss = { state.groupsOf = null }) }
    state.guideOf?.let { p -> MissingGuideDialog(app, p, onDismiss = { state.guideOf = null }) }
    if (state.countries) CountryDialog(app, onDismiss = { state.countries = false })
    if (state.importing) ImportDialog(app, onDismiss = { state.importing = false })
    dialog.value?.invoke()
}

/** Links die Bereiche. Mit Tasten genügt der Fokus zum Umschalten, rechts stehen die Einstellungen dazu. */
@Composable
private fun PageColumn(
    page: SettingsPage,
    drill: DrillDown,
    focus: Map<SettingsPage, FocusRequester>,
    pending: () -> SettingsPage?,
    setPending: (SettingsPage?) -> Unit,
    onPage: (SettingsPage) -> Unit,
) {
    Column(
        Modifier.width(250.dp).fillMaxHeight()
            .background(Palette.surface.copy(alpha = 0.5f))
            .opensFocusedGroup {
                val target = pending()?.takeIf { it != page }
                if (target != null) {
                    setPending(null)
                    onPage(target)
                    drill.enter()
                }
                target != null
            }
            .keepVerticalFocus()
            // Von rechts oder aus der Seitenleiste landet der Fokus auf dem gewählten Bereich, nicht auf dem gerade daneben liegenden.
            .restoresFocus(focus.getValue(page)).focusGroup()
            .verticalScroll(rememberScrollState())
            .padding(vertical = 32.dp, horizontal = 14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Label("Einstellungen", Type.heading.copy(fontSize = 24.sp), Modifier.padding(start = 10.dp, bottom = 18.dp))
        SettingsPage.entries.forEach { entry ->
            PageButton(
                entry,
                selected = page == entry,
                focusRequester = focus.getValue(entry),
                onFocus = { if (!Pointing.mouse) { setPending(entry); drill.stay() } },
                onClick = { setPending(null); onPage(entry); drill.enter() },
            )
        }
        Spacer(Modifier.height(12.dp))
        Label("DnA-TV ${de.ayutv.desktop.update.Updater.installedVersion()}", Type.small, Modifier.padding(start = 10.dp))
    }
}

@Composable
private fun PageTitle(app: AppState, page: SettingsPage, drill: DrillDown) {
    val syncing by app.sync.status.collectAsState()
    Column(Modifier.padding(bottom = 8.dp)) {
        Label(
            if (drill.isOpen) "‹  ${page.title}" else page.title,
            Type.title.copy(fontSize = 28.sp, fontWeight = FontWeight.ExtraBold),
            Modifier.tapToGoBack(if (drill.isOpen) ({ drill.close() }) else null),
        )
        Label(page.description, Type.small.copy(fontSize = 14.sp), maxLines = 2)
        syncing?.let { Label(it, Type.small.copy(color = Palette.accent), Modifier.padding(top = 4.dp)) }
    }
}

/**
 * Nach jeder Änderung am Proxy gleich prüfen, ob er so geht. Sonst fällt eine falsche Art oder ein Tippfehler erst beim nächsten Sender auf.
 */
@Composable
private fun CheckProxyAfterEdit(user: UserData, state: SettingsState) {
    val config = user.proxy.config()
    LaunchedEffect(state.proxyEdits, config.active, config.hops) {
        state.proxyVerdict = null
        if (state.proxyEdits == 0 || !config.active) return@LaunchedEffect
        // Erst, wenn gerade niemand mehr tippt.
        delay(1_500)
        state.proxyVerdict = true to "${config.label} wird geprüft …"
        val way = ProxyCheck.run(Network.http, config, askDirect = false).main
        state.proxyVerdict = way?.let { w -> w.seen?.let { true to "✓ ${w.label} geht, zu sehen bist du damit aus: ${it.country}" } ?: (false to "✗ ${w.error}") }
    }
}

// ---------------------------------------------------------------- Bausteine der Seiten

/** Überschrift eines Abschnitts: OK klappt ihn auf und den vorigen zu. */
internal fun LazyListScope.group(c: SettingsContext, name: String, title: String, value: String, description: String, rows: LazyListScope.() -> Unit) {
    item(key = Sections.keyOf(name)) {
        SettingRow(if (c.app.settingsGroup == name) "$title  ▾" else "$title  ›", value, description) { c.sections.toggle(name) }
    }
    section(c.sections, name, rows)
}

internal fun LazyListScope.row(title: String, value: String, description: String, first: FocusRequester? = null, onMenu: (() -> Unit)? = null, onClick: () -> Unit) =
    item { SettingRow(title, value, description, focusRequester = first, onMenu = onMenu, onClick = onClick) }

/** An oder Aus. */
internal fun LazyListScope.switch(title: String, on: Boolean, description: String, first: FocusRequester? = null, onToggle: () -> Unit) =
    row(title, onOff(on), description, first, onClick = onToggle)

/** Auswahl aus festen Werten: OK oder Klick nimmt den nächsten, Rechtsklick (☰) zeigt alle. */
internal fun <T> LazyListScope.choice(
    c: SettingsContext,
    title: String,
    options: List<T>,
    current: T,
    label: (T) -> String,
    description: String,
    first: FocusRequester? = null,
    next: (T) -> T = { options[(options.indexOf(it) + 1).mod(options.size)] },
    onPick: (T) -> Unit,
) = row(
    title, label(current), description, first,
    onMenu = { c.menu(title, options.map { o -> MenuItem((if (o == current) "✓  " else "") + label(o)) { onPick(o) } }) },
) { onPick(next(current)) }

internal fun <T : Choice> LazyListScope.choice(c: SettingsContext, title: String, options: List<T>, current: T, description: String, first: FocusRequester? = null, onPick: (T) -> Unit) =
    choice(c, title, options, current, { it.label }, description, first, onPick = onPick)

/** Zwei Felder nebeneinander. */
internal fun LazyListScope.fields(content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit) =
    item { Row(Modifier.fillMaxWidth().focusGroup(), horizontalArrangement = Arrangement.spacedBy(16.dp), content = content) }

/** Eingabefeld, das jede Änderung gleich speichert. Bis zur ersten Eingabe zeigt es den gespeicherten Wert, danach nur noch die eigene. */
@Composable
internal fun SavingField(label: String, current: String, modifier: Modifier = Modifier.fillMaxWidth(0.8f), secret: Boolean = false, onSave: (String) -> Unit) {
    var edited by remember { mutableStateOf<String?>(null) }
    Field(label, edited ?: current, { edited = it; onSave(it) }, modifier, secret = secret)
}

/** Zwischentext auf einer Seite (nicht wählbar). */
internal fun LazyListScope.note(text: String, color: androidx.compose.ui.graphics.Color = Palette.secondary, bold: Boolean = false, key: Any? = null) = item(key = key) {
    Label(text, Type.small.copy(fontSize = 14.sp, color = color, fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal), Modifier.padding(top = if (bold) 12.dp else 4.dp, bottom = 2.dp), maxLines = 12)
}

/** Untertitelsprache wählen: eigene Seite mit allen Sprachen, bei der gewählten beginnend. */
@Composable
private fun LanguageList(app: AppState, selected: String, onClose: () -> Unit, onSelect: (String) -> Unit) {
    BackHandler(app) { onClose() }
    val focus = remember { FocusRequester() }
    val all = de.ayutv.data.Languages.all
    val start = all.indexOfFirst { it.code == selected }
    LazyColumn(
        state = rememberLazyListState((start - 3).coerceAtLeast(0)),
        modifier = Modifier.fillMaxSize().keepVerticalFocus(),
        contentPadding = PaddingValues(horizontal = 48.dp, vertical = 32.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        item { Label("‹  Bevorzugte Untertitelsprache", Type.title.copy(fontSize = 28.sp, fontWeight = FontWeight.ExtraBold), Modifier.padding(bottom = 12.dp).tapToGoBack(onClose)) }
        items(all, key = { it.code }) { language ->
            SettingRow(
                language.label,
                if (language.code == selected) "✓" else "",
                if (app.pcTranslator.supports(language.code)) "" else "nur Untertitel aus dem Internet, keine Übersetzung",
                focusRequester = if (language.code == selected) focus else null,
            ) { onSelect(language.code); onClose() }
        }
    }
    FocusOnShow(focus)
}

/** Sender ohne Programm (oder mit falschem): einen wählen und ihm von Hand eines geben ([GuideChoiceDialog]). */
@Composable
private fun MissingGuideDialog(app: AppState, playlist: Playlist, onDismiss: () -> Unit) {
    val content by app.store.content.collectAsState()
    val guide by app.store.guide.collectAsState()
    val missing = remember(content, guide) { content[playlist.id]?.channels.orEmpty().filter { guide[it.key].isNullOrEmpty() } }
    var chosen by remember { mutableStateOf<de.ayutv.desktop.data.Channel?>(null) }
    val first = remember { FocusRequester() }
    Overlay(app, onDismiss, width = 620) {
        Column {
            Label("Ohne Programm: ${missing.size} Sender", Type.heading)
            Label("Sender wählen und ihm das Programm eines anderen geben. Gilt dauerhaft.", Type.small, Modifier.padding(bottom = 10.dp), maxLines = 2)
            if (missing.isEmpty()) TextButton("Schließen", onDismiss, focusRequester = first)
            LazyColumn {
                items(missing, key = { it.key }) { channel ->
                    ListRow(channel.name, { chosen = channel }, subtitle = channel.group, focusRequester = if (channel === missing.first()) first else null)
                }
            }
        }
    }
    FocusOnShow(first)
    chosen?.let { GuideChoiceDialog(app, it) { chosen = null } }
}

/** Knöpfe, die bei zu wenig Breite in eine weitere Zeile umbrechen. */
@Composable
internal fun ButtonRow(modifier: Modifier = Modifier, content: @Composable () -> Unit) =
    androidx.compose.foundation.layout.FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }

/** Seitlich angeordneter Text neben einem Bild, etwa dem QR-Code. */
@Composable
internal fun RowTextColumn(content: @Composable ColumnScope.() -> Unit) = Column(verticalArrangement = Arrangement.spacedBy(6.dp), content = content)
