package de.ayutv.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import de.ayutv.data.MinQuality
import de.ayutv.data.net.AppProxy
import de.ayutv.data.net.OnlyEncrypted
import de.ayutv.data.net.ProviderTls
import de.ayutv.data.net.ProxyCheck
import de.ayutv.data.net.VpnGuard
import de.ayutv.desktop.data.KeywordAlarm
import de.ayutv.desktop.data.Network
import de.ayutv.desktop.data.Playlist
import de.ayutv.desktop.data.ProxySettings
import de.ayutv.desktop.data.VpnPath
import de.ayutv.desktop.data.config
import de.ayutv.desktop.data.encryption
import de.ayutv.desktop.data.withEncryption
import de.ayutv.desktop.data.guideFrom
import de.ayutv.desktop.data.PlaylistType
import kotlinx.coroutines.Dispatchers
import de.ayutv.desktop.player.BufferProfile
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val DATE_TIME = DateTimeFormatter.ofPattern("dd.MM. HH:mm").withZone(ZoneId.systemDefault())

/** Playlists, Sicherung vom Fire TV, TV-Guide, Schlüssel für Untertitel und Übersetzung. */
@Composable
fun SettingsScreen(app: AppState) {
    val playlists by app.store.playlists.collectAsState()
    val user by app.store.user.collectAsState()
    val content by app.store.content.collectAsState()
    var editing by remember { mutableStateOf<Playlist?>(null) }
    var importing by remember { mutableStateOf(false) }
    var groupsOf by remember { mutableStateOf<Playlist?>(null) }
    var countries by remember { mutableStateOf(false) }
    val dialogState = remember { mutableStateOf<(@Composable () -> Unit)?>(null) }
    var dialog by dialogState

    LazyColumn(Modifier.fillMaxSize(), rememberLazyListState(app.settingsStart)) {
        item { ScreenHeader("Einstellungen", "OK ändert · ☰ Menü einer Playlist") }

        item { Section("Update") }
        item { UpdateSection(app) }

        item { Section("Fernbedienung") }
        item { RemoteSection(app) }

        item { Section("Playlists") }
        items(playlists, key = { it.id }) { p ->
            val c = content[p.id]
            val counts = c?.let { "${it.channels.size} Sender · ${it.movies.size} Filme · ${it.series.size} Serien" } ?: "noch nicht geladen"
            val synced = if (p.lastSync > 0) " · geladen ${DATE_TIME.format(Instant.ofEpochMilli(p.lastSync))}" else ""
            ListRow(
                title = (if (p.enabled) "" else "⏸ ") + p.name,
                // Xtream ohne Passwort (z. B. aus einer Sicherungsdatei ohne Passwort): lädt nichts – deutlich zeigen.
                subtitle = "${if (p.type == PlaylistType.XTREAM) "Xtream" else "M3U"} · $counts$synced" +
                    if (p.type == PlaylistType.XTREAM && p.password.isNullOrEmpty()) " · ⚠ Passwort fehlt (OK: bearbeiten)" else "",
                onClick = { editing = p },
                onMenu = {
                    dialog = {
                        MenuDialog(app, p.name, listOf(
                            MenuItem("Bearbeiten") { editing = p },
                            MenuItem("Umbenennen") {
                                dialog = {
                                    NameDialog(app, "Playlist umbenennen", p.name, onDone = { name ->
                                        val trimmed = name.trim().take(60)
                                        if (trimmed.isNotEmpty()) app.store.savePlaylist(p.copy(name = trimmed))
                                    }, onDismiss = { dialog = null })
                                }
                            },
                            MenuItem("Gruppen ein-/ausblenden …") { groupsOf = p },
                            MenuItem("Jetzt neu laden") { app.scope.launch { runCatching { app.sync.syncPlaylist(p.id) }.onFailure { app.toast("${p.name}: ${it.message}") } } },
                            MenuItem(if (p.enabled) "Ausschalten" else "Einschalten") { app.store.savePlaylist(p.copy(enabled = !p.enabled)) },
                            MenuItem("Löschen") {
                                dialog = { ConfirmDialog(app, "Playlist „${p.name}“ löschen?", "Löschen", { app.store.deletePlaylist(p.id) }, { dialog = null }) }
                            },
                        ), onDismiss = { if (dialog != null) dialog = null })
                    }
                },
            )
        }
        item {
            Row(Modifier.padding(vertical = 8.dp)) {
                TextButton("＋ Playlist hinzufügen", { editing = Playlist(app.store.nextPlaylistId(), "", PlaylistType.XTREAM, "") }, primary = true)
                Spacer(Modifier.width(8.dp))
                TextButton("⟳ Alle neu laden", { app.syncNow() })
                Spacer(Modifier.width(8.dp))
                if (playlists.size == 1) TextButton("Gruppen …", { groupsOf = playlists.first() })
                else if (playlists.isNotEmpty()) TextButton("Gruppen …", {
                    dialog = { MenuDialog(app, "Gruppen welcher Playlist?", playlists.map { p -> MenuItem(p.name) { groupsOf = p } }, onDismiss = { if (dialog != null) dialog = null }) }
                })
                Spacer(Modifier.width(8.dp))
                if (playlists.isNotEmpty()) TextButton("Länder auswählen …", { countries = true })
            }
            Label("Playlists laden alle 12 Stunden neu, der TV-Guide alle 8 Stunden (auch während DnA-TV läuft). Menü einer Playlist: ☰, Rechtsklick oder OK lange drücken.", Type.small, maxLines = 2)
        }

        item { Section("Wiedergabe") }
        item {
            Label("Puffer", Type.body)
            Row(Modifier.padding(vertical = 4.dp)) {
                BufferProfile.entries.forEach { b ->
                    Selectable({ app.store.updateUser { it.copy(bufferProfile = b.name) }; app.applyBuffer(); app.toast("Puffer: ${b.label} (gilt ab dem nächsten Sender)") }, selected = user.bufferProfile == b.name) {
                        Label(b.label)
                    }
                    Spacer(Modifier.width(6.dp))
                }
            }
            Label(BufferProfile.of(user.bufferProfile).hint, Type.small)
            Spacer(Modifier.height(8.dp))
            Toggle("Sender als HLS holen (aus: MPEG-TS, startet schneller; hilft, wenn Sender eines Xtream-Anbieters stocken)", user.liveHls) {
                app.store.updateUser { u -> u.copy(liveHls = !u.liveHls) }
            }
            Field("User-Agent (leer lassen; nur manche Anbieter verlangen einen bestimmten)", user.userAgent, { v -> app.store.updateUser { it.copy(userAgent = v.filter { c -> c in ' '..'~' }.take(200)) } }, Modifier.width(520.dp))
            Spacer(Modifier.height(8.dp))
            Label("HDR-Anpassung (HDR10/HLG auf normalem Bildschirm)", Type.body)
            Row(Modifier.padding(vertical = 4.dp)) {
                HDR_MODES.forEach { (value, label) ->
                    Selectable({ app.store.updateUser { it.copy(hdrMode = value) }; app.applyBuffer() }, selected = user.hdrMode == value) { Label(label) }
                    Spacer(Modifier.width(6.dp))
                }
            }
            Label(
                if (app.player.gpuVideo) "Videoausgabe: Grafikkarte (schnell, auch für 4K). Automatisch: HEVC/AV1 mit 10 Bit in 4K gilt als HDR10."
                else "Videoausgabe: RGB (kompatibel; die Grafik kann den schnellen Weg nicht). HDR wird nicht angepasst.",
                Type.small, maxLines = 2,
            )
            if (app.player.gpuVideo) {
                Spacer(Modifier.height(8.dp))
                Label("Videoweg", Type.body)
                Row(Modifier.padding(vertical = 4.dp)) {
                    listOf("AUTO" to "Automatisch (10 Bit für HDR)", "I420" to "Kompatibel").forEach { (value, label) ->
                        Selectable({
                            app.store.updateUser { it.copy(videoLayout = value) }
                            app.applyBuffer()
                            app.toast("Videoweg: $label (gilt ab dem nächsten Sender)")
                        }, selected = user.videoLayout == value) { Label(label) }
                        Spacer(Modifier.width(6.dp))
                    }
                }
                Label(
                    "Automatisch übernimmt das Bild so, wie die Hardware-Dekodierung es liefert (weniger Arbeit bei 4K), und HDR/10-Bit-Sender mit voller Genauigkeit (keine Farbstufen in Verläufen). „Kompatibel“ nur, falls das Bild damit fehlerhaft ist.",
                    Type.small, maxLines = 3,
                )
            }
            Spacer(Modifier.height(8.dp))
            Toggle("Doppelte Sender zusammenfassen („Sender HD“, „Sender 4K“, „Sender (Backup)“ einmal, in der besten Fassung; fällt sie aus, nimmt der Player die nächste)", user.mergeVariants) {
                app.store.updateUser { u -> u.copy(mergeVariants = !u.mergeVariants) }
            }
            Chips("Mindestqualität der Sender", MinQuality.entries, user.minQuality, { it.label }) { v -> app.store.updateUser { it.copy(minQuality = v) } }
            Label("Sender, deren Auflösung bekanntermaßen darunter liegt (gemessen oder laut Name wie „SD“), erscheinen nicht. Gibt es den Sender auch besser, bleibt die bessere Fassung. Unbekannte bleiben sichtbar.", Type.small, maxLines = 2)
            Toggle("Bei doppelten Sendern 4K bevorzugen (aus: Full HD, stabiler)", user.preferUhd) {
                app.store.updateUser { u -> u.copy(preferUhd = !u.preferUhd) }
            }
            Toggle("Nicht laufende Fassungen ausblenden (im Sender-Check oder beim Schauen zweimal ausgefallen)", user.hideBrokenChannels) {
                app.store.updateUser { u -> u.copy(hideBrokenChannels = !u.hideBrokenChannels) }
            }
            Toggle("Mini-Vorschau in der Senderliste (ausgewählter Sender läuft stumm im Infofeld)", user.livePreview) {
                app.store.updateUser { u -> u.copy(livePreview = !u.livePreview) }
            }
            Toggle("Im Bild schalten ↑/↓ um (aus: ↑/↓ öffnen die Senderliste)", user.zapWithUpDown) {
                app.store.updateUser { u -> u.copy(zapWithUpDown = !u.zapWithUpDown) }
            }
            if (de.ayutv.desktop.player.DisplayRate.supported) {
                Toggle("Bildwiederholrate anpassen (50 Hz für deutsches TV, 24 Hz für Filme – wie auf dem Fire TV)", user.matchFrameRate) {
                    app.updateSettings { u -> u.copy(matchFrameRate = !u.matchFrameRate) }
                }
                Label(
                    "Der Bildschirm läuft sonst meist mit 60 Hz, das ruckelt bei Schwenks. Beim Umschalten ist das Bild 1–2 s schwarz (nur wenn sich die Rate ändert); " +
                        "die Rate jedes Senders und Films wird gemerkt. Nach dem Player kommt die alte Rate zurück. Bildschirm jetzt: ${de.ayutv.desktop.player.DisplayRate.current()} Hz.",
                    Type.small, maxLines = 3,
                )
            }
            Spacer(Modifier.height(8.dp))
            Chips("Bildformat", de.ayutv.desktop.data.PictureFit.entries, user.pictureFit) { v -> app.updateSettings { it.copy(pictureFit = v) } }
        }

        item { Section("Ton") }
        item {
            Chips("Klang", de.ayutv.desktop.data.AudioMode.entries, user.audioMode) { v -> app.updateSettings { it.copy(audioMode = v) } }
            Label("Nachtmodus: laute Stellen leiser, leise lauter. Dialoge verstärken: Sprache lauter als Musik und Effekte. Auch im Bild über ☰.", Type.small, maxLines = 2)
            Spacer(Modifier.height(4.dp))
            Toggle("Lautstärke angleichen (laute Werbung und leise Sender kommen auf ähnliche Lautstärke)", user.normalizeVolume) {
                app.updateSettings { u -> u.copy(normalizeVolume = !u.normalizeVolume) }
            }
            Spacer(Modifier.height(6.dp))
            Label("Ton-Versatz (Lippensynchron, z. B. für eine Soundbar): ${delayLabel(user.audioDelayMs)}", Type.body)
            Row(Modifier.padding(vertical = 4.dp)) {
                listOf(-250L to "−0,25 s", -50L to "−0,05 s", 50L to "+0,05 s", 250L to "+0,25 s", 0L to "Zurücksetzen").forEach { (delta, label) ->
                    TextButton(label, { app.updateSettings { it.copy(audioDelayMs = if (delta == 0L) 0 else (it.audioDelayMs + delta).coerceIn(-5_000, 5_000)) } })
                    Spacer(Modifier.width(6.dp))
                }
            }
        }

        item { Section("Aussehen") }
        item {
            Column {
                Label("Design", Type.body)
                // Viele Designs: in mehreren Zeilen statt aus dem Bild hinaus.
                androidx.compose.foundation.layout.FlowRow(
                    Modifier.padding(vertical = 4.dp),
                    horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(6.dp),
                    verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(6.dp),
                ) {
                    Palette.THEMES.forEach { (value, label) ->
                        Selectable({ app.store.updateUser { it.copy(uiTheme = value) } }, selected = user.uiTheme == value) { Label(label) }
                    }
                }
                Label("Akzentfarbe (Auswahlrahmen, Fortschritt, Hervorhebungen)", Type.body)
                Row(Modifier.padding(vertical = 4.dp)) {
                    Palette.ACCENTS.forEach { (value, label, colors) ->
                        Selectable({ app.store.updateUser { it.copy(accent = value) } }, selected = user.accent == value) {
                            androidx.compose.foundation.layout.Box(
                                Modifier.size(14.dp).background(colors.first, androidx.compose.foundation.shape.RoundedCornerShape(7.dp)),
                            )
                            Spacer(Modifier.width(6.dp))
                            Label(label)
                        }
                        Spacer(Modifier.width(6.dp))
                    }
                }
                Label("OLED-Schwarz: echtes Schwarz statt Dunkelblau – auf OLED-Fernsehern ohne Grauschleier.", Type.small)
            }
        }

        item { Section("Sicherheit") }
        item {
            Column(Modifier.width(560.dp)) {
                Toggle("Verschlüsselte Namensauflösung (DNS über HTTPS)", user.secureDns) {
                    app.store.updateUser { u -> u.copy(secureDns = !u.secureDns) }
                    app.applyProxy()
                }
                Label(
                    "Welche Server DnA-TV anspricht (Anbieter, Untertitel, TV-Guide), sieht der Internetanbieter nicht mehr; ist der Dienst " +
                        "nicht erreichbar, gilt automatisch die normale Namensauflösung. Der Abgleich mit dem Fire TV ist immer verschlüsselt.",
                    Type.small, maxLines = 3,
                )
                Chips("Nur verschlüsselt", OnlyEncrypted.entries, user.encryption, { it.label }) { choice ->
                    app.store.updateUser { it.withEncryption(choice) }
                    app.applyProxy()
                }
                Label(
                    "Zum Anbieter nimmt DnA-TV HTTPS, sobald er es kann. " + when (user.encryption) {
                        OnlyEncrypted.OFF -> "Aus: Kann er es nicht, geht es wie bisher ohne."
                        OnlyEncrypted.ON -> "An: Kann er es nicht, wird gesperrt statt unverschlüsselt gesendet. Läuft auf dem PC ein VPN, spielt er trotzdem, denn bis zum " +
                            "VPN-Server ist dann alles verschlüsselt."
                        OnlyEncrypted.THROUGHOUT -> "Durchgehend: Auch hinter dem VPN geht nichts ohne HTTPS hinaus. Kann der Server eines Senders oder Films es nicht, spielt er nicht."
                    } + " Die kostenlose WireGuard-App für Windows nimmt dieselbe Datei wie der VPN-Tunnel auf dem Fire TV.",
                    Type.small, maxLines = 5,
                )
                Chips("Nur mit VPN senden", VpnGuard.entries, user.vpnGuard, { it.label }) { choice ->
                    app.store.updateUser { it.copy(vpnGuard = choice) }
                    app.applyProxy()
                }
                Label(
                    when (user.vpnGuard) {
                        VpnGuard.AUTO -> "Automatisch: Lief hier einmal ein VPN, etwa NordVPN oder WireGuard, sendet DnA-TV nur noch mit VPN. Fällt es aus, wartet die App, statt offen mit deiner eigenen Adresse weiterzumachen."
                        VpnGuard.ON -> "Immer: Ohne VPN auf diesem PC sendet DnA-TV nichts."
                        VpnGuard.OFF -> "Aus: Fällt dein VPN aus, macht DnA-TV offen mit deiner eigenen Adresse weiter."
                    },
                    Type.small, maxLines = 3,
                )
                VpnLine()
                val playlists by app.store.playlists.collectAsState()
                for (p in playlists) ProviderConnection(app, p)
            }
        }

        item { Section("TV-Modus (Mini-PC am Fernseher)") }
        item {
            Toggle("TV-Modus: mit Windows starten, immer Vollbild, Mauszeiger ausblenden", user.tvMode) {
                val on = !user.tvMode
                app.store.updateUser { u -> u.copy(tvMode = on, fullscreen = on || u.fullscreen) }
                val autostart = de.ayutv.desktop.TvMode.setAutostart(on)
                app.toast(
                    if (!on) "TV-Modus aus" else if (autostart) "TV-Modus an: DnA-TV startet ab jetzt mit Windows im Vollbild"
                    else "TV-Modus an (Autostart nur mit der installierten App möglich)",
                )
            }
            Label(
                "Für einen Mini-PC als TV-Box: DnA-TV startet nach dem Einschalten direkt im Vollbild, Bedienung mit der Fire-TV-Fernbedienung. " +
                    "Ohne Kennwort-Abfrage beim Start: Windows-Taste + R → „netplwiz“ → Haken bei „Benutzer müssen Benutzernamen und Kennwort eingeben“ entfernen.",
                Type.small, maxLines = 4,
            )
            if (user.tvMode) {
                Spacer(Modifier.height(8.dp))
                Row {
                    TextButton("☾ PC schlafen legen", { de.ayutv.desktop.TvMode.sleep() })
                    Spacer(Modifier.width(8.dp))
                    TextButton("⏻ PC ausschalten", { app.close(); de.ayutv.desktop.TvMode.shutdown() })
                }
            }
        }

        item { Section("Abgleich mit dem Fire TV") }
        item {
            Column(Modifier.width(560.dp)) {
                Label("Favoriten, Verlauf, eigene und ausgeblendete Gruppen zwischen PC und Fire TV abgleichen – so hat jedes Gerät eine Kopie. Adresse und PIN: Fire TV → Einstellungen → Netz & Daten → Handy als Fernbedienung.", Type.small, maxLines = 3)
                Row {
                    Field("Adresse des Fire TV (z. B. http://192.168.178.40:8096)", user.syncAddress, { v -> app.store.updateUser { it.copy(syncAddress = v.trim()) } }, Modifier.weight(1f))
                    Spacer(Modifier.width(8.dp))
                    Field(if (user.syncDevice.isNotEmpty()) "PIN (gekoppelt ✓)" else "PIN", user.syncPin, { v -> app.store.updateUser { it.copy(syncPin = v.filter(Char::isLetterOrDigit).take(12)) } }, Modifier.width(170.dp))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton("⇄ Jetzt abgleichen", {
                        if (!app.fireTv.ready) return@TextButton app.toast("Bitte Adresse und PIN des Fire TV eintragen")
                        app.scope.launch { app.syncDevices() }
                    }, primary = true)
                    Spacer(Modifier.width(12.dp))
                    app.deviceSyncStatus?.let { Label(it, Type.small, maxLines = 2) }
                }
                Toggle("Automatisch alle 30 Minuten abgleichen", user.autoSync) { app.store.updateUser { u -> u.copy(autoSync = !u.autoSync) } }
            }
        }

        item { Section("Vom Fire TV übernehmen") }
        item {
            Label("Playlists, Favoriten, eigene Gruppen, Reihenfolgen und Schlüssel aus der Fire-TV-App übernehmen.", Type.small, maxLines = 2)
            Spacer(Modifier.height(6.dp))
            TextButton("Sicherung übernehmen …", { importing = true })
        }

        item { Section("TV-Guide") }
        item {
            val guideCount = app.store.guide.collectAsState().value.size
            Label("Programm für $guideCount Sender geladen. Eigene Adresse (XMLTV) je Playlist unter „Bearbeiten“.", Type.small, maxLines = 2)
            Spacer(Modifier.height(6.dp))
            TextButton("TV-Guide neu laden", { app.scope.launch { runCatching { app.sync.syncGuide() }.onFailure { app.toast("TV-Guide: ${it.message}") } } })
            Spacer(Modifier.height(8.dp))
            Chips("Quelle", de.ayutv.desktop.data.GuideSource.entries, user.guideFrom) { v ->
                app.store.updateUser { it.copy(guideSource = v, publicEpg = v != de.ayutv.desktop.data.GuideSource.PROVIDER) }
                app.reloadGuideSoon()
            }
            Label(
                "Eigener TV-Guide: freies EPG für Deutschland, Österreich und die Schweiz (epgshare01, open-epg, kostenlose 24/7-Dienste), richtige Zeiten auch nach der " +
                    "Zeitumstellung. Der des Anbieters liegt manchmal daneben; „Nur eigener“ lädt ihn gar nicht. Nach dem Umschalten lädt der TV-Guide neu.",
                Type.small, maxLines = 3,
            )
            Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Label("Zeitverschiebung: ${if (user.epgShiftHours > 0) "+" else ""}${user.epgShiftHours} Std.", Type.body, Modifier.width(220.dp))
                TextButton("−1", { app.store.setEpgShift(user.epgShiftHours - 1) })
                Spacer(Modifier.width(6.dp))
                TextButton("+1", { app.store.setEpgShift(user.epgShiftHours + 1) })
                Spacer(Modifier.width(6.dp))
                if (user.epgShiftHours != 0) TextButton("Zurücksetzen", { app.store.setEpgShift(0) })
            }
        }

        item { Section("Profile") }
        item { ProfileSection(app, dialogState) }

        item { Section("Aufnahmen") }
        item {
            Column(Modifier.width(760.dp)) {
                Label("Ordner: ${app.recorder.folder.absolutePath}. Aufnehmen: im TV-Guide eine Sendung öffnen → „Aufnehmen“, im Bild ☰ → „aufnehmen“. Jede laufende Aufnahme braucht beim Anbieter eine weitere Verbindung.", Type.small, maxLines = 3)
                user.recordings.sortedByDescending { it.start }.forEach { r ->
                    val state = when (r.state) {
                        de.ayutv.desktop.data.Recording.PLANNED -> "geplant ${DATE_TIME.format(Instant.ofEpochMilli(r.start))}"
                        de.ayutv.desktop.data.Recording.RUNNING -> "⏺ läuft"
                        de.ayutv.desktop.data.Recording.DONE -> "fertig"
                        else -> "fehlgeschlagen"
                    }
                    ListRow("${r.channelName}: ${r.title}", {
                        if (r.state == de.ayutv.desktop.data.Recording.DONE) app.playRecording(r)
                    }, subtitle = state, trailing = if (r.state == de.ayutv.desktop.data.Recording.RUNNING) "☰ Beenden" else "☰ Löschen", onMenu = {
                        askRemoveRecording(app, r, { dialog = it }) { dialog = null }
                    })
                }
            }
        }

        item { Section("Kindersicherung") }
        item { ParentalSection(app, dialogState) }

        item { Section("Erinnerungen") }
        item {
            val upcoming = user.reminders.filter { it.start > System.currentTimeMillis() }.sortedBy { it.start }
            Label(
                if (upcoming.isEmpty()) "Keine Erinnerungen. Im TV-Guide eine kommende Sendung öffnen → „Erinnern“, im Sport ☰ → „Verein folgen“."
                else "${upcoming.size} Erinnerungen, die nächste: ${upcoming.first().title} (${clock(upcoming.first().start)}, ${upcoming.first().channelName})",
                Type.small, maxLines = 2,
            )
            upcoming.take(SHOWN_REMINDERS).forEach { r ->
                ListRow("⏰  ${r.title}", { app.store.removeReminder(r) }, Modifier.width(760.dp), subtitle = "${DATE_TIME.format(Instant.ofEpochMilli(r.start))} · ${r.channelName}", trailing = "OK = löschen")
            }
            var words by remember(user.alertKeywords) { mutableStateOf(user.alertKeywords.sorted().joinToString(", ")) }
            Spacer(Modifier.height(8.dp))
            Field("Stichwort-Alarm: Begriffe mit Komma, z. B. Krimi, Finale (Erinnerung an jede neue Sendung damit)", words, { words = it }, Modifier.width(760.dp))
            val typed = KeywordAlarm.words(words)
            if (typed != user.alertKeywords) TextButton("Übernehmen", {
                app.setAlertKeywords(typed)
                app.toast(if (typed.isEmpty()) "Stichwort-Alarm aus" else "Stichwort-Alarm: ${typed.joinToString(", ")}")
            }, primary = true)
            user.followedTeams.sorted().forEach { team ->
                ListRow("⚽  $team", { app.store.toggleTeam(team) }, Modifier.width(760.dp), trailing = "OK = nicht mehr folgen")
            }
        }

        item { Section("Proxy") }
        item { ProxySection(app, playlists) }

        item { Section("Untertitel und Übersetzung") }
        item {
            Toggle("Untertitel starten von selbst mit (in der Untertitel-Sprache; aus: bei Bedarf im Bild über ☰)", user.subtitlesAutoOn) {
                app.store.updateUser { u -> u.copy(subtitlesAutoOn = !u.subtitlesAutoOn) }
            }
            if (user.subtitlesAutoOn) Toggle("Auch bei Sendern (Videotext und DVB; „Aus“ im Untertitel-Menü eines Senders schaltet das ab)", user.liveSubtitlesAuto) {
                app.store.updateUser { u -> u.copy(liveSubtitlesAuto = !u.liveSubtitlesAuto) }
            }
        }
        item {
            Column(Modifier.width(520.dp)) {
                Field("OpenSubtitles-Schlüssel (eigener, kommt auch mit der Sicherung vom Fire TV)", user.openSubtitlesKey, { v -> app.store.updateUser { it.copy(openSubtitlesKey = v.trim()) } }, secret = true)
                Field("OpenSubtitles-Benutzer (Konto, z. B. VIP: mehr Downloads am Tag)", user.openSubtitlesUser, { v -> app.store.updateUser { it.copy(openSubtitlesUser = v.trim()) } })
                Field("OpenSubtitles-Passwort", user.openSubtitlesPassword, { v -> app.store.updateUser { it.copy(openSubtitlesPassword = v) } }, secret = true)
                Field("DeepL-Schlüssel", user.deeplKey, { v -> app.store.updateUser { it.copy(deeplKey = v.trim()) } }, secret = true)
                Field("Untertitel-Sprache (z. B. de)", user.subtitleLanguage, { v -> app.store.updateUser { it.copy(subtitleLanguage = v.trim().lowercase().take(5)) } })
            }
            Spacer(Modifier.height(10.dp))
            Label("Aussehen der Untertitel (auch im Bild über ☰)", Type.body)
            SubtitlePreview(user)
            Chips("Größe", de.ayutv.desktop.data.SubtitleSize.entries, user.subtitleSize) { v -> app.updateSettings { it.copy(subtitleSize = v) } }
            Chips("Schriftfarbe", de.ayutv.desktop.data.SubtitleColor.entries, user.subtitleColor) { v -> app.updateSettings { it.copy(subtitleColor = v) } }
            Chips("Hintergrund", de.ayutv.desktop.data.SubtitleBackground.entries, user.subtitleBackground) { v -> app.updateSettings { it.copy(subtitleBackground = v) } }
            Chips("Position", de.ayutv.desktop.data.SubtitlePosition.entries, user.subtitlePosition) { v -> app.updateSettings { it.copy(subtitlePosition = v) } }
        }

        item { Section("Handy als Fernbedienung") }
        item {
            val address = app.remoteAddress
            Label(
                if (address != null) "Auf dem Handy im Browser öffnen (gleiches WLAN): $address  ·  PIN ${app.remote.pin()}"
                else "Steuert DnA-TV vom Handy aus: Pfeile, OK, Zurück, Lautstärke, Sender suchen. Keine App nötig.",
                if (address != null) Type.heading else Type.small, maxLines = 3,
            )
            Spacer(Modifier.height(6.dp))
            TextButton(if (address != null) "Ausschalten" else "Einschalten", { app.setPhoneRemote(address == null) })
        }

        item { Section("Bedienung mit Maus und Tastatur") }
        item {
            Label(
                "Maus: Klick wählt, Rechtsklick öffnet das Menü, Doppelklick im Bild = Vollbild, Mausrad = Lautstärke.\n" +
                    "Tastatur: Pfeiltasten, Enter = OK (lange drücken = Menü), Kontextmenü-Taste = Menü, Esc/Rücktaste = Zurück, " +
                    "F11 = Vollbild (wird gemerkt), Bild ↑/↓ = Sender ±, Leertaste = Pause, Ziffern = Sendernummer.\n" +
                    "Im Bild zusätzlich: +/− Lautstärke, M Ton aus, T/U Ton und Untertitel, L Untertitel laden, G/H Untertitel früher/später, N nächste Folge, Umschalt+◀/▶ 1 Minute.",
                Type.small, maxLines = 8,
            )
            Spacer(Modifier.height(8.dp))
            Label("Daten: ${app.store.dir.absolutePath}", Type.small)
            Spacer(Modifier.height(6.dp))
            Label("Alles darin ist verschlüsselt und nur mit deinem Windows-Konto auf diesem PC lesbar. Aufnahmen liegen als normale Videos im Ordner „Videos“.", Type.small, maxLines = 2)
            Spacer(Modifier.height(6.dp))
            Toggle("Spuren löschen beim Schließen", user.wipeOnClose) { app.store.updateUser { u -> u.copy(wipeOnClose = !u.wipeOnClose) } }
            Label("Protokoll und Absturzberichte sind danach weg. Bei einem Fehler das Protokoll also kopieren, bevor du DnA-TV schließt.", Type.small, maxLines = 2)
            Spacer(Modifier.height(6.dp))
            // Auf der Platte ist das Protokoll verschlüsselt; hier kommt es lesbar (ohne Adressen und Zugangsdaten) in die Zwischenablage.
            TextButton("Protokoll kopieren", {
                val text = de.ayutv.desktop.Log.text()
                runCatching { java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection(text), null) }
                    .onSuccess { app.toast("Protokoll kopiert (${text.lines().size} Zeilen) – im Chat einfügen") }
                    .onFailure { app.toast("Zwischenablage nicht erreichbar") }
            })
            Spacer(Modifier.height(40.dp))
        }
    }

    editing?.let { p -> PlaylistDialog(app, p, onDismiss = { editing = null }) }
    groupsOf?.let { p -> GroupsDialog(app, p, onDismiss = { groupsOf = null }) }
    if (countries) CountryDialog(app, onDismiss = { countries = false })
    if (importing) ImportDialog(app, onDismiss = { importing = false })
    dialog?.invoke()
}

