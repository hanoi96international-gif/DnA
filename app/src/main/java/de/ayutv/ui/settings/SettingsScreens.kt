package de.ayutv.ui.settings

import kotlinx.coroutines.async
import de.ayutv.ui.components.focusNow
import de.ayutv.ui.components.tapToGoBack
import androidx.compose.ui.platform.LocalContext
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.rememberLauncherForActivityResult
import de.ayutv.data.setup.Backup
import de.ayutv.ui.components.drillContent
import de.ayutv.ui.components.entersAtTop
import de.ayutv.ui.components.opensFocusedGroup
import de.ayutv.ui.components.isTouchDevice
import de.ayutv.ui.components.isPortrait
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.layout.layout
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.ayutv.ui.components.Button
import androidx.tv.material3.ButtonDefaults
import de.ayutv.ui.components.ClickableSurfaceDefaults
import androidx.tv.material3.MaterialTheme
import de.ayutv.ui.components.OutlinedButton
import de.ayutv.ui.components.Surface
import androidx.tv.material3.Text
import de.ayutv.BuildConfig
import de.ayutv.AppContainer
import de.ayutv.data.AppSettings
import de.ayutv.data.AudioOutput
import de.ayutv.data.BufferProfile
import de.ayutv.data.LiveFormat
import de.ayutv.data.Languages
import de.ayutv.data.TranslationProvider
import de.ayutv.data.SubtitleSize
import de.ayutv.data.db.PlaylistEntity
import de.ayutv.data.db.PlaylistType
import de.ayutv.data.net.OpenStretch
import de.ayutv.data.net.ProviderTls
import de.ayutv.ui.LocalContainer
import de.ayutv.data.repo.PlaylistRepository
import de.ayutv.ui.components.SectionTitle
import de.ayutv.ui.components.Sections
import de.ayutv.ui.components.section
import de.ayutv.ui.components.SyncBanner
import de.ayutv.ui.components.TvTextField
import de.ayutv.ui.theme.AyuColors
import de.ayutv.ui.theme.AyuFocus
import kotlinx.coroutines.Job
import androidx.compose.runtime.DisposableEffect
import androidx.compose.foundation.background
import de.ayutv.data.setup.KeyCheck
import de.ayutv.data.setup.PhoneSetupServer
import de.ayutv.ui.components.QrCode
import de.ayutv.data.repo.Translators
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.ui.focus.onFocusChanged
import de.ayutv.ui.components.restoresFocus
import de.ayutv.ui.components.keepVerticalFocus
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.tv.material3.Border
import androidx.compose.foundation.BorderStroke
import androidx.compose.runtime.key
import androidx.compose.ui.text.style.TextAlign
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

