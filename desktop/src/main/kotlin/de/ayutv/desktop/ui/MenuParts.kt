package de.ayutv.desktop.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

/** Breite des Menüs rechts im Bild. */
internal val MENU_WIDTH = 450.dp

/** Abdunkeln des Bildes hinter dem Menü, zur rechten Seite hin stärker. */
internal val MenuScrim = Brush.horizontalGradient(0f to Color.Transparent, 0.45f to Color.Black.copy(alpha = 0.18f), 1f to Color.Black.copy(alpha = 0.55f))

/** Fast deckend, links etwas durchscheinend: Das Bild bleibt zu ahnen, der Text ist gut lesbar. */
private val MenuBackground = Brush.horizontalGradient(listOf(Color(0xE6090A0D), Color(0xF7090A0D)))

/** Dunkle Schrift auf der hellen Fokus-Pille. */
private val OnPill = Color(0xFF111216)

/** Rahmen des Menüs rechts im Bild: Glaskante links und ein Hauch Akzentlicht oben rechts. */
@Composable
internal fun MenuPanel(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val accent = Palette.accent
    Column(
        modifier.fillMaxHeight().width(MENU_WIDTH).background(MenuBackground)
            .drawBehind {
                drawRect(Brush.radialGradient(listOf(accent.copy(alpha = 0.14f), Color.Transparent), Offset(size.width, 0f), size.width * 0.9f))
                drawRect(Color.White.copy(alpha = 0.08f), size = Size(1.dp.toPx(), size.height))
            }
            .padding(top = 28.dp),
        content = content,
    )
}

/** Überschrift des Menüs, auf Unterseiten mit „‹“ (auch zum Anklicken), darunter eine hauchfeine Linie. */
@Composable
internal fun MenuTitle(text: String, back: (() -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth().then(if (back != null) Modifier.clickable(remember { MutableInteractionSource() }, indication = null, onClick = back) else Modifier)
            .padding(start = 28.dp, end = 20.dp, bottom = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (back != null) Label("‹", Type.body.copy(color = Palette.accent, fontSize = 26.sp, fontWeight = FontWeight.Bold), Modifier.padding(end = 10.dp))
        Label(text, Type.body.copy(color = Color.White, fontSize = 25.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = (-0.3).sp))
    }
    Box(Modifier.padding(horizontal = 28.dp).fillMaxWidth().height(1.dp).background(Color.White.copy(alpha = 0.07f)))
}

/** Die Zeilen unter der Überschrift. */
@Composable
internal fun MenuList(content: LazyListScope.() -> Unit) =
    LazyColumn(contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 28.dp), verticalArrangement = Arrangement.spacedBy(4.dp), content = content)

/** Zwischenüberschrift: kleine Versalien mit Sperrung. */
@Composable
internal fun MenuHeader(text: String) = Label(
    text.uppercase(), Type.small.copy(color = Palette.secondary, fontWeight = FontWeight.Bold, fontSize = 11.5.sp, letterSpacing = 1.6.sp),
    Modifier.padding(start = 14.dp, top = 18.dp, bottom = 6.dp),
)

@Composable
internal fun MenuHint(text: String) =
    Label(text, Type.small.copy(color = Palette.secondary, fontSize = 13.sp, lineHeight = 18.sp), Modifier.padding(horizontal = 14.dp, vertical = 6.dp), maxLines = 8)