/** So viele kommende Erinnerungen stehen einzeln da. */
private const val SHOWN_REMINDERS = 15

/** Auswahl aus festen Werten als Reihe (gewählter Wert hervorgehoben). */
@Composable
private fun <T : de.ayutv.desktop.data.Choice> Chips(title: String, options: List<T>, current: T, onPick: (T) -> Unit) =
    Chips(title, options, current, { it.label }, onPick)

@Composable
private fun <T> Chips(title: String, options: List<T>, current: T, label: (T) -> String, onPick: (T) -> Unit) {
    Label(title, Type.body, Modifier.padding(top = 6.dp))
    Row(Modifier.padding(vertical = 4.dp)) {
        options.forEach { option ->
            Selectable({ onPick(option) }, selected = option == current) { Label(label(option)) }
            Spacer(Modifier.width(6.dp))
        }
    }
}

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

/** Erkennt die App das VPN auf dem PC? Sonst nennt die Zeile den Netzwerkadapter, dann sieht man, warum nicht ([VpnPath]). */
@Composable
private fun VpnLine() {
    // Wer das VPN einschaltet, während die Seite offen ist, sieht es gleich.
    val text by produceState("") {
        while (true) {
            value = withContext(Dispatchers.IO) {
                val way = VpnPath.way()
                val vpn = VpnPath.vpn()
                when {
                    vpn != null -> "VPN: läuft ($vpn)."
                    way == null -> "VPN: nicht erkannt."
                    else -> "VPN: nicht erkannt, die Verbindung geht über „$way“."
                }
            }
            delay(3_000)
        }
    }
    Label(text, Type.small, maxLines = 2)
}

