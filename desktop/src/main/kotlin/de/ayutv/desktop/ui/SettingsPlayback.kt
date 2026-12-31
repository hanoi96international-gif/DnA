package de.ayutv.desktop.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import de.ayutv.data.Languages
import de.ayutv.desktop.data.AudioMode
import de.ayutv.desktop.data.PictureFit
import de.ayutv.desktop.data.Playlist
import de.ayutv.desktop.data.PlaylistType
import de.ayutv.desktop.data.SubtitleBackground
import de.ayutv.desktop.data.SubtitleColor
import de.ayutv.desktop.data.SubtitlePosition
import de.ayutv.desktop.data.SubtitleSize
import de.ayutv.desktop.data.SubtitleTranslation
import de.ayutv.desktop.player.BufferProfile
import de.ayutv.desktop.player.DisplayRate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

// ---------------------------------------------------------------- Playlists

internal fun LazyListScope.playlistsPage(c: SettingsContext) {
    val app = c.app
    items(c.playlists, key = { it.id }) { p -> PlaylistRow(c, p, if (p == c.playlists.first()) c.first else null) }
    item {
        ButtonRow(Modifier.padding(vertical = 8.dp)) {
            TextButton(
                "+ Playlist hinzufügen", { c.state.editing = Playlist(app.store.nextPlaylistId(), "", PlaylistType.XTREAM, "") }, primary = true,
                focusRequester = if (c.playlists.isEmpty()) c.first else null,
            )
            TextButton("Alles aktualisieren", { app.syncNow() })
            TextButton("Länder auswählen", { c.state.countries = true })
            TextButton("Vom Fire TV übernehmen", { c.state.importing = true })
        }
    }
    note(
        "„Vom Fire TV übernehmen“ holt Playlists, Favoriten, eigene Gruppen, Reihenfolgen und Schlüssel aus der Android-App. " +
            "Playlists laden alle 12 Stunden neu, der TV-Guide alle 8 Stunden, auch während DnA-TV läuft.",
    )
}