/** Zeile im Menü: Fokus als helle Pille mit dunkler Schrift (wie die Seitenleiste), ohne Vergrößern. Die Maus hebt sie nur leicht hervor. */
@Composable
internal fun MenuSurface(onClick: () -> Unit, focusRequester: FocusRequester? = null, content: @Composable RowScope.(focused: Boolean) -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val hovered by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()
    Row(
        Modifier.fillMaxWidth()
            .let { if (focusRequester != null) it.focusRequester(focusRequester) else it }
            .clip(RoundedCornerShape(12.dp))
            .background(
                when {
                    focused -> if (pressed) Color(0xFFDADADF) else PILL
                    hovered -> Color.White.copy(alpha = 0.09f)
                    else -> Color.Transparent
                },
            )
            .pressable(interaction, onClick)
            .padding(horizontal = 12.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) { content(focused) }
}

/** Auswahl: Punkt (eins von mehreren) oder Kästchen ([check]: an/aus). */
@Composable
internal fun OptionRow(label: String, selected: Boolean, focusRequester: FocusRequester? = null, check: Boolean = false, onClick: () -> Unit) =
    MenuSurface(onClick, focusRequester) { focused ->
        MenuIndicator(selected, check, focused)
        Spacer(Modifier.width(16.dp))
        Label(
            label, Type.body.copy(color = if (focused) OnPill else Color.White, fontSize = 16.sp, fontWeight = if (selected || focused) FontWeight.Bold else FontWeight.Medium),
            maxLines = 2,
        )
    }

@Composable
private fun MenuIndicator(selected: Boolean, check: Boolean, focused: Boolean) {
    val shape = if (check) RoundedCornerShape(5.dp) else CircleShape
    val ring = if (focused) OnPill.copy(alpha = 0.45f) else Color.White.copy(alpha = 0.45f)
    Box(
        Modifier.size(20.dp).clip(shape).background(if (selected) Palette.accent else Color.Transparent).border(2.dp, if (selected) Palette.accent else ring, shape),
        contentAlignment = Alignment.Center,
    ) {
        if (selected) {
            if (check) Canvas(Modifier.size(12.dp)) {
                val tick = Path().apply {
                    moveTo(size.width * 0.12f, size.height * 0.55f)
                    lineTo(size.width * 0.42f, size.height * 0.82f)
                    lineTo(size.width * 0.9f, size.height * 0.2f)
                }
                drawPath(tick, Color.White, style = Stroke(2.2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            } else Box(Modifier.size(8.dp).clip(CircleShape).background(Color.White))
        }
    }
}

/** Einmalige Aktion (Favorit, Aufnahme, Datei laden …): Symbol statt Auswahlpunkt. */
@Composable
internal fun ActionRow(icon: String, label: String, focusRequester: FocusRequester? = null, onClick: () -> Unit) = MenuSurface(onClick, focusRequester) { focused ->
    Box(Modifier.width(38.dp), contentAlignment = Alignment.Center) { Label(icon, Type.body.copy(color = Palette.accent, fontSize = 18.sp)) }
    Spacer(Modifier.width(16.dp))
    Label(label, Type.body.copy(color = if (focused) OnPill else Color.White, fontSize = 15.sp, fontWeight = if (focused) FontWeight.Bold else FontWeight.Medium), maxLines = 2)
}

/** Zeile der Übersicht: Symbol, Name, aktueller Wert, Pfeil zur Unterseite. */
@Composable
internal fun PageRow(section: MenuSection, value: String, focusRequester: FocusRequester, onClick: () -> Unit) = MenuSurface(onClick, focusRequester) { focused ->
    Box(
        Modifier.size(38.dp).clip(RoundedCornerShape(10.dp)).background(if (focused) Palette.accent else Color.White.copy(alpha = 0.07f)),
        contentAlignment = Alignment.Center,
    ) { MenuGlyph(section, if (focused) Color.White else Color.White.copy(alpha = 0.85f)) }
    Spacer(Modifier.width(16.dp))
    Column(Modifier.weight(1f)) {
        Label(section.title, Type.body.copy(color = if (focused) OnPill else Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold))
        Label(value, Type.small.copy(color = if (focused) OnPill.copy(alpha = 0.62f) else Palette.secondary, fontSize = 13.sp))
    }
    val arrow = if (focused) OnPill.copy(alpha = 0.55f) else Color.White.copy(alpha = 0.35f)
    Canvas(Modifier.size(width = 10.dp, height = 16.dp)) {
        val path = Path().apply {
            moveTo(size.width * 0.2f, size.height * 0.15f)
            lineTo(size.width * 0.8f, size.height * 0.5f)
            lineTo(size.width * 0.2f, size.height * 0.85f)
        }
        drawPath(path, arrow, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

/** Fokus auf die Zeile, sobald sie da ist. */
@Composable
internal fun FocusOnOpen(requester: FocusRequester) {
    LaunchedEffect(requester) {
        repeat(20) {
            if (requester.focusNow()) return@LaunchedEffect
            delay(16)
        }
    }
}

/** Symbole der Menüseiten als Linien, wie auf dem Fire TV: Sprechblase mit Zeilen, Lautsprecher, Schieberegler, Bild mit Bergen, Mond. */
@Composable
private fun MenuGlyph(section: MenuSection, color: Color) {
    if (section == MenuSection.LOOK) return Label("Aa", Type.body.copy(color = color, fontSize = 15.sp, fontWeight = FontWeight.Bold))
    Canvas(Modifier.size(20.dp)) {
        val w = size.width
        val h = size.height
        val stroke = Stroke(1.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        fun line(x1: Float, y1: Float, x2: Float, y2: Float) = drawLine(color, Offset(w * x1, h * y1), Offset(w * x2, h * y2), stroke.width, StrokeCap.Round)
        fun path(vararg points: Pair<Float, Float>, closed: Boolean = false) = Path().apply {
            points.forEachIndexed { i, (x, y) -> if (i == 0) moveTo(w * x, h * y) else lineTo(w * x, h * y) }
            if (closed) close()
        }
        when (section) {
            MenuSection.SUBTITLES -> {
                drawRoundRect(color, Offset(w * 0.06f, h * 0.18f), Size(w * 0.88f, h * 0.64f), CornerRadius(w * 0.14f), style = stroke)
                line(0.24f, 0.44f, 0.5f, 0.44f); line(0.6f, 0.44f, 0.76f, 0.44f)
                line(0.24f, 0.62f, 0.36f, 0.62f); line(0.46f, 0.62f, 0.76f, 0.62f)
            }
            MenuSection.AUDIO -> {
                drawPath(path(0.08f to 0.38f, 0.26f to 0.38f, 0.48f to 0.18f, 0.48f to 0.82f, 0.26f to 0.62f, 0.08f to 0.62f, closed = true), color, style = stroke)
                drawArc(color, -45f, 90f, false, Offset(w * 0.42f, h * 0.3f), Size(w * 0.3f, h * 0.4f), style = stroke)
                drawArc(color, -50f, 100f, false, Offset(w * 0.4f, h * 0.14f), Size(w * 0.54f, h * 0.72f), style = stroke)
            }
            MenuSection.SOUND -> for ((x, knob) in listOf(0.22f to 0.62f, 0.5f to 0.32f, 0.78f to 0.55f)) {
                line(x, 0.12f, x, 0.88f)
                drawCircle(color, w * 0.1f, Offset(w * x, h * knob))
            }
            MenuSection.PICTURE -> {
                drawRoundRect(color, Offset(w * 0.06f, h * 0.16f), Size(w * 0.88f, h * 0.68f), CornerRadius(w * 0.1f), style = stroke)
                drawPath(path(0.14f to 0.74f, 0.4f to 0.46f, 0.58f to 0.64f, 0.7f to 0.54f, 0.86f to 0.74f), color, style = stroke)
                drawCircle(color, w * 0.07f, Offset(w * 0.7f, h * 0.34f))
            }
            MenuSection.SLEEP -> {
                val moon = Path().apply { addOval(Rect(w * 0.1f, h * 0.1f, w * 0.9f, h * 0.9f)) }
                val bite = Path().apply { addOval(Rect(w * 0.32f, h * -0.04f, w * 1.06f, h * 0.7f)) }
                drawPath(Path.combine(PathOperation.Difference, moon, bite), color, style = stroke)
            }
            MenuSection.LOOK -> Unit
        }
    }
}
