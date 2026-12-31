package de.ayutv.ui

import de.ayutv.ui.components.FocusRescue
import de.ayutv.ui.components.focusNow
import de.ayutv.ui.components.rememberFocusRescue
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.ThumbUp
import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.layout.layout
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.runtime.State
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import kotlinx.coroutines.delay
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusProperties
import de.ayutv.ui.components.restoresFocus
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import de.ayutv.ui.components.ClickableSurfaceDefaults
import androidx.tv.material3.Icon
import de.ayutv.ui.components.Surface
import de.ayutv.ui.components.isTouchDevice
import de.ayutv.ui.components.isPortrait
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.draw.drawBehind
import kotlinx.coroutines.flow.first
import androidx.tv.material3.Text
import de.ayutv.AppContainer
import de.ayutv.data.db.PlaylistEntity
import de.ayutv.data.db.SeriesEntity
import de.ayutv.ui.guide.GuideScreen
import de.ayutv.ui.home.HomeScreen
import de.ayutv.ui.live.LiveScreen
import de.ayutv.ui.search.SearchScreen
import de.ayutv.ui.settings.AddPlaylistScreen
import de.ayutv.ui.settings.CountryScreen
import kotlinx.coroutines.launch
import de.ayutv.ui.settings.GroupManagerScreen
import de.ayutv.ui.settings.SettingsScreen
import de.ayutv.ui.sport.SportScreen
import de.ayutv.ui.theme.AyuColors
import de.ayutv.ui.vod.MoviesScreen
import de.ayutv.ui.vod.SeriesScreen

val LocalContainer = staticCompositionLocalOf<AppContainer> { error("AppContainer fehlt") }

private val NAV_COLLAPSED = 72.dp
private val NAV_EXPANDED = 220.dp
private val NAV_BOTTOM = 68.dp

enum class Section(val label: String, val icon: ImageVector) {
    HOME("Start", Icons.Filled.Home),
    LIVE("Live TV", Icons.AutoMirrored.Filled.List),
    GUIDE("TV-Guide", Icons.Filled.DateRange),
    SPORT("Sport", Icons.Filled.ThumbUp),
    MOVIES("Filme", Icons.Filled.PlayArrow),
    SERIES("Serien", Icons.Filled.Star),
    SEARCH("Suche", Icons.Filled.Search),
    APPS("Apps", Icons.AutoMirrored.Filled.ExitToApp),
    SETTINGS("Einstellungen", Icons.Filled.Settings),
}