/** Eine Playlist: vorne der Schalter, daneben Name und Stand, darunter die Knöpfe; Seltenes erst unter „Mehr“. */
@Composable
private fun PlaylistRow(c: SettingsContext, p: Playlist, first: FocusRequester?) {
    val app = c.app
    val content by app.store.content.collectAsState()
    val guide by app.store.guide.collectAsState()
    var more by remember(p.id) { mutableStateOf(false) }
    var renaming by remember(p.id) { mutableStateOf(false) }
    var deleting by remember(p.id) { mutableStateOf(false) }
    var newName by remember(p.name) { mutableStateOf(p.name) }
    val nameField = remember { FocusRequester() }
    val renameButton = remember { FocusRequester() }
    var opened by remember { mutableStateOf(false) }
    // Nach dem Umbenennen zurück auf den Knopf: Das Feld, auf dem die Auswahl stand, ist dann weg.
    LaunchedEffect(renaming) {
        if (renaming) opened = true
        if (!opened) return@LaunchedEffect
        val target = if (renaming) nameField else renameButton
        repeat(10) {
            if (target.focusNow()) return@LaunchedEffect
            delay(30)
        }
    }
    BackHandler(app, enabled = renaming || deleting) { renaming = false; deleting = false }
    val channels = content[p.id]?.channels.orEmpty()
    // Wie viele Sender ein Programm haben und welche keins.
    val missing by produceState<List<String>?>(null, content, guide, p.id) {
        value = withContext(Dispatchers.Default) { channels.filter { guide[it.key].isNullOrEmpty() }.map { it.name } }
    }
    fun save() {
        val name = newName.trim().take(60)
        if (name.isNotEmpty() && name != p.name) app.store.updatePlaylist(p.id) { it.copy(name = name) }
        renaming = false
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ActiveToggle(p.enabled, first) { app.store.updatePlaylist(p.id) { it.copy(enabled = !p.enabled) } }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Label(p.name, Type.heading.copy(fontSize = 17.sp, color = if (p.enabled) Palette.text else Palette.secondary))
                val synced = if (p.lastSync > 0) "aktualisiert " + DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, java.util.Locale.GERMANY).format(Date(p.lastSync)) else "noch nicht geladen"
                Label("${if (p.type == PlaylistType.XTREAM) "Xtream Codes" else "M3U"} · $synced" + if (p.enabled) "" else " · ausgeschaltet, erscheint nirgends", Type.small)
                // Xtream ohne Passwort (etwa aus einer Sicherung ohne Passwort) lädt nichts: deutlich zeigen.
                if (p.type == PlaylistType.XTREAM && p.password.isNullOrEmpty()) Label("⚠ Das Passwort fehlt: Mehr … → Bearbeiten", Type.small.copy(color = Palette.live))
                missing?.takeIf { channels.isNotEmpty() }?.let { without ->
                    Label("TV-Guide: ${channels.size - without.size} von ${channels.size} Sendern", Type.small)
                    if (without.isNotEmpty()) Label(
                        "Ohne Programm: " + without.take(12).joinToString(", ") + if (without.size > 12) " … (ganze Liste: „TV-Guide zuordnen“)" else "",
                        Type.small.copy(fontSize = 12.sp), maxLines = 2,
                    )
                }
            }
        }
        ButtonRow(Modifier.fillMaxWidth().padding(start = 134.dp, top = 8.dp)) {
            TextButton("Gruppen", { c.state.groupsOf = p })
            TextButton("Aktualisieren", { app.scope.launch { runCatching { app.sync.syncPlaylist(p.id) }.onSuccess { if (it) app.toast("${p.name} geladen") }.onFailure { app.toast("${p.name}: ${de.ayutv.data.net.NetError.tell(it)}") } } })
            if (missing?.isNotEmpty() == true) TextButton("TV-Guide zuordnen", { c.state.guideOf = p })
            if (more || renaming || deleting) {
                TextButton("Bearbeiten", { c.state.editing = p })
                TextButton(if (renaming) "Abbrechen" else "Umbenennen", { newName = p.name; renaming = !renaming }, focusRequester = renameButton)
                TextButton(if (deleting) "Wirklich löschen?" else "Löschen", { if (deleting) app.store.deletePlaylist(p.id) else deleting = true }, danger = deleting)
            }
            if (!renaming && !deleting) TextButton(if (more) "Weniger" else "Mehr …", { more = !more })
        }
        if (renaming) Row(Modifier.fillMaxWidth().padding(start = 134.dp, top = 10.dp), verticalAlignment = Alignment.Bottom) {
            Field("Neuer Name der Playlist", newName, { newName = it.take(60) }, Modifier.weight(1f), focusRequester = nameField, onSubmit = ::save)
            Spacer(Modifier.width(10.dp))
            TextButton("Speichern", ::save, Modifier.padding(bottom = 8.dp), primary = true)
        }
    }
}

// ---------------------------------------------------------------- Wiedergabe

