package de.ayutv.desktop.ui

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

/** Breite der Seitenleiste: zugeklappt nur Symbole, aufgeklappt liegt sie über dem Inhalt. */
val NAV_COLLAPSED = 72.dp
private val NAV_EXPANDED = 220.dp

/**
 * Seitenleiste wie in der Android-App: zugeklappt nur die Symbole; mit dem Fokus der Tastatur oder dem Mauszeiger klappt sie über den Inhalt
 * auf und nennt die Namen. OK oder Klick öffnet den Bereich, ▲/▼ bleiben in der Leiste.
 */
@Composable
fun Sidebar(app: AppState) {
    val user by app.store.user.collectAsState()
    val screens = remember(user.showGuide) { Screen.entries.filter { it != Screen.GUIDE || user.showGuide } }
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    var pointed by remember { mutableStateOf(false) }
    var focused by remember { mutableStateOf(false) }
    // Erst nach kurzem Verweilen auf: Wer mit der Maus nur vorbeifährt, soll den Inhalt nicht verdeckt bekommen.
    LaunchedEffect(hovered) {
        delay(if (hovered) 120 else 180)
        pointed = hovered
    }
    val expanded = pointed || focused && !Pointing.mouse
    val width by animateDpAsState(if (expanded) NAV_EXPANDED else NAV_COLLAPSED, spring(dampingRatio = 0.9f, stiffness = 700f))
    val dim by animateFloatAsState(if (expanded) 1f else 0f, tween(220))
    val names by animateFloatAsState(if (expanded) 1f else 0f, if (expanded) tween(180, delayMillis = 60) else tween(90))
    val current = remember { FocusRequester() }
    // OK mit Tasten: gleich in den Bereich hinein, statt erst noch ▶ drücken zu müssen.
    var enterTick by remember { mutableStateOf(0) }
    val focusManager = LocalFocusManager.current
    LaunchedEffect(enterTick) {
        if (enterTick == 0) return@LaunchedEffect
        // Ein Bereich baut sich gerade noch auf und holt sich den Fokus oft selbst; darum mehrmals nachsehen.
        delay(200)
        for (attempt in 0 until 20) {
            if (!focused || focusManager.moveFocus(FocusDirection.Right)) break
            delay(50)
        }
    }
    val shade = remember { Brush.horizontalGradient(listOf(Color.Black.copy(alpha = 0.6f), Color.Black.copy(alpha = 0.24f), Color.Transparent)) }
    if (dim > 0f) Box(Modifier.fillMaxSize().drawBehind { drawRect(shade, alpha = dim) })
    BoxWithConstraints(
        Modifier.fillMaxHeight().width(width).clipToBounds()
            .background(Brush.horizontalGradient(listOf(Palette.surface, Palette.surface.copy(alpha = if (expanded) 0.97f else 0.88f))))
            // Hauchfeine Kante rechts, statt eines harten Übergangs zum Inhalt.
            .drawBehind { drawRect(Color.White.copy(alpha = 0.06f), Offset(size.width - 1.dp.toPx(), 0f), Size(1.dp.toPx(), size.height)) }
            .hoverable(hover)
            .onFocusChanged { focused = it.hasFocus }
            .keepVerticalFocus(),
        contentAlignment = Alignment.TopStart,
    ) {
        // Alle Bereiche sollen ohne Scrollen ins Fenster passen: Abstand je Eintrag aus der Höhe.
        val rowPadding = ((maxHeight - 32.dp - 48.dp - 3.dp * (screens.size + 1)) / screens.size - 22.dp).div(2).coerceIn(2.dp, 10.dp)
        Column(
            // In voller Breite angeordnet, zu sehen ist nur der Teil bis zur Kante: So springt beim Aufklappen nichts.
            Modifier.fillMaxHeight().requiredWidthFromStart(NAV_EXPANDED).restoresFocus(current).focusGroup()
                .verticalScroll(rememberScrollState())
                .padding(vertical = 16.dp, horizontal = 10.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            BasicText(
                buildAnnotatedString {
                    append("DnA")
                    pushStyle(SpanStyle(color = Palette.accent))
                    append(if (expanded) "·TV" else "·")
                    pop()
                },
                Modifier.padding(start = 12.dp, bottom = 12.dp),
                style = Type.title.copy(fontWeight = FontWeight.ExtraBold, fontSize = if (expanded) 23.sp else 19.sp, lineHeight = 31.sp, letterSpacing = (-0.4).sp),
                maxLines = 1,
            )
            screens.forEach { screen ->
                NavItem(screen, app.screen == screen, rowPadding, if (expanded) NAV_EXPANDED - 20.dp else NAV_COLLAPSED - 20.dp, names, if (app.screen == screen) current else null) {
                    app.screen = screen
                    pointed = false
                    if (!Pointing.mouse) enterTick++
                }
            }
        }
    }
}

/** Feste Breite ab dem linken Rand, auch wenn außen weniger Platz ist (dann abgeschnitten statt gestaucht oder mittig verschoben). */
private fun Modifier.requiredWidthFromStart(width: Dp): Modifier = layout { measurable, constraints ->
    val w = width.roundToPx()
    val placeable = measurable.measure(constraints.copy(minWidth = w, maxWidth = w))
    layout(constraints.constrainWidth(w), placeable.height) { placeable.place(0, 0) }
}

@Composable
private fun NavItem(screen: Screen, selected: Boolean, rowPadding: Dp, width: Dp, names: Float, requester: FocusRequester?, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val hovered by interaction.collectIsHoveredAsState()
    val pill = focused && !Pointing.mouse
    val accent = Palette.accent
    val icon = if (pill) (if (selected) Palette.accentSoft else ON_PILL) else if (selected) accent else if (hovered) Palette.text else Palette.secondary
    Row(
        Modifier.width(width)
            .let { if (requester != null) it.focusRequester(requester) else it }
            .background(if (pill) PILL else if (hovered) Color.White.copy(alpha = 0.06f) else Color.Transparent, RoundedCornerShape(12.dp))
            // Der gewählte Bereich trägt links einen Akzentstrich.
            .drawBehind {
                if (selected && !pill) drawRoundRect(accent, Offset(0f, size.height * 0.25f), Size(3.dp.toPx(), size.height * 0.5f), CornerRadius(2.dp.toPx()))
            }
            .pressable(interaction, onClick)
            .padding(horizontal = 14.dp, vertical = rowPadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        NavIcon(screen.icon, icon)
        Spacer(Modifier.width(14.dp))
        Label(
            screen.label,
            Type.body.copy(fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold, color = if (pill) ON_PILL else if (selected || hovered) Palette.text else Palette.secondary),
            Modifier.graphicsLayer { alpha = names },
        )
    }
}