@OptIn(ExperimentalComposeUiApi::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(onAddPlaylist: () -> Unit, onManageGroups: (PlaylistEntity) -> Unit, onChooseCountries: () -> Unit = {}) {
    val container = LocalContainer.current
    val scope = de.ayutv.ui.components.rememberTaskScope()
    val playlists by container.playlists.playlists.collectAsStateWithLifecycle(emptyList())
    val settings by container.settings.settings.collectAsStateWithLifecycle(container.settings.latest ?: AppSettings())
    val sync by container.playlists.state.collectAsStateWithLifecycle()
    var confirmDelete by remember { mutableStateOf<Long?>(null) }
    var pickingLanguage by remember { mutableStateOf(false) }
    var epgReloadJob by remember { mutableStateOf<Job?>(null) }
    // Einrichtung per Handy: Webseite im Heimnetz, solange die Einstellungen offen sind.
    val phoneSetup = remember { PhoneSetupServer(container) }
    val phone by phoneSetup.state.collectAsStateWithLifecycle()
    // Auf dem Handy selbst wird direkt eingegeben: dort keine Einrichtungsseite im Heimnetz.
    val touch = isTouchDevice
    DisposableEffect(touch) {
        if (!touch) phoneSetup.start()
        onDispose { phoneSetup.stop() }
    }
    val context = LocalContext.current
    // DNA Player: Engine-Wahl nur auf Handys (Fernseher/Fire TV spielen immer mit der Exo-Engine).
    var backupInfo by remember { mutableStateOf<String?>(null) }
    // Passwort für Sicherungen: neue gibt es nur verschlüsselt, alte ohne Passwort lassen sich noch einspielen.
    var backupPassword by remember { mutableStateOf("") }
    val saveBackup = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            backupInfo = runCatching {
                val text = Backup(container).create(backupPassword)
                withContext(Dispatchers.IO) {
                    // „wt“: Eine ältere, längere Datei gleichen Namens ganz ersetzen (sonst bliebe ihr Ende stehen).
                    val out = runCatching { context.contentResolver.openOutputStream(uri, "wt") }.getOrNull()
                        ?: context.contentResolver.openOutputStream(uri) ?: error("Datei nicht beschreibbar")
                    out.use { it.write(text.toByteArray()) }
                }
                "Sicherung verschlüsselt gespeichert. Ohne das Passwort kann sie niemand öffnen – gut merken."
            }.getOrElse { "Speichern fehlgeschlagen: ${it.message}" }
        }
    }
    val loadBackup = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            backupInfo = runCatching {
                val text = withContext(Dispatchers.IO) { context.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) } }
                    ?: error("Datei nicht lesbar")
                // Läuft zu Ende, auch wenn die Einstellungen inzwischen geschlossen werden (sonst nur halb eingespielt).
                val password = backupPassword.ifBlank { null }
                container.scope.async { Backup(container).restore(text, password) }.await()
            }.getOrElse { it.message ?: "Einspielen fehlgeschlagen" }
        }
    }
    var keyReport by remember { mutableStateOf<String?>(null) }
    var avTest by remember { mutableStateOf(false) }
    var hdrTest by remember { mutableStateOf(false) }
    // Nur auf dem Handy gebraucht: Am Fernseher fragte die Seite sonst bei jedem Öffnen die Grafik ab, auf dem Hauptfaden.
    val hdrPhone = touch && remember {
        val engine = de.ayutv.player.dna.engine.DnaEngineCore
        if (engine.appContext == null) engine.appContext = context.applicationContext
        engine.displayHdr10() && de.ayutv.player.dna.engine.GlYuvRenderer.hdrAvailable
    }
    var page by rememberSaveable { mutableStateOf(SettingsPage.PLAYLISTS) }
    // Aufgeklappter Abschnitt (Technik, TV-Guide, Prüfen & Testen …): immer nur einer, damit die Seite kurz bleibt.
    var openGroup by rememberSaveable { mutableStateOf<String?>(null) }
    var proxyEdits by remember { mutableIntStateOf(0) }
    val verdict = proxyVerdict(settings, container, proxyEdits)
    val ways = shieldWays(page == SettingsPage.DATA, playlists, settings, container)
    // Bereich erst nach kurzem Verweilen wechseln: Beim schnellen Durchscrollen wird nicht jede Seite aufgebaut.
    var pendingPage by remember { mutableStateOf<SettingsPage?>(null) }
    LaunchedEffect(pendingPage) {
        val target = pendingPage ?: return@LaunchedEffect
        delay(200)
        page = target
    }
    val pageFocus = remember { SettingsPage.entries.associateWith { FocusRequester() } }

    fun update(transform: (AppSettings) -> AppSettings) {
        scope.launch { container.settings.update(transform) }
    }

    if (avTest) {
        val current = settings.avSyncMs
        AvSyncTestDialog(
            valueMs = current,
            onChange = { ms ->
                val value = ms.coerceIn(de.ayutv.data.AV_SYNC_MIN_MS, de.ayutv.data.AV_SYNC_MAX_MS)
                de.ayutv.player.dna.engine.DnaEngineCore.avSyncUs = value * 1000L
                update { it.copy(avSyncMs = value) }
            },
            onClose = { avTest = false },
        )
    }
    if (hdrTest) {
        HdrTestDialog(
            current = settings.hdrVariant,
            onChoose = { name ->
                de.ayutv.player.dna.engine.DnaEngineCore.hdrVariant = de.ayutv.player.dna.engine.HdrVariant.entries.firstOrNull { it.name == name }
                update { it.copy(hdrVariant = name) }
            },
            onClose = { hdrTest = false },
        )
    }

    // Bereich geöffnet: nur noch seine Einstellungen, die Bereichsspalte ist weg. Zurück holt sie wieder. Vor den
    // Unterseiten, damit der Zustand bleibt; nach einer Unterseite steht der Fokus auf dem Bereich, aus dem man kam
    // (sonst fiel er in die Seitenleiste auf „Start“).
    val drill = de.ayutv.ui.components.rememberDrillDown()

    var showRemote by remember { mutableStateOf(false) }
    if (showRemote) {
        RemoteScreen(onClose = { showRemote = false; drill.close() })
        return
    }

    var mappingFor by remember { mutableStateOf<PlaylistEntity?>(null) }
    mappingFor?.let { target ->
        GuideMappingScreen(target, onClose = { mappingFor = null; drill.close() })
        return
    }

    if (pickingLanguage) {
        BackHandler { pickingLanguage = false; drill.close() }
        LanguageList(selected = settings.subtitleLanguage) { code ->
            update { it.copy(subtitleLanguage = code) }
            pickingLanguage = false
            drill.close()
        }
        return
    }

    LaunchedEffect(drill.backTick) {
        if (drill.backTick == 0) return@LaunchedEffect
        repeat(10) {
            if (pageFocus.getValue(page).focusNow()) return@LaunchedEffect
            delay(16)
        }
    }
    Row(Modifier.fillMaxSize()) {
        // Links die Bereiche: Fokus genügt zum Umschalten, rechts stehen die Einstellungen dazu.
        if (!drill.isOpen) Column(
            // restoresFocus: Von rechts zurück landet der Fokus auf dem gewählten Bereich, nicht auf dem
            // gerade daneben liegenden (der sonst sofort umschalten würde).
            // fallback: Beim ersten Betreten (noch nichts gemerkt) auf den gewählten Bereich, nicht auf den nächstgelegenen.
            Modifier.width(if (isPortrait) 170.dp else 250.dp).fillMaxHeight()
                // ▲/▼ am Ende bleiben in der Spalte (sprangen sonst in die Seitenleiste oder nach rechts).
                .background(AyuColors.Surface.copy(alpha = 0.5f))
                .opensFocusedGroup {
                    val target = pendingPage?.takeIf { it != page }
                    if (target != null) {
                        pendingPage = null
                        page = target
                        drill.enter()
                    }
                    target != null
                }
                .keepVerticalFocus()
                .restoresFocus(pageFocus.getValue(page))
                .verticalScroll(rememberScrollState())
                .padding(vertical = 32.dp, horizontal = 14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text("Einstellungen", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(start = 10.dp, bottom = 18.dp))
            SettingsPage.entries.forEach { entry ->
                PageButton(
                    entry,
                    selected = page == entry,
                    focusRequester = pageFocus.getValue(entry),
                    onFocus = { pendingPage = entry; drill.stay() },
                    onClick = { pendingPage = null; page = entry; drill.enter() },
                )
            }
            Spacer(Modifier.height(12.dp))
            Text("DnA-TV ${BuildConfig.VERSION_NAME}", color = AyuColors.TextSecondary, fontSize = 13.sp, modifier = Modifier.padding(start = 10.dp))
        }
        // Jeder Bereich mit eigenem Listenzustand: beginnt oben statt an der Scrollposition des vorigen.
        key(page) {
        // Neuer Bereich gleitet kurz von rechts herein (nur Verschieben der Ebene: auch auf dem Stick flüssig).
        val appear = remember { androidx.compose.animation.core.Animatable(1f) }
        LaunchedEffect(Unit) { appear.animateTo(0f, androidx.compose.animation.core.tween(170, easing = androidx.compose.animation.core.FastOutSlowInEasing)) }
        val list = rememberLazyListState()
        val sections = remember(list) { Sections(list, { openGroup }) { openGroup = it } }
        LazyColumn(
            state = list,
            // Am Listenende nicht in die linke Spalte (würde den Bereich wechseln) oder die Seitenleiste springen.
            modifier = Modifier.weight(1f).fillMaxHeight().drillContent(drill).keepVerticalFocus().entersAtTop()
                .graphicsLayer { translationX = appear.value * 40.dp.toPx() },
            contentPadding = PaddingValues(horizontal = 32.dp, vertical = 32.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item(key = "title-${page.name}") {
                Column(Modifier.padding(bottom = 8.dp)) {
                    Text(
                        if (drill.isOpen) "‹  ${page.title}" else page.title,
                        style = MaterialTheme.typography.headlineMedium,
                        // Handy: Antippen von „‹ Wiedergabe“ führt zurück zur Übersicht.
                        modifier = Modifier.tapToGoBack(if (drill.isOpen) ({ drill.close() }) else null),
                    )
                    Text(page.description, color = AyuColors.TextSecondary, fontSize = 14.sp)
                    SyncBanner(sync, Modifier.padding(top = 4.dp))
                }
            }
            when (page) {
                SettingsPage.PLAYLISTS -> {
                    items(playlists, key = { it.id }) { playlist ->
                        PlaylistRow(
                            playlist = playlist,
                            confirmingDelete = confirmDelete == playlist.id,
                            onToggle = { container.scope.launch { container.playlists.setEnabled(playlist.id, !playlist.enabled) } },
                            onGroups = { onManageGroups(playlist) },
                            onMapGuide = { mappingFor = playlist },
                            onRename = { name -> container.scope.launch { container.playlists.rename(playlist.id, name) } },
                            onRefresh = { container.scope.launch { container.playlists.sync(playlist.id) } },
                            onDelete = {
                                if (confirmDelete == playlist.id) {
                                    confirmDelete = null
                                    container.scope.launch { container.playlists.delete(playlist.id) }
                                } else {
                                    confirmDelete = playlist.id
                                }
                            },
                        )
                    }
                    item {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.padding(vertical = 8.dp),
                        ) {
                            Button(onClick = onAddPlaylist) { Text("+ Playlist hinzufügen") }
                            OutlinedButton(onClick = { container.scope.launch { container.playlists.syncAll(force = true) } }) {
                                Text("Alles aktualisieren")
                            }
                            OutlinedButton(onClick = onChooseCountries) { Text("Länder auswählen") }
                        }
                    }

                    if (!touch) item { PhoneSetupCard(phone, keyReport ?: phone.lastSaved) }
                }
                SettingsPage.PLAYBACK -> {
                    item {
                        SettingRow(
                            "Puffer",
                            settings.bufferProfile.label,
                            "Schnell = kürzeste Umschaltzeit. Stabil = für 4K und schwankende Leitungen.",
                        ) { update { it.copy(bufferProfile = it.bufferProfile.next()) } }
                    }
                    item {
                        SettingRow(
                            "Bildwiederholrate anpassen",
                            when {
                                !settings.matchFrameRate -> "Aus"
                                settings.frameRateFilmsOnly -> "Nur Filme und Serien"
                                settings.frameRateFixed50 -> "Fest 50 Hz"
                                else -> "An (schonend)"
                            },
                            "Empfohlen: Fest 50 Hz. Deutsches TV läuft mit 50 Bildern/s, der Fire TV gibt sonst 60 Hz aus – das ruckelt bei Schwenks. " +
                                "Fest 50 Hz: Der Fernseher schaltet beim Öffnen der App auf 50 Hz und bleibt dort, egal ob Sender oder Film " +
                                "(Filme mit 24 Bildern/s: siehe nächste Zeile). Springt er von selbst auf 60 Hz, holt ihn DnA-TV nach wenigen " +
                                "Sekunden zurück. Noch schonender: am Fire TV unter Einstellungen → " +
                                "Display & Audio → Display → Videoauflösung eine Auflösung mit 50 Hz wählen – dann schaltet gar nichts mehr um. " +
                                "An (schonend): Live-TV einmal auf 50 Hz, Filme einmal beim Start auf ihre Rate; nie zwei Wechsel in einer Minute. " +
                                "Nur Filme und Serien: Live-TV schaltet nie um. Ist der Fernseher nach einem Wechsel nicht erreichbar, schaltet " +
                                "DnA-TV die Anpassung zum Schutz aus. Fire TV: „Originalbildrate anpassen“ muss dafür an sein.",
                        ) {
                            // Von Hand umgestellt: neu versuchen dürfen (Sperren und Schutz aufheben).
                            de.ayutv.player.FrameRateMatcher.resetProtection()
                            // Fest 50 Hz → An (schonend) → Nur Filme → Aus → Fest 50 Hz
                            if (settings.matchFrameRate && settings.frameRateFilmsOnly) {
                                // Ausschalten: Menüs zurück auf den Standard des Fire TV.
                                de.ayutv.player.FrameRateMatcher.keptModeId = 0
                                (context as? android.app.Activity)?.let { de.ayutv.player.FrameRateMatcher.applyKept(it, enabled = false) }
                            }
                            update {
                                when {
                                    !it.matchFrameRate -> it.copy(matchFrameRate = true, frameRateFilmsOnly = false, frameRateFixed50 = true)
                                    it.frameRateFilmsOnly -> it.copy(matchFrameRate = false, frameRateFilmsOnly = false)
                                    it.frameRateFixed50 -> it.copy(frameRateFixed50 = false)
                                    else -> it.copy(frameRateFilmsOnly = true)
                                }
                            }
                        }
                    }
                    item {
                        SettingRow(
                            "Filme flüssig bei 50 Hz",
                            onOff(settings.filmPace),
                            "Empfohlen: An. Kinofilme haben 24 Bilder/s, das geht in 50 Hz nicht auf – Schwenks ruckeln leicht. An: Solche Filme " +
                                "laufen mit 25 Bildern/s, also 4 % schneller wie im Fernsehen und auf DVD, die Tonhöhe bleibt gleich. Dolby-Ton " +
                                "kommt dabei als Stereo. Mit Surround-Anlage und lieber Dolby 5.1: Aus. Wirkt nur, wenn der Fernseher mit 50 Hz läuft.",
                        ) { update { it.copy(filmPace = !it.filmPace) } }
                    }
                    item {
                        SettingRow(
                            "Halbbilder flüssig (Deinterlacing)",
                            onOff(settings.deinterlace),
                            "Empfohlen: An. Viele HD-Sender senden Halbbilder (1080i, 50 je Sekunde). Ohne Umrechnung " +
                                "zeigt das Gerät daraus nur 25 Bilder – Bewegungen und Laufschriften ruckeln. An: 50 Bilder je Sekunde wie bei Kodi.",
                        ) { update { it.copy(deinterlace = !it.deinterlace) } }
                    }
                    item {
                        SettingRow(
                            "Klang",
                            settings.audioMode.label,
                            "Nachtmodus: laute Stellen leiser, leise lauter. Dialoge verstärken: Sprache lauter als Musik und Effekte. Auch im Film über ☰.",
                        ) { update { it.copy(audioMode = it.audioMode.cycle()) } }
                    }
                    item {
                        SettingRow(
                            "Lautstärke angleichen",
                            onOff(settings.loudnessLevel),
                            "Laute Werbung und leise Sender kommen auf ähnliche Lautstärke (wirkt, wenn der Ton im Gerät dekodiert wird). Auch im Film über ☰.",
                        ) { update { it.copy(loudnessLevel = !it.loudnessLevel) } }
                    }
                    item {
                        SettingRow(
                            "Ton-Bild-Abgleich (Lippensynchron)",
                            de.ayutv.data.avSyncLabel(settings.avSyncMs),
                            "Beamer und Fernseher mit Bildverbesserung zeigen das Bild verzögert, Soundbar oder Receiver spielen " +
                                "den Ton sofort. Kommt der Ton vor den Lippen: später stellen. Feiner im Film über ☰ → Klang " +
                                "(20-ms-Schritte, wirkt sofort). OK wechselt.",
                        ) {
                            update {
                                val steps = listOf(0, 40, 80, 120, 160, 200, 250, 300, -40, -80, -120)
                                it.copy(avSyncMs = steps[(steps.indexOf(it.avSyncMs) + 1) % steps.size])
                            }
                        }
                    }
                    item(key = Sections.keyOf("tech")) {
                        SettingRow(
                            if (openGroup == "tech") "Technik  ▾" else "Technik  ›",
                            "Live-Format, Tonausgabe, User-Agent",
                            "Selten nötig: Live-Format (MPEG-TS/HLS), Tonausgabe (Dolby/DTS an Soundbar oder im Gerät) und User-Agent.",
                        ) { sections.toggle("tech") }
                    }
                    section(sections, "tech") {
                        item {
                            SettingRow(
                                "Live-Format (Xtream)",
                                settings.liveFormat.label,
                                "MPEG-TS (empfohlen): startet schneller, Pause und Zurückspulen im Live-Bild gehen nur damit. HLS nur, wenn der " +
                                    "Leitungs-Check es vorschlägt (manche Anbieter schicken darüber eine höhere Datenrate). Sender, die der Anbieter " +
                                    "nicht als HLS liefert, laufen automatisch über MPEG-TS weiter.",
                            ) { update { it.copy(liveFormat = if (it.liveFormat == LiveFormat.TS) LiveFormat.HLS else LiveFormat.TS) } }
                        }
                        item {
                            SettingRow(
                                "Tonausgabe",
                                settings.audioOutput.label,
                                "Automatisch: Dolby/DTS gehen an Soundbar oder Receiver. Bei Stille oder Aussetzern auf „Immer im Gerät dekodieren“ stellen.",
                            ) {
                                update {
                                    it.copy(audioOutput = if (it.audioOutput == AudioOutput.AUTO) AudioOutput.PCM else AudioOutput.AUTO)
                                }
                            }
                        }
                        item {
                            UserAgentRow(settings.userAgent) { ua -> update { it.copy(userAgent = ua) } }
                        }
                    }
                }
                SettingsPage.SUBTITLES -> {
                    if (!touch) item { PhoneSetupCard(phone, keyReport ?: phone.lastSaved) }
                    item {
                        SettingRow(
                            "Automatisch einschalten",
                            onOff(settings.subtitlesAutoOn),
                            "Aus: Untertitel nur bei Bedarf im Film über die Menütaste ☰. An: bevorzugte Sprache startet mit.",
                        ) { update { it.copy(subtitlesAutoOn = !it.subtitlesAutoOn) } }
                    }
                    if (settings.subtitlesAutoOn) item {
                        SettingRow(
                            "Auch bei Sendern (Live-TV)",
                            onOff(settings.liveSubtitlesAuto),
                            "An: Untertitel der Sender (Videotext 150/777, DVB) starten mit, in anderer Sprache live übersetzt. " +
                                "Aus: Bei Sendern nur über ☰ → Untertitel. „Aus“ im Untertitel-Menü eines Senders schaltet das hier auch ab.",
                        ) { update { it.copy(liveSubtitlesAuto = !it.liveSubtitlesAuto) } }
                    }
                    item {
                        SettingRow(
                            "Bevorzugte Sprache",
                            Languages.label(settings.subtitleLanguage),
                            "Wird beim Einschalten zuerst gewählt. Jede andere Sprache geht im Film über ☰ → Andere Sprache.",
                        ) { pickingLanguage = true }
                    }
                    item(key = Sections.keyOf("subLook")) {
                        SettingRow(
                            if (openGroup == "subLook") "Aussehen der Untertitel  ▾" else "Aussehen der Untertitel  ›",
                            "${settings.subtitleSize.label} · ${settings.subtitleColor.label}",
                            "Größe, Schriftfarbe, Hintergrund und Position.",
                        ) { sections.toggle("subLook") }
                    }
                    section(sections, "subLook") {
                        item {
                            SettingRow("Größe", settings.subtitleSize.label, "Gut lesbar aus Sofa-Entfernung.") {
                                update { it.copy(subtitleSize = it.subtitleSize.next()) }
                            }
                        }
                        item {
                            SettingRow("Schriftfarbe", settings.subtitleColor.label, "Gelb ist auf hellen Bildern besser lesbar.") {
                                update { it.copy(subtitleColor = it.subtitleColor.cycle()) }
                            }
                        }
                        item {
                            SettingRow("Hintergrund", settings.subtitleBackground.label, "Rand, Schatten oder ein dunkler Kasten hinter der Schrift.") {
                                update { it.copy(subtitleBackground = it.subtitleBackground.cycle()) }
                            }
                        }
                        item {
                            SettingRow("Position", settings.subtitlePosition.label, "Etwas höher, wenn der Fernseher den unteren Rand abschneidet. Kinoformat: für 21:9-Leinwände, " +
                                "auf denen der Rand eines 16:9-Bildes neben die Leinwand fällt – die Untertitel bleiben im Bild.") {
                                update { it.copy(subtitlePosition = it.subtitlePosition.cycle()) }
                            }
                        }
                    }
                    item(key = Sections.keyOf("opensubs")) {
                        SettingRow(
                            if (openGroup == "opensubs") "Untertitel aus dem Internet  ▾" else "Untertitel aus dem Internet  ›",
                            onOff(settings.onlineSubtitles),
                            "OpenSubtitles: ein- und ausschalten, API-Key und Konto.",
                        ) { sections.toggle("opensubs") }
                    }
                    section(sections, "opensubs") {
                        item {
                            SettingRow(
                                "Untertitel aus dem Internet",
                                onOff(settings.onlineSubtitles),
                                "Sucht bei OpenSubtitles, wenn ein Film keine passenden Untertitel hat (eigener API-Key per Handy eintragen oder per Sicherung übertragen).",
                            ) { update { it.copy(onlineSubtitles = !it.onlineSubtitles) } }
                        }
                        item {
                            CredentialField(
                                current = settings.openSubtitlesKey,
                                label = "OpenSubtitles API-Key",
                            ) { key -> update { it.copy(openSubtitlesKey = key) } }
                        }
                        item {
                            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                CredentialField(settings.openSubtitlesUser, "Benutzername (optional, mehr Downloads pro Tag)", Modifier.weight(1f)) { user ->
                                    update { it.copy(openSubtitlesUser = user) }
                                }
                                CredentialField(settings.openSubtitlesPassword, "Passwort (optional)", Modifier.weight(1f), password = true) { pw ->
                                    update { it.copy(openSubtitlesPassword = pw) }
                                }
                            }
                        }
                    }
                    item(key = Sections.keyOf("translate")) {
                        SettingRow(
                            if (openGroup == "translate") "Übersetzung  ▾" else "Übersetzung  ›",
                            settings.translationProvider.label,
                            "Womit übersetzt wird (DeepL oder auf dem Gerät), DeepL-Schlüssel, Vorübersetzen in der Ruhezeit und Sprachmodelle.",
                        ) { sections.toggle("translate") }
                    }
                    section(sections, "translate") {
                        item {
                            SettingRow(
                                "Automatische Übersetzung",
                                settings.translationProvider.label,
                                "Hat ein Film keine Untertitel in der Wunschsprache, werden vorhandene übersetzt. Auf dem Gerät: ohne Konto und " +
                                    "ohne Grenze, pro Sprache einmalig ein Modell (ca. 110 MB), auf schwachen Sticks aber langsam. DeepL: über das " +
                                    "Internet, schnell und besser, eigener Schlüssel nötig (DeepL API Free: 500.000 Zeichen im Monat kostenlos, " +
                                    "etwa 8–12 Filme). DeepL übersetzt nur, was geschaut wird (Filme bis 10 Minuten voraus), Sender nur, solange " +
                                    "mehr als 30 % übrig sind. Geht DeepL nicht (Kontingent leer), übersetzt das Gerät.",
                            ) { update { it.copy(translationProvider = it.translationProvider.next()) } }
                        }
                        if (settings.translationProvider == de.ayutv.data.TranslationProvider.DEEPL) item {
                            CredentialField(
                                settings.deeplKey,
                                "DeepL-API-Schlüssel (deepl.com → API-Konto → Schlüssel; bequemer per Handy-Einrichtung)",
                                password = true,
                            ) { key -> update { it.copy(deeplKey = key) } }
                        }
                        item {
                            val pretranslation = remember { de.ayutv.data.repo.Pretranslation(context, container) }
                            var last by remember { mutableStateOf(pretranslation.lastResult) }
                            SettingRow(
                                "Vorübersetzen in der Ruhezeit",
                                onOff(settings.pretranslate),
                                "Wenn der Fire TV nicht benutzt wird: Untertitel für „Weiter schauen“, die nächste Folge und „Meine Liste“ " +
                                    "vorbereiten. Eingebettete Untertitel (Englisch bevorzugt) werden dafür aus der Filmdatei gelesen – der Stick lädt " +
                                    "den Film einmal (je Film einige GB, höchstens ${de.ayutv.data.repo.EmbeddedPrep.MAX_READS_PER_DAY} pro Nacht) – und " +
                                    "übersetzt. Beim Schauen sind sie dann sofort da und passen exakt. Mit DeepL wird nachts nichts übersetzt " +
                                    "(das schafft DeepL beim Schauen, und das Kontingent bleibt für das, was wirklich geschaut wird)." +
                                    (last?.let { "\nZuletzt $it" } ?: ""),
                            ) { update { it.copy(pretranslate = !it.pretranslate) } }
                            if (settings.pretranslate) {
                                SettingRow("Jetzt vorbereiten", "", "Startet sofort statt in der Ruhezeit (läuft im Hintergrund; hört auf, sobald ein Film läuft).") {
                                    de.ayutv.data.repo.PretranslateWorker.runNow(context)
                                    last = "läuft …"
                                }
                            }
                        }
                        item {
                            var modelInfo by remember { mutableStateOf("") }
                            LaunchedEffect(Unit) {
                                modelInfo = withContext(Dispatchers.IO) {
                                    val pairs = Translators.onDevice.installedPairs()
                                    if (pairs.isEmpty()) "noch keine geladen" else "${pairs.size} · ${Translators.onDevice.installedBytes() / 1_000_000} MB"
                                }
                            }
                            SettingRow(
                                "Sprachmodelle auf dem Gerät",
                                modelInfo,
                                "Auswählen löscht alle geladenen Modelle (werden bei Bedarf neu geladen). Übersetzung: OPUS-MT, Universität Helsinki, CC BY 4.0.",
                            ) {
                                scope.launch {
                                    Translators.onDevice.deleteAll()
                                    modelInfo = "noch keine geladen"
                                }
                            }
                        }
                    }
                }
                SettingsPage.DISPLAY -> {
                    item {
                        SettingRow(
                            "Live-TV anhalten und zurückspulen",
                            if (settings.liveTimeshift) "An · ${settings.timeshiftMinutes} Min." else "Aus",
                            "Pause hält das Bild an, ⏪ spult zurück (auch ins Tor von vorhin). Der laufende Sender wird dafür auf dem " +
                                "Gerät zwischengespeichert, höchstens gut die Hälfte des freien Speichers. Auswählen: 15 → 30 → 60 → 90 Min. → Aus.",
                        ) {
                            update {
                                val index = de.ayutv.data.TIMESHIFT_MINUTES.indexOf(it.timeshiftMinutes)
                                when {
                                    !it.liveTimeshift -> it.copy(liveTimeshift = true, timeshiftMinutes = de.ayutv.data.TIMESHIFT_MINUTES.first())
                                    index == de.ayutv.data.TIMESHIFT_MINUTES.lastIndex -> it.copy(liveTimeshift = false)
                                    else -> it.copy(timeshiftMinutes = de.ayutv.data.TIMESHIFT_MINUTES[index + 1])
                                }
                            }
                        }
                    }
                    if (settings.liveTimeshift) item {
                        SettingRow(
                            "Zwischenspeichern",
                            if (settings.timeshiftOnPause) "Erst beim Anhalten" else "Immer",
                            "Immer: Zurückspulen geht jederzeit, der Sender wird dafür ständig auf dem Gerät gespeichert. Erst beim " +
                                "Anhalten: Live läuft direkt, gespeichert wird erst ab der Pause – schont Speicher und Gerät, Zurückspulen " +
                                "geht dann nur bis zur Pause (beim Anhalten springt das Bild ein paar Sekunden vor).",
                        ) { update { it.copy(timeshiftOnPause = !it.timeshiftOnPause) } }
                    }
                    item {
                        SettingRow(
                            "Hoch/Runter schaltet um",
                            onOff(settings.zapWithUpDown),
                            "Aus: Hoch/Runter öffnet stattdessen die Senderliste.",
                        ) { update { it.copy(zapWithUpDown = !it.zapWithUpDown) } }
                    }
                    item {
                        SettingRow(
                            "Serien: nächste Folge automatisch",
                            onOff(settings.autoNextEpisode),
                            "In der letzten Minute erscheint „Nächste Folge“ mit Countdown, am Ende startet sie von selbst (OK sofort, andere Taste hält an).",
                        ) { update { it.copy(autoNextEpisode = !it.autoNextEpisode) } }
                    }
                    item {
                        SettingRow(
                            "Mini-Vorschau in Live TV",
                            onOff(settings.livePreview),
                            "Der ausgewählte Sender läuft nach kurzer Zeit stumm in der Detailspalte. Beim Abspielen wird sie vorher beendet (auch bei Konten mit nur einer Verbindung).",
                        ) { update { it.copy(livePreview = !it.livePreview) } }
                    }
                    if (de.ayutv.data.FireTvHome.supported(context)) item {
                        SettingRow(
                            "Auf der Fire-TV-Startseite",
                            onOff(settings.homeRow),
                            if (settings.wipeOnClose) "Aus, solange „Spuren löschen“ an ist (Netz & Daten): Auf der Startseite des Fire TV stünde offen, was du schaust."
                            else "Weiterschauen und Lieblingssender in der Reihe „Empfohlen von deinen Apps“ – startet direkt, ohne DnA-TV erst zu öffnen.",
                        ) {
                            if (settings.wipeOnClose) return@SettingRow
                            update { it.copy(fireTvHome = !it.fireTvHome) }
                            container.scope.launch {
                                delay(300)
                                de.ayutv.data.FireTvHome.update(context.applicationContext, container)
                            }
                        }
                    }
                    if (touch) item {
                        SettingRow(
                            "Datensparmodus bei mobilen Daten",
                            onOff(settings.dataSaver),
                            "Ohne WLAN: Sender in der SD-Fassung (wenn vorhanden), Streams mit mehreren Qualitäten höchstens in 720p. " +
                                "HD braucht sonst etwa 2–3 GB pro Stunde.",
                        ) { update { it.copy(dataSaver = !it.dataSaver) } }
                    }
                    item(key = Sections.keyOf("dupes")) {
                        SettingRow(
                            if (openGroup == "dupes") "Doppelte Sender  ▾" else "Doppelte Sender  ›",
                            if (settings.mergeVariants) "zusammengefasst" else "alle einzeln",
                            "Zusammenfassen, beste Fassung, Mindestqualität, nicht laufende ausblenden und Sender-Check in der Ruhezeit.",
                        ) { sections.toggle("dupes") }
                    }
                    section(sections, "dupes") {
                        item {
                            SettingRow(
                                "Doppelte Sender zusammenfassen",
                                onOff(settings.mergeVariants),
                                "Gleiche Sender in SD, HD, 4K, RAW oder als Backup erscheinen einmal, in der besten Fassung. " +
                                    "Fällt sie aus, schaltet der Player automatisch auf die nächste.",
                            ) { update { it.copy(mergeVariants = !it.mergeVariants) } }
                        }
                        item {
                            SettingRow(
                                "Mindestqualität",
                                settings.minQuality.label,
                                "Sender, deren Auflösung bekanntermaßen darunter liegt (gemessen oder laut Name wie „SD“), werden ausgeblendet. " +
                                    "Gibt es den Sender auch besser, bleibt die bessere Fassung. Unbekannte bleiben sichtbar.",
                            ) { update { it.copy(minQuality = it.minQuality.next()) } }
                        }
                        item {
                            SettingRow(
                                "Beste Fassung bei doppelten Sendern",
                                if (settings.preferUhd) "4K, wenn vorhanden" else "Full HD (stabiler)",
                                "Welche Fassung ein doppelt geführter Sender zeigt. Gemessenes zählt vor dem Namen; ausgefallene Fassungen kommen nach hinten.",
                            ) { update { it.copy(preferUhd = !it.preferUhd) } }
                        }
                        item {
                            SettingRow(
                                "Nicht laufende Fassungen ausblenden",
                                onOff(settings.hideBrokenChannels),
                                "Fassungen, die im Sender-Check oder beim Schauen zweimal nicht liefen, verschwinden aus den Listen.",
                            ) { update { it.copy(hideBrokenChannels = !it.hideBrokenChannels) } }
                        }
                        item {
                            val check = remember { de.ayutv.data.repo.ChannelCheck(context, container) }
                            var last by remember { mutableStateOf(check.lastResult) }
                            SettingRow(
                                "Sender-Check in der Ruhezeit",
                                onOff(settings.channelCheck),
                                "Wenn der Fire TV nicht benutzt wird: jede Fassung doppelter Sender und deine Favoriten kurz anspielen " +
                                    "(ohne Bild und Ton) und Auflösung, Startzeit und Ausfälle merken. Gemessen: ${de.ayutv.data.parse.ChannelQuality.size} Fassungen." +
                                    (last?.let { "\nZuletzt $it" } ?: ""),
                            ) { update { it.copy(channelCheck = !it.channelCheck) } }
                            if (settings.channelCheck) {
                                SettingRow("Jetzt prüfen", "", "Startet den Check sofort im Hintergrund (einige Minuten, nur solange nichts läuft).") {
                                    de.ayutv.data.repo.ChannelCheckWorker.runNow(context)
                                    last = "läuft …"
                                }
                            }
                        }
                    }
                    item(key = Sections.keyOf("guide")) {
                        SettingRow(
                            if (openGroup == "guide") "TV-Guide  ▾" else "TV-Guide  ›",
                            if (settings.showGuide) "im Menü" else "ausgeblendet",
                            "Quelle, Raster im Menü, Stichwort-Alarm, Uhrzeit und Zeitverschiebung.",
                        ) { sections.toggle("guide") }
                    }
                    section(sections, "guide") {
                        item {
                            SettingRow(
                                "TV-Guide",
                                when {
                                    settings.ownGuideOnly -> "Nur eigener"
                                    !settings.internetGuide -> "Nur vom Anbieter"
                                    settings.preferInternetGuide -> "Eigener zuerst, Anbieter ergänzt"
                                    else -> "Anbieter zuerst, eigener ergänzt"
                                },
                                "Eigener TV-Guide: freies EPG für Deutschland, Österreich und die Schweiz (epgshare01, open-epg, kostenlose 24/7-Dienste), richtige Zeiten auch nach " +
                                    "der Zeitumstellung. Der TV-Guide des Anbieters liegt oft daneben; „Nur eigener“ lädt ihn gar nicht. " +
                                    "Der Guide wird nach dem Umschalten neu geladen.",
                            ) {
                                scope.launch {
                                    // Nur eigener → Eigener zuerst → Anbieter zuerst → Nur Anbieter → Nur eigener
                                    container.settings.update {
                                        when {
                                            it.ownGuideOnly -> it.copy(ownGuideOnly = false, internetGuide = true, preferInternetGuide = true)
                                            it.internetGuide && it.preferInternetGuide -> it.copy(preferInternetGuide = false)
                                            it.internetGuide -> it.copy(internetGuide = false)
                                            else -> it.copy(ownGuideOnly = true, internetGuide = true, preferInternetGuide = false)
                                        }
                                    }
                                    epgReloadJob?.cancel()
                                    epgReloadJob = container.scope.launch {
                                        delay(2_500)
                                        container.playlists.reloadAllEpg()
                                    }
                                }
                            }
                        }
                        item {
                            SettingRow(
                                "TV-Guide im Menü",
                                onOff(settings.showGuide),
                                "Das Programm-Raster. Die Programmdaten (Jetzt läuft, Suche, Empfehlungen) bleiben auch ausgeblendet aktiv.",
                            ) { update { it.copy(showGuide = !it.showGuide) } }
                        }
                        item {
                            var words by remember(settings.alertKeywords) { mutableStateOf(settings.alertKeywords.sorted().joinToString(", ")) }
                            TvTextField(
                                words,
                                { words = it },
                                "Stichwort-Alarm: Begriffe mit Komma, z. B. „Krimi, Finale“ (Erinnerung an jede neue Sendung damit)",
                                imeAction = ImeAction.Done,
                                onEditEnd = {
                                    update { it.copy(alertKeywords = words.split(',').map(String::trim).filter { w -> w.length >= 3 }.toSet()) }
                                    container.scope.launch {
                                        delay(500)
                                        container.refreshTeamReminders()
                                    }
                                },
                            )
                        }
                        item {
                            val context = androidx.compose.ui.platform.LocalContext.current
                            val zone = java.util.TimeZone.getDefault()
                            val name = zone.getDisplayName(zone.inDaylightTime(Date()), java.util.TimeZone.LONG, java.util.Locale.GERMAN)
                            SettingRow(
                                "Uhrzeit und Zeitzone",
                                zone.id,
                                when {
                                    de.ayutv.AppTime.corrected ->
                                        "Der Fire TV steht auf ${de.ayutv.AppTime.deviceZone}. DnA-TV rechnet trotzdem mit $name, Uhr und TV-Guide stimmen. " +
                                            "Für andere Apps am Fire TV: Einstellungen → Präferenzen → Datum und Uhrzeit → Zeitzone. OK öffnet die Einstellung, falls möglich."
                                    de.ayutv.AppTime.deviceOnUtc ->
                                        "Der Fire TV steht auf UTC: Uhr und TV-Guide sind dann verschoben. Bitte die Zeitzone einstellen " +
                                            "(Einstellungen → Präferenzen → Datum und Uhrzeit). OK öffnet die Einstellung, falls möglich."
                                    else -> "$name, wie am Gerät eingestellt."
                                },
                            ) {
                                runCatching {
                                    context.startActivity(android.content.Intent(android.provider.Settings.ACTION_DATE_SETTINGS).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                                }
                            }
                        }
                        item {
                            val shift = settings.epgShiftHours
                            SettingRow(
                                "TV-Guide-Zeitverschiebung",
                                if (shift == 0) "Keine" else "%+d Std.".format(shift),
                                "Falls „Jetzt läuft“ nicht stimmt: Zeiten des Anbieters korrigieren. Der Guide wird danach neu geladen.",
                            ) {
                                // Zyklus 0, +1 … +12, −12 … −1
                                val next = if (shift >= 12) -12 else shift + 1
                                scope.launch {
                                    container.settings.update { it.copy(epgShiftHours = next) }
                                    epgReloadJob?.cancel()
                                    epgReloadJob = container.scope.launch {
                                        delay(2_500) // mehrere Klicks abwarten, dann einmal neu laden
                                        container.playlists.reloadAllEpg()
                                    }
                                }
                            }
                        }
                    }
                    item(key = Sections.keyOf("look")) {
                        SettingRow(
                            if (openGroup == "look") "Aussehen  ▾" else "Aussehen  ›",
                            settings.uiTheme.label,
                            "Design, Akzentfarbe, ruhiger Hintergrund, flüssige Bedienung, Bildrand und Ruhebildschirm.",
                        ) { sections.toggle("look") }
                    }
                    section(sections, "look") {
                        item {
                            SettingRow(
                                "Design",
                                settings.uiTheme.label,
                                "Prestige: Carbon-Schwarz mit Kohlefaser-Muster und Rosso-Akzent, wie ein Sportwagen-Cockpit. " +
                                    "Nordlicht: Nachthimmel mit Polarlicht in Türkis und Violett. Hannover 96: Stadionabend mit Flutlicht, " +
                                    "Schärpe, Fanschal und Linie in Schwarz-Weiß-Grün. Kino: roter Samtvorhang mit Spotlicht und Gold. Tiefsee: Lichtstrahlen " +
                                    "im dunklen Wasser, Türkis. Abendrot: Retro-Sonne über dem Horizont in Violett und Orange. Graphit: modernes Anthrazit " +
                                    "mit Glanz. Smaragd: Waldnacht mit Glühwürmchen. Neon: Stadt bei Nacht in Magenta und Cyan. Standard: schlichtes " +
                                    "Dunkelblau. OLED-Schwarz: echtes Schwarz für OLED-Fernseher. OK wechselt.",
                            ) {
                                val next = de.ayutv.ui.theme.UiTheme.entries[(settings.uiTheme.ordinal + 1) % de.ayutv.ui.theme.UiTheme.entries.size]
                                de.ayutv.ui.theme.AyuColors.use(next, settings.accent)
                                update { it.copy(uiTheme = next) }
                            }
                        }
                        item {
                            SettingRow(
                                "Akzentfarbe",
                                settings.accent.label,
                                "Farbe von Auswahlrahmen, Fortschritt und Hervorhebungen – zu jedem Design frei wählbar. OK wechselt.",
                            ) {
                                val next = de.ayutv.ui.theme.AccentChoice.entries[(settings.accent.ordinal + 1) % de.ayutv.ui.theme.AccentChoice.entries.size]
                                de.ayutv.ui.theme.AyuColors.use(settings.uiTheme, next)
                                update { it.copy(accent = next) }
                            }
                        }
                        item {
                            SettingRow(
                                "Ruhiger Hintergrund",
                                onOff(settings.calmBackground),
                                "Menüs ohne Hintergrundbild, nur in der dunklen Grundfarbe des Designs. Entlastet schwache Sticks " +
                                    "(flüssigeres Scrollen) und ist am Beamer dunkler. Farben und Akzent des Designs bleiben.",
                            ) {
                                de.ayutv.ui.theme.AyuColors.calm = !settings.calmBackground
                                update { it.copy(calmBackground = !it.calmBackground) }
                            }
                        }
                        item {
                            SettingRow(
                                "Flüssige Bedienung",
                                onOff(settings.smoothUi),
                                "Ohne Überblendungen zwischen den Bereichen und mit sparsamerem Hintergrund: Die Menüs reagieren schneller, " +
                                    "vor allem auf älteren Sticks (dort automatisch an).",
                            ) { update { it.copy(smoothUi = !it.smoothUi) } }
                        }
                        item {
                            SettingRow(
                                "Bildrand ausgleichen (Fernseher, Beamer)",
                                settings.screenMargin.label,
                                "Schneidet der Fernseher (Overscan) oder der Beamer (Trapezkorrektur, Leinwand-Rahmen) den Rand ab, " +
                                    "rücken Menüs, Uhr, Untertitel und Bild um diesen Anteil nach innen. Richtig ist es, wenn der " +
                                    "Rand dieser Seite gerade ganz zu sehen ist. OK wechselt.",
                            ) { update { it.copy(screenMargin = it.screenMargin.cycle()) } }
                        }
                        item {
                            SettingRow(
                                "Ruhebildschirm",
                                onOff(settings.ambient),
                                "Nach 3 Minuten ohne Bedienung im Menü: große Uhr und Poster. Eine Taste beendet ihn.",
                            ) { update { it.copy(ambient = !it.ambient) } }
                        }
                    }
                    item(key = Sections.keyOf("parental")) {
                        SettingRow(
                            if (openGroup == "parental") "Kindersicherung  ▾" else "Kindersicherung  ›",
                            "",
                            "Gruppen mit PIN sperren.",
                        ) { sections.toggle("parental") }
                    }
                    section(sections, "parental") {
                        item { ParentalSettings() }
                    }
                }
                SettingsPage.DATA -> {
                    val shield = de.ayutv.data.net.Shield
                    val parts = shield.parts(settings.shield, ways)
                    item(key = Sections.keyOf("shield")) {
                        SettingRow(
                            if (openGroup == "shield") "Schutzschild  ▾" else "Schutzschild  ›", shield.label(parts),
                            "Alles, was DnA-TV zum Schutz kann, auf einen Blick, mit einer Taste für alles.",
                        ) { sections.toggle("shield") }
                    }
                    section(sections, "shield") {
                        shield.raised(settings.shield, parts)?.let { full ->
                            item {
                                SettingRow("Alles einschalten", "${parts.count { it.fix != null }} noch aus", parts.filter { it.fix != null }.joinToString(", ", postfix = ". Kein Sender hört dadurch auf.") { it.title }) {
                                    update { it.withShield(full) }
                                }
                            }
                        }
                        items(parts, key = { "shield-${it.title}" }) { part ->
                            SettingRow((if (part.good) "✓  " else "○  ") + part.title, part.value, part.text) { part.fix?.let { fix -> update { it.withShield(fix(it.shield)) } } }
                        }
                        item { SettingRow("✓  Immer an", "", de.ayutv.data.net.Shield.ALWAYS) {} }
                    }
                    item(key = Sections.keyOf("tunnel")) {
                        val tunnel by de.ayutv.data.net.SecureTunnel.state.collectAsStateWithLifecycle()
                        val vpn by de.ayutv.data.net.DeviceVpn.active.collectAsStateWithLifecycle()
                        SettingRow(
                            if (openGroup == "tunnel") "VPN-Tunnel & Verschlüsselung  ▾" else "VPN-Tunnel & Verschlüsselung  ›",
                            if (vpn && tunnel == de.ayutv.data.net.SecureTunnel.State.OFF) "VPN läuft" else tunnel.label,
                            "Läuft ein VPN, was passiert, wenn es ausfällt, und ob dein Anbieter verschlüsselt sendet.",
                        ) { sections.toggle("tunnel") }
                    }
                    section(sections, "tunnel") {
                        item {
                            val vpn by de.ayutv.data.net.DeviceVpn.active.collectAsStateWithLifecycle()
                            val running = vpn && de.ayutv.data.net.DeviceVpn.foreign
                            val blocked = de.ayutv.data.net.DeviceVpn.blocking.collectAsStateWithLifecycle().value
                            SettingRow(
                                "Nur mit VPN senden",
                                settings.vpnGuard.label,
                                (if (blocked != null) "$blocked " else if (running) "Auf diesem Gerät läuft gerade ein VPN. " else "Auf diesem Gerät läuft gerade kein VPN (eines im Router erkennt die App nicht). ") +
                                    when (settings.vpnGuard) {
                                        de.ayutv.data.net.VpnGuard.AUTO -> "Automatisch: Lief hier einmal ein VPN, etwa NordVPN oder CyberGhost, sendet DnA-TV nur noch mit VPN. Fällt es aus, wartet die App, statt offen mit deiner eigenen Adresse weiterzumachen."
                                        de.ayutv.data.net.VpnGuard.ON -> "Immer: Ohne VPN auf diesem Gerät sendet DnA-TV nichts."
                                        de.ayutv.data.net.VpnGuard.OFF -> "Aus: Fällt dein VPN aus, macht DnA-TV offen mit deiner eigenen Adresse weiter."
                                    },
                            ) { update { it.copy(vpnGuard = it.vpnGuard.cycle()) } }
                        }
                        item { TunnelRow(settings, touch) { change -> update(change) } }
                        items(playlists, key = { "tls-${it.id}" }) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { ProviderRow(it.id, it.name, it.url, container) }
                        }
                        item {
                            SettingRow(
                                "Nur verschlüsselt",
                                settings.encryption.label,
                                when (settings.encryption) {
                                    de.ayutv.data.net.OnlyEncrypted.OFF -> "Aus: HTTPS, wo es geht, sonst wie bisher."
                                    de.ayutv.data.net.OnlyEncrypted.ON -> "An: Unverschlüsselt geht nichts mehr hinaus. Läuft ein VPN, spielt auch ein Anbieter ohne HTTPS weiter: " +
                                        "bis zum VPN-Server verschlüsselt, danach lesbar. Wie kurz dieses Stück wird, bestimmt der Standort deines VPNs (siehe „Offenes Stück“)."
                                    de.ayutv.data.net.OnlyEncrypted.THROUGHOUT -> "Durchgehend: Auch hinter dem VPN geht nichts ohne HTTPS hinaus. Das sperrt nur, es verschlüsselt nicht mehr als „An“: Kann der Server " +
                                        "eines Senders oder Films kein HTTPS und findet die App keinen anderen Weg zu ihm, spielt er nicht."
                                } + settings.proxyConfig.openSignIn?.takeIf { settings.onlyEncrypted && !de.ayutv.data.net.AppProxy.rests(settings.proxyConfig, settings.encryption) }?.let { " $it" }.orEmpty(),
                            ) { update { it.withEncryption(it.encryption.next()) } }
                        }
                    }
                    val proxyRests = de.ayutv.data.net.AppProxy.rests(settings.proxyConfig, settings.encryption)
                    item(key = Sections.keyOf("proxy")) {
                        SettingRow(
                            if (openGroup == "proxy") "Proxy  ▾" else "Proxy  ›",
                            settings.proxyChoiceLabel + if (proxyRests) " (ruht)" else "",
                            "Eigene IP nur für DnA-TV, z. B. aus einem anderen Land: aus, nur Proxy 1, nur Proxy 2 oder beide hintereinander " +
                                "(doppelter Schutz) – mit Art, Adresse, Anmeldung und ob Videos darüber laufen.",
                        ) { sections.toggle("proxy") }
                    }
                    section(sections, "proxy") {
                        val proxyOn = settings.proxyMode != de.ayutv.data.net.ProxyMode.OFF
                        val route = settings.proxyRoute
                        fun updateProxy(change: (AppSettings) -> AppSettings) {
                            proxyEdits++
                            update(change)
                        }
                        item {
                            SettingRow(
                                "Proxy",
                                settings.proxyChoiceLabel + if (proxyRests) " (ruht)" else "",
                                when {
                                    proxyRests -> "Ruht, solange „Nur verschlüsselt“ an ist: DnA-TV → VPN-Server → Anbieter, ohne Umweg über den Proxy (siehe „Proxys ohne Verschlüsselung“)."
                                    !proxyOn -> "Alles läuft direkt. OK wechselt: Nur Proxy 1 → Nur Proxy 2 → Proxy 1 + Proxy 2 → Aus."
                                    route == de.ayutv.data.net.ProxyRoute.CHAIN ->
                                        "Doppelter Schutz: DnA-TV → Proxy 1 → Proxy 2 → Anbieter. Der Anbieter sieht nur die IP von Proxy 2, " +
                                            "Proxy 2 nur die von Proxy 1 – deine eigene IP kennt allein Proxy 1. Beide Proxys müssen Tunnel " +
                                            "erlauben (SOCKS5 immer, HTTP-Proxys meist). Jedes Datenpaket läuft über zwei Proxys: Ping höher, " +
                                            "für 4K beide schnell genug wählen (Proxy-Speedtest)."
                                    else -> "DnA-TV → ${settings.proxyConfig.label} → Anbieter: Der Anbieter sieht die IP von ${settings.proxyConfig.label}."
                                } + " Nur DnA-TV läuft über den Proxy, andere Apps und die Handy-Fernbedienung nicht. Fällt ein Proxy aus, " +
                                    "spielt die App nicht heimlich ohne ihn weiter, sondern meldet es.",
                            ) { updateProxy { it.nextProxyChoice() } }
                        }
                        if (proxyOn && settings.onlyEncrypted && settings.proxyConfig.open) item {
                            SettingRow(
                                "Proxys ohne Verschlüsselung",
                                if (settings.proxyEvenOpen) "Benutzen" else "Ruhen",
                                de.ayutv.data.net.AppProxy.REST_TEXT,
                            ) { updateProxy { it.copy(proxyEvenOpen = !it.proxyEvenOpen) } }
                        }
                        if (proxyOn) item {
                            SettingRow(
                                "Gilt für",
                                settings.proxyScope.label,
                                "Alle Verbindungen oder nur die ausgewählten Playlists (deren Server laufen über den Proxy, der Rest direkt).",
                            ) { update { it.nextProxyScope() } }
                        }
                        // Proxy 1 und Proxy 2: immer beide eintragbar (auch vorbereiten, solange der andere Weg gewählt ist).
                        listOf(1, 2).forEach { n ->
                            val used = n in when (route) {
                                de.ayutv.data.net.ProxyRoute.FIRST -> listOf(1)
                                de.ayutv.data.net.ProxyRoute.SECOND -> listOf(2)
                                de.ayutv.data.net.ProxyRoute.CHAIN -> listOf(1, 2)
                            }
                            item(key = "proxy-hop-$n") {
                                Text(
                                    "Proxy $n" + when {
                                        !proxyOn -> ""
                                        !used -> " – gerade nicht genutzt"
                                        route == de.ayutv.data.net.ProxyRoute.CHAIN -> if (n == 1) " – erstes Glied (sieht deine IP)" else " – zweites Glied (Ausgang zum Anbieter)"
                                        else -> " – in Betrieb"
                                    },
                                    color = if (proxyOn && used) AyuColors.Accent else AyuColors.TextSecondary,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(top = 12.dp, bottom = 2.dp),
                                )
                            }
                            item {
                                SettingRow(
                                    "Art Proxy $n",
                                    (if (n == 1) settings.proxyType else settings.proxy2Type).label,
                                    "Steht beim Anbieter des Proxys in den Zugangsdaten. „HTTPS“ verschlüsselt den Weg bis zum Proxy, HTTP und SOCKS5 " +
                                        "nicht. Das muss dein Proxy-Anbieter ausdrücklich anbieten (oft auf einem anderen Port, mit Namen statt IP). Ob dein " +
                                        "TV-Anbieter verschlüsselt sendet, hat damit nichts zu tun: Das nimmt die App mit jeder Art von selbst.",
                                ) {
                                    updateProxy { if (n == 1) it.copy(proxyType = it.proxyType.cycle()) else it.copy(proxy2Type = it.proxy2Type.cycle()) }
                                }
                            }
                            item {
                                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                    CredentialField(if (n == 1) settings.proxyHost else settings.proxy2Host, "Proxy $n: Adresse (IP oder Name)", Modifier.weight(2f)) { host ->
                                        updateProxy { if (n == 1) it.copy(proxyHost = host) else it.copy(proxy2Host = host) }
                                    }
                                    CredentialField(
                                        (if (n == 1) settings.proxyPort else settings.proxy2Port).takeIf { it > 0 }?.toString().orEmpty(),
                                        "Port", Modifier.weight(1f), keyboardType = KeyboardType.Number,
                                    ) { port ->
                                        val value = port.trim().toIntOrNull() ?: 0
                                        updateProxy { if (n == 1) it.copy(proxyPort = value) else it.copy(proxy2Port = value) }
                                    }
                                }
                            }
                            item {
                                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                    CredentialField(if (n == 1) settings.proxyUser else settings.proxy2User, "Benutzer Proxy $n (falls verlangt)", Modifier.weight(1f)) { user ->
                                        updateProxy { if (n == 1) it.copy(proxyUser = user) else it.copy(proxy2User = user) }
                                    }
                                    CredentialField(if (n == 1) settings.proxyPassword else settings.proxy2Password, "Passwort", Modifier.weight(1f), password = true) { pw ->
                                        updateProxy { if (n == 1) it.copy(proxyPassword = pw) else it.copy(proxy2Password = pw) }
                                    }
                                }
                            }
                            // Unter dem letzten Proxy, der gerade benutzt wird.
                            if (proxyOn && n == (if (route == de.ayutv.data.net.ProxyRoute.FIRST) 1 else 2)) verdict?.let { (ok, text) ->
                                item(key = "proxy-verdict") { Text(text, color = if (ok) AyuColors.Accent else AyuColors.Live, fontSize = 14.sp, modifier = Modifier.padding(vertical = 6.dp)) }
                            }
                        }
                        if (settings.proxyMode != de.ayutv.data.net.ProxyMode.OFF) item {
                            SettingRow(
                                "Videostreams über den Proxy",
                                onOff(settings.proxyStreams),
                                "Aus: Nur Anmeldung, Listen und TV-Guide laufen über den Proxy, die Videos direkt. Viele Proxys liefern nur " +
                                    "10–20 Mbit/s – zu wenig für 4K (Bild hängt, Puffer leer). Der Proxy-Speedtest zeigt, was deiner schafft. " +
                                    "Hinweis: Der Anbieter sieht beim direkten Weg deine eigene Adresse.",
                            ) { update { it.copy(proxyStreams = !it.proxyStreams) } }
                        }
                        if (settings.proxyMode == de.ayutv.data.net.ProxyMode.ALL) item {
                            SettingRow(
                                "Untertitel über den Proxy",
                                onOff(settings.proxySubtitles),
                                "An: Auch OpenSubtitles und DeepL sehen nur die Adresse des Proxys. Aus: Diese beiden laden direkt. Das ist schneller, " +
                                    "wenn der Proxy langsam ist, aber sie sehen dann deine eigene Adresse.",
                            ) { update { it.copy(proxySubtitles = !it.proxySubtitles) } }
                        }
                        if (settings.proxyMode == de.ayutv.data.net.ProxyMode.SELECTED) {
                            item {
                                Text(
                                    "Über den Proxy laufen (OK schaltet um):",
                                    color = AyuColors.TextSecondary,
                                    fontSize = 14.sp,
                                    modifier = Modifier.padding(top = 12.dp, bottom = 4.dp),
                                )
                            }
                            items(playlists, key = { "proxy-${it.id}" }) { playlist ->
                                val on = playlist.id.toString() in settings.proxyPlaylists
                                SettingRow(playlist.name, if (on) "über Proxy" else "direkt", "") {
                                    update {
                                        val id = playlist.id.toString()
                                        it.copy(proxyPlaylists = if (id in it.proxyPlaylists) it.proxyPlaylists - id else it.proxyPlaylists + id)
                                    }
                                }
                            }
                            if (playlists.isNotEmpty() && settings.proxyPlaylists.none { id -> playlists.any { it.id.toString() == id } }) {
                                item {
                                    Text("Noch keine Playlist gewählt: Bis dahin geht alles direkt.", color = AyuColors.Live, fontSize = 14.sp)
                                }
                            }
                        }
                        if (settings.proxyMode != de.ayutv.data.net.ProxyMode.OFF && !settings.proxyConfig.complete) {
                            item {
                                Text("${settings.proxyConfig.missing}: Bis dahin ist die Verbindung gesperrt, damit nichts mit deiner eigenen Adresse hinausgeht.", color = AyuColors.Live, fontSize = 14.sp)
                            }
                        }
                    }
                    item {
                        SettingRow(
                            "Verschlüsselte Namensauflösung",
                            if (settings.onlyEncrypted) "An („Nur verschlüsselt“)" else onOff(settings.secureDns),
                            "DNS über HTTPS: Welche Server DnA-TV anspricht (Anbieter, Untertitel, TV-Guide), sieht der Internetanbieter " +
                                "nicht mehr. Ist der Dienst nicht erreichbar, gilt die normale Namensauflösung, mit „Nur verschlüsselt“ nie. Abgleich, " +
                                "Fehlerbericht und Fernbedienung zwischen Handy-App, Windows und Fire TV sind immer verschlüsselt.",
                        ) { update { it.copy(secureDns = !it.secureDns) } }
                    }
                    item(key = Sections.keyOf("tests")) {
                        SettingRow(
                            if (openGroup == "tests") "Prüfen & Testen  ▾" else "Prüfen & Testen  ›",
                            "",
                            "Gerät prüfen, Leitungs-Check, 4K-Test, Zugänge, DeepL, Übersetzer, Proxy, Speedtest, IP-Adresse und Testbilder.",
                        ) { sections.toggle("tests") }
                    }
                    section(sections, "tests") {
                        item {
                            // Alles Wichtige auf diesem Gerät in einer Minute gemessen.
                            var running by remember { mutableStateOf(false) }
                            var result by remember { mutableStateOf<String?>(null) }
                            SettingRow(
                                "Gerät prüfen",
                                if (running) "misst …" else if (result == null) "Jetzt prüfen" else "",
                                result ?: "Misst in etwa einer Minute Ruckeln der Menüs, Speicher, Übersetzung pro Zeile, Leitung, Proxy, " +
                                    "DeepL und OpenSubtitles – als kurzer Text zum Abfotografieren.",
                            ) {
                                if (running) return@SettingRow
                                running = true
                                result = "Messe …"
                                scope.launch {
                                    result = runCatching {
                                        de.ayutv.data.DeviceCheck.run(context, container) { line -> result = (result?.takeIf { it != "Messe …" }?.plus("\n") ?: "") + line }
                                    }.getOrElse { "Prüfung abgebrochen: ${it.message}" }
                                    running = false
                                }
                            }
                        }
                        item {
                            // Leitungs-Check: zuletzt geschauter Sender (sonst ein Favorit) einige Sekunden laden und messen.
                            var running by remember { mutableStateOf(false) }
                            var result by remember { mutableStateOf<de.ayutv.data.repo.LineCheck.Result?>(null) }
                            var variants by remember { mutableStateOf<String?>(null) }
                            var hlsBetter by remember { mutableStateOf(false) }
                            SettingRow(
                                "Leitungs-Check",
                                if (running) "misst …" else "Jetzt messen",
                                result?.let { r -> r.summary + (variants?.let { "\n$it" } ?: "") + "\nEmpfehlung: Puffer „${r.recommendation.label}“" }
                                    ?: "Lädt den zuletzt geschauten Sender (ohne Bild) und misst Antwortzeit, Aussetzer und Datenrate, dann alle Fassungen desselben Senders (auch als HLS) und kurz einen Film für die Höchstgeschwindigkeit vom Anbieter. Dauert bis zu einer Minute.",
                            ) {
                                if (running) return@SettingRow
                                running = true
                                scope.launch {
                                    val channel = container.db.history().recentLiveKeys(1).firstOrNull()?.let { container.db.channels().byKey(it) }
                                        ?: container.db.favorites().keys().firstOrNull()?.let { container.db.channels().byKey(it) }
                                        ?: container.db.channels().all().firstOrNull()
                                    val check = de.ayutv.data.repo.LineCheck(ProviderTls.aside(container.http))
                                    variants = null
                                    val live = channel?.let { check.run(it, it.userAgent ?: settings.userAgent) }
                                    result = live
                                    // Maximum suchen: alle Fassungen desselben Senders (auch anderer Playlists) und bei Xtream beide
                                    // Formate je 5 s messen. Die beste wird ab jetzt bei doppelten Sendern bevorzugt.
                                    hlsBetter = false
                                    if (channel != null && live != null && live.failed == null) {
                                        val outcome = de.ayutv.data.repo.VariantCompare(container.db, check)
                                            .run(channel, settings.userAgent, settings.liveFormat, current = live.kbps.takeIf { de.ayutv.data.repo.VariantCompare.hlsForm(channel.url) == null || settings.liveFormat == LiveFormat.TS })
                                        hlsBetter = outcome.hlsWins && settings.liveFormat == LiveFormat.TS
                                        variants = (outcome.text() + (outcome.better?.let { b ->
                                            "\nSchärfer: „${b.label}“ mit ${"%.1f".format(b.kbps / 1000.0)} Mbit/s" +
                                                if (b.hls && settings.liveFormat == LiveFormat.TS) " – dafür unter Wiedergabe → Technik das Live-Format auf HLS stellen (oder unten übernehmen)." else " – wird ab jetzt bevorzugt."
                                        } ?: if (outcome.candidates.size > 1) "\nDie geschaute Fassung ist schon die beste." else "")).ifBlank { null }
                                    }
                                    // Dazu die echte Geschwindigkeit vom Anbieter: ein Film wird nicht in Echtzeit, sondern so schnell wie möglich geliefert.
                                    val movie = runCatching { container.db.vod().search("", 1).firstOrNull() }.getOrNull()
                                    val provider = movie?.let { check.provider(it.url, settings.userAgent) }
                                    // Videos laufen trotz Proxy direkt: beide Wege vergleichen. Sonst nie direkt laden, der Anbieter sähe die eigene Adresse.
                                    val direct = if (provider != null && de.ayutv.data.net.AppProxy.current.active && !settings.proxyStreams) {
                                        check.provider(movie.url, settings.userAgent, direct = true)
                                    } else null
                                    val uhd = channel?.let { de.ayutv.data.parse.ChannelQuality.height(it.key, it.name) >= 2_000 } == true
                                    if (live != null) result = live.copy(providerKbps = provider, directKbps = direct, uhd = uhd)
                                    running = false
                                }
                            }
                            if (hlsBetter) {
                                SettingRow("Live-Format auf HLS stellen", "Übernehmen", "Dein Anbieter schickt über HLS eine höhere Datenrate (schärferes Bild) als über MPEG-TS. Dafür gehen Pause und Zurückspulen im Live-Bild nicht.") {
                                    update { it.copy(liveFormat = LiveFormat.HLS) }
                                    hlsBetter = false
                                }
                            }
                            result?.takeIf { it.recommendation != settings.bufferProfile }?.let { r ->
                                SettingRow("Empfehlung übernehmen", r.recommendation.label, "Stellt den Puffer auf „${r.recommendation.label}“.") {
                                    update { it.copy(bufferProfile = r.recommendation) }
                                }
                            }
                        }
                        item {
                            // 4K-Test: mitgelieferter UHD-Clip (HEVC 10 Bit, HDR10, 50 Bilder/s) im normalen Player.
                            val last = remember { de.ayutv.player.UhdSelfTest.lastResult(context) }
                            SettingRow(
                                "4K-Test",
                                "",
                                last ?: "Spielt 8 s 4K (HEVC 10 Bit, HDR10, 50 Bilder/s) und zeigt, ob es auf diesem Gerät flüssig läuft",
                            ) { de.ayutv.player.UhdSelfTest.start(context) }
                        }
                        item {
                            SettingRow(
                                "Zugänge prüfen",
                                "",
                                // Auf dem Handy fehlt die Einrichtungs-Karte, in der das Ergebnis sonst steht: hier zeigen.
                                if (touch && keyReport != null) keyReport.orEmpty() else "Testet den OpenSubtitles-Zugang sofort.",
                            ) {
                                keyReport = "Prüfe …"
                                scope.launch {
                                    keyReport = KeyCheck.run(container.http, container.settings.current())
                                        .joinToString("\n") { (if (it.ok) "✓ " else "✗ ") + it.text }
                                }
                            }
                        }
                        if (settings.translationProvider == de.ayutv.data.TranslationProvider.DEEPL) item {
                            var result by remember { mutableStateOf<String?>(null) }
                            SettingRow(
                                "DeepL prüfen",
                                if (result == null) "Jetzt prüfen" else "",
                                result ?: "Prüft den Schlüssel und zeigt, wie viel vom Monatskontingent schon verbraucht ist.",
                            ) {
                                result = "prüft …"
                                scope.launch {
                                    result = runCatching {
                                        val usage = de.ayutv.data.translate.DeepLTranslator(container.http, settings.deeplKey, null).usage()
                                        val format = java.text.NumberFormat.getIntegerInstance(java.util.Locale.GERMANY)
                                        val head = if (usage.limit > 0 && usage.used >= usage.limit) "✗ Kontingent für diesen Monat aufgebraucht – bis dahin übersetzt das Gerät"
                                        else "✓ Schlüssel gültig"
                                        // Dazu, wohin es ging (Filme/Serien oder Sender): Nachts wird nicht mehr über DeepL übersetzt.
                                        "$head · ${format.format(usage.used)} von ${format.format(usage.limit)} Zeichen in diesem Monat verbraucht · " +
                                            de.ayutv.data.translate.DeepLUsage.sent()
                                    }.getOrElse { "✗ ${it.message}" }
                                }
                            }
                        }
                        item {
                            var testResult by remember { mutableStateOf("Prüft Texterkennung und Übersetzung auf diesem Gerät") }
                            SettingRow(
                                "Übersetzer testen",
                                "",
                                testResult,
                            ) {
                                testResult = "Läuft … (beim ersten Mal werden die Modelle geladen)"
                                scope.launch {
                                    testResult = de.ayutv.data.translate.TranslatorSelfTest.run(settings.subtitleLanguage)
                                    de.ayutv.data.Diagnostics.saveSelfTest(context, testResult)
                                    // Übersetzer-Prozess wieder beenden: Speicher frei für die Wiedergabe.
                                    Translators.remote.release()
                                }
                            }
                        }
                        item {
                            var running by remember { mutableStateOf(false) }
                            var result by remember { mutableStateOf<de.ayutv.data.net.ProxyCheck.Result?>(null) }
                            SettingRow(
                                "Proxy testen",
                                when {
                                    running -> "prüft …"
                                    result?.ok == true -> "✓"
                                    result != null -> "✗"
                                    else -> "Jetzt prüfen"
                                },
                                result?.summary() ?: ("Zeigt, mit welcher IP und aus welchem Land der Stick ${if (de.ayutv.data.net.AppProxy.hidesAddress) "" else "direkt und "}über ${settings.proxyConfig.label} " +
                                    "zu sehen ist." + if (settings.proxyRoute == de.ayutv.data.net.ProxyRoute.CHAIN) {
                                        " Bei Proxy 1 + Proxy 2: über Proxy 1 allein und über die ganze Kette (Proxy 2 allein nie – er soll deine IP nicht sehen)."
                                    } else "") + (if (settings.proxyConfig.hops.any { it.type != de.ayutv.data.net.ProxyType.HTTPS }) " Sucht dabei auch, ob deine Proxys HTTPS können." else ""),
                            ) {
                                if (running) return@SettingRow
                                running = true
                                scope.launch {
                                    result = de.ayutv.data.net.ProxyCheck.run(container.http, settings.proxyConfig, askSecure = true)
                                    running = false
                                }
                            }
                            result?.takeIf { it.canSecure && !running }?.let { found ->
                                fun secured(s: AppSettings) = s.copy(
                                    proxyType = if (found.securePort(1) != null) de.ayutv.data.net.ProxyType.HTTPS else s.proxyType, proxyPort = found.securePort(1) ?: s.proxyPort,
                                    proxy2Type = if (found.securePort(2) != null) de.ayutv.data.net.ProxyType.HTTPS else s.proxy2Type, proxy2Port = found.securePort(2) ?: s.proxy2Port,
                                )
                                SettingRow("Proxys auf HTTPS umstellen", "Jetzt umstellen", de.ayutv.data.net.ProxyCheck.SECURE_TEXT) {
                                    running = true
                                    update(::secured)
                                    scope.launch {
                                        // Gleich noch einmal, jetzt auf dem neuen Weg.
                                        result = de.ayutv.data.net.ProxyCheck.run(container.http, secured(settings).proxyConfig, askSecure = true)
                                        running = false
                                    }
                                }
                            }
                        }
                        if (settings.proxyConfig.complete) item {
                            // Speedtest: direkt, Proxy 1 (bzw. Proxy 2) und bei der Kette Proxy 1 → Proxy 2 (neutraler Messserver, eine Verbindung).
                            var phase by remember { mutableStateOf<String?>(null) }
                            var result by remember { mutableStateOf(de.ayutv.data.net.ProxySpeedTest.last) }
                            val ways = (if (de.ayutv.data.net.AppProxy.hidesAddress) emptyList() else listOf("direkt")) + de.ayutv.data.net.ProxyCheck.plan(settings.proxyConfig).map { "über ${it.first}" }
                            SettingRow(
                                "Proxy-Speedtest",
                                phase?.let { "misst $it" } ?: "Jetzt messen",
                                result?.summary()
                                    ?: ("Misst Ping und Geschwindigkeit nacheinander ${ways.joinToString(", ")}, je etwa 10 Sekunden über eine " +
                                        "Verbindung wie bei einem Videostream – so ist zu sehen, welcher Proxy bremst. Die schwächste Sekunde zeigt, " +
                                        "ob 4K oder Full HD ohne Hänger durchkommt. Verbraucht bis zu ${ways.size * 150} MB, vorher die Wiedergabe beenden."),
                            ) {
                                if (phase != null) return@SettingRow
                                phase = "…"
                                scope.launch {
                                    result = de.ayutv.data.net.ProxySpeedTest.run(container.http, settings.proxyConfig) { phase = it }
                                    phase = null
                                }
                            }
                        }
                        item {
                            // „Wie ist meine IP?“: direkt und, wenn eingeschaltet, über den Proxy.
                            var running by remember { mutableStateOf(false) }
                            var result by remember { mutableStateOf<String?>(null) }
                            SettingRow(
                                "Meine IP-Adresse",
                                if (running) "prüft …" else if (result == null) "Jetzt prüfen" else "",
                                result ?: ("Zeigt, mit welcher IP und aus welchem Land der Fire TV im Internet zu sehen ist." + if (de.ayutv.data.net.AppProxy.hidesAddress) " Alles läuft über den Proxy, deshalb fragt auch dieser Test nie direkt." else ""),
                            ) {
                                if (running) return@SettingRow
                                running = true
                                scope.launch {
                                    val check = de.ayutv.data.net.ProxyCheck.run(container.http, settings.proxyConfig)
                                    result = if (settings.proxyConfig.active) check.summary()
                                    else "Direkt: " + (check.direct?.label ?: "nicht ermittelt") + "\nProxy: aus"
                                    running = false
                                }
                            }
                        }
                        item {
                            SettingRow(
                                "Testbild: Ton-Bild-Abgleich",
                                "",
                                "Piepton und weißer Blitz im Sekundentakt – so lange „Ton später“ oder „früher“ drücken, bis beide " +
                                    "genau zusammenfallen. Genauer als nach Gefühl beim Film.",
                            ) { avTest = true }
                        }
                        // Handy mit HDR-Display: wie der eigene Software-Decoder (4K) HDR10 ausgibt – per Testbild gewählt.
                        if (hdrPhone) item {
                            SettingRow(
                                "Echtes HDR (Testbild)",
                                de.ayutv.player.dna.engine.HdrVariant.entries.firstOrNull { it.name == settings.hdrVariant }?.label ?: "Aus",
                                "4K HDR im eigenen Software-Decoder (wenn der des Handys scheitert) und Dolby Vision, das die App umrechnet, " +
                                    "erscheinen sonst als normales Bild. Im Testbild zeigt sich, welche HDR-Ausgabe dieses Handy richtig darstellt – die wählen.",
                            ) { hdrTest = true }
                        }
                    }
                    item {
                        var usage by remember { mutableStateOf<String?>(null) }
                        LaunchedEffect(Unit) {
                            usage = withContext(Dispatchers.IO) {
                                "Frei: " + de.ayutv.data.StorageCleaner.format(de.ayutv.data.StorageCleaner.freeBytes(context)) +
                                    de.ayutv.data.StorageCleaner.usage(context).joinToString("") { "\n${it.label}: ${de.ayutv.data.StorageCleaner.format(it.bytes)}" }
                            }
                        }
                        var cleaned by remember { mutableStateOf<String?>(null) }
                        SettingRow(
                            "Speicher",
                            "Aufräumen",
                            (usage ?: "wird ermittelt …") + "\nAufräumen: leert den Bilder-Zwischenspeicher (Logos laden neu), löscht installierte Updates, " +
                                "verdichtet die Datenbank und entfernt Übersetzungsmodelle, die 7 Tage nicht benutzt wurden. Nachts räumt die App " +
                                "von selbst auf (Modelle nach 30, Untertitel nach 60 Tagen)." + (cleaned?.let { "\nZuletzt: $it" } ?: ""),
                        ) {
                            scope.launch {
                                cleaned = "räumt auf …"
                                cleaned = withContext(Dispatchers.IO) { de.ayutv.data.StorageCleaner.clean(context, manual = true, database = container.db) }
                                usage = withContext(Dispatchers.IO) {
                                    "Frei: " + de.ayutv.data.StorageCleaner.format(de.ayutv.data.StorageCleaner.freeBytes(context)) +
                                        de.ayutv.data.StorageCleaner.usage(context).joinToString("") { "\n${it.label}: ${de.ayutv.data.StorageCleaner.format(it.bytes)}" }
                                }
                            }
                        }
                    }
                    item {
                        val update by container.updates.state.collectAsStateWithLifecycle()
                        val context = LocalContext.current
                        SettingRow(
                            "App-Version ${BuildConfig.VERSION_NAME}",
                            de.ayutv.ui.components.updateText(update) ?: when (update) {
                                de.ayutv.data.update.Updater.State.Checking -> "Suche …"
                                de.ayutv.data.update.Updater.State.UpToDate -> "Aktuell"
                                else -> "Nach Updates suchen"
                            },
                            "Neue Versionen kommen direkt von GitHub und werden über die alte installiert (Einstellungen und Playlists bleiben). " +
                                "Beim ersten Mal fragt Android, ob DnA-TV Apps installieren darf.",
                        ) {
                            scope.launch {
                                val release = when (val s = update) {
                                    is de.ayutv.data.update.Updater.State.Available -> s.release
                                    is de.ayutv.data.update.Updater.State.Ready -> s.release
                                    else -> container.updates.check(force = true)
                                }
                                if (release != null) container.updates.downloadAndInstall(release) { context.startActivity(it) }
                            }
                        }
                        if (update is de.ayutv.data.update.Updater.State.Failed && container.updates.viaProxy) SettingRow(
                            "Update ohne Proxy laden",
                            "",
                            "Lässt der Proxy GitHub nicht durch, geht es auch direkt. Nur GitHub sieht dabei deine eigene Adresse, dein Anbieter nicht.",
                        ) {
                            scope.launch {
                                container.updates.check(force = true, direct = true)?.let { release ->
                                    container.updates.downloadAndInstall(release, direct = true) { context.startActivity(it) }
                                }
                            }
                        }
                    }
                    item {
                        var showReport by remember { mutableStateOf(false) }
                        SettingRow(
                            "Fehlerbericht",
                            "",
                            if (touch) "Gerät, Übersetzer, letzte Wiedergabe und Protokoll als Text teilen (ohne Passwörter)."
                            else "Kurzbericht (TV-Guide-Lücken, Ruckler, Neuverbindungen, WLAN, Proxy) oder vollen Bericht (ohne Passwörter) aufs Handy holen.",
                        ) {
                            if (touch) scope.launch {
                                val text = de.ayutv.data.Diagnostics.build(context, container)
                                val send = android.content.Intent(android.content.Intent.ACTION_SEND).setType("text/plain")
                                    .putExtra(android.content.Intent.EXTRA_SUBJECT, "DnA-TV Fehlerbericht")
                                    .putExtra(android.content.Intent.EXTRA_TEXT, text)
                                runCatching { context.startActivity(android.content.Intent.createChooser(send, "Fehlerbericht senden")) }
                            } else showReport = !showReport
                        }
                        if (showReport && !touch) {
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 8.dp)) {
                                val url = phone.url?.let { "$it/report" }
                                if (url != null) {
                                    QrCode(url, size = 150.dp)
                                    Spacer(Modifier.width(16.dp))
                                }
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        if (url != null) "Code mit dem Handy scannen (gleiches WLAN): Dort steht der Kurzbericht (fehlende TV-Guide-Sender, Ruckler, " +
                                            "Neuverbindungen, WLAN, Proxy der letzten 48 h) mit Taste zum Kopieren, und der volle Bericht als Datei."
                                        else phone.error ?: "Kein Heimnetz gefunden.",
                                        fontSize = 14.sp,
                                    )
                                    url?.let { Text(it, color = AyuColors.Accent, fontSize = 16.sp, modifier = Modifier.padding(top = 6.dp)) }
                                }
                            }
                        }
                    }
                    if (touch) {
                        item {
                            SettingRow(
                                "Fernseher fernbedienen",
                                "",
                                "Das Handy als Fernbedienung für DnA-TV auf dem Fernseher (gleiches WLAN); gleicht auch Favoriten und „Weiter schauen“ ab.",
                            ) { showRemote = true }
                        }
                    } else {
                        item {
                            val remote = container.remote
                            var pin by remember { mutableStateOf(remote.pin) }
                            val address = remote.address
                            SettingRow(
                                "Handy als Fernbedienung",
                                onOff(settings.phoneRemote),
                                if (settings.phoneRemote && address != null) {
                                    "In der DnA-TV-App auf dem Handy: Einstellungen → Fernseher fernbedienen. Adresse $address, PIN $pin. " +
                                        "Oder den Code scannen (Fernbedienung im Browser). Auch wenn DnA-TV nicht geöffnet ist: 📺 im Handy-Player " +
                                        "startet Sender oder Film hier. OK schaltet aus."
                                } else "Steuert DnA-TV vom Handy aus (gleiches WLAN, nur mit PIN) und gleicht Favoriten, Verlauf und eigene Gruppen ab.",
                            ) {
                                val on = !settings.phoneRemote
                                update { it.copy(phoneRemote = on) }
                                if (on) {
                                    remote.start()
                                    de.ayutv.data.remote.RemoteService.start(context)
                                } else {
                                    de.ayutv.data.remote.RemoteService.stop(context)
                                    remote.stop()
                                }
                            }
                            if (settings.phoneRemote && address != null) {
                                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 8.dp)) {
                                    de.ayutv.ui.components.QrCode("$address/#$pin", size = 150.dp)
                                    Spacer(Modifier.width(16.dp))
                                    SettingRow("Neue PIN", pin, (if (remote.pairedDevices.isEmpty()) "" else "Gekoppelt: ${remote.pairedDevices.joinToString()}. ") +
                                        "Mit einer neuen PIN müssen sich alle Geräte neu koppeln.", Modifier.weight(1f)) {
                                        pin = remote.newPin()
                                    }
                                }
                            }
                        }
                    }
                    if (touch) {
                        item {
                            de.ayutv.ui.components.TvTextField(
                                backupPassword,
                                { backupPassword = it },
                                "Passwort für die Sicherung (mindestens ${Backup.MIN_PASSWORD} Zeichen)",
                                modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                                password = true,
                            )
                        }
                        item {
                            SettingRow(
                                "Sicherung speichern",
                                backupInfo.orEmpty(),
                                "Playlists, Favoriten, ausgeblendete Gruppen, Vereine und Einstellungen in eine Datei, z. B. für ein neues Handy " +
                                    "oder den Fire TV. Mit allen Zugangsdaten, darum nur mit Passwort verschlüsselt. Ohne Kindersicherung.",
                            ) {
                                if (backupPassword.length < Backup.MIN_PASSWORD) {
                                    backupInfo = "Bitte zuerst oben ein Passwort mit mindestens ${Backup.MIN_PASSWORD} Zeichen eingeben."
                                    return@SettingRow
                                }
                                val day = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.GERMANY).format(java.util.Date())
                                runCatching { saveBackup.launch("dna-tv-sicherung-$day.json") }
                            }
                        }
                        item {
                            SettingRow("Sicherung einspielen", "", "Übernimmt eine gespeicherte Sicherung; nichts wird doppelt angelegt.") {
                                runCatching { loadBackup.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) }
                            }
                        }
                    }
                    item {
                        SettingRow(
                            "Spuren löschen beim Schließen",
                            onOff(settings.wipeOnClose),
                            "An: Sobald DnA-TV nicht mehr zu sehen ist, werden Protokolle, letzte Suchen und Reste gelöscht, und auf der Startseite des Fire TV " +
                                "steht nichts davon. Einen Kurzbericht also vorher holen. Playlists, Favoriten, Aufnahmen und „Weiter schauen“ bleiben, verschlüsselt.",
                        ) {
                            update { it.copy(wipeOnClose = !it.wipeOnClose) }
                            container.scope.launch {
                                delay(300)
                                de.ayutv.data.FireTvHome.update(context.applicationContext, container)
                            }
                        }
                    }
                    item {
                        SettingRow("Verlauf löschen", "", "Entfernt „Zuletzt gesehen“, „Weiter schauen“ und die Empfehlungen.") {
                            scope.launch { container.content.clearHistory() }
                        }
                    }
                    item {
                        SettingRow("Suchverlauf löschen", "", "Entfernt die „Letzten Suchen“ in der Suche.") {
                            scope.launch { container.settings.clearSearchHistory() }
                        }
                    }
                    item {
                        Text(
                            "DnA-TV ${BuildConfig.VERSION_NAME} · Übersetzung: OPUS-MT (Universität Helsinki, CC BY 4.0) · " +
                                "Untertitel: OpenSubtitles.com · Spracherkennung: Silero VAD (MIT) · Wiedergabe: AndroidX Media3, FFmpeg",
                            color = AyuColors.TextSecondary,
                            fontSize = 13.sp,
                            modifier = Modifier.padding(top = 20.dp),
                        )
                    }
                }
            }
        } }
    }

    BackHandler(enabled = confirmDelete != null) { confirmDelete = null }
}