internal fun LazyListScope.playbackPage(c: SettingsContext) {
    val app = c.app
    val user = c.user
    choice(
        c, "Puffer", BufferProfile.entries, BufferProfile.of(user.bufferProfile), { it.label },
        "Schnell = kürzeste Umschaltzeit. Stabil = für 4K und schwankende Leitungen. Gilt ab dem nächsten Sender.", c.first,
    ) { b -> c.update { it.copy(bufferProfile = b.name) }; app.applyBuffer() }
    if (DisplayRate.supported) switch(
        "Bildwiederholrate anpassen", user.matchFrameRate,
        "Deutsches TV läuft mit 50 Bildern/s, Filme mit 24, ein Bildschirm am PC meist mit 60 Hz – das ruckelt bei Schwenks. An: Beim Schauen wechselt er " +
            "auf die passende Rate, das Bild ist dabei 1–2 s schwarz. Die Rate jedes Senders und Films wird gemerkt, nach dem Player kommt die alte zurück. " +
            "Bildschirm jetzt: ${DisplayRate.current()} Hz.",
    ) { app.updateSettings { it.copy(matchFrameRate = !it.matchFrameRate) } }
    switch(
        "Halbbilder flüssig (Deinterlacing)", user.deinterlace,
        "Empfohlen: An. Viele HD-Sender senden Halbbilder (1080i, 50 je Sekunde). Ohne Umrechnung bleiben daraus nur 25 Bilder – Bewegungen und " +
            "Laufschriften ruckeln. An: 50 Bilder je Sekunde wie bei Kodi.",
    ) { app.updateSettings { it.copy(deinterlace = !it.deinterlace) } }
    choice(
        c, "Klang", AudioMode.entries, user.audioMode,
        "Nachtmodus: laute Stellen leiser, leise lauter. Dialoge verstärken: Sprache lauter als Musik und Effekte. Auch im Film über ☰.",
    ) { v -> app.updateSettings { it.copy(audioMode = v) } }
    switch(
        "Lautstärke angleichen", user.normalizeVolume,
        "Laute Werbung und leise Sender kommen auf ähnliche Lautstärke. Auch im Film über ☰.",
    ) { app.updateSettings { it.copy(normalizeVolume = !it.normalizeVolume) } }
    choice(
        c, "Ton-Bild-Abgleich (Lippensynchron)", SYNC_STEPS, user.audioDelayMs, ::syncLabel,
        "Beamer und Fernseher mit Bildverbesserung zeigen das Bild verzögert, Soundbar oder Receiver spielen den Ton sofort. Kommt der Ton vor den " +
            "Lippen: später stellen. Feiner im Film über ☰ → Klang. OK wechselt.",
    ) { ms -> app.updateSettings { it.copy(audioDelayMs = ms) } }
    group(c, "tech", "Technik", "Live-Format, HDR, User-Agent", "Selten nötig: Live-Format (MPEG-TS/HLS), Bildformat, HDR auf normalen Bildschirmen, Videoweg und User-Agent.") {
        row(
            "Live-Format (Xtream)", if (user.liveHls) "HLS" else "MPEG-TS",
            "MPEG-TS (empfohlen): startet schneller. HLS hilft, wenn Sender eines Xtream-Anbieters stocken (manche schicken darüber eine höhere Datenrate).",
        ) { c.update { it.copy(liveHls = !it.liveHls) } }
        choice(c, "Bildformat", PictureFit.entries, user.pictureFit, "Wie das Bild ins Fenster passt. Auch im Film über ☰ → Bild.") { v -> app.updateSettings { it.copy(pictureFit = v) } }
        choice(
            c, "HDR-Anpassung", HDR_MODES.map { it.first }, user.hdrMode, ::hdrLabel,
            "HDR10, HLG und Dolby Vision auf einem normalen Bildschirm. " + if (app.player.gpuVideo) "Automatisch erkennt es am Video selbst."
            else "Die Grafik dieses PCs kann den schnellen Weg nicht, HDR wird darum nicht angepasst.",
        ) { v -> c.update { it.copy(hdrMode = v) }; app.applyBuffer() }
        if (app.player.gpuVideo) row(
            "Videoweg", if (user.videoLayout == "AUTO") "Automatisch" else "Kompatibel",
            "Automatisch: das Bild so, wie die Grafikkarte es liefert, HDR und 10 Bit mit voller Genauigkeit. Kompatibel nur, falls das Bild damit " +
                "fehlerhaft ist. Gilt ab dem nächsten Sender.",
        ) { c.update { it.copy(videoLayout = if (it.videoLayout == "AUTO") "I420" else "AUTO") }; app.applyBuffer() }
        item { SavingField("User-Agent (leer lassen; nur manche Anbieter verlangen einen bestimmten)", user.userAgent) { v -> c.update { it.copy(userAgent = v.filter { ch -> ch in ' '..'~' }.take(200)) } } }
    }
}

private val SYNC_STEPS = listOf(0L, 40L, 80L, 120L, 160L, 200L, 250L, 300L, -40L, -80L, -120L)

internal fun syncLabel(ms: Long): String = when {
    ms == 0L -> "Aus"
    ms > 0 -> "Ton $ms ms später"
    else -> "Ton ${-ms} ms früher"
}

// ---------------------------------------------------------------- Untertitel & Übersetzung

