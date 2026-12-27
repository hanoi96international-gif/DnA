package de.ayutv.desktop.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import de.ayutv.desktop.data.Recording
import de.ayutv.desktop.input.RemoteButton
import de.ayutv.desktop.input.remote
import de.ayutv.desktop.player.KeepAwake

/** Die ganze Oberfläche: Seitenleiste und Bereiche, darüber Player, Hinweise, Ruhebildschirm und die Knöpfe des Fensters. */
@Composable
fun App(app: AppState, idle: Idle = remember { Idle() }) {
    val focus = LocalFocusManager.current
    val status by app.sync.status.collectAsState()
    val user by app.store.user.collectAsState()
    val root = remember { FocusRequester() }
    val content = remember { FocusRequester() }
    var rootFocused by remember { mutableStateOf(false) }
    var rootHasFocus by remember { mutableStateOf(false) }
    val source = app.input.source
    val window = app.window
    val playing = app.playing
    val multiview = app.multiview
    val watching = playing != null || multiview != null

    // Erste Taste der Fire-TV-Fernbedienung: kurz bestätigen, dass sie erkannt wurde.
    LaunchedEffect(source?.deviceName) { if (source != null) app.toast("✓ ${source.label} erkannt") }
    // Beim Start etwas auswählen, damit Pfeiltasten und Fernbedienung sofort wirken. Geht die Auswahl verloren
    // (ausgewähltes Element verschwindet: Player oder Menü geschlossen), fängt die Oberfläche sie wieder auf –
    // sonst kämen Tasten der Fernbedienung nirgends an, bis jemand mit der Maus klickt.
    LaunchedEffect(rootHasFocus) {
        if (rootHasFocus) return@LaunchedEffect
        kotlinx.coroutines.delay(120)
        if (!rootHasFocus) runCatching { root.requestFocus() }
    }
    // Mit Tasten bedient: gleich in den Bereich hinein, wie auf dem Fire TV. Mit der Maus bleibt es unauffällig, bis eine Taste kommt.
    LaunchedEffect(rootFocused, watching) {
        if (!rootFocused || watching) return@LaunchedEffect
        repeat(20) {
            // Hat es geklappt, endet diese Schleife von selbst: Dann ist nicht mehr [root] ausgewählt.
            if (Pointing.mouse) return@LaunchedEffect
            content.enter()
            kotlinx.coroutines.delay(100)
        }
    }
    LaunchedEffect(watching) { window?.onPlayback(watching) }
    // Beim Schauen geht der Bildschirm nicht aus, bei einer Aufnahme oder der Übertragung auf einen Fernseher schläft der PC nicht ein.
    val recording = user.recordings.any { it.state == Recording.RUNNING }
    val need = when {
        multiview != null || playing != null && app.player.playing -> KeepAwake.Need.SCREEN
        recording || app.castTarget != null -> KeepAwake.Need.PC
        else -> KeepAwake.Need.NOTHING
    }
    LaunchedEffect(need) { KeepAwake.set(need) }

    // Im Vollbild verschwindet der Mauszeiger beim Schauen nach kurzer Ruhe, im TV-Modus überall.
    val hidePointer = window != null && window.fullscreen && !window.mouseActive && (watching || user.tvMode)
    Box(
        idle.watch(Modifier.fillMaxSize()).noticesPointing()
            .onPointerEvent(PointerEventType.Move, PointerEventPass.Initial) { e ->
                val at = e.changes.first().position
                window?.mouseMoved(overButtons = at.y < 40.dp.toPx() && at.x > size.width - 160.dp.toPx())
            }
            .let { if (hidePointer) it.pointerHoverIcon(PointerIcon(de.ayutv.desktop.TvMode.blank), overrideDescendants = true) else it }
            .then(if (user.calmBackground) Modifier.background(Palette.background) else Modifier.background(Palette.backdrop).glow())
            .focusRequester(root)
            .onFocusChanged { rootFocused = it.isFocused; rootHasFocus = it.hasFocus }
            .focusable()
            .onKeyEvent { e ->
                // Was kein Element selbst nutzt: Pfeiltasten wechseln den Fokus, Zurück geht eine Ebene zurück,
                // Home zur Startseite, Suche/Einstellungen/Guide direkt.
                if (e.type != KeyEventType.KeyDown) return@onKeyEvent false
                fun move(direction: FocusDirection): Boolean {
                    // Noch nichts ausgewählt: in den Bereich springen, sonst (Player, leere Seite) ins erste Element.
                    if (rootFocused) return !watching && content.enter() || focus.moveFocus(FocusDirection.Enter) || focus.moveFocus(FocusDirection.Next)
                    return focus.moveFocus(direction)
                }
                when (e.remote()) {
                    RemoteButton.UP -> move(FocusDirection.Up)
                    RemoteButton.DOWN -> move(FocusDirection.Down)
                    RemoteButton.LEFT -> move(FocusDirection.Left)
                    RemoteButton.RIGHT -> move(FocusDirection.Right)
                    RemoteButton.BACK -> if (e.key == Key.Escape) app.escape() else app.backToHome()
                    RemoteButton.HOME -> { app.goHome(); true }
                    RemoteButton.SEARCH -> { if (app.playing == null) app.screen = Screen.SEARCH; true }
                    RemoteButton.SETTINGS -> { if (app.playing == null) app.screen = Screen.SETTINGS; true }
                    RemoteButton.GUIDE -> { if (app.playing == null) app.screen = Screen.GUIDE; true }
                    else -> false
                }
            },
    ) {
        // Rand für Fernseher und Beamer, die ihn abschneiden: nur im Vollbild, im Fenster gibt es ihn nicht.
        Box(Modifier.fillMaxSize().inset(if (window?.fullscreen == true) user.screenMargin.fraction else 0f)) {
            if (multiview != null) {
                MultiviewScreen(app, multiview)
            } else if (playing != null) {
                // Player öffnet: wächst aus der Mitte auf und blendet ein (nur beim Öffnen, nicht bei jedem Umschalten).
                Box(Modifier.fillMaxSize().appear(Unit, 0.dp, 280, scaleFrom = 0.92f)) { PlayerScreen(app, playing) }
            } else {
                // Zurück aus dem Player: Die Übersicht kommt aus dem Hintergrund nach vorn.
                Box(Modifier.fillMaxSize().appear(Unit, 0.dp, 260, scaleFrom = 1.04f)) {
                    Column(Modifier.fillMaxSize().padding(start = NAV_COLLAPSED)) {
                        VpnBanner(app)
                        Sections(app, user.smoothUi, Modifier.weight(1f).focusRequester(content).focusGroup())
                    }
                    Sidebar(app)
                }
                if (app.askCountries) CountryDialog(app, first = true, onDismiss = { app.askCountries = false })
                if (app.choosingProfile) ProfileDialog(app, onDismiss = { app.choosingProfile = false })
            }
            app.dueReminder?.let { r -> ReminderDialog(app, r) }
            Toast(app.message ?: status, Modifier.align(Alignment.BottomCenter).padding(24.dp))
        }
        AmbientScreen(app, idle, inMenus = !watching && app.dueReminder == null)
        if (window != null) WindowButtons(window, Modifier.align(Alignment.TopEnd))
    }
}

