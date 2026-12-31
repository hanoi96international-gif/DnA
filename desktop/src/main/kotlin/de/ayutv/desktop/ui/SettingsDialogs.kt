package de.ayutv.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import de.ayutv.desktop.data.Playlist
import de.ayutv.desktop.data.PlaylistType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.FileDialog
import java.awt.Frame
import java.io.File

/** Beispielzeile im eingestellten Aussehen der Untertitel. */
@Composable
internal fun SubtitlePreview(user: de.ayutv.desktop.data.UserData, modifier: Modifier = Modifier.width(520.dp)) {
    val color = androidx.compose.ui.graphics.Color(0xFF000000 or user.subtitleColor.rgb.toLong())
    val shadow = when (user.subtitleBackground) {
        de.ayutv.desktop.data.SubtitleBackground.OUTLINE -> androidx.compose.ui.graphics.Shadow(androidx.compose.ui.graphics.Color.Black, androidx.compose.ui.geometry.Offset(1.5f, 1.5f), 3f)
        de.ayutv.desktop.data.SubtitleBackground.SHADOW -> androidx.compose.ui.graphics.Shadow(androidx.compose.ui.graphics.Color.Black, androidx.compose.ui.geometry.Offset(4f, 4f), 6f)
        de.ayutv.desktop.data.SubtitleBackground.BOX -> null
    }
    val bottom = when (user.subtitlePosition) {
        de.ayutv.desktop.data.SubtitlePosition.LOW -> 6.dp
        de.ayutv.desktop.data.SubtitlePosition.NORMAL -> 16.dp
        de.ayutv.desktop.data.SubtitlePosition.HIGH -> 40.dp
    }
    androidx.compose.foundation.layout.Box(
        modifier.height(130.dp).padding(vertical = 4.dp)
            .background(
                androidx.compose.ui.graphics.Brush.linearGradient(listOf(androidx.compose.ui.graphics.Color(0xFF2B4B6F), androidx.compose.ui.graphics.Color(0xFF6B8E5A), androidx.compose.ui.graphics.Color(0xFFC9B37E))),
                androidx.compose.foundation.shape.RoundedCornerShape(10.dp),
            ),
        contentAlignment = Alignment.BottomCenter,
    ) {
        val style = androidx.compose.ui.text.TextStyle(
            color = color, fontSize = (20 * user.subtitleSize.percent / 100).sp,
            fontWeight = androidx.compose.ui.text.font.FontWeight.Medium, shadow = shadow,
        )
        androidx.compose.foundation.layout.Box(
            Modifier.padding(bottom = bottom)
                .background(
                    if (user.subtitleBackground == de.ayutv.desktop.data.SubtitleBackground.BOX) androidx.compose.ui.graphics.Color(0xAA000000) else androidx.compose.ui.graphics.Color.Transparent,
                    androidx.compose.foundation.shape.RoundedCornerShape(4.dp),
                )
                .padding(horizontal = 8.dp, vertical = 2.dp),
        ) { Label("So sehen die Untertitel aus.", style) }
    }
}

/** Aufnahme beenden (läuft sie noch) bzw. löschen – erst nach Rückfrage, denn die Datei ist danach weg. */
internal fun askRemoveRecording(app: AppState, r: de.ayutv.desktop.data.Recording, show: (@Composable () -> Unit) -> Unit, onDismiss: () -> Unit) {
    val state = de.ayutv.desktop.data.Recording
    val (question, yes, done) = when (r.state) {
        state.RUNNING -> Triple("Aufnahme „${r.title}“ jetzt beenden? Was schon aufgenommen ist, bleibt.", "Beenden", "Aufnahme beendet")
        state.PLANNED -> Triple("Geplante Aufnahme „${r.title}“ löschen?", "Löschen", "Aufnahme gelöscht")
        else -> Triple("Aufnahme „${r.title}“ mit der Datei löschen?", "Löschen", "Aufnahme gelöscht")
    }
    show {
        ConfirmDialog(app, question, yes, {
            app.removeRecording(r, deleteFile = r.state != state.RUNNING)
            app.toast(done)
        }, onDismiss)
    }
}