@OptIn(androidx.compose.animation.ExperimentalAnimationApi::class)
@Composable
fun AyuRoot() {
    val container = LocalContainer.current
    val playlists by container.playlists.playlists.collectAsStateWithLifecycle(initialValue = null)
    val appSettings by container.settings.settings.collectAsStateWithLifecycle(initialValue = container.settings.latest)
    val sections = remember(appSettings?.showGuide) {
        Section.entries.filter { it != Section.GUIDE || appSettings?.showGuide != false }
    }
    var section by rememberSaveable { mutableStateOf(Section.HOME) }
    var addingPlaylist by remember { mutableStateOf(false) }
    var openSeries by remember { mutableStateOf<SeriesEntity?>(null) }
    var managingGroups by remember { mutableStateOf<PlaylistEntity?>(null) }
    var choosingCountries by remember { mutableStateOf(false) }
    // Einmal nach dem ersten Laden: Länder wählen, wenn der Anbieter Sender aus mehreren Ländern liefert.
    val channelCount by container.content.channelCount.collectAsStateWithLifecycle(initialValue = 0)
    LaunchedEffect(appSettings?.countryChoiceDone, channelCount > 0) {
        if (appSettings?.countryChoiceDone != false || channelCount == 0) return@LaunchedEffect
        val countries = container.content.countries.first().count { it.code.isNotEmpty() }
        if (countries >= 2) choosingCountries = true
        // Speicher des Geräts voll: Dann fragt der nächste Start noch einmal (unbehandelt endete die App bei jedem Start).
        else de.ayutv.data.attempt { container.settings.update { it.copy(countryChoiceDone = true) } }.onFailure(de.ayutv.BackgroundErrors::record)
    }
    // Nach „Zurück“ verschwindet der fokussierte Inhalt: dann den Fokus gezielt in die Navigation setzen.
    var navTick by remember { mutableIntStateOf(0) }
    // Suchtaste oder Sprachassistent: zur Suche (den Begriff übernimmt die Suche selbst).
    val searchRequest by container.searchRequests.collectAsStateWithLifecycle()
    LaunchedEffect(searchRequest) {
        if (searchRequest != null) section = Section.SEARCH
    }
    // Bereich, dessen Überblendung fertig ist: Erst dann darf OK den Fokus hineinsetzen. Vorher liegt rechts
    // noch der alte, ausblendende Bereich; landet der Fokus dort, verschwindet er mit ihm und springt nach „Start“.
    var settled by remember { mutableStateOf<Section?>(null) }
    // Jeder Bereich behält seinen Zustand (gewählte Gruppe, Scrollposition), auch wenn man zwischendurch wechselt.
    val sectionState = rememberSaveableStateHolder()

    LaunchedEffect(section) { UiPerformance.section = section.label }
    // Listen für die nächsten Seiten bereithalten. Nur solange die Menüs zu sehen sind: Neben einem Film soll nichts gelesen werden.
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val merge = appSettings?.mergeVariants
    LaunchedEffect(lifecycle, merge) {
        if (merge != null) lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            launch { container.startRows.keepReady() }
            launch { container.content.keepWarm(merge) }
        }
    }
    LaunchedEffect(appSettings?.uiTheme, appSettings?.accent) { appSettings?.let { AyuColors.use(it.uiTheme, it.accent) } }
    LaunchedEffect(appSettings?.calmBackground) { appSettings?.let { AyuColors.calm = it.calmBackground } }

    de.ayutv.ui.theme.AppBackground {
        val list = playlists
        when {
            list == null -> Unit
            list.isEmpty() || addingPlaylist -> AddPlaylistScreen(
                onDone = { addingPlaylist = false; navTick++ },
                onCancel = if (list.isEmpty()) null else ({ addingPlaylist = false; navTick++ }),
            )
            managingGroups != null -> GroupManagerScreen(managingGroups!!, onBack = { managingGroups = null; navTick++ })
            choosingCountries -> CountryScreen(onDone = {
                choosingCountries = false
                navTick++
                container.scope.launch { container.settings.update { it.copy(countryChoiceDone = true) } }
            })
            else -> {
                BackHandler(enabled = section != Section.HOME) {
                    section = Section.HOME
                    navTick++
                }
                // Die Navigation liegt über dem Inhalt: Aufklappen verschiebt nichts und löst kein Neu-Layout aus.
                val portrait = isPortrait
                val rescue = rememberFocusRescue(section) { navTick++ }
                Box(Modifier.fillMaxSize().then(rescue.window)) {
                    Box(
                        Modifier.fillMaxSize().padding(start = if (portrait) 0.dp else NAV_COLLAPSED, bottom = if (portrait) NAV_BOTTOM else 0.dp)
                            .then(rescue.content),
                    ) {
                        // Weicher Wechsel zwischen den Bereichen statt hartem Umschalten.
                        androidx.compose.animation.AnimatedContent(
                            targetState = section,
                            transitionSpec = {
                                // Schwaches Gerät: keine Überblendung (die zeichnet zwei ganze Bildschirme halbdurchsichtig),
                                // aber der neue Bereich gleitet kurz herein. Verschieben kostet den Grafikchip fast nichts:
                                // Die fertig gezeichnete Ebene wird nur versetzt, der alte Bereich ist sofort weg.
                                // Richtung wie in der Seitenleiste: ein Bereich weiter unten kommt von unten, weiter oben von oben.
                                val down = targetState.ordinal >= initialState.ordinal
                                val ease = de.ayutv.ui.components.EaseOutSoft
                                if (UiPerformance.reduced) {
                                    androidx.compose.animation.slideInVertically(
                                        androidx.compose.animation.core.tween(220, easing = ease),
                                    ) { if (down) it / 9 else -it / 9 } togetherWith androidx.compose.animation.ExitTransition.None
                                } else {
                                    (androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(240, delayMillis = 50, easing = ease)) +
                                        androidx.compose.animation.slideInVertically(androidx.compose.animation.core.tween(300, easing = ease)) { if (down) it / 10 else -it / 10 } +
                                        androidx.compose.animation.scaleIn(androidx.compose.animation.core.tween(300, easing = ease), initialScale = 0.97f)) togetherWith
                                        (androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(120)) +
                                            androidx.compose.animation.slideOutVertically(androidx.compose.animation.core.tween(180)) { if (down) -it / 24 else it / 24 })
                                }
                            },
                            label = "section",
                        ) { shown ->
                            val visibility = transition
                            LaunchedEffect(visibility.currentState, visibility.targetState) {
                                if (visibility.currentState == androidx.compose.animation.EnterExitState.Visible &&
                                    visibility.targetState == androidx.compose.animation.EnterExitState.Visible
                                ) settled = shown
                            }
                            sectionState.SaveableStateProvider(shown.name) { when (shown) {
                            Section.HOME -> HomeScreen(onOpenSeries = { openSeries = it; section = Section.SERIES })
                            Section.LIVE -> LiveScreen()
                            Section.GUIDE -> GuideScreen()
                            Section.SPORT -> SportScreen()
                            Section.MOVIES -> MoviesScreen()
                            Section.SERIES -> SeriesScreen(openSeries = openSeries, onOpenSeries = { openSeries = it })
                            Section.SEARCH -> SearchScreen(onOpenSeries = { openSeries = it; section = Section.SERIES })
                            Section.APPS -> de.ayutv.ui.apps.AppsScreen()
                            Section.SETTINGS -> SettingsScreen(
                                onAddPlaylist = { addingPlaylist = true },
                                onManageGroups = { managingGroups = it },
                                onChooseCountries = { choosingCountries = true },
                            )
                        } } }
                    }
                    if (portrait) {
                        BottomNav(sections, section, Modifier.align(Alignment.BottomCenter)) { section = it }
                    } else {
                        SideNav(sections = sections, selected = section, settled = settled, refocusTick = navTick, rescue = rescue, onSelect = { section = it })
                    }
                }
            }
        }
    }
}