/** In eine Gruppe hinein, auf den Eintrag, den sie dafür vorsieht. */
private fun FocusRequester.enter(): Boolean = runCatching { requestFocus(FocusDirection.Enter) }.getOrDefault(false)

/** Die Bereiche. Beim Wechsel blendet der neue weich ein und rückt ein Stück herauf, der alte blendet schnell aus. */
@Composable
private fun Sections(app: AppState, plain: Boolean, modifier: Modifier) = AnimatedContent(
    targetState = app.screen,
    modifier = modifier.fillMaxWidth(),
    transitionSpec = {
        // Richtung wie in der Seitenleiste: ein Bereich weiter unten kommt von unten, weiter oben von oben.
        val down = targetState.ordinal >= initialState.ordinal
        if (plain) EnterTransition.None togetherWith ExitTransition.None
        else (fadeIn(tween(240, delayMillis = 50, easing = EaseOutSoft)) +
            slideInVertically(tween(300, easing = EaseOutSoft)) { if (down) it / 12 else -it / 12 } +
            androidx.compose.animation.scaleIn(tween(300, easing = EaseOutSoft), initialScale = 0.97f)) togetherWith
            (fadeOut(tween(110)) + slideOutVertically(tween(180)) { if (down) -it / 28 else it / 28 })
    },
) { screen ->
    // Start und Einstellungen reichen bis an den Rand (Kacheln laufen dort hinaus, die linke Spalte schließt an die Seitenleiste an).
    Box(if (screen == Screen.SETTINGS || screen == Screen.HOME) Modifier.fillMaxSize() else Modifier.fillMaxSize().padding(start = 22.dp, end = 22.dp, top = 18.dp, bottom = 12.dp)) {
        when (screen) {
            Screen.HOME -> HomeScreen(app)
            Screen.LIVE -> LiveScreen(app)
            Screen.GUIDE -> GuideScreen(app)
            Screen.SPORT -> SportScreen(app)
            Screen.MOVIES -> LibraryScreen(app, series = false)
            Screen.SERIES -> LibraryScreen(app, series = true)
            Screen.SEARCH -> SearchScreen(app)
            Screen.APPS -> AppsScreen(app)
            Screen.SETTINGS -> SettingsScreen(app)
        }
    }
}

