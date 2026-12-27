package de.ayutv.desktop.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Bereiche der Einstellungen (linke Spalte), wie in der Android-App. */
enum class SettingsPage(val title: String, val description: String, val icon: String) {
    PLAYLISTS("Playlists", "Anbieter hinzufügen, ein- und ausschalten, Gruppen wählen", "☰"),
    PLAYBACK("Wiedergabe", "Puffer, Bild und Ton", "▶"),
    SUBTITLES("Untertitel & Übersetzung", "Sprache, Aussehen, OpenSubtitles, DeepL", "💬"),
    DISPLAY("Bedienung", "Umschalten, TV-Guide, Aussehen, Vollbild, Kindersicherung", "📺"),
    DATA("Netz & Daten", "Proxy, Prüfen & Testen, Speicher, Version, Fehlerbericht", "🌐"),
}

fun onOff(value: Boolean) = if (value) "An" else "Aus"

/**
 * Zeile der Einstellungen wie auf dem Fire TV: links Titel und Beschreibung, rechts der Wert in der Akzentfarbe. OK oder Klick ändert ihn,
 * [onMenu] (Rechtsklick, ☰) zeigt alle Möglichkeiten auf einmal.
 */
@Composable
fun SettingRow(
    title: String,
    value: String,
    description: String,
    modifier: Modifier = Modifier,
    focusRequester: FocusRequester? = null,
    onMenu: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val hovered by interaction.collectIsHoveredAsState()
    val fill by animateColorAsState(if (focused) Palette.accentSoft else if (hovered) Palette.raised else Palette.surface, tween(FOCUS_MS))
    val ring by animateFloatAsState(if (focused) 1f else 0f, tween(FOCUS_MS))
    val scale by animateFloatAsState(if (focused) 1.01f else 1f, tween(FOCUS_MS))
    val shape = RoundedCornerShape(10.dp)
    Row(
        modifier.fillMaxWidth()
            .let { if (focusRequester != null) it.focusRequester(focusRequester) else it }
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .background(fill, shape)
            .border(2.dp, Palette.accent.copy(alpha = ring), shape)
            .pressable(interaction, onClick, onMenu)
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Label(title, Type.body.copy(fontSize = 16.sp), maxLines = 2)
            // Auf der farbigen Fläche heller: Grau auf Rot war kaum zu lesen.
            if (description.isNotEmpty()) Label(description, Type.small, maxLines = Int.MAX_VALUE, color = if (focused) Color.White.copy(alpha = 0.82f) else null)
        }
        if (value.isNotEmpty()) {
            Spacer(Modifier.width(16.dp))
            Label(
                value,
                Type.body.copy(color = if (focused) Color.White else Palette.accent, fontWeight = if (focused) FontWeight.Bold else FontWeight.Normal, textAlign = TextAlign.End),
                Modifier.widthIn(max = 320.dp),
                maxLines = 3,
            )
        }
    }
}

/** Bereich in der linken Spalte. Mit Tasten genügt der Fokus zum Umschalten, mit der Maus ein Klick. */
@Composable
fun PageButton(page: SettingsPage, selected: Boolean, focusRequester: FocusRequester, onFocus: () -> Unit, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val hovered by interaction.collectIsHoveredAsState()
    val fill by animateColorAsState(
        when {
            focused -> Palette.accentSoft
            selected -> Palette.accentSoft.copy(alpha = 0.45f)
            hovered -> Palette.raised
            else -> Palette.raised.copy(alpha = 0f)
        },
        tween(FOCUS_MS),
    )
    val scale by animateFloatAsState(if (focused) 1.02f else 1f, tween(FOCUS_MS))
    Row(
        Modifier.fillMaxWidth().focusRequester(focusRequester).onFocusChanged { if (it.isFocused) onFocus() }
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .background(fill, RoundedCornerShape(10.dp))
            .pressable(interaction, onClick)
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Den Pfeil zeichnet Windows sonst als buntes Kästchen.
        Box(Modifier.width(30.dp)) {
            if (page == SettingsPage.PLAYBACK) NavIcon(NavIcons.PLAY, Palette.text, 20.dp) else Label(page.icon, Type.body.copy(fontSize = 16.sp))
        }
        Label(page.title, Type.body.copy(fontSize = 16.sp, color = if (selected || focused) Color.White else Palette.secondary), maxLines = 2)
    }
}

/** Gut sichtbarer An/Aus-Schalter: grün = aktiv, grau = aus, im Fokus mit weißem Rahmen. */
@Composable
fun ActiveToggle(enabled: Boolean, focusRequester: FocusRequester? = null, onToggle: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val hovered by interaction.collectIsHoveredAsState()
    val scale by animateFloatAsState(if (focused) 1.06f else 1f, tween(FOCUS_MS))
    val shape = RoundedCornerShape(20.dp)
    Box(
        Modifier.width(120.dp)
            .let { if (focusRequester != null) it.focusRequester(focusRequester) else it }
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .background(if (enabled) Color(0xFF2E9E5B) else if (focused || hovered) Palette.raised else Palette.surface, shape)
            .border(3.dp, if (focused) Color.White else Color.Transparent, shape)
            .pressable(interaction, onToggle)
            .padding(vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) { Label(if (enabled) "● Aktiv" else "○ Aus", Type.body.copy(color = Color.White)) }
}
