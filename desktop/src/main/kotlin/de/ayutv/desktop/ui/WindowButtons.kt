package de.ayutv.desktop.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import de.ayutv.desktop.WindowControl

/**
 * Knöpfe des Fensters im Vollbild, oben rechts wie bei Windows: minimieren, zurück zum Fenster, schließen. Sichtbar, solange sich die Maus
 * bewegt. Mit Tasten sind sie nicht wählbar (dort genügen Esc und F11), damit der Fokus nie aus Versehen auf „Schließen“ landet.
 */
@Composable
fun WindowButtons(window: WindowControl, modifier: Modifier = Modifier) {
    AnimatedVisibility(window.fullscreen && window.mouseActive, modifier, enter = fadeIn(tween(120)), exit = fadeOut(tween(250))) {
        Row(Modifier.background(Color(0xCC0B0C0F), RoundedCornerShape(bottomStart = 10.dp))) {
            WindowButton(Color.White.copy(alpha = 0.14f), window::minimize) { drawLine(it, Offset(0f, size.height * 0.55f), Offset(size.width, size.height * 0.55f), LINE.toPx()) }
            WindowButton(Color.White.copy(alpha = 0.14f), window::leave) { color ->
                // Zwei versetzte Rechtecke: „Verkleinern“.
                val d = size.width * 0.25f
                drawRect(color, Offset(0f, d), Size(size.width - d, size.height - d), style = Stroke(LINE.toPx()))
                drawLine(color, Offset(d, 0f), Offset(size.width, 0f), LINE.toPx())
                drawLine(color, Offset(size.width, 0f), Offset(size.width, size.height - d), LINE.toPx())
                drawLine(color, Offset(d, 0f), Offset(d, d), LINE.toPx())
                drawLine(color, Offset(size.width - d, size.height - d), Offset(size.width, size.height - d), LINE.toPx())
            }
            WindowButton(Color(0xFFE81123), { window.onClose() }) {
                drawLine(it, Offset.Zero, Offset(size.width, size.height), LINE.toPx())
                drawLine(it, Offset(size.width, 0f), Offset(0f, size.height), LINE.toPx())
            }
        }
    }
}

private val LINE = 1.4.dp

@Composable
private fun WindowButton(hover: Color, onClick: () -> Unit, draw: DrawScope.(Color) -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Box(
        Modifier.width(52.dp).height(38.dp).background(if (hovered) hover else Color.Transparent)
            .focusProperties { canFocus = false }.hoverable(interaction).clickable(interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Canvas(Modifier.size(11.dp)) { draw(Color.White) } }
}