private fun onOff(value: Boolean) = if (value) "An" else "Aus"

private fun BufferProfile.next(): BufferProfile = BufferProfile.entries[(ordinal + 1) % BufferProfile.entries.size]
private fun TranslationProvider.next(): TranslationProvider = TranslationProvider.entries[(ordinal + 1) % TranslationProvider.entries.size]

@Composable
private fun LanguageList(selected: String, onSelect: (String) -> Unit) {
    val focus = remember { FocusRequester() }
    // Gleich bei der gewählten Sprache beginnen: Weiter unten in der Liste ist ihre Zeile sonst noch gar nicht da.
    val start = Languages.all.indexOfFirst { it.code == selected }
    LazyColumn(
        state = rememberLazyListState((start - 3).coerceAtLeast(0)),
        modifier = Modifier.fillMaxSize().keepVerticalFocus(),
        contentPadding = PaddingValues(horizontal = 48.dp, vertical = 32.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        item { Text("Bevorzugte Untertitelsprache", style = MaterialTheme.typography.headlineMedium, modifier = Modifier.padding(bottom = 12.dp)) }
        items(Languages.all, key = { it.code }) { language ->
            SettingRow(
                language.label,
                if (language.code == selected) "✓" else "",
                if (Translators.onDevice.supports(language.code)) "" else "nur Untertitel aus dem Internet, keine Übersetzung",
                modifier = if (language.code == selected) Modifier.focusRequester(focus) else Modifier,
            ) { onSelect(language.code) }
        }
    }
    LaunchedEffect(Unit) {
        repeat(20) {
            if (focus.focusNow()) return@LaunchedEffect
            delay(16)
        }
    }
}
private fun SubtitleSize.next(): SubtitleSize = SubtitleSize.entries[(ordinal + 1) % SubtitleSize.entries.size]

/** VPN-Tunnel an/aus: fragt beim ersten Mal die Erlaubnis des Systems ab. Die Datei kommt vom Handy oder (am Handy) aus einem Ordner. */
@Composable
private fun TunnelRow(settings: de.ayutv.data.AppSettings, touch: Boolean, update: ((de.ayutv.data.AppSettings) -> de.ayutv.data.AppSettings) -> Unit) {
    val tunnel = de.ayutv.data.net.SecureTunnel
    val state by tunnel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var note by remember { mutableStateOf<String?>(null) }
    val allow = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (tunnel.permission(context) == null) {
            note = null
            update { it.copy(tunnelOn = true) }
            tunnel.retry()
        } else note = "Ohne diese Erlaubnis kann DnA-TV den Tunnel nicht aufbauen."
    }
    fun turnOn() {
        val ask = tunnel.permission(context)
        if (ask == null) { update { it.copy(tunnelOn = true) }; tunnel.retry() }
        else runCatching { allow.launch(ask) }.onFailure { note = "Dieses Gerät erlaubt Apps keinen VPN-Tunnel." }
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching { context.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) } }.getOrNull()
            }
            note = if (text == null) "Datei nicht lesbar" else de.ayutv.data.net.TunnelConfig.problem(text)
            if (note != null) return@launch
            update { it.copy(tunnelConfig = text!!) }
            // Ein anderes VPN läuft: nur speichern, der Tunnel würde es abschalten.
            if (!de.ayutv.data.net.DeviceVpn.foreign) turnOn()
        }
    }
    val ready = settings.tunnelConfig.isNotBlank()
    val vpn by de.ayutv.data.net.DeviceVpn.active.collectAsStateWithLifecycle()
    // Android lässt nur ein VPN zu: Der eigene Tunnel würde das laufende abschalten.
    val other = vpn && !settings.tunnelOn && state == de.ayutv.data.net.SecureTunnel.State.OFF
    Column {
        SettingRow(
            "VPN-Tunnel (WireGuard)",
            if (settings.tunnelOn && ready) state.label else if (other) "Nicht nötig" else if (ready) "Aus" else "Nicht eingerichtet",
            note ?: when {
                other -> "Dein VPN läuft schon und verschlüsselt auch DnA-TV. Es kann nur eines geben: Dieser Tunnel ist für Geräte ohne eigene VPN-App."
                !tunnel.supported -> "Braucht Android 8 oder neuer."
                settings.tunnelOn && ready && state == de.ayutv.data.net.SecureTunnel.State.PERMISSION -> "OK drücken und die Verbindungsanfrage erlauben. Bis dahin ist die Verbindung gesperrt."
                settings.tunnelOn && ready -> tunnel.describe() + ". Dein Internetanbieter sieht nur noch den VPN-Server, der Proxy statt deiner Adresse die des VPN-Servers. " +
                    "Fällt der Tunnel aus, spielt die App nicht heimlich ohne ihn weiter. Andere Apps und das Heimnetz laufen nicht hindurch."
                ready -> "Datei ist gespeichert. OK schaltet ein: Danach läuft alles von DnA-TV verschlüsselt durch das VPN, auch der Weg zum Proxy."
                else -> "Du brauchst ein VPN, das WireGuard anbietet. Die Datei (.conf) aus deinem Konto dort " +
                    (if (touch) "hier auswählen." else "am Handy eintragen: Einstellungen → Playlists zeigt Adresse und PIN der Einrichtungsseite.")
            },
        ) {
            when {
                !tunnel.supported || other -> Unit
                !ready -> if (touch) pick.launch(arrayOf("*/*")) else note = null
                settings.tunnelOn && state != de.ayutv.data.net.SecureTunnel.State.PERMISSION -> update { it.copy(tunnelOn = false) }
                else -> turnOn()
            }
        }
        if (ready) SettingRow(
            if (touch) "Andere Datei wählen" else "VPN-Datei löschen",
            "",
            if (touch) "Ersetzt die gespeicherte WireGuard-Datei." else "Entfernt die WireGuard-Datei von diesem Gerät und schaltet den Tunnel aus.",
        ) { if (touch) pick.launch(arrayOf("*/*")) else update { it.copy(tunnelOn = false, tunnelConfig = "") } }
    }
}

