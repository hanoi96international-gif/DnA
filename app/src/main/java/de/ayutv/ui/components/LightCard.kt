package de.ayutv.ui.components

import android.view.KeyEvent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.inset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Border
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.contentColorFor
import de.ayutv.ui.theme.AyuColors

/** Aussehen einer Kachel: Ecken, Flächen und Rahmen, je in Ruhe und mit Fokus. */
data class CardLook(
    val corner: Dp = 8.dp,
    val container: Color,
    val focusedContainer: Color = container,
    val line: Dp = 1.dp,
    val lineColor: Color = Color.White.copy(alpha = 0.07f),
    val focusedLine: Dp = 2.5.dp,
    val focusedLineColor: Color = Color.White.copy(alpha = 0.92f),
    /** Reicht der Inhalt bis in die Ecken (Bilder)? Nur dann muss er rund zugeschnitten werden. */
    val fillsCorners: Boolean = true,
)

/**
 * Kachel für schwache Geräte (Fire TV Stick). Sie sieht aus wie die Fernseh-Kachel aus der Bibliothek und reagiert auf dieselben
 * Tasten, kostet je Bild aber viel weniger:
 *  - eine Ebene statt drei, und rund zugeschnitten wird nur, wo ein Bild bis in die Ecken reicht. Jeder Zuschnitt zwingt den
 *    Grafikchip, die Kachel für sich zu zeichnen – Texte und Flächen mehrerer Kacheln fasst er sonst zu einem Auftrag zusammen;
 *  - die Reihenfolge (gewählte Kachel oben) wechselt sofort. In der Bibliothek läuft sie rund 0,15 s lang weich um: Das sieht
 *    niemand, baute aber bei jedem Tastendruck rund neun Bilder lang zwei Kacheln neu auf.
 * Kurzbericht 24.12.: „Start“ 94 % der Bilder über 25 ms, 154 Bilder für 17 Tasten, meist im Warten auf die Grafik.
 *
 * Der Fokus wird nur beim Zeichnen und Anordnen gelesen: Der Inhalt baut sich dafür nicht neu auf.
 */
@Composable
internal fun LightCard(
    onClick: () -> Unit,
    onLongClick: (() -> Unit)?,
    look: CardLook,
    focusedScale: Float,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val focused = remember { mutableStateOf(false) }
    val click = rememberUpdatedState(onClick)
    val longClick = rememberUpdatedState(onLongClick)
    val keys = remember { CardKeys({ click.value() }, { longClick.value }) }
    val shape = remember(look.corner) { androidx.compose.foundation.shape.RoundedCornerShape(look.corner) }
    Column(
        modifier
            .focusedOnTop(focused)
            .graphicsLayer {
                val scale = if (focused.value) focusedScale else 1f
                scaleX = scale
                scaleY = scale
                this.shape = shape
                clip = look.fillsCorners
            }
            .tileKeys(focused, keys, { click.value() }, { longClick.value })
            .drawWithContent {
                val on = focused.value
                val radius = look.corner.toPx()
                val fill = if (on) look.focusedContainer else look.container
                if (fill.alpha > 0f) drawRoundRect(fill, cornerRadius = CornerRadius(radius))
                drawContent()
                // Rahmen innen am Rand: Außerhalb läge er im Zuschnitt.
                val line = (if (on) look.focusedLine else look.line).toPx()
                drawRoundRect(
                    if (on) look.focusedLineColor else look.lineColor,
                    topLeft = Offset(line / 2, line / 2),
                    size = Size(size.width - line, size.height - line),
                    cornerRadius = CornerRadius((radius - line / 2).coerceAtLeast(0f)),
                    style = Stroke(line),
                )
            },
    ) {
        CompositionLocalProvider(LocalContentColor provides AyuColors.TextPrimary) { content() }
    }
}

/** Das gewählte Element liegt über seinen Nachbarn – sofort, ohne die Seite neu aufzubauen. */
private fun Modifier.focusedOnTop(focused: State<Boolean>) = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints)
    layout(placeable.width, placeable.height) { placeable.place(0, 0, zIndex = if (focused.value) 0.5f else 0f) }
}

/** Fokus und Tasten einer Kachel oder Zeile, auch für die Bedienungshilfen. */
private fun Modifier.tileKeys(focused: MutableState<Boolean>, keys: CardKeys, click: () -> Unit, longClick: () -> (() -> Unit)?) = this
    .onFocusChanged {
        focused.value = it.isFocused
        if (!it.isFocused) keys.reset()
    }
    .onKeyEvent { keys.handle(it.nativeKeyEvent.action, it.nativeKeyEvent.keyCode, it.nativeKeyEvent.repeatCount) }
    .focusable()
    .semantics(mergeDescendants = true) {
        onClick { click(); true }
        onLongClick { longClick()?.let { it(); true } ?: false }
    }

/**
 * Zeile oder Schaltfläche für schwache Geräte (Senderliste, Seitenleiste, Einstellungen …), sparsam wie [LightCard]: Die Fläche der
 * Bibliothek baute bei jedem Tastendruck rund neun Bilder lang zwei Zeilen neu auf und schnitt jede rund zu. Rund zugeschnitten
 * wird hier nur mit [fillsCorners] (Bild bis in die Ecken).
 */