/** Playlist anlegen oder ändern: M3U-Link oder Xtream-Zugang. Ein Xtream-Zugang wird vor dem Speichern geprüft. */
@Composable
internal fun PlaylistDialog(app: AppState, original: Playlist, onDismiss: () -> Unit) {
    val isNew = remember { app.store.playlists.value.none { it.id == original.id } }
    var name by remember { mutableStateOf(original.name) }
    var type by remember { mutableStateOf(original.type) }
    var url by remember { mutableStateOf(original.url) }
    var username by remember { mutableStateOf(original.username.orEmpty()) }
    var password by remember { mutableStateOf(original.password.orEmpty()) }
    var epg by remember { mutableStateOf(original.epgUrl.orEmpty()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val first = remember { FocusRequester() }
    val xtream = type == PlaylistType.XTREAM

    fun save() {
        error = when {
            url.isBlank() -> if (xtream) "Bitte die Server-Adresse eingeben." else "Bitte den Playlist-Link eingeben."
            xtream && (username.isBlank() || password.isBlank()) -> "Bitte Benutzername und Passwort eingeben."
            else -> null
        }
        if (busy || error != null) return
        // Denselben Zugang gibt es schon: den aktualisieren statt einen zweiten anlegen (eigene Gruppen bleiben).
        val same = if (!isNew) null else app.store.playlists.value.firstOrNull {
            de.ayutv.data.parse.PlaylistIdentity.same(it.type.name, it.url, it.username, type.name, url, username)
        }
        val saved = (same ?: original).copy(
            id = same?.id ?: if (isNew) app.store.playlistIdFor(type, url, username) else original.id,
            name = if (same != null && name.isBlank()) same.name else name.ifBlank { if (xtream) "Xtream" else "Playlist" }.trim(),
            type = type,
            url = url.trim(),
            username = username.trim().takeIf { xtream && it.isNotEmpty() },
            password = password.trim().takeIf { xtream && it.isNotEmpty() },
            epgUrl = epg.trim().ifEmpty { null },
        )
        busy = true
        scope.launch {
            // Nur einen neuen oder geänderten Zugang prüfen: Umbenennen geht auch, während der Server nicht antwortet.
            val access = listOf(saved.type, saved.url, saved.username, saved.password) != listOf(original.type, original.url, original.username, original.password)
            error = if (xtream && (isNew || access)) app.sync.verify(saved) else null
            busy = false
            if (error != null) return@launch
            app.store.savePlaylist(saved)
            if (same != null) app.toast("„${same.name}“ gibt es schon – aktualisiert, eigene Gruppen bleiben")
            onDismiss()
            app.scope.launch {
                runCatching { app.sync.syncPlaylist(saved.id).also { if (it) app.sync.syncGuide() } }
                    .onSuccess { if (it) app.toast("${saved.name} geladen") }
                    .onFailure { app.toast("${saved.name}: ${de.ayutv.data.net.NetError.tell(it)}") }
            }
        }
    }

    Overlay(app, onDismiss, width = 760) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Label(if (isNew) "Playlist hinzufügen" else "Playlist bearbeiten", Type.title.copy(fontSize = 26.sp))
            Label("Zugang deines IPTV-Anbieters eintragen – DnA-TV ist ein reiner Player.", Type.small.copy(fontSize = 14.sp))
            Row(Modifier.height(IntrinsicSize.Min).padding(top = 16.dp, bottom = 10.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TypeCard("Xtream Codes", "Server, Benutzername und Passwort. Filme, Serien und TV-Guide kommen automatisch.", xtream, Modifier.weight(1f), first) { type = PlaylistType.XTREAM }
                TypeCard("M3U-Link", "Eine Adresse (.m3u / .m3u8 / get.php). TV-Guide optional per XMLTV-Link.", !xtream, Modifier.weight(1f)) { type = PlaylistType.M3U }
            }
            Field("Name (optional), z. B. „Mein Anbieter“", name, { name = it })
            if (xtream) {
                Field("Server, z. B. http://anbieter.tv:8080", url, { url = it })
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Field("Benutzername", username, { username = it }, Modifier.weight(1f))
                    Field("Passwort", password, { password = it }, Modifier.weight(1f), secret = true)
                }
            } else Field("Playlist-Link (M3U/M3U8)", url, { url = it })
            Field(
                if (xtream) "EPG-Link (optional, der des Anbieters gilt immer zusätzlich)" else "EPG-Link XMLTV (optional, sonst automatisch aus der Playlist)",
                epg, { epg = it }, onSubmit = ::save,
            )
            error?.let {
                Label("⚠ $it", Type.body.copy(color = Color.White), Modifier.padding(top = 10.dp).fillMaxWidth().background(Palette.live.copy(alpha = 0.35f), RoundedCornerShape(8.dp)).padding(12.dp), maxLines = 4)
            }
            Row(Modifier.padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TextButton(if (busy) "Wird geprüft …" else "Speichern und laden", ::save, primary = true)
                TextButton("Abbrechen", onDismiss)
            }
        }
    }
    FocusOnShow(first)
}