/** Wie verschlüsselt der Anbieter einer Playlist sendet. Was noch offen ist, prüft die Zeile selbst, etwa nach einem Wechsel des Proxys. */
@Composable
private fun ProviderConnection(app: AppState, playlist: Playlist) {
    val proxy = app.store.user.collectAsState().value.proxy
    var status by remember { mutableStateOf<ProviderTls.Status?>(null) }
    var checking by remember { mutableStateOf(false) }
    suspend fun look(ask: (List<String>) -> ProviderTls.Status) = withContext(Dispatchers.IO) {
        checking = true
        try {
            // Je Server eine Adresse genügt.
            val content = app.store.content.value[playlist.id]
            val streams = LinkedHashMap<String, String>()
            content?.channels?.forEach { c -> AppProxy.hostOf(c.url)?.let { streams.putIfAbsent(it, c.url) } }
            content?.movies?.forEach { m -> AppProxy.hostOf(m.url)?.let { streams.putIfAbsent(it, m.url) } }
            status = ask(streams.values.toList())
        } finally {
            checking = false
        }
    }
    LaunchedEffect(playlist.url, proxy) {
        look { ProviderTls.status(playlist.url, it) }
        if (status?.state == ProviderTls.State.UNKNOWN || status?.state == ProviderTls.State.UNREACHABLE) look { ProviderTls.check(playlist.url, it) }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        val text = if (checking) "wird geprüft …" else status?.let { listOf(it.toString(), ProviderTls.meaning(it)).filter(String::isNotEmpty).joinToString(". ") }.orEmpty()
        Label("${playlist.name}: $text", Type.small, Modifier.weight(1f), maxLines = 6)
        Spacer(Modifier.width(8.dp))
        TextButton("Neu prüfen", { if (!checking) app.scope.launch {
            look {
                // Erst nach dem HTTPS-Port fragen, den der Anbieter nennt: Er gilt meist auch für die Server mit den Videos.
                runCatching { app.sync.account(playlist) }
                ProviderTls.recheck(playlist.url, it)
            }
        } })
    }
}