internal fun LazyListScope.subtitlesPage(c: SettingsContext) {
    val app = c.app
    val user = c.user
    switch(
        "Automatisch einschalten", user.subtitlesAutoOn,
        "Aus: Untertitel nur bei Bedarf im Film über die Menütaste ☰. An: bevorzugte Sprache startet mit.", c.first,
    ) { c.update { it.copy(subtitlesAutoOn = !it.subtitlesAutoOn) } }
    if (user.subtitlesAutoOn) switch(
        "Auch bei Sendern (Live-TV)", user.liveSubtitlesAuto,
        "An: Untertitel der Sender (Videotext 150/777, DVB) starten mit, in anderer Sprache live übersetzt. Aus: Bei Sendern nur über ☰ → Untertitel. " +
            "„Aus“ im Untertitel-Menü eines Senders schaltet das hier auch ab.",
    ) { c.update { it.copy(liveSubtitlesAuto = !it.liveSubtitlesAuto) } }
    row(
        "Bevorzugte Sprache", Languages.label(user.subtitleLanguage.ifBlank { "de" }),
        "Wird beim Einschalten zuerst gewählt. Jede andere Sprache geht im Film über ☰ → Andere Sprache.",
    ) { c.state.pickingLanguage = true }
    group(c, "subLook", "Aussehen der Untertitel", "${user.subtitleSize.label} · ${user.subtitleColor.label}", "Größe, Schriftfarbe, Hintergrund und Position.") {
        choice(c, "Größe", SubtitleSize.entries, user.subtitleSize, "Gut lesbar aus Sofa-Entfernung.") { v -> app.updateSettings { it.copy(subtitleSize = v) } }
        choice(c, "Schriftfarbe", SubtitleColor.entries, user.subtitleColor, "Gelb ist auf hellen Bildern besser lesbar.") { v -> app.updateSettings { it.copy(subtitleColor = v) } }
        choice(c, "Hintergrund", SubtitleBackground.entries, user.subtitleBackground, "Rand, Schatten oder ein dunkler Kasten hinter der Schrift.") { v -> app.updateSettings { it.copy(subtitleBackground = v) } }
        choice(c, "Position", SubtitlePosition.entries, user.subtitlePosition, "Etwas höher, wenn der Fernseher den unteren Rand abschneidet.") { v -> app.updateSettings { it.copy(subtitlePosition = v) } }
        item { SubtitlePreview(user) }
    }
    group(c, "opensubs", "Untertitel aus dem Internet", onOff(user.onlineSubtitles), "OpenSubtitles: ein- und ausschalten, API-Key und Konto.") {
        switch(
            "Untertitel aus dem Internet", user.onlineSubtitles,
            "Sucht bei OpenSubtitles, wenn ein Film keine passenden Untertitel hat (eigener API-Key, hier eintragen oder vom Fire TV übernehmen).",
        ) { c.update { it.copy(onlineSubtitles = !it.onlineSubtitles) } }
        item { SavingField("OpenSubtitles API-Key", user.openSubtitlesKey, secret = true) { v -> c.update { it.copy(openSubtitlesKey = v.trim()) } } }
        fields {
            SavingField("Benutzername (optional, mehr Downloads pro Tag)", user.openSubtitlesUser, Modifier.weight(1f)) { v -> c.update { it.copy(openSubtitlesUser = v.trim()) } }
            SavingField("Passwort (optional)", user.openSubtitlesPassword, Modifier.weight(1f), secret = true) { v -> c.update { it.copy(openSubtitlesPassword = v) } }
        }
    }
    group(c, "translate", "Übersetzung", user.subtitleTranslation.label, "Womit übersetzt wird (DeepL oder auf dem PC), DeepL-Schlüssel und Sprachmodelle.") {
        choice(
            c, "Automatische Übersetzung", SubtitleTranslation.entries, user.subtitleTranslation,
            "Hat ein Film oder Sender keine Untertitel in der Wunschsprache, werden vorhandene beim Schauen übersetzt, auch Untertitel, die als Bild gesendet " +
                "werden. Auf dem PC: ohne Konto und ohne Grenze, pro Sprache einmalig ein Modell (ca. 110 MB). Automatisch: mit DeepL, wenn unten ein " +
                "Schlüssel steht (DeepL API Free: 500.000 Zeichen im Monat kostenlos), sonst und bei leerem Kontingent auf dem PC.",
        ) { v -> c.update { it.copy(subtitleTranslation = v) } }
        if (user.subtitleTranslation == SubtitleTranslation.AUTO) item {
            SavingField("DeepL-API-Schlüssel (deepl.com → API-Konto → Schlüssel)", user.deeplKey, secret = true) { v -> c.update { it.copy(deeplKey = v.trim()) } }
        }
        item {
            var info by remember { mutableStateOf("") }
            suspend fun look() {
                info = withContext(Dispatchers.IO) {
                    val pairs = app.pcTranslator.installedModels()
                    if (pairs.isEmpty()) "noch keine geladen" else "${pairs.size} · ${app.pcTranslator.installedBytes() / 1_000_000} MB"
                }
            }
            LaunchedEffect(Unit) { look() }
            SettingRow(
                "Sprachmodelle auf dem PC", info,
                "Auswählen löscht alle geladenen Modelle (werden bei Bedarf neu geladen). Übersetzung: OPUS-MT, Universität Helsinki, CC BY 4.0.",
            ) { app.scope.launch { app.pcTranslator.deleteAll(); look() } }
        }
    }
}