/** Nächster Wert einer Auswahl (Einstellungen per OK durchschalten). */
private inline fun <reified T : Enum<T>> T.cycle(): T = enumValues<T>().let { it[(ordinal + 1) % it.size] }

/** Speichert bei jeder Eingabe: Auf Fire TV schließt man die Tastatur oft mit "Zurück" statt "Fertig". */
@Composable
private fun CredentialField(
    current: String,
    label: String,
    modifier: Modifier = Modifier.fillMaxWidth(0.8f),
    password: Boolean = false,
    keyboardType: KeyboardType = KeyboardType.Text,
    onSave: (String) -> Unit,
) {
    // Bis zur ersten Eingabe den gespeicherten Wert zeigen, danach nur noch die eigene Eingabe.
    var edited by remember { mutableStateOf<String?>(null) }
    val value = edited ?: current
    TvTextField(
        value = value,
        onValueChange = {
            edited = it
            onSave(it)
        },
        label = label,
        password = password,
        keyboardType = keyboardType,
        imeAction = ImeAction.Done,
        modifier = modifier.padding(vertical = 6.dp),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PlaylistRow(
    playlist: PlaylistEntity,
    confirmingDelete: Boolean,
    onToggle: () -> Unit,
    onGroups: () -> Unit,
    onMapGuide: () -> Unit,
    onRename: (String) -> Unit,
    onRefresh: () -> Unit,
    onDelete: () -> Unit,
) {
    // Umbenennen direkt in der Zeile: Feld mit dem jetzigen Namen, OK/Fertig speichert.
    var renaming by remember { mutableStateOf(false) }
    var newName by remember(playlist.name) { mutableStateOf(playlist.name) }
    val nameField = remember { FocusRequester() }
    val renameButton = remember { FocusRequester() }
    var opened by remember { mutableStateOf(false) }
    LaunchedEffect(renaming) {
        if (renaming) opened = true
        if (!opened) return@LaunchedEffect
        // Danach zurück auf „Umbenennen“: Das Feld samt „Speichern“, auf dem die Auswahl stand, ist dann weg.
        val target = if (renaming) nameField else renameButton
        repeat(10) {
            if (target.focusNow()) return@LaunchedEffect
            delay(30)
        }
    }
    BackHandler(enabled = renaming) { renaming = false }
    var more by remember(playlist.id) { mutableStateOf(false) }
    fun saveName() {
        val trimmed = newName.trim()
        if (trimmed.isNotEmpty() && trimmed != playlist.name) onRename(trimmed)
        renaming = false
    }
    // Wie viele Sender ein Programm haben, woher es kommt und welche keins haben.
    val container = LocalContainer.current
    val guide by produceState<PlaylistRepository.EpgStatus?>(null, playlist.id, playlist.lastEpgSync) {
        value = withContext(Dispatchers.IO) { container.playlists.epgStatus(playlist.id) }
    }
    val missingGuide = guide?.missing?.isNotEmpty() == true
    // Zwei Zeilen: oben Schalter und Name, darunter die Knöpfe. Nebeneinander war die Seite schmaler als alle Knöpfe
    // zusammen; der Name bekam dann keine Breite, die Zeile wurde riesig hoch und die Liste sah leer aus.
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // Schalter vorne: Welche Playlists aktiv sind, entscheidet der Nutzer selbst.
            ActiveToggle(playlist.enabled, onToggle)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    playlist.name,
                    style = MaterialTheme.typography.titleMedium,
                    color = if (playlist.enabled) Color.Unspecified else AyuColors.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val type = if (playlist.type == PlaylistType.XTREAM) "Xtream Codes" else "M3U"
                val synced = if (playlist.lastSync > 0) {
                    "aktualisiert " + DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(playlist.lastSync))
                } else {
                    "noch nicht geladen"
                }
                val state = if (playlist.enabled) "" else " · ausgeschaltet, erscheint nirgends"
                Text("$type · $synced$state", color = AyuColors.TextSecondary, fontSize = 13.sp)
                guide?.let { g ->
                    val sources = g.sources.filter { it.second > 0 }.joinToString(", ") { "${it.first}: ${it.second}" }
                    Text(
                        "TV-Guide: ${g.withGuide} von ${g.total} Sendern" + (if (sources.isNotEmpty()) " ($sources)" else ""),
                        color = AyuColors.TextSecondary, fontSize = 13.sp,
                    )
                    if (g.missing.isNotEmpty()) {
                        Text(
                            "Ohne Programm: " + g.missing.take(12).joinToString(", ") + (if (g.total - g.withGuide > 12) " … (ganze Liste: „TV-Guide zuordnen“)" else ""),
                            color = AyuColors.TextSecondary, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        // Reicht die Breite nicht (schmale Seite, große Schrift), brechen die Knöpfe in eine weitere Zeile um.
        FlowRow(
            Modifier.fillMaxWidth().padding(start = 134.dp, top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Übersichtlich: Was man oft braucht, steht da; Umbenennen und Löschen erst unter „Mehr“.
            OutlinedButton(onClick = onGroups) { Text("Gruppen") }
            OutlinedButton(onClick = onRefresh) { Text("Aktualisieren") }
            if (missingGuide) OutlinedButton(onClick = onMapGuide) { Text("TV-Guide zuordnen") }
            val expanded = more || renaming || confirmingDelete
            if (expanded) {
                OutlinedButton(onClick = { newName = playlist.name; renaming = !renaming }, modifier = Modifier.focusRequester(renameButton)) {
                    Text(if (renaming) "Abbrechen" else "Umbenennen")
                }
                OutlinedButton(
                    onClick = onDelete,
                    colors = if (confirmingDelete) ButtonDefaults.colors(containerColor = AyuColors.Live) else ButtonDefaults.colors(),
                ) { Text(if (confirmingDelete) "Wirklich löschen?" else "Löschen", maxLines = 1) }
            }
            if (!renaming && !confirmingDelete) OutlinedButton(onClick = { more = !more }) { Text(if (more) "Weniger" else "Mehr …") }
        }
        if (renaming) {
            Row(Modifier.fillMaxWidth().padding(start = 134.dp, top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                de.ayutv.ui.components.TvTextField(
                    value = newName,
                    onValueChange = { newName = it.take(60) },
                    label = "Neuer Name der Playlist",
                    imeAction = androidx.compose.ui.text.input.ImeAction.Done,
                    onImeAction = { saveName() },
                    focusRequester = nameField,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(10.dp))
                Button(onClick = { saveName() }) { Text("Speichern") }
            }
        }
    }
}

/**
 * Wie verschlüsselt der Anbieter einer Playlist sendet. Was noch offen ist, prüft die Zeile gleich selbst, etwa nach einem Wechsel des Proxys.
 */
/** Wie die Sender jeder Playlist ankommen, für das Schutzschild. Hier wird nichts geprüft, nur nachgesehen, was schon bekannt ist. */
@Composable
private fun shieldWays(shown: Boolean, playlists: List<de.ayutv.data.db.PlaylistEntity>, settings: AppSettings, container: AppContainer): List<de.ayutv.data.net.Shield.Way> {
    val vpn by de.ayutv.data.net.DeviceVpn.active.collectAsStateWithLifecycle()
    var ways by remember { mutableStateOf(emptyList<de.ayutv.data.net.Shield.Way>()) }
    LaunchedEffect(shown, playlists, settings.proxyConfig, settings.encryption, vpn) {
        // Die Zeile „Verbindung zu …“ darunter prüft vielleicht gerade: Das Ergebnis steht dann auch hier.
        while (shown) {
            ways = withContext(Dispatchers.IO) {
                playlists.map { de.ayutv.data.net.Shield.way(it.name, it.url, container.db.channels().originsOf(it.id) + container.db.vod().originsOf(it.id)) }
            }
            delay(5_000)
        }
    }
    return ways
}

@Composable
private fun ProviderRow(id: Long, name: String, url: String, container: AppContainer) {
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf<ProviderTls.Status?>(null) }
    var checking by remember { mutableStateOf(false) }
    var search by remember { mutableStateOf(false) }
    suspend fun look(searching: Boolean = false, ask: (List<String>) -> ProviderTls.Status) = withContext(Dispatchers.IO) {
        checking = true
        search = searching
        try {
            status = ask(container.db.channels().originsOf(id) + container.db.vod().originsOf(id))
        } finally {
            checking = false
        }
    }
    /** Alles neu, und ein ganz verschlüsselter Weg für die Videos. */
    suspend fun recheck() {
        val samples = container.encryption.samples(id)
        // Wer die Seite verlässt, startet vielleicht gleich einen Sender: Die Suche belegte ihm sonst die eine Verbindung.
        val job = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
        look(searching = true) { ProviderTls.recheck(url, it, samples.urls, samples.agent) { job?.isActive == false } }
    }
    LaunchedEffect(url) {
        look { ProviderTls.status(url, it) }
        if (status?.state == ProviderTls.State.UNKNOWN || status?.state == ProviderTls.State.UNREACHABLE) look { ProviderTls.check(url, it) }
        // Hat die Suche nebenbei ([EncryptionSearch]) noch nichts ergeben, dann jetzt: Der Nutzer sieht ja nach. Nicht neben einer Aufnahme:
        // Mancher Anbieter erlaubt nur eine Verbindung.
        else if (ProviderTls.worthSearching(url) && !container.recordings.running) recheck()
    }
    val shown = status
    SettingRow(
        "Verbindung zu $name",
        if (checking) (if (search) "sucht einen verschlüsselten Weg …" else "prüft …") else shown?.label.orEmpty(),
        ProviderTls.explain(shown.takeIf { !checking }),
    ) { if (!checking) scope.launch { recheck() } }
    if (shown != null && !checking) StretchRow(id, name, url, shown, container)
}

/**
 * Das Stück vom Videoserver bis zum VPN-Server, solange dort etwas lesbar ist ([OpenStretch]). Gemessen wird gleich beim Hinsehen und immer, wenn der
 * Nutzer hierher zurückkommt: Dann hat er vielleicht gerade in der VPN-App einen anderen Standort gewählt.
 */
@Composable
private fun StretchRow(id: Long, name: String, url: String, status: ProviderTls.Status, container: AppContainer) {
    val scope = rememberCoroutineScope()
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    var row by remember(url) { mutableStateOf<Pair<String, String>?>(null) }
    var measuring by remember { mutableStateOf(false) }
    suspend fun look(again: Boolean) = withContext(Dispatchers.IO) {
        val streams = container.db.channels().originsOf(id) + container.db.vod().originsOf(id)
        fun show(problem: String? = null) {
            row = if (!OpenStretch.matters(url, streams)) null
            else (if (problem != null) "nicht gemessen" else OpenStretch.value(url)) to listOfNotNull(problem, OpenStretch.explain(url, streams)).joinToString(" ")
        }
        show()
        if (!(if (again) OpenStretch.matters(url, streams) else OpenStretch.due(url, streams))) return@withContext
        measuring = true
        try {
            show(OpenStretch.measure(container.http, url, streams, again))
        } finally {
            measuring = false
        }
    }
    LaunchedEffect(url, status) { lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) { look(again = false) } }
    row?.let { (value, text) ->
        SettingRow("Offenes Stück zu $name", if (measuring) "misst …" else value, text) { if (!measuring) scope.launch { look(again = true) } }
    }
}

/**
 * Nach jeder Änderung am Proxy ([edits] zählt sie) gleich prüfen, ob er so geht. Sonst fällt eine falsche Art oder ein Tippfehler erst beim
 * nächsten Sender auf. Geht er? Und der Satz dazu; null = nichts geändert.
 */
@Composable
private fun proxyVerdict(settings: AppSettings, container: AppContainer, edits: Int): Pair<Boolean, String>? {
    val config = settings.proxyConfig
    var verdict by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    LaunchedEffect(edits, config.active, config.hops) {
        verdict = null
        if (edits == 0 || !config.active) return@LaunchedEffect
        // Erst, wenn gerade niemand mehr tippt.
        delay(1_500)
        verdict = true to "${config.label} wird geprüft …"
        val way = de.ayutv.data.net.ProxyCheck.run(container.http, config, askDirect = false).main
        verdict = way?.let { w -> w.seen?.let { true to "✓ ${w.label} geht, zu sehen bist du damit aus: ${it.country}" } ?: (false to "✗ ${w.error}") }
    }
    return verdict
}

@Composable
private fun SettingRow(title: String, value: String, description: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    // Ausgewählt ist die Zeile rot hinterlegt: Wert dann weiß (rot auf rot war kaum zu lesen).
    var focused by remember { mutableStateOf(false) }
    Surface(
        onClick = onClick,
        modifier = modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused },
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(10.dp)),
        colors = ClickableSurfaceDefaults.colors(containerColor = AyuColors.Surface, focusedContainerColor = AyuColors.AccentSoft),
        border = AyuFocus.border,
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.01f),
    ) {
        Row(Modifier.padding(horizontal = 18.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, fontSize = 16.sp)
                if (description.isNotEmpty()) Text(description, color = AyuColors.TextSecondary, fontSize = 13.sp)
            }
            if (value.isNotEmpty()) {
                Spacer(Modifier.width(16.dp))
                Text(
                    value, Modifier.narrow(), color = if (focused) Color.White else AyuColors.Accent, fontSize = 15.sp,
                    fontWeight = if (focused) FontWeight.Bold else null, textAlign = androidx.compose.ui.text.style.TextAlign.End,
                )
            }
        }
    }
}