@Composable
private fun Section(title: String) {
    Label(title, Type.heading, Modifier.padding(top = 22.dp, bottom = 6.dp))
}

/** Profile: eigene Favoriten, Gruppen und Verlauf je Person; optional mit PIN. */
@Composable
private fun ProfileSection(app: AppState, dialogState: androidx.compose.runtime.MutableState<(@Composable () -> Unit)?>) {
    val profiles by app.store.profiles.collectAsState()
    val current by app.store.profile.collectAsState()
    var dialog by dialogState
    Column(Modifier.width(760.dp)) {
        Label("Jedes Profil hat eigene Favoriten, eigene Gruppen, Verlauf und Erinnerungen. Playlists und Einstellungen werden beim Anlegen übernommen. Beim Start fragt DnA-TV, wer schaut.", Type.small, maxLines = 2)
        profiles.forEach { p ->
            ListRow(
                "👤  ${p.name}" + if (p.pin.isNotEmpty()) "  🔒" else "",
                onClick = { app.switchProfile(p.id).also { ok -> if (!ok) dialog = { PinDialog(app, "PIN für „${p.name}“", { app.switchProfile(p.id, it) }, { dialog = null }) } } },
                subtitle = if (p.id == current) "aktiv" else null,
                trailing = "☰ Menü",
                onMenu = {
                    dialog = {
                        MenuDialog(app, p.name, buildList {
                            add(MenuItem("Umbenennen") { dialog = { NameDialog(app, "Profil umbenennen", p.name, { app.store.updateProfile(p.copy(name = it)) }, { dialog = null }) } })
                            add(MenuItem(if (p.pin.isEmpty()) "🔒 PIN festlegen" else "PIN entfernen") {
                                if (p.pin.isNotEmpty()) app.store.updateProfile(p.copy(pin = ""))
                                else dialog = { NameDialog(app, "PIN für „${p.name}“ (Ziffern)", onDone = { pin ->
                                    val digits = pin.filter(Char::isDigit)
                                    if (digits.isEmpty()) app.toast("Bitte nur Ziffern eingeben") else app.store.updateProfile(p.copy(pin = digits))
                                }, onDismiss = { dialog = null }) }
                            })
                            if (p.id != 0L && p.id != current) add(MenuItem("Löschen") {
                                // Weg sind auch Favoriten, Gruppen und Verlauf: erst fragen (wie bei Playlists und Gruppen).
                                dialog = { ConfirmDialog(app, "Profil „${p.name}“ mit seinen Favoriten, Gruppen und dem Verlauf löschen?", "Löschen", { app.store.deleteProfile(p.id) }, { dialog = null }) }
                            })
                        }, onDismiss = { if (dialog != null) dialog = null })
                    }
                },
            )
        }
        Spacer(Modifier.height(6.dp))
        TextButton("＋ Profil anlegen", { dialog = { NameDialog(app, "Neues Profil", onDone = { app.store.createProfile(it) }, onDismiss = { dialog = null }) } })
    }
}