@Composable
internal fun LightSurface(
    onClick: () -> Unit,
    onLongClick: (() -> Unit)?,
    shape: Shape,
    colors: SurfaceTones,
    focusedScale: Float,
    border: SurfaceLines,
    fillsCorners: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val focused = remember { mutableStateOf(false) }
    val click = rememberUpdatedState(onClick)
    val longClick = rememberUpdatedState(onLongClick)
    val keys = remember { CardKeys({ click.value() }, { longClick.value }) }
    Box(
        modifier
            .focusedOnTop(focused)
            .graphicsLayer {
                val scale = if (focused.value) focusedScale else 1f
                scaleX = scale
                scaleY = scale
            }
            .tileKeys(focused, keys, { click.value() }, { longClick.value })
            .drawWithCache {
                val area = shape.createOutline(size, layoutDirection, this)
                val rest = lineOf(border.rest, shape)
                val chosen = lineOf(border.focused, shape)
                onDrawWithContent {
                    val on = focused.value
                    val fill = if (on) colors.focusedContainer else colors.container
                    if (fill.alpha > 0f) drawOutline(area, fill)
                    drawContent()
                    (if (on) chosen else rest)?.let { line -> inset(-line.inset) { drawOutline(line.outline, line.brush, style = line.stroke) } }
                }
            }
            .then(if (fillsCorners) Modifier.clip(shape) else Modifier),
        propagateMinConstraints = true,
    ) {
        // Nur wo die Schrift mit dem Fokus die Farbe wechselt, baut sich der Inhalt dafür (einmal) neu auf.
        val text = if (colors.content == colors.focusedContent || !focused.value) colors.content else colors.focusedContent
        CompositionLocalProvider(LocalContentColor provides text) { content() }
    }
}

private class TileLine(val outline: Outline, val brush: Brush, val stroke: Stroke, val inset: Float)

/** So kennzeichnet die Bibliothek einen Rahmen ohne eigene Form: mit einer leeren Form (gezeichnet sähe man nichts). */
private val NO_OWN_SHAPE = Border(BorderStroke(0.dp, Color.Transparent)).shape

/** Form des Rahmens: seine eigene, sonst die der Zeile. */
internal fun lineShape(border: Border, tile: Shape): Shape = if (border.shape == NO_OWN_SHAPE) tile else border.shape

/** Rahmen einer Zeile, fertig zum Zeichnen; wie in der Bibliothek mittig auf dem Rand. */
private fun CacheDrawScope.lineOf(border: Border, shape: Shape): TileLine? {
    val width = border.border.width.toPx()
    if (border == Border.None || width <= 0f) return null
    val inset = border.inset.toPx()
    return TileLine(lineShape(border, shape).createOutline(Size(size.width + 2 * inset, size.height + 2 * inset), layoutDirection, this), border.border.brush, Stroke(width), inset)
}

/** Farben einer Zeile, je in Ruhe und mit Fokus. */
data class SurfaceTones(val container: Color, val content: Color, val focusedContainer: Color, val focusedContent: Color, val pressedContainer: Color)

/** Rahmen einer Zeile, je in Ruhe und mit Fokus. */
data class SurfaceLines(val rest: Border, val focused: Border)

/**
 * Vorgaben für [Surface], mit denselben Namen und Werten wie in der Bibliothek (androidx.tv.material3). Deren Klassen geben ihre
 * Werte nicht heraus, die sparsame Zeile ([LightSurface]) braucht sie aber.
 */
object ClickableSurfaceDefaults {
    @Composable
    fun shape(shape: Shape = MaterialTheme.shapes.medium): Shape = shape

    @Composable
    fun colors(
        containerColor: Color = MaterialTheme.colorScheme.surface,
        contentColor: Color = contentColorFor(containerColor),
        focusedContainerColor: Color = MaterialTheme.colorScheme.inverseSurface,
        focusedContentColor: Color = contentColorFor(focusedContainerColor),
        pressedContainerColor: Color = focusedContainerColor,
    ) = SurfaceTones(containerColor, contentColor, focusedContainerColor, focusedContentColor, pressedContainerColor)

    fun scale(focusedScale: Float = 1.1f): Float = focusedScale

    fun border(border: Border = Border.None, focusedBorder: Border = border) = SurfaceLines(border, focusedBorder)
}

/**
 * Tasten einer Kachel, wie bei den Fernseh-Kacheln der Bibliothek: OK löst beim Loslassen aus, gehalten löst es (einmal) die
 * lange Taste aus. Kommt das Loslassen, ohne dass OK hier gedrückt wurde (Seite öffnete sich mit gedrückter Taste), passiert nichts.
 */
internal class CardKeys(private val click: () -> Unit, private val longClick: () -> (() -> Unit)?) {
    private var down = false
    private var long = false

    fun reset() {
        down = false
        long = false
    }

    /** Liefert true, wenn die Taste hier verbraucht ist. */
    fun handle(action: Int, keyCode: Int, repeat: Int): Boolean {
        if (!isOk(keyCode)) return false
        when (action) {
            KeyEvent.ACTION_DOWN -> {
                if (repeat == 0) {
                    down = true
                    long = false
                } else if (down && !long) longClick()?.let {
                    long = true
                    it()
                }
            }
            KeyEvent.ACTION_UP -> {
                val fire = down && !long
                reset()
                if (fire) click()
            }
        }
        return true
    }
}

/**
 * Für die Elemente der Bibliothek, die beim Loslassen auslösen, egal wo OK gedrückt wurde: Kam der Fokus erst mit gedrückter Taste hierher
 * (Seite gewechselt, gewählter Eintrag verschwunden), löste das Loslassen sonst dieses Element aus.
 */
internal class OwnPress {
    private var down = false

    fun reset() {
        down = false
    }

    /** Liefert true, wenn die Taste woanders gedrückt wurde und hier nichts auslösen darf. */
    fun isForeign(action: Int, keyCode: Int, repeat: Int): Boolean {
        if (!isOk(keyCode)) return false
        if (action == KeyEvent.ACTION_DOWN && repeat == 0) down = true
        val foreign = !down
        if (action == KeyEvent.ACTION_UP) down = false
        return foreign
    }
}

private fun isOk(keyCode: Int) =
    keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