/**
 * Der Wert rechts bricht um, statt der Beschreibung den Platz zu nehmen („Listen ganz verschlüsselt, Videos bis zum VPN-Server“ ließ ihr nur
 * die halbe Zeile). Ein einzelnes langes Wort bleibt ganz.
 */
private fun Modifier.narrow(): Modifier = layout { measurable, constraints ->
    val most = maxOf((constraints.maxWidth * 0.36f).toInt(), measurable.minIntrinsicWidth(constraints.maxHeight)).coerceAtMost(constraints.maxWidth)
    val placeable = measurable.measure(constraints.copy(minWidth = 0, maxWidth = most))
    layout(placeable.width, placeable.height) { placeable.place(0, 0) }
}

@Composable
private fun UserAgentRow(current: String, onChange: (String) -> Unit) {
    // Ab der ersten Eingabe nur noch sie zeigen: Gespeichert wird im Hintergrund, der ältere Stand kam beim Tippen zurück,
    // verschluckte Buchstaben und füllte ein geleertes Feld sofort wieder mit der Vorgabe.
    var edited by remember { mutableStateOf<String?>(null) }
    Column(Modifier.padding(vertical = 6.dp)) {
        TvTextField(
            value = edited ?: current,
            // Bei jeder Änderung speichern: Wer die Tastatur mit „Zurück“ schließt, verliert sonst die Eingabe.
            onValueChange = {
                edited = it
                onChange(it.trim().ifEmpty { AppSettings.DEFAULT_USER_AGENT })
            },
            label = "User-Agent (manche Anbieter verlangen einen bestimmten)",
            imeAction = ImeAction.Done,
            modifier = Modifier.fillMaxWidth(0.8f),
        )
    }
}

