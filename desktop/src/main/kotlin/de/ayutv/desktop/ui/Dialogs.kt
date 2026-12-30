package de.ayutv.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

/** Eintrag in einem Auswahlmenü. */
data class MenuItem(val label: String, val action: () -> Unit)

/**
 * Abgedunkelte Fläche mit Kasten in der Mitte (Aussehen wie auf dem Fire TV); Klick daneben oder Esc schließt. Im Kasten ist immer etwas
 * ausgewählt, und die Pfeiltasten bleiben darin: Sonst wählte man blind auf der Seite dahinter.
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun Overlay(app: AppState, onDismiss: () -> Unit, width: Int = 520, content: @Composable () -> Unit) {
    BackHandler(app) { onDismiss() }
    val page = LocalFocusMemory.current
    val own = remember { FocusMemory() }
    DisposableEffect(page, own) {
        page.opened(own)
        onDispose { page.closed(own) }
    }
    // Weich einblenden: Hintergrund dunkelt ab, der Kasten wächst leicht heran (nur Grafikkarte, kein neues Layout).
    val appear = remember { androidx.compose.animation.core.Animatable(0f) }
    LaunchedEffect(Unit) { appear.animateTo(1f, androidx.compose.animation.core.tween(180)) }
    val box = remember { FocusRequester() }
    var inside by remember { mutableStateOf(false) }
    // Hat der Inhalt nicht selbst schon etwas gewählt: das Erste.
    LaunchedEffect(Unit) {
        delay(120)
        repeat(20) {
            if (inside) return@LaunchedEffect
            runCatching { box.requestFocus(FocusDirection.Enter) }
            delay(50)
        }
    }
    Box(
        Modifier.fillMaxSize()
            .graphicsLayer { alpha = appear.value }
            .background(Color(0x99000000))
            .focusProperties { canFocus = false }
            .clickable(remember { MutableInteractionSource() }, indication = null, onClick = onDismiss)
            .padding(vertical = 24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.width(width.dp).heightIn(max = 760.dp)
                .graphicsLayer {
                    val s = 0.94f + 0.06f * appear.value
                    scaleX = s
                    scaleY = s
                    translationY = (1f - appear.value) * 24f
                }
                .focusRequester(box)
                .onFocusChanged { inside = it.hasFocus }
                .focusProperties { onExit = { if (requestedFocusDirection !in listOf(FocusDirection.Enter, FocusDirection.Exit)) cancelFocusChange() } }
                .focusGroup()
                .focusProperties { canFocus = false }
                .clickable(remember { MutableInteractionSource() }, indication = null) {}
                .background(Palette.raised, RoundedCornerShape(14.dp))
                .padding(24.dp),
        ) { CompositionLocalProvider(LocalFocusMemory provides own, content) }
    }
}

/**
 * Auswahlmenü. OK wird erst angenommen, wenn die Taste losgelassen wurde, nachdem das Menü offen ist (sonst wählt
 * das Loslassen des langen Drückens, das das Menü geöffnet hat, gleich den ersten Eintrag).
 */
@Composable
fun MenuDialog(app: AppState, title: String, items: List<MenuItem>, onDismiss: () -> Unit) {
    Overlay(app, onDismiss) {
        Column {
            Label(title, Type.heading, Modifier.padding(bottom = 12.dp), maxLines = 2)
            val first = remember { FocusRequester() }
            val opened = remember { System.currentTimeMillis() }
            LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                itemsIndexed(items) { index, item ->
                    MenuRow(item.label, focusRequester = if (index == 0) first else null) {
                        if (System.currentTimeMillis() - opened < 250) return@MenuRow
                        onDismiss()
                        item.action()
                    }
                }
            }
            FocusOnShow(first)
        }
    }
}

/** Zeile in einem Kasten ([MenuDialog], Profilwahl): dunkle Fläche, ausgewählt in der Akzentfarbe. */
@Composable
fun MenuRow(label: String, selected: Boolean = false, focusRequester: FocusRequester? = null, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val hovered by interaction.collectIsHoveredAsState()
    Row(
        Modifier.fillMaxWidth()
            .let { if (focusRequester != null) it.focusRequester(focusRequester) else it }
            .background(if (focused) Palette.accentSoft else if (hovered) Palette.accentSoft.copy(alpha = 0.35f) else Palette.surface, RoundedCornerShape(8.dp))
            .pressable(interaction, onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Label(label, Type.body.copy(fontSize = 16.sp), Modifier.weight(1f))
        if (selected) Label("✓", Type.body.copy(color = if (focused) Color.White else Palette.accent))
    }
}

/** Namen eingeben (neue Gruppe, Umbenennen). */
@Composable
fun NameDialog(app: AppState, title: String, initial: String = "", onDone: (String) -> Unit, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf(initial) }
    val field = remember { FocusRequester() }
    Overlay(app, onDismiss) {
        Column {
            Label(title, Type.heading)
            Spacer(Modifier.height(8.dp))
            val submit = {
                if (name.isNotBlank()) {
                    onDismiss()
                    onDone(name.trim())
                }
            }
            Field("Name", name, { name = it }, focusRequester = field, onSubmit = submit)
            Spacer(Modifier.height(12.dp))
            Row {
                TextButton("Speichern", submit, primary = true)
                Spacer(Modifier.width(8.dp))
                TextButton("Abbrechen", onDismiss)
            }
        }
    }
    FocusOnShow(field)
}

