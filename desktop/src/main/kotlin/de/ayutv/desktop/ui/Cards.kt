package de.ayutv.desktop.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Kachel wie in der Android-App: feiner Rand, ausgewählt weiß umrandet, etwas größer und mit Leuchten in der Akzentfarbe. */
@Composable
fun Card(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onMenu: (() -> Unit)? = null,
    focusRequester: FocusRequester? = null,
    corner: Dp = 8.dp,
    container: Color = Palette.surface,
    focusedContainer: Color = container,
    focusScale: Float = 1.1f,
    content: @Composable BoxScope.(focused: Boolean) -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val hovered by interaction.collectIsHoveredAsState()
    val scale by animateFloatAsState(if (focused) focusScale else 1f, tween(FOCUS_MS + 40))
    val accent = Palette.accent
    val shape = RoundedCornerShape(corner)
    Box(
        modifier
            .let { if (focusRequester != null) it.focusRequester(focusRequester) else it }
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .drawBehind {
                // Drei weiche Ringe um die Kachel.
                if (focused) for (i in 1..3) {
                    val spread = i * 3.dp.toPx()
                    drawRoundRect(
                        accent.copy(alpha = 0.18f / i), Offset(-spread, -spread), Size(size.width + 2 * spread, size.height + 2 * spread),
                        CornerRadius(corner.toPx() + spread), Stroke(3.dp.toPx()),
                    )
                }
            }
            .pressable(interaction, onClick, onMenu)
            .clip(shape)
            .background(if (focused || hovered) focusedContainer else container)
            .border(if (focused) 2.5.dp else 1.dp, Color.White.copy(alpha = if (focused) 0.92f else if (hovered) 0.3f else 0.07f), shape),
    ) { content(focused) }
}

/** Sender-Kachel für die Reihen der Startseite: Logo und Name, darunter die laufende Sendung mit Fortschritt. */
@Composable
fun ChannelCard(name: String, line: String?, logo: String?, onClick: () -> Unit, progress: Float? = null, onMenu: (() -> Unit)? = null, focusRequester: FocusRequester? = null) =
    Card(onClick, Modifier.width(220.dp), onMenu, focusRequester, focusedContainer = Palette.raised) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val picture = rememberImage(logo)
                Box(Modifier.size(64.dp, 40.dp), contentAlignment = Alignment.Center) {
                    if (picture != null) Image(picture, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                    else Box(Modifier.fillMaxSize().background(Palette.raised, RoundedCornerShape(6.dp)), contentAlignment = Alignment.Center) {
                        Label(name.filter(Char::isLetterOrDigit).take(2).uppercase(), Type.small.copy(fontWeight = FontWeight.Bold))
                    }
                }
                Spacer(Modifier.width(10.dp))
                Label(name, Type.body.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold), Modifier.height(40.dp).padding(top = 1.dp), maxLines = 2)
            }
            Spacer(Modifier.height(10.dp))
            Label(line?.ifBlank { null } ?: "Keine Programminfo", Type.small.copy(fontSize = 12.sp))
            Spacer(Modifier.height(6.dp))
            Box(Modifier.fillMaxWidth().height(3.dp)) { if (progress != null) Progress(progress, height = 3) }
        }
    }

/** Poster-Kachel für Filme und Serien, der Titel steht im Bild. */
@Composable
fun PosterCard(
    title: String, image: String?, onClick: () -> Unit, modifier: Modifier = Modifier.width(150.dp), progress: Float? = null, subtitle: String? = null,
    onMenu: (() -> Unit)? = null, focusRequester: FocusRequester? = null,
) = Column(modifier) {
    Card(onClick, Modifier.fillMaxWidth().aspectRatio(2f / 3f), onMenu, focusRequester, container = Color.Transparent) {
        val picture = rememberImage(image)
        if (picture != null) Image(picture, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Palette.raised, Palette.surface))), contentAlignment = Alignment.Center) {
            Label(
                title.trim().firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "–",
                Type.display.copy(fontSize = 56.sp, fontWeight = FontWeight.Normal, color = Palette.secondary.copy(alpha = 0.45f)), Modifier.padding(bottom = 30.dp),
            )
        }
        Box(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xE6000000))))
                .padding(start = 8.dp, end = 8.dp, top = 26.dp, bottom = if (progress != null) 14.dp else 8.dp),
        ) { Label(title, Type.body.copy(fontSize = 14.sp, color = Color.White, fontWeight = FontWeight.SemiBold), maxLines = 3) }
        if (progress != null) Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(6.dp)) { Progress(progress, height = 3) }
    }
    if (subtitle != null) Label(subtitle, Type.small.copy(fontSize = 11.sp), Modifier.padding(top = 6.dp))
}

/** Überschrift mit kurzem Akzentstrich davor. */
@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) = Row(modifier.padding(start = 4.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
    Box(Modifier.width(4.dp).height(20.dp).background(Palette.accent, RoundedCornerShape(2.dp)))
    Spacer(Modifier.width(10.dp))
    Label(text, Type.heading.copy(fontSize = 20.sp, fontWeight = FontWeight.SemiBold))
}