/** Playlist anlegen: M3U-Link oder Xtream-Zugang. Xtream wird vor dem Speichern geprüft. */
@Composable
fun AddPlaylistScreen(onDone: () -> Unit, onCancel: (() -> Unit)?) {
    val container = LocalContainer.current
    val scope = de.ayutv.ui.components.rememberTaskScope()
    var type by remember { mutableStateOf(PlaylistType.XTREAM) }
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var epgUrl by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val firstField = remember { FocusRequester() }

    if (onCancel != null) BackHandler(onBack = onCancel)

    fun save() {
        error = null
        val trimmedUrl = url.trim()
        if (trimmedUrl.isEmpty()) {
            error = if (type == PlaylistType.XTREAM) "Bitte die Server-Adresse eingeben." else "Bitte den Playlist-Link eingeben."
            return
        }
        if (type == PlaylistType.XTREAM && (username.isBlank() || password.isBlank())) {
            error = "Bitte Benutzername und Passwort eingeben."
            return
        }
        busy = true
        scope.launch {
            if (type == PlaylistType.XTREAM) {
                val problem = container.playlists.verifyXtream(trimmedUrl, username.trim(), password.trim())
                if (problem != null) {
                    error = problem
                    busy = false
                    return@launch
                }
            }
            val playlist = PlaylistEntity(
                name = name.trim().ifEmpty { if (type == PlaylistType.XTREAM) "Xtream" else "Playlist" },
                type = type,
                url = if (type == PlaylistType.XTREAM) de.ayutv.data.repo.XtreamClient.normalizeServer(trimmedUrl) else trimmedUrl,
                epgUrl = epgUrl.trim().ifEmpty { null },
                username = username.trim().ifEmpty { null },
                password = password.trim().ifEmpty { null },
            )
            // Speichern und Laden im App-Scope: Sobald die erste Playlist in der Datenbank steht, verschwindet dieser
            // Bildschirm von selbst – sie wäre dann gespeichert, aber nie geladen worden.
            container.scope.async {
                val id = container.playlists.add(playlist)
                container.scope.launch { container.playlists.sync(id) }
            }.await()
            busy = false
            onDone()
        }
    }

    // Zugangsdaten lassen sich auch vom Handy einfügen (QR-Code rechts), statt sie zu tippen.
    // Auf dem Handy selbst nicht nötig: dort direkt eingeben.
    val phoneSetup = remember { PhoneSetupServer(container) }
    val phone by phoneSetup.state.collectAsStateWithLifecycle()
    val touch = isTouchDevice
    DisposableEffect(touch) {
        if (!touch) phoneSetup.start()
        onDispose { phoneSetup.stop() }
    }

    Row(
        Modifier.fillMaxSize().padding(horizontal = if (touch) 16.dp else 56.dp, vertical = if (touch) 16.dp else 36.dp),
        horizontalArrangement = Arrangement.spacedBy(28.dp),
    ) {
        Column(
            Modifier.weight(1.4f).fillMaxHeight()
                .background(AyuColors.Surface, RoundedCornerShape(16.dp))
                .verticalScroll(rememberScrollState())
                .padding(28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text("Playlist hinzufügen", style = MaterialTheme.typography.headlineMedium)
            Text("Zugang deines IPTV-Anbieters eintragen – DnA-TV ist ein reiner Player.", color = AyuColors.TextSecondary, fontSize = 14.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.padding(vertical = 6.dp)) {
                TypeCard(
                    "Xtream Codes",
                    "Server, Benutzername und Passwort. Filme, Serien und TV-Guide kommen automatisch.",
                    type == PlaylistType.XTREAM,
                    Modifier.weight(1f),
                ) { type = PlaylistType.XTREAM }
                TypeCard(
                    "M3U-Link",
                    "Eine Adresse (.m3u / .m3u8 / get.php). TV-Guide optional per XMLTV-Link.",
                    type == PlaylistType.M3U,
                    Modifier.weight(1f),
                ) { type = PlaylistType.M3U }
            }
            TvTextField(name, { name = it }, "Name (optional), z. B. „Mein Anbieter“", focusRequester = firstField)
            if (type == PlaylistType.XTREAM) {
                TvTextField(url, { url = it }, "Server, z. B. http://anbieter.tv:8080", keyboardType = KeyboardType.Uri)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TvTextField(username, { username = it }, "Benutzername", Modifier.weight(1f))
                    TvTextField(password, { password = it }, "Passwort", Modifier.weight(1f), password = true)
                }
            } else {
                TvTextField(url, { url = it }, "Playlist-Link (M3U/M3U8)", keyboardType = KeyboardType.Uri)
            }
            TvTextField(
                epgUrl,
                { epgUrl = it },
                if (type == PlaylistType.XTREAM) "EPG-Link (optional, der des Anbieters gilt immer zusätzlich)" else "EPG-Link XMLTV (optional, sonst automatisch aus der Playlist)",
                keyboardType = KeyboardType.Uri,
                imeAction = ImeAction.Done,
                onImeAction = { save() },
            )
            error?.let {
                Text(
                    "⚠ $it",
                    color = Color.White,
                    modifier = Modifier.fillMaxWidth().background(AyuColors.Live.copy(alpha = 0.35f), RoundedCornerShape(8.dp)).padding(12.dp),
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.padding(top = 6.dp)) {
                Button(onClick = { if (!busy) save() }) { Text(if (busy) "Wird geprüft …" else "Speichern und laden") }
                if (onCancel != null) OutlinedButton(onClick = onCancel) { Text("Abbrechen") }
            }
        }
        if (!touch) Column(
            Modifier.weight(1f).fillMaxHeight()
                .background(AyuColors.Surface.copy(alpha = 0.6f), RoundedCornerShape(16.dp))
                .padding(28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text("Bequemer per Handy", style = MaterialTheme.typography.titleLarge)
            Text(
                "QR-Code scannen (gleiches WLAN) und Adresse, Benutzername und Passwort einfach einfügen. " +
                    "Die Playlist erscheint danach sofort hier.",
                color = AyuColors.TextSecondary,
                fontSize = 14.sp,
            )
            phone.url?.let { url ->
                QrCode(url, size = 190.dp, modifier = Modifier.padding(top = 8.dp))
                Text(url, color = AyuColors.Accent, fontSize = 16.sp)
            }
            phone.error?.let { Text(it, color = AyuColors.Live, fontSize = 13.sp) }
            phone.lastSaved?.let { Text(it, fontSize = 13.sp) }
        }
    }

    LaunchedEffect(Unit) { firstField.focusNow() }
}

@Composable
private fun TypeCard(title: String, description: String, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(12.dp)),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (selected) AyuColors.AccentSoft.copy(alpha = 0.55f) else AyuColors.Background.copy(alpha = 0.6f),
            focusedContainerColor = AyuColors.AccentSoft,
        ),
        border = ClickableSurfaceDefaults.border(
            border = Border(BorderStroke(2.dp, if (selected) AyuColors.Accent else Color.Transparent), shape = RoundedCornerShape(12.dp)),
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.03f),
    ) {
        Column(Modifier.padding(16.dp)) {
            Text((if (selected) "● " else "○ ") + title, fontSize = 17.sp, color = Color.White)
            Text(description, fontSize = 13.sp, color = AyuColors.TextSecondary, modifier = Modifier.padding(top = 4.dp))
        }
    }
}