/** PIN festlegen, gesperrte Gruppen zeigen, bis zum Beenden entsperren. Gesperrte Gruppen fehlen überall. */
@Composable
private fun ParentalSection(app: AppState, dialogState: androidx.compose.runtime.MutableState<(@Composable () -> Unit)?>) {
    val user = app.store.user.collectAsState().value
    var dialog by dialogState
    Column(Modifier.width(760.dp)) {
        Label(
            when {
                user.parentalPin.isEmpty() -> "Keine PIN. Mit PIN lassen sich Gruppen sperren (☰ auf einer Gruppe → „Mit PIN sperren“)."
                user.parentalUnlocked -> "Entsperrt bis zum Beenden. ${user.lockedGroups.size} gesperrte Gruppen sind gerade sichtbar."
                else -> "${user.lockedGroups.size} Gruppen gesperrt. Sie fehlen in Listen, Suche, Sport, TV-Guide und Favoriten."
            },
            Type.small, maxLines = 2,
        )
        Spacer(Modifier.height(6.dp))
        Row {
            if (user.parentalPin.isEmpty()) {
                TextButton("PIN festlegen …", {
                    dialog = { NameDialog(app, "Neue PIN (nur Ziffern)", onDone = { pin ->
                        val digits = pin.filter(Char::isDigit)
                        if (digits.length < 4) app.toast("Bitte mindestens 4 Ziffern") else { app.store.updateUser { it.copy(parentalPin = digits) }; app.toast("PIN gespeichert") }
                    }, onDismiss = { dialog = null }) }
                })
            } else {
                if (user.parentalUnlocked) TextButton("🔒 Wieder sperren", { app.store.relock() }, primary = true)
                else TextButton("🔓 Entsperren …", { dialog = { PinDialog(app, "PIN eingeben", { app.store.unlock(it) }, { dialog = null }) } }, primary = true)
                Spacer(Modifier.width(8.dp))
                TextButton("PIN und Sperren entfernen …", {
                    dialog = { PinDialog(app, "Zum Entfernen die PIN eingeben", { pin ->
                        (pin == user.parentalPin).also { ok -> if (ok) app.store.updateUser { it.copy(parentalPin = "", lockedGroups = emptySet(), parentalUnlocked = false) } }
                    }, { dialog = null }) }
                })
            }
        }
        if (user.parentalUnlocked) user.lockedGroups.sorted().forEach { key ->
            val (kind, _, name) = key.split('|', limit = 3).let { Triple(it.getOrElse(0) { "" }, it.getOrElse(1) { "" }, it.getOrElse(2) { key }) }
            val groupKind = de.ayutv.desktop.data.GroupKind.entries.firstOrNull { it.lockName == kind } ?: de.ayutv.desktop.data.GroupKind.LIVE
            ListRow("🔒  $name", { app.store.setLocked(groupKind, name, lock = false) }, trailing = "${groupKind.label} · OK = freigeben")
        }
    }
}