/** Fällige Erinnerung: „Gleich: … auf … – umschalten?“ (OK schaltet um, Zurück schließt). */
@Composable
fun ReminderDialog(app: AppState, reminder: de.ayutv.desktop.data.Reminder) {
    val first = remember { FocusRequester() }
    Overlay(app, { app.dueReminder = null }) {
        Column {
            Label("⏰ " + if (reminder.start > System.currentTimeMillis()) "Gleich um ${clock(reminder.start)}" else "Läuft seit ${clock(reminder.start)}", Type.small, color = Palette.accent)
            Label(reminder.title, Type.heading, maxLines = 3)
            Label("auf ${reminder.channelName}", Type.body)
            Spacer(Modifier.height(14.dp))
            Row {
                TextButton("Umschalten", { app.acceptReminder(reminder) }, primary = true, focusRequester = first)
                Spacer(Modifier.width(8.dp))
                TextButton("Später", { app.dueReminder = null })
            }
        }
    }
    FocusOnShow(first, reminder)
}

/** Wer schaut? Profile wählen (mit PIN, falls gesetzt) oder ein neues anlegen. */
@Composable
fun ProfileDialog(app: AppState, onDismiss: () -> Unit) {
    val profiles by app.store.profiles.collectAsState()
    val current by app.store.profile.collectAsState()
    var dialog by remember { mutableStateOf<(@Composable () -> Unit)?>(null) }
    val first = remember { FocusRequester() }
    Overlay(app, onDismiss) {
        Column {
            Label("Wer schaut?", Type.heading)
            Spacer(Modifier.height(10.dp))
            LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                itemsIndexed(profiles) { index, p ->
                    MenuRow("👤  ${p.name}" + if (p.pin.isNotEmpty()) "  🔒" else "", p.id == current, if (index == 0) first else null) {
                        if (p.pin.isEmpty() || p.id == current) app.switchProfile(p.id)
                        else dialog = { PinDialog(app, "PIN für „${p.name}“", { pin -> app.switchProfile(p.id, pin) }, { dialog = null }, { app.store.profilePinRefusal(p.id) }) }
                    }
                }
                item {
                    MenuRow("＋  Neues Profil") {
                        dialog = { NameDialog(app, "Neues Profil", onDone = { name -> app.store.createProfile(name) }, onDismiss = { dialog = null }) }
                    }
                }
            }
        }
    }
    FocusOnShow(first)
    dialog?.invoke()
}

/** PIN eingeben (Kindersicherung). [onPin] liefert true, wenn die PIN stimmt, [refusal] sonst, was dasteht. */
@Composable
fun PinDialog(app: AppState, title: String, onPin: (String) -> Boolean, onDismiss: () -> Unit, refusal: () -> String = { "Falsche PIN." }) {
    var pin by remember { mutableStateOf("") }
    val field = remember { FocusRequester() }
    Overlay(app, onDismiss) {
        Column {
            Label(title, Type.heading, maxLines = 2)
            Spacer(Modifier.height(8.dp))
            val submit: () -> Unit = {
                if (onPin(pin)) {
                    onDismiss()
                } else {
                    app.toast(refusal())
                    pin = ""
                }
            }
            Field("PIN", pin, { pin = it.filter(Char::isDigit) }, secret = true, focusRequester = field, onSubmit = submit)
            Spacer(Modifier.height(12.dp))
            Row {
                TextButton("OK", submit, primary = true)
                Spacer(Modifier.width(8.dp))
                TextButton("Abbrechen", onDismiss)
            }
        }
    }
    FocusOnShow(field)
}

/** Ja/Nein-Frage. */
@Composable
fun ConfirmDialog(app: AppState, question: String, yes: String = "Ja", onYes: () -> Unit, onDismiss: () -> Unit) {
    val first = remember { FocusRequester() }
    Overlay(app, onDismiss) {
        Column {
            Label(question, Type.body, maxLines = 4)
            Spacer(Modifier.height(14.dp))
            Row {
                TextButton(yes, { onDismiss(); onYes() }, primary = true, focusRequester = first)
                Spacer(Modifier.width(8.dp))
                TextButton("Abbrechen", onDismiss)
            }
        }
    }
    FocusOnShow(first)
}