/** Hochformat (Handy): Leiste unten mit Symbol und kurzer Beschriftung, wie in Handy-Apps üblich. */
@Composable
private fun BottomNav(sections: List<Section>, selected: Section, modifier: Modifier = Modifier, onSelect: (Section) -> Unit) {
    Row(
        modifier.fillMaxWidth().height(NAV_BOTTOM).background(AyuColors.Surface).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        sections.forEach { item ->
            val isSelected = item == selected
            Surface(
                onClick = { onSelect(item) },
                modifier = Modifier.weight(1f).fillMaxHeight().padding(vertical = 6.dp, horizontal = 2.dp),
                shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(10.dp)),
                colors = ClickableSurfaceDefaults.colors(
                    containerColor = if (isSelected) AyuColors.SurfaceRaised else Color.Transparent,
                    focusedContainerColor = AyuColors.AccentSoft,
                ),
                scale = ClickableSurfaceDefaults.scale(focusedScale = 1f),
            ) {
                Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    Icon(
                        item.icon,
                        contentDescription = item.label,
                        tint = if (isSelected) AyuColors.Accent else AyuColors.TextSecondary,
                        modifier = Modifier.size(24.dp),
                    )
                    Text(
                        when (item) {
                            Section.LIVE -> "Live"
                            Section.GUIDE -> "Guide"
                            Section.SETTINGS -> "Optionen"
                            else -> item.label
                        },
                        color = if (isSelected) AyuColors.TextPrimary else AyuColors.TextSecondary,
                        fontSize = 11.sp,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/**
 * Schmale Leiste mit Symbolen, die sich beim Fokussieren mit Beschriftung aufklappt.
 *
 * Alles, was sich bewegt oder mit dem Fokus die Farbe wechselt, lesen nur Anordnung und Zeichnen. Bis 0.75.0 baute sich die Leiste bei jedem
 * Bild der Bewegung mit allen Einträgen neu auf: Frisch nach einem Update, wenn Android die App noch nicht übersetzt hat, war das ein
 * Drittel der ganzen Rechenzeit beim Wechsel in einen anderen Bereich.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun SideNav(sections: List<Section>, selected: Section, settled: Section?, refocusTick: Int, rescue: FocusRescue, onSelect: (Section) -> Unit) {
    val expanded = remember { mutableStateOf(false) }
    // Alle Bereiche sollen ohne Scrollen auf den Bildschirm passen, auch mit großer Schrift oder kleiner Auflösung
    // (sonst war „Einstellungen“ unten abgeschnitten): Abstand je Eintrag aus der Bildschirmhöhe berechnen.
    val screenHeight = androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp
    val fontScale = androidx.compose.ui.platform.LocalDensity.current.fontScale
    val rowPadding = remember(screenHeight, fontScale, sections.size) {
        val fixed = 32f + 40f * fontScale + 8f + 3f * (sections.size + 1)
        val perRow = (screenHeight - fixed) / sections.size.coerceAtLeast(1)
        ((perRow - 22f * maxOf(1f, fontScale)) / 2f).coerceIn(2f, 10f).dp
    }
    val initialFocus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    // Nicht das Gerät entscheidet, sondern die Eingabe: Manche TV-Boxen (und der Emulator) melden einen Touchscreen,
    // werden aber mit der Fernbedienung bedient.
    val inputMode = androidx.compose.ui.platform.LocalInputModeManager.current
    var enterTick by remember { mutableIntStateOf(0) }

    NavMotion(expanded, onOutside = { focusManager.clearFocus() }) { width, labels ->
        // Ein- oder ausgeklappt angeordnet wird genau einmal; dazwischen wandert nur die Kante, bis zu der die Leiste zu sehen ist.
        val wide = remember { androidx.compose.runtime.derivedStateOf { expanded.value || width.value > NAV_COLLAPSED } }
        val surface = AyuColors.Surface
        val open = remember(surface) { androidx.compose.ui.graphics.Brush.horizontalGradient(listOf(surface, surface.copy(alpha = 0.97f))) }
        val closed = remember(surface) { androidx.compose.ui.graphics.Brush.horizontalGradient(listOf(surface, surface.copy(alpha = 0.88f))) }
        Column(
            Modifier
                .fillMaxHeight()
                // Eigene Ebene: Bewegt sich die Kante, wird nur sie neu gezeichnet und nicht die ganze Seite daneben mit.
                .graphicsLayer()
                .drawWithContent {
                    clipRect(right = minOf(size.width, width.value.toPx())) {
                        drawRect(if (wide.value) open else closed)
                        this@drawWithContent.drawContent()
                    }
                    // Hauchfeine Kante rechts (wie Glas), statt eines harten Übergangs zum Inhalt.
                    drawRect(
                        Color.White.copy(alpha = 0.06f),
                        topLeft = androidx.compose.ui.geometry.Offset(minOf(size.width, width.value.toPx()) - 1.dp.toPx(), 0f),
                        size = androidx.compose.ui.geometry.Size(1.dp.toPx(), size.height),
                    )
                }
                .layout { measurable, constraints ->
                    val w = (if (wide.value) NAV_EXPANDED else NAV_COLLAPSED).roundToPx()
                    val placeable = measurable.measure(constraints.copy(minWidth = w, maxWidth = w))
                    layout(w, placeable.height) { placeable.place(0, 0) }
                }
                .onFocusChanged {
                    expanded.value = it.hasFocus
                    if (it.hasFocus) rescue.left()
                }
                // ▲/▼ am Anfang oder Ende der Leiste bleiben in ihr (sprangen sonst schräg in den Inhalt daneben, z. B. von
                // „Einstellungen“ auf den untersten Bereich der Einstellungen). Hinein geht es mit OK oder ▶.
                .focusProperties {
                    onEnter = { if (FocusRescue.searching) cancelFocusChange() }
                    onExit = {
                        if (requestedFocusDirection == androidx.compose.ui.focus.FocusDirection.Up ||
                            requestedFocusDirection == androidx.compose.ui.focus.FocusDirection.Down
                        ) cancelFocusChange()
                    }
                }
                // Eigene Gruppe innen: Auch restoresFocus merkt sich etwas beim Verlassen, beides an derselben Stelle ersetzte sich.
                .focusGroup()
                .restoresFocus()
                // Passt sie nicht ganz auf den Bildschirm (viele Bereiche, kleiner Bildschirm), lässt sie sich scrollen.
                .verticalScroll(androidx.compose.foundation.rememberScrollState())
                .padding(vertical = 16.dp, horizontal = 10.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            NavTitle(wide)
            sections.forEach { item ->
                val isSelected = item == selected
                NavItem(item, isSelected, rowPadding, labels, if (isSelected) Modifier.focusRequester(initialFocus) else Modifier) {
                    onSelect(item)
                    // Per Touch: nach der Wahl zuklappen. Mit der Fernbedienung: OK geht gleich in den Bereich
                    // (die Leiste klappt dabei zu), statt erst noch ▶ drücken zu müssen.
                    if (inputMode.inputMode == androidx.compose.ui.input.InputMode.Touch) focusManager.clearFocus() else enterTick++
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }

    LaunchedEffect(refocusTick) {
        repeat(20) {
            if (initialFocus.focusNow()) return@LaunchedEffect
            delay(16)
        }
    }
    // OK auf einem Bereich: sobald er da ist, den Fokus hineinsetzen (wie ▶).
    val currentSelected by rememberUpdatedState(selected)
    val currentSettled by rememberUpdatedState(settled)
    LaunchedEffect(enterTick) {
        if (enterTick == 0) return@LaunchedEffect
        // Erst wenn der alte Bereich ganz ausgeblendet ist, sonst landet der Fokus noch in ihm.
        kotlinx.coroutines.withTimeoutOrNull(1_500) {
            androidx.compose.runtime.snapshotFlow { currentSettled == currentSelected }.first { it }
        }
        // Ein Bereich kann direkt nach dem Öffnen noch nachladen (Gruppen, Sender) und dabei die Zeile mit dem
        // Fokus ersetzen; dann fällt der Fokus auf den ersten Eintrag der Leiste („Start“) zurück. Darum nachsehen,
        // ob er im Bereich geblieben ist, und sonst erneut hineingehen.
        for (attempt in 0 until 4) {
            for (step in 0 until 12) {
                delay(40)
                if (focusManager.moveFocus(androidx.compose.ui.focus.FocusDirection.Right)) break
            }
            delay(450)
            if (!expanded.value) return@LaunchedEffect
        }
    }
}

/** Bewegt die Seitenleiste: ihre rechte Kante, die Beschriftung und das Abdunkeln des Inhalts dahinter ([onOutside]: daneben getippt). */
@Composable
private fun NavMotion(
    expanded: State<Boolean>,
    onOutside: () -> Unit,
    content: @Composable (width: State<androidx.compose.ui.unit.Dp>, labels: State<Float>) -> Unit,
) {
    // Schwaches Gerät: kurz und ohne Federn (die Leiste liegt über dem Inhalt, nur sie selbst wird neu gezeichnet).
    val calm = UiPerformance.reduced
    val width = animateDpAsState(
        if (expanded.value) NAV_EXPANDED else NAV_COLLAPSED,
        animationSpec = if (calm) tween(130, easing = androidx.compose.animation.core.FastOutSlowInEasing)
        else androidx.compose.animation.core.spring(dampingRatio = 0.9f, stiffness = 700f),
        label = "nav",
    )
    val dim = animateFloatAsState(if (expanded.value) 1f else 0f, tween(if (calm) 130 else 220), label = "dim")
    // Schwaches Gerät: Die Beschriftung ist gleich da, die wandernde Kante deckt sie auf (sonst zeichnete jedes Bild alle neun neu).
    val labels = animateFloatAsState(
        if (expanded.value) 1f else 0f,
        if (calm) androidx.compose.animation.core.snap() else if (expanded.value) tween(180, delayMillis = 60) else tween(90),
        label = "labels",
    )
    val dimmed by remember { androidx.compose.runtime.derivedStateOf { dim.value > 0f } }
    if (dimmed) {
        // Sanftes Abdunkeln des Inhalts hinter der aufgeklappten Navigation; Tippen daneben klappt sie zu.
        val shade = remember {
            androidx.compose.ui.graphics.Brush.horizontalGradient(listOf(Color.Black.copy(alpha = 0.6f), Color.Black.copy(alpha = 0.24f), Color.Transparent))
        }
        Box(
            Modifier.fillMaxSize().drawBehind { drawRect(shade, alpha = dim.value) }
                .then(if (isTouchDevice) Modifier.pointerInput(Unit) { detectTapGestures { onOutside() } } else Modifier)
        )
    }
    content(width, labels)
}

/** Schriftzug: „DnA“ kräftig in Weiß, „·TV“ in der Akzentfarbe (eingeklappt nur „DnA“ mit Akzentpunkt). */
@Composable
private fun NavTitle(wide: State<Boolean>) {
    Text(
        androidx.compose.ui.text.buildAnnotatedString {
            append("DnA")
            pushStyle(androidx.compose.ui.text.SpanStyle(color = AyuColors.Accent))
            append(if (wide.value) "·TV" else "·")
            pop()
        },
        fontWeight = FontWeight.ExtraBold,
        fontSize = if (wide.value) 23.sp else 19.sp,
        // Gleich hoch in beiden Größen: Sonst springen beim Auf- und Zuklappen alle Bereiche darunter.
        lineHeight = 31.sp,
        letterSpacing = (-0.4).sp,
        maxLines = 1,
        color = AyuColors.TextPrimary,
        modifier = Modifier.padding(start = 12.dp, bottom = 12.dp),
    )
}

private val NAV_FOCUS = Color(0xFFF4F4F6)
private val NAV_ON_FOCUS = Color(0xFF15171C)

/** Ein Bereich in der Seitenleiste. Der Fokus ändert nur Farben: Gezeichnet wird neu, aufgebaut nichts. */
@Composable
private fun NavItem(item: Section, isSelected: Boolean, rowPadding: androidx.compose.ui.unit.Dp, labels: State<Float>, modifier: Modifier, onClick: () -> Unit) {
    val focused = remember { mutableStateOf(false) }
    // Der gewählte Bereich trägt links einen Akzentstrich; der Fokus ist die deutlich hellere Fläche.
    val accent = AyuColors.Accent
    val accentSoft = AyuColors.AccentSoft
    val quiet = AyuColors.TextSecondary
    val bright = AyuColors.TextPrimary
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().onFocusChanged { focused.value = it.isFocused }.then(modifier),
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(12.dp)),
        // Fokus als helle Pille mit dunkler Schrift (gut aus der Entfernung zu sehen, wirkt edel).
        colors = ClickableSurfaceDefaults.colors(containerColor = Color.Transparent, focusedContainerColor = NAV_FOCUS),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1f),
    ) {
        Row(
            Modifier
                .then(if (isSelected) Modifier.drawBehind {
                    drawRoundRect(
                        accent,
                        topLeft = androidx.compose.ui.geometry.Offset(0f, size.height * 0.25f),
                        size = androidx.compose.ui.geometry.Size(3.dp.toPx(), size.height * 0.5f),
                        cornerRadius = androidx.compose.ui.geometry.CornerRadius(2.dp.toPx()),
                    )
                } else Modifier)
                .padding(horizontal = 14.dp, vertical = rowPadding),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val icon = androidx.compose.ui.graphics.vector.rememberVectorPainter(item.icon)
            Box(
                Modifier.size(22.dp).semantics { contentDescription = item.label }.drawBehind {
                    val color = if (focused.value) (if (isSelected) accentSoft else NAV_ON_FOCUS) else if (isSelected) accent else quiet
                    with(icon) { draw(size, colorFilter = ColorFilter.tint(color)) }
                },
            )
            Spacer(Modifier.width(14.dp))
            // Steht immer da, zugeklappt nur unsichtbar: Beim Aufklappen entstünden sonst neun Texte auf einmal. Den Namen nennt schon das Symbol.
            androidx.compose.foundation.text.BasicText(
                item.label,
                style = androidx.tv.material3.LocalTextStyle.current.copy(fontSize = 15.sp, fontWeight = if (isSelected) FontWeight.Bold else FontWeight.SemiBold),
                maxLines = 1,
                softWrap = false,
                color = { (if (focused.value) NAV_ON_FOCUS else if (isSelected) bright else quiet).let { it.copy(alpha = it.alpha * labels.value) } },
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
    }
}