@Composable
private fun TypeCard(title: String, description: String, selected: Boolean, modifier: Modifier, focusRequester: FocusRequester? = null, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val hovered by interaction.collectIsHoveredAsState()
    val shape = RoundedCornerShape(12.dp)
    Column(
        modifier.fillMaxHeight()
            .let { if (focusRequester != null) it.focusRequester(focusRequester) else it }
            .background(if (focused) Palette.accentSoft else if (selected) Palette.accentSoft.copy(alpha = 0.55f) else Palette.background.copy(alpha = if (hovered) 0.35f else 0.6f), shape)
            .border(2.dp, if (selected) Palette.accent else Color.Transparent, shape)
            .pressable(interaction, onClick)
            .padding(16.dp),
    ) {
        Label((if (selected) "● " else "○ ") + title, Type.body.copy(fontSize = 17.sp, color = Color.White))
        Label(description, Type.small.copy(fontSize = 13.sp, color = if (focused) Color.White else Palette.secondary), Modifier.padding(top = 4.dp), maxLines = 3)
    }
}

/** Sicherung übernehmen: direkt vom Fire TV (Adresse aus „Einrichtung per Handy“) oder aus einer Datei. */
@Composable
internal fun ImportDialog(app: AppState, onDismiss: () -> Unit) {
    var address by remember { mutableStateOf("") }
    var pin by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    fun done(result: Result<de.ayutv.desktop.data.BackupImport.Result>) {
        busy = false
        result.onSuccess { r ->
            onDismiss()
            app.toast(r.summary)
            app.applyProxy()
            app.syncNow()
        }.onFailure { app.toast(de.ayutv.data.net.NetError.tell(it)) }
    }

    Overlay(app, onDismiss, width = 600) {
        Column {
            Label("Sicherung vom Fire TV übernehmen", Type.heading)
            Spacer(Modifier.height(6.dp))
            Label(
                "Auf dem Fire TV: Einstellungen → Playlists öffnen (und offen lassen). Im Kasten „Einrichtung per Handy“ steht die " +
                    "Adresse mit Port 8095 und eine PIN – beides hier eintragen (nicht die der Handy-Fernbedienung). " +
                    "Passwörter von Playlists und Proxy kommen dabei immer mit (verschlüsselt übertragen).",
                Type.small, maxLines = 4,
            )
            Field("Adresse vom Fire TV (z. B. http://192.168.178.40:8095)", address, { address = it })
            Field("PIN aus „Einrichtung per Handy“", pin, { v -> pin = v.filter(Char::isDigit).take(8) })
            Field("Passwort (nur für „Aus Datei“, wenn die Datei eines hat)", password, { password = it }, secret = true)
            Spacer(Modifier.height(12.dp))
            Row {
                TextButton(if (busy) "Lädt …" else "Vom Fire TV laden", {
                    if (busy || address.isBlank()) return@TextButton
                    busy = true
                    app.scope.launch { done(runCatching { app.backup.fromFireTv(app.sync.http, address, pin) }) }
                }, primary = true)
                Spacer(Modifier.width(8.dp))
                TextButton("Aus Datei …", {
                    val file = chooseFile() ?: return@TextButton
                    busy = true
                    app.scope.launch {
                        done(runCatching {
                            val text = withContext(Dispatchers.IO) { file.readText() }
                            app.backup.import(text, password.ifEmpty { null })
                        })
                    }
                })
                Spacer(Modifier.width(8.dp))
                TextButton("Abbrechen", onDismiss)
            }
        }
    }
}

private fun chooseFile(): File? {
    val dialog = FileDialog(null as Frame?, "DnA-TV-Sicherung wählen", FileDialog.LOAD)
    dialog.setFilenameFilter { _, name -> name.endsWith(".json", ignoreCase = true) }
    dialog.isVisible = true
    val name = dialog.file ?: return null
    return File(dialog.directory, name)
}