/** Version und Updates (wie auf dem Fire TV über die Releases bei GitHub). */
@Composable
private fun UpdateSection(app: AppState) {
    val updater = app.updater
    val state = updater.state
    Column(Modifier.width(760.dp)) {
        Label(
            "Installiert: ${updater.currentVersion} · " + when (state) {
                de.ayutv.desktop.update.Updater.State.Idle -> "noch nicht geprüft"
                de.ayutv.desktop.update.Updater.State.Checking -> "prüfe …"
                de.ayutv.desktop.update.Updater.State.UpToDate -> "aktuell"
                is de.ayutv.desktop.update.Updater.State.Available -> "Version ${state.release.version} verfügbar"
                is de.ayutv.desktop.update.Updater.State.Downloading -> "lädt ${state.release.version}: ${state.percent} %"
                is de.ayutv.desktop.update.Updater.State.Failed -> state.message
            },
            Type.body,
        )
        Spacer(Modifier.height(6.dp))
        Row {
            if (state is de.ayutv.desktop.update.Updater.State.Available) {
                TextButton("Jetzt installieren", { app.installUpdate(state.release) }, primary = true)
                Spacer(Modifier.width(8.dp))
            }
            TextButton("Nach Updates suchen", { app.scope.launch { app.updater.check(force = true) } })
        }
        Label("Der Installer ersetzt die App, Playlists und Einstellungen bleiben. Bei der ZIP-Fassung den Installer nehmen oder die neue ZIP entpacken.", Type.small, maxLines = 2)
    }
}

/** Ein/Aus-Schalter als Zeile (OK oder Klick schaltet um). */
@Composable
private fun Toggle(text: String, on: Boolean, onToggle: () -> Unit) {
    Selectable(onToggle, Modifier.width(760.dp).fillMaxWidth()) { Label((if (on) "☑  " else "☐  ") + text, Type.body, Modifier.weight(1f), maxLines = 2) }
}