@Composable
private fun PhoneSetupCard(state: PhoneSetupServer.State, report: String?) {
    Row(
        Modifier.fillMaxWidth().background(AyuColors.Surface, RoundedCornerShape(12.dp)).padding(18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        state.url?.let { QrCode(it, size = 150.dp) }
        Spacer(Modifier.width(20.dp))
        Column(Modifier.weight(1f)) {
            Text("Einrichtung per Handy", style = MaterialTheme.typography.titleMedium)
            Text(
                "QR-Code mit dem Handy scannen (gleiches WLAN) und dort Playlist-Adressen oder den OpenSubtitles-Zugang " +
                    "bequem einfügen statt mit der Fernbedienung zu tippen.",
                color = AyuColors.TextSecondary,
                fontSize = 13.sp,
            )
            state.address?.let { Text("$it · PIN ${state.pin}", color = AyuColors.Accent, fontSize = 18.sp, modifier = Modifier.padding(top = 8.dp)) }
            state.error?.let { Text(it, color = AyuColors.Live, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp)) }
            report?.let { Text(it, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp)) }
        }
    }
}

/** Bereiche der Einstellungen (linke Spalte). */
private enum class SettingsPage(val title: String, val description: String, val icon: String) {
    PLAYLISTS("Playlists", "Anbieter hinzufügen, ein- und ausschalten, Gruppen wählen", "☰"),
    PLAYBACK("Wiedergabe", "Puffer, Bild und Ton", "▶"),
    SUBTITLES("Untertitel & Übersetzung", "Sprache, Aussehen, OpenSubtitles, DeepL", "💬"),
    DISPLAY("Bedienung", "Umschalten, TV-Guide, Aussehen, Sport, Kindersicherung", "📺"),
    DATA("Netz & Daten", "Proxy, Prüfen & Testen, Speicher, Version, Fehlerbericht", "🌐"),
}