/** Umgebungslicht: zwei weiche Lichtflecken in der Akzentfarbe (einmal je Größe und Farbe berechnet). */
private fun Modifier.glow(): Modifier = drawWithCache {
    val top = Brush.radialGradient(
        listOf(Palette.accent.copy(alpha = 0.13f), Color.Transparent),
        center = Offset(size.width * 0.82f, size.height * 0.05f), radius = size.width * 0.55f,
    )
    val bottom = Brush.radialGradient(
        listOf(Palette.accentSoft.copy(alpha = 0.18f), Color.Transparent),
        center = Offset(size.width * 0.12f, size.height * 1.05f), radius = size.width * 0.5f,
    )
    onDrawBehind {
        drawRect(top)
        drawRect(bottom)
    }
}

/** Ringsum um [fraction] der Breite und Höhe nach innen. */
private fun Modifier.inset(fraction: Float): Modifier = if (fraction <= 0f) this else layout { measurable, constraints ->
    val x = (constraints.maxWidth * fraction).toInt()
    val y = (constraints.maxHeight * fraction).toInt()
    val placeable = measurable.measure(androidx.compose.ui.unit.Constraints.fixed(constraints.maxWidth - 2 * x, constraints.maxHeight - 2 * y))
    layout(constraints.constrainWidth(constraints.maxWidth), constraints.constrainHeight(constraints.maxHeight)) { placeable.place(x, y) }
}

/** Hinweis unten: gleitet herein und wieder hinaus (der letzte Text bleibt dabei stehen). */
@Composable
private fun Toast(line: String?, modifier: Modifier) {
    val last = remember { arrayOf("") }.also { if (line != null) it[0] = line }
    AnimatedVisibility(
        visible = line != null, modifier = modifier,
        enter = fadeIn(tween(160)) + slideInVertically(tween(200)) { it / 2 },
        exit = fadeOut(tween(160)) + slideOutVertically(tween(200)) { it / 2 },
    ) {
        Row(
            Modifier.background(Palette.raised, RoundedCornerShape(12.dp)).border(1.dp, Palette.accent.copy(alpha = 0.35f), RoundedCornerShape(12.dp))
                .padding(start = 10.dp, end = 18.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.width(4.dp).height(22.dp).background(Palette.accent, RoundedCornerShape(2.dp)))
            Spacer(Modifier.width(12.dp))
            Label(last[0], Type.body, maxLines = 3)
        }
    }
}