/**
 * Fire-TV-Fernbedienung: Status, Tastentest und Belegung. Koppeln geht in Windows (Einstellungen → Bluetooth und
 * Geräte → Gerät hinzufügen; auf der Fernbedienung Home 10 Sekunden halten).
 */
@Composable
private fun RemoteSection(app: AppState) {
    val input = app.input
    val source = input.source
    Column(Modifier.width(760.dp)) {
        Label(
            when {
                !input.windowsAvailable -> "Die Erkennung der Fire-TV-Fernbedienung gibt es nur unter Windows. Pfeile und OK gehen trotzdem."
                input.problem != null -> "Fernbedienungs-Erkennung nicht verfügbar: ${input.problem}. Pfeile und OK gehen trotzdem."
                source != null -> "✓ ${source.label} verbunden und erkannt."
                else -> "Bereit. Drück eine Taste auf der Fernbedienung – hier erscheint, was ankommt."
            },
            Type.body, maxLines = 2,
        )
        Spacer(Modifier.height(4.dp))
        Label("Zuletzt gedrückt: ${input.lastPress ?: "–"}", Type.heading)
        Spacer(Modifier.height(6.dp))
        Label(
            "Koppeln: Windows-Einstellungen → Bluetooth und Geräte → Gerät hinzufügen → Bluetooth; auf der Fire-TV-Fernbedienung " +
                "Home 10 Sekunden gedrückt halten, bis „Amazon Fire TV Remote“ erscheint. Danach einfach DnA-TV nutzen.",
            Type.small, maxLines = 3,
        )
        Spacer(Modifier.height(6.dp))
        Label(
            "Belegung wie auf dem Fire TV: Steuerkreuz und OK wählen (OK lange = Menü), ↩ Zurück, ⌂ Home = Startseite, ☰ Menü, " +
                "⏯ Pause, ⏪/⏩ spulen (gehalten schneller). Im Live-TV: ▲/▼ umschalten, OK Senderliste, ◀ letzter Sender, ▶ Stream-Info, " +
                "☰ Ton/Untertitel/Favorit. Lautstärke und Ein/Aus steuern Windows bzw. den Fernseher.",
            Type.small, maxLines = 4,
        )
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

@Composable
private fun PlaylistDialog(app: AppState, original: Playlist, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf(original.name) }
    var type by remember { mutableStateOf(original.type) }
    var url by remember { mutableStateOf(original.url) }
    var username by remember { mutableStateOf(original.username.orEmpty()) }
    var password by remember { mutableStateOf(original.password.orEmpty()) }
    var epg by remember { mutableStateOf(original.epgUrl.orEmpty()) }
    val isNew = app.store.playlists.value.none { it.id == original.id }
    Overlay(app, onDismiss, width = 560) {
        Column {
            Label(if (isNew) "Playlist hinzufügen" else "Playlist bearbeiten", Type.heading)
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Selectable({ type = PlaylistType.XTREAM }, selected = type == PlaylistType.XTREAM) { Label("Xtream-Zugang") }
                Spacer(Modifier.width(8.dp))
                Selectable({ type = PlaylistType.M3U }, selected = type == PlaylistType.M3U) { Label("M3U-Adresse") }
            }
            Field("Name", name, { name = it })
            Field(if (type == PlaylistType.XTREAM) "Server (z. B. http://anbieter.tv:8080)" else "M3U-Adresse", url, { url = it })
            if (type == PlaylistType.XTREAM) {
                Field("Benutzername", username, { username = it })
                Field("Passwort", password, { password = it }, secret = true)
            }
            Field("TV-Guide-Adresse (optional, XMLTV)", epg, { epg = it })
            Spacer(Modifier.height(12.dp))
            Row {
                TextButton("Speichern und laden", {
                    if (url.isBlank()) return@TextButton app.toast("Bitte die Adresse eintragen")
                    // Denselben Zugang gibt es schon: den aktualisieren statt einen zweiten anlegen (eigene Gruppen bleiben).
                    val same = if (!isNew) null else app.store.playlists.value.firstOrNull {
                        de.ayutv.data.parse.PlaylistIdentity.same(it.type.name, it.url, it.username, type.name, url, username)
                    }
                    val saved = (same ?: original).copy(
                        id = same?.id ?: if (isNew) app.store.playlistIdFor(type, url, username) else original.id,
                        name = if (same != null && name.isBlank()) same.name else name.ifBlank { if (type == PlaylistType.XTREAM) "Xtream" else "M3U" }.trim(),
                        type = type,
                        url = url.trim(),
                        username = username.trim().takeIf { type == PlaylistType.XTREAM && it.isNotEmpty() },
                        password = password.takeIf { type == PlaylistType.XTREAM && it.isNotEmpty() },
                        epgUrl = epg.trim().ifEmpty { null },
                    )
                    app.store.savePlaylist(saved)
                    if (same != null) app.toast("„${same.name}“ gibt es schon – aktualisiert, eigene Gruppen bleiben")
                    onDismiss()
                    app.scope.launch {
                        runCatching { app.sync.syncPlaylist(saved.id); app.sync.syncGuide() }
                            .onSuccess { app.toast("${saved.name} geladen") }
                            .onFailure { app.toast("${saved.name}: ${it.message}") }
                    }
                }, primary = true)
                Spacer(Modifier.width(8.dp))
                TextButton("Abbrechen", onDismiss)
            }
        }
    }
}

/** Sicherung übernehmen: direkt vom Fire TV (Adresse aus „Einrichtung per Handy“) oder aus einer Datei. */
@Composable
private fun ImportDialog(app: AppState, onDismiss: () -> Unit) {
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
        }.onFailure { app.toast(it.message ?: "Übernehmen fehlgeschlagen") }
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

/**
 * Proxy wie auf dem Fire TV: aus, nur Proxy 1, nur Proxy 2 oder beide als Kette (Proxy 1 → Proxy 2); für alle
 * Verbindungen oder nur für ausgewählte Playlists; je Proxy HTTP oder SOCKS5. Testen und Speedtest messen jeden Weg.
 */