@Composable
private fun PageButton(page: SettingsPage, selected: Boolean, focusRequester: FocusRequester, onFocus: () -> Unit, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().focusRequester(focusRequester).onFocusChanged { if (it.isFocused) onFocus() },
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(10.dp)),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (selected) AyuColors.AccentSoft.copy(alpha = 0.45f) else Color.Transparent,
            focusedContainerColor = AyuColors.AccentSoft,
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.02f),
    ) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(page.icon, fontSize = 16.sp, modifier = Modifier.width(30.dp))
            Text(page.title, fontSize = 16.sp, color = if (selected) Color.White else AyuColors.TextSecondary)
        }
    }
}

/** Gut sichtbarer An/Aus-Schalter: grün = aktiv, grau = aus, im Fokus mit weißem Rahmen. */
@Composable
private fun ActiveToggle(enabled: Boolean, onToggle: () -> Unit) {
    val active = Color(0xFF2E9E5B)
    Surface(
        onClick = onToggle,
        modifier = Modifier.width(120.dp),
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(20.dp)),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (enabled) active else AyuColors.Surface,
            focusedContainerColor = if (enabled) active else AyuColors.SurfaceRaised,
            contentColor = Color.White,
            focusedContentColor = Color.White,
        ),
        border = ClickableSurfaceDefaults.border(
            focusedBorder = Border(BorderStroke(3.dp, Color.White), shape = RoundedCornerShape(20.dp)),
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.06f),
    ) {
        Text(
            if (enabled) "● Aktiv" else "○ Aus",
            modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
            textAlign = TextAlign.Center,
            fontSize = 15.sp,
        )
    }
}

/** PIN festlegen, entsperren, wieder sperren. Gesperrt wird in Playlists → Gruppen (OK halten). */
@Composable
private fun ParentalSettings() {
    val container = LocalContainer.current
    val scope = de.ayutv.ui.components.rememberTaskScope()
    val hasPin by container.parental.hasPin.collectAsStateWithLifecycle(false)
    val unlocked by container.parental.unlocked.collectAsStateWithLifecycle()
    val locked by container.parental.lockedGroups.collectAsStateWithLifecycle(emptySet())
    var pin by remember { mutableStateOf("") }
    var info by remember { mutableStateOf<String?>(null) }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        val status = when {
            !hasPin -> "Keine PIN festgelegt – nichts ist gesperrt."
            unlocked -> "🔓 Entsperrt, bis die App verlassen wird. ${locked.size} Gruppe(n) mit Sperre."
            else -> "🔒 Gesperrt: ${locked.size} Gruppe(n) sind ausgeblendet."
        }
        Text(status, fontSize = 17.sp)
        Text(
            "Gesperrte Gruppen verschwinden überall: Listen, TV-Guide, Suche und Umschalten. Sperren: Playlists → Gruppen → " +
                "Gruppe auswählen und OK gedrückt halten. Beim Verlassen der App wird automatisch wieder gesperrt.",
            color = AyuColors.TextSecondary,
            fontSize = 13.sp,
        )
        TvTextField(
            value = pin,
            onValueChange = { value -> pin = value.filter(Char::isDigit).take(8) },
            label = if (hasPin) "PIN" else "Neue PIN (mindestens 4 Ziffern)",
            password = true,
            keyboardType = KeyboardType.NumberPassword,
            imeAction = ImeAction.Done,
            modifier = Modifier.width(320.dp),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (!hasPin) {
                Button(onClick = {
                    scope.launch {
                        info = runCatching { container.parental.setPin(pin) }
                            .fold({ "PIN gespeichert. Jetzt Gruppen sperren (Playlists → Gruppen → OK halten)." }, { it.message })
                        pin = ""
                    }
                }) { Text("PIN festlegen") }
            } else if (!unlocked) {
                Button(onClick = {
                    scope.launch {
                        info = if (container.parental.unlock(pin)) "Entsperrt." else container.parental.refusal()
                        pin = ""
                    }
                }) { Text("Entsperren") }
            } else {
                Button(onClick = { scope.launch { container.parental.lock(); info = "Wieder gesperrt." } }) { Text("Wieder sperren") }
                OutlinedButton(onClick = {
                    scope.launch {
                        info = if (container.parental.removePin(pin)) "PIN entfernt, Kindersicherung aus."
                            else if (pin.isEmpty()) "Zum Entfernen die PIN eingeben." else container.parental.refusal()
                        pin = ""
                    }
                }) { Text("PIN entfernen") }
            }
        }
        info?.let { Text(it, color = AyuColors.Accent, fontSize = 14.sp) }
    }
}