@Composable
private fun ProxySection(app: AppState, playlists: List<Playlist>) {
    val saved = app.store.user.collectAsState().value.proxy
    var mode by remember(saved) { mutableStateOf(saved.mode) }
    var scope by remember(saved) { mutableStateOf(if (saved.mode == "SELECTED") "SELECTED" else "ALL") }
    var route by remember(saved) { mutableStateOf(saved.route) }
    var type by remember(saved) { mutableStateOf(saved.type) }
    var host by remember(saved) { mutableStateOf(saved.host) }
    var port by remember(saved) { mutableStateOf(if (saved.port > 0) saved.port.toString() else "") }
    var user by remember(saved) { mutableStateOf(saved.user) }
    var password by remember(saved) { mutableStateOf(saved.password) }
    var selected by remember(saved) { mutableStateOf(saved.playlists) }
    var type2 by remember(saved) { mutableStateOf(saved.type2) }
    var host2 by remember(saved) { mutableStateOf(saved.host2) }
    var port2 by remember(saved) { mutableStateOf(if (saved.port2 > 0) saved.port2.toString() else "") }
    var user2 by remember(saved) { mutableStateOf(saved.user2) }
    var password2 by remember(saved) { mutableStateOf(saved.password2) }
    var subtitles by remember(saved) { mutableStateOf(saved.subtitles) }
    var testing by remember { mutableStateOf<String?>(null) }
    var result by remember { mutableStateOf<String?>(null) }

    fun current() = ProxySettings(
        mode, type, host.trim(), port.trim().toIntOrNull() ?: 0, user.trim(), password, selected,
        route, type2, host2.trim(), port2.trim().toIntOrNull() ?: 0, user2.trim(), password2, subtitles,
    )

    Column(Modifier.width(560.dp)) {
        Label("Nur für DnA-TV, keine VPN-App nötig. Geräte im Heimnetz (Fire TV, Handy) laufen nie über den Proxy.", Type.small, maxLines = 2)
        Spacer(Modifier.height(6.dp))
        Row {
            listOf("OFF" to "Aus", "FIRST" to "Nur Proxy 1", "SECOND" to "Nur Proxy 2", "CHAIN" to "Proxy 1 + Proxy 2").forEach { (value, label) ->
                val on = if (value == "OFF") mode == "OFF" else mode != "OFF" && route == value
                Selectable({
                    if (value == "OFF") {
                        mode = "OFF"
                    } else {
                        route = value
                        if (mode == "OFF") mode = scope
                    }
                }, selected = on) { Label(label) }
                Spacer(Modifier.width(6.dp))
            }
        }
        if (mode != "OFF") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Label("Gilt für:", Type.small)
                Spacer(Modifier.width(8.dp))
                listOf("ALL" to "Alle Verbindungen", "SELECTED" to "Nur ausgewählte Playlists").forEach { (value, label) ->
                    Selectable({ scope = value; mode = value }, selected = mode == value) { Label(label) }
                    Spacer(Modifier.width(6.dp))
                }
            }
            Label(
                when (route) {
                    "CHAIN" -> "Doppelter Schutz: DnA-TV → Proxy 1 → Proxy 2 → Anbieter. Der Anbieter sieht nur die IP von Proxy 2, Proxy 2 nur " +
                        "die von Proxy 1 – deine eigene IP kennt allein Proxy 1. Beide müssen Tunnel erlauben (SOCKS5 immer, HTTP meist). Ping höher."
                    "SECOND" -> "DnA-TV → Proxy 2 → Anbieter: Der Anbieter sieht die IP von Proxy 2."
                    else -> "DnA-TV → Proxy 1 → Anbieter: Der Anbieter sieht die IP von Proxy 1."
                } + " Fällt ein Proxy aus, geht nichts heimlich direkt raus.",
                Type.small, maxLines = 3,
            )
            if (route != "SECOND") {
                Label("Proxy 1" + if (route == "CHAIN") " – erstes Glied (sieht deine IP)" else "", Type.heading, Modifier.padding(top = 8.dp))
                Row {
                    listOf("HTTP", "SOCKS5", "HTTPS").forEach { value ->
                        Selectable({ type = value }, selected = type == value) { Label(value) }
                        Spacer(Modifier.width(6.dp))
                    }
                }
                Row {
                    Field("Server Proxy 1", host, { host = it }, Modifier.weight(1f))
                    Spacer(Modifier.width(8.dp))
                    Field("Port", port, { port = it.filter(Char::isDigit).take(5) }, Modifier.width(110.dp))
                }
                Field("Benutzer Proxy 1 (optional)", user, { user = it })
                Field("Passwort Proxy 1 (optional)", password, { password = it }, secret = true)
            }
            if (route != "FIRST") {
                Label("Proxy 2" + if (route == "CHAIN") " – zweites Glied (Ausgang zum Anbieter)" else "", Type.heading, Modifier.padding(top = 8.dp))
                Row {
                    listOf("HTTP", "SOCKS5", "HTTPS").forEach { value ->
                        Selectable({ type2 = value }, selected = type2 == value) { Label(value) }
                        Spacer(Modifier.width(6.dp))
                    }
                }
                Row {
                    Field("Server Proxy 2", host2, { host2 = it }, Modifier.weight(1f))
                    Spacer(Modifier.width(8.dp))
                    Field("Port", port2, { port2 = it.filter(Char::isDigit).take(5) }, Modifier.width(110.dp))
                }
                Field("Benutzer Proxy 2 (optional)", user2, { user2 = it })
                Field("Passwort Proxy 2 (optional)", password2, { password2 = it }, secret = true)
            }
            if (mode == "ALL") {
                ListRow((if (subtitles) "☑ " else "☐ ") + "Untertitel und Übersetzung auch über den Proxy", { subtitles = !subtitles })
                Label("Aus: OpenSubtitles und DeepL laden direkt (schneller bei langsamem Proxy), sehen dann aber deine eigene Adresse.", Type.small, maxLines = 2)
            }
            if (mode == "SELECTED") {
                Label("Über den Proxy:", Type.small, Modifier.padding(top = 6.dp))
                playlists.forEach { p ->
                    val on = p.id in selected
                    ListRow((if (on) "☑ " else "☐ ") + p.name, { selected = if (on) selected - p.id else selected + p.id })
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Row {
            TextButton("Speichern", {
                val next = current()
                val missing = next.config().missing
                if (next.mode != "OFF" && missing != null) return@TextButton app.toast("Bitte eintragen – $missing")
                app.store.updateUser { it.copy(proxy = next) }
                app.applyProxy()
                app.toast(if (next.mode == "OFF") "Proxy aus" else "Proxy gespeichert: ${next.config().label}. Gilt ab dem nächsten Sender.")
            }, primary = true)
            Spacer(Modifier.width(8.dp))
            // Testen und Speedtest gehen auch bei „Aus“ (vor dem Einschalten): über den zuletzt gewählten Weg.
            TextButton(if (testing == "check") "Teste …" else "Testen", {
                if (testing != null) return@TextButton
                val config = current().config()
                testing = "check"
                app.scope.launch {
                    result = ProxyCheck.run(Network.http, config).summary()
                    testing = null
                }
            })
            Spacer(Modifier.width(8.dp))
            TextButton(testing?.takeIf { it != "check" }?.let { "Misst $it" } ?: "Speedtest", {
                if (testing != null) return@TextButton
                val config = current().config()
                testing = "…"
                app.scope.launch {
                    result = de.ayutv.data.net.ProxySpeedTest.run(Network.http, config) { phase -> testing = phase }.summary()
                    testing = null
                }
            })
        }
        Label(
            result ?: "Testen zeigt IP und Land über jeden Proxy (bei der Kette Proxy 1 allein und Proxy 1 → Proxy 2) und direkt, solange nicht schon alles über den Proxy läuft. " +
                "Speedtest misst nacheinander direkt, Proxy 1 bzw. Proxy 2 und bei der Kette Proxy 1 → Proxy 2 (je Weg etwa 10 Sekunden, bis zu 150 MB).",
            Type.small, Modifier.padding(top = 6.dp), maxLines = 12,
        )
    }
}
