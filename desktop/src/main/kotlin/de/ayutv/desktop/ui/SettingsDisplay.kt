package de.ayutv.desktop.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import de.ayutv.data.MinQuality
import de.ayutv.data.parse.ChannelQuality
import de.ayutv.desktop.TvMode
import de.ayutv.desktop.data.GroupKind
import de.ayutv.desktop.data.GuideSource
import de.ayutv.desktop.data.KeywordAlarm
import de.ayutv.desktop.data.ScreenMargin
import de.ayutv.desktop.data.guideFrom
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal val DATE_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("dd.MM. HH:mm").withZone(ZoneId.systemDefault())

/** So viele kommende Erinnerungen stehen einzeln da. */
private const val SHOWN_REMINDERS = 15

internal fun LazyListScope.displayPage(c: SettingsContext) {
    val app = c.app
    val user = c.user
    switch("Hoch/Runter schaltet um", user.zapWithUpDown, "Aus: Hoch/Runter öffnet stattdessen die Senderliste.", c.first) { c.update { it.copy(zapWithUpDown = !it.zapWithUpDown) } }
    switch(
        "Serien: nächste Folge automatisch", user.autoNextEpisode,
        "In der letzten Minute erscheint „Nächste Folge“ mit Countdown, am Ende startet sie von selbst (OK sofort, andere Taste hält an).",
    ) { c.update { it.copy(autoNextEpisode = !it.autoNextEpisode) } }
    switch(
        "Mini-Vorschau in Live TV", user.livePreview,
        "Der ausgewählte Sender läuft nach kurzer Zeit stumm in der Detailspalte. Beim Abspielen wird sie vorher beendet (auch bei Konten mit nur einer Verbindung).",
    ) { c.update { it.copy(livePreview = !it.livePreview) } }
    windowGroup(c)
    group(
        c, "dupes", "Doppelte Sender", if (user.mergeVariants) "zusammengefasst" else "alle einzeln",
        "Zusammenfassen, beste Fassung, Mindestqualität, nicht laufende ausblenden und Sender-Check in der Ruhezeit.",
    ) {
        switch(
            "Doppelte Sender zusammenfassen", user.mergeVariants,
            "Gleiche Sender in SD, HD, 4K, RAW oder als Backup erscheinen einmal, in der besten Fassung. Fällt sie aus, schaltet der Player automatisch auf die nächste.",
        ) { c.update { it.copy(mergeVariants = !it.mergeVariants) } }
        choice(
            c, "Mindestqualität", MinQuality.entries, user.minQuality, { it.label },
            "Sender, deren Auflösung bekanntermaßen darunter liegt (gemessen oder laut Name wie „SD“), werden ausgeblendet. Gibt es den Sender auch " +
                "besser, bleibt die bessere Fassung. Unbekannte bleiben sichtbar.",
        ) { v -> c.update { it.copy(minQuality = v) } }
        row(
            "Beste Fassung bei doppelten Sendern", if (user.preferUhd) "4K, wenn vorhanden" else "Full HD (stabiler)",
            "Welche Fassung ein doppelt geführter Sender zeigt. Gemessenes zählt vor dem Namen; ausgefallene Fassungen kommen nach hinten.",
        ) { c.update { it.copy(preferUhd = !it.preferUhd) } }
        switch(
            "Nicht laufende Fassungen ausblenden", user.hideBrokenChannels,
            "Fassungen, die im Sender-Check oder beim Schauen zweimal nicht liefen, verschwinden aus den Listen.",
        ) { c.update { it.copy(hideBrokenChannels = !it.hideBrokenChannels) } }
        switch(
            "Sender-Check in der Ruhezeit", user.channelCheck,
            "Wenn nichts läuft: jede Fassung doppelter Sender und deine Favoriten kurz anspielen (ohne Bild und Ton) und Auflösung, Startzeit und " +
                "Ausfälle merken. Gemessen: ${ChannelQuality.size} Fassungen.",
        ) { c.update { it.copy(channelCheck = !it.channelCheck) } }
        if (user.channelCheck) row(
            "Jetzt prüfen", if (app.checkingChannels) "läuft …" else "", "Startet den Check sofort im Hintergrund (einige Minuten, nur solange nichts läuft).",
        ) { app.checkChannelsNow() }
    }
    guideGroup(c)
    group(c, "look", "Aussehen", themeLabel(user.uiTheme), "Design, Akzentfarbe, ruhiger Hintergrund, flüssige Bedienung, Bildrand und Ruhebildschirm.") {
        choice(
            c, "Design", Palette.THEMES.map { it.first }, user.uiTheme, ::themeLabel,
            "Prestige: Carbon-Schwarz mit Rosso-Akzent, wie ein Sportwagen-Cockpit. Standard: schlichtes Dunkelblau. OLED-Schwarz: echtes Schwarz für " +
                "OLED-Fernseher. Kino: Samtrot und Gold. Tiefsee: dunkles Wasser, Türkis. Abendrot: Violett und Orange. Graphit: modernes Anthrazit. " +
                "Smaragd: Waldnacht. Neon: Stadt bei Nacht in Magenta und Cyan. Hannover 96: Schwarz-Weiß-Grün. OK wechselt, Rechtsklick oder ☰ zeigt alle.",
        ) { v -> c.update { it.copy(uiTheme = v) } }
        choice(
            c, "Akzentfarbe", Palette.ACCENTS.map { it.first }, user.accent, { a -> Palette.ACCENTS.firstOrNull { it.first == a }?.second ?: a },
            "Farbe von Auswahlrahmen, Fortschritt und Hervorhebungen – zu jedem Design frei wählbar. OK wechselt.",
        ) { v -> c.update { it.copy(accent = v) } }
        switch(
            "Ruhiger Hintergrund", user.calmBackground,
            "Menüs ohne Lichtflecken und Verlauf, nur in der dunklen Grundfarbe des Designs, auch am Beamer dunkler. Farben und Akzent des Designs bleiben.",
        ) { c.update { it.copy(calmBackground = !it.calmBackground) } }
        switch(
            "Flüssige Bedienung", user.smoothUi,
            "Ohne Überblendungen zwischen den Bereichen: Die Menüs reagieren schneller, vor allem auf älteren PCs.",
        ) { c.update { it.copy(smoothUi = !it.smoothUi) } }
        choice(
            c, "Bildrand ausgleichen (Fernseher, Beamer)", ScreenMargin.entries, user.screenMargin,
            "Schneidet der Fernseher (Overscan) oder der Beamer (Trapezkorrektur, Leinwand-Rahmen) den Rand ab, rücken im Vollbild Menüs, Uhr, " +
                "Untertitel und Bild um diesen Anteil nach innen. Richtig ist es, wenn der Rand dieser Seite gerade ganz zu sehen ist. OK wechselt.",
        ) { v -> c.update { it.copy(screenMargin = v) } }
        switch(
            "Ruhebildschirm", user.ambient, "Nach 3 Minuten ohne Bedienung im Menü: große Uhr und Poster. Eine Taste oder die Maus beendet ihn.",
        ) { c.update { it.copy(ambient = !it.ambient) } }
    }
    group(c, "parental", "Kindersicherung", "", "Gruppen mit PIN sperren.") { item { ParentalSettings(app) } }
    controlsGroup(c)
    profilesGroup(c)
}

private fun themeLabel(theme: String) = Palette.THEMES.firstOrNull { it.first == theme }?.second ?: theme

// ---------------------------------------------------------------- Fenster und Vollbild (nur Windows)

private fun LazyListScope.windowGroup(c: SettingsContext) {
    val app = c.app
    val user = c.user
    val window = app.window
    group(c, "window", "Fenster & Vollbild", if (user.tvMode) "TV-Modus" else if (window?.fullscreen == true) "Vollbild" else "Fenster", "Vollbild, Videos im Vollbild öffnen und TV-Modus für einen PC am Fernseher.") {
        if (window != null) switch(
            "Vollbild", window.fullscreen,
            "Geht jederzeit auch mit F11, Alt+Enter oder einem Doppelklick ins Bild. Esc führt zurück zum Fenster, wie es vorher war. Das Vollbild liegt " +
                "auf dem Monitor, auf dem das Fenster steht.",
        ) { window.toggle() }
        switch(
            "Videos im Vollbild öffnen", user.playFullscreen,
            "An: Sender und Filme starten im Vollbild. Danach ist das Fenster wieder wie vorher.",
        ) { c.update { it.copy(playFullscreen = !it.playFullscreen) } }
        switch(
            "TV-Modus (Mini-PC am Fernseher)", user.tvMode,
            "DnA-TV startet mit Windows, immer im Vollbild und ohne Mauszeiger; Bedienung mit der Fire-TV-Fernbedienung. Ohne Kennwort-Abfrage beim " +
                "Start: Windows-Taste + R → „netplwiz“ → Haken bei „Benutzer müssen Benutzernamen und Kennwort eingeben“ entfernen.",
        ) {
            val on = !user.tvMode
            c.update { it.copy(tvMode = on) }
            if (on) window?.enter()
            val autostart = TvMode.setAutostart(on)
            app.toast(
                if (!on) "TV-Modus aus" else if (autostart) "TV-Modus an: DnA-TV startet ab jetzt mit Windows im Vollbild"
                else "TV-Modus an (Autostart nur mit der installierten App möglich)",
            )
        }
        if (user.tvMode) {
            row("PC schlafen legen", "", "Energiesparmodus. Maus, Tastatur oder Einschalttaste wecken ihn.") { TvMode.sleep() }
            row("PC ausschalten", "", "Beendet DnA-TV und fährt den PC herunter.") { app.close(); TvMode.shutdown() }
        }
    }
}

// ---------------------------------------------------------------- TV-Guide

private fun LazyListScope.guideGroup(c: SettingsContext) {
    val app = c.app
    val user = c.user
    group(c, "guide", "TV-Guide", if (user.showGuide) "im Menü" else "ausgeblendet", "Quelle, Raster im Menü, Stichwort-Alarm, Erinnerungen, Uhrzeit und Zeitverschiebung.") {
        choice(
            c, "TV-Guide", GuideSource.entries, user.guideFrom, ::guideLabel,
            "Eigener TV-Guide: freies EPG für Deutschland, Österreich und die Schweiz (epgshare01, open-epg, kostenlose 24/7-Dienste), richtige Zeiten auch " +
                "nach der Zeitumstellung. Der TV-Guide des Anbieters liegt oft daneben; „Nur eigener“ lädt ihn gar nicht. Der Guide wird nach dem " +
                "Umschalten neu geladen. Eigene Adresse (XMLTV): Playlists → Mehr … → Bearbeiten.",
        ) { v ->
            c.update { it.copy(guideSource = v, publicEpg = v != GuideSource.PROVIDER) }
            app.reloadGuideSoon()
        }
        switch(
            "TV-Guide im Menü", user.showGuide,
            "Das Programm-Raster. Die Programmdaten (Jetzt läuft, Suche, Sport) bleiben auch ausgeblendet aktiv.",
        ) { c.update { it.copy(showGuide = !it.showGuide) } }
        row("TV-Guide neu laden", "", "Holt das Programm sofort neu, sonst alle 8 Stunden.") {
            app.scope.launch { runCatching { app.sync.syncGuide() }.onFailure { app.toast("TV-Guide: ${de.ayutv.data.net.NetError.tell(it)}") } }
        }
        item {
            var words by remember(user.alertKeywords) { mutableStateOf(user.alertKeywords.sorted().joinToString(", ")) }
            val typed = KeywordAlarm.words(words)
            fun take() {
                app.setAlertKeywords(typed)
                app.toast(if (typed.isEmpty()) "Stichwort-Alarm aus" else "Stichwort-Alarm: ${typed.joinToString(", ")}")
            }
            Column {
                Field("Stichwort-Alarm: Begriffe mit Komma, z. B. „Krimi, Finale“ (Erinnerung an jede neue Sendung damit)", words, { words = it }, onSubmit = ::take)
                if (typed != user.alertKeywords) TextButton("Übernehmen", ::take, Modifier.padding(top = 4.dp), primary = true)
            }
        }
        val shift = user.epgShiftHours
        row(
            "TV-Guide-Zeitverschiebung", if (shift == 0) "Keine" else "%+d Std.".format(shift),
            "Falls „Jetzt läuft“ nicht stimmt: Zeiten des Anbieters korrigieren. OK stellt eine Stunde weiter, nach +12 geht es bei −12 weiter; Rechtsklick oder ☰ setzt zurück.",
            onMenu = { app.store.setEpgShift(0) },
        ) { app.store.setEpgShift(if (shift >= 12) -12 else shift + 1) }
        // Uhrzeit wie am PC eingestellt.
        val zone = java.util.TimeZone.getDefault()
        row(
            "Uhrzeit und Zeitzone", zone.id,
            zone.getDisplayName(zone.inDaylightTime(java.util.Date()), java.util.TimeZone.LONG, java.util.Locale.GERMAN) + ", wie in Windows eingestellt. OK öffnet die Einstellung.",
        ) { openWindowsPage("ms-settings:dateandtime") }
        val upcoming = user.reminders.filter { it.start > System.currentTimeMillis() }.sortedBy { it.start }
        note(
            if (upcoming.isEmpty() && user.followedTeams.isEmpty()) "Keine Erinnerungen. Im TV-Guide eine kommende Sendung öffnen → „Erinnern“, im Sport ☰ → „Verein folgen“."
            else "Erinnerungen und Vereine (OK löscht)", bold = upcoming.isNotEmpty() || user.followedTeams.isNotEmpty(),
        )
        items(upcoming.take(SHOWN_REMINDERS)) { r -> SettingRow("⏰  ${r.title}", DATE_TIME.format(Instant.ofEpochMilli(r.start)), r.channelName) { app.store.removeReminder(r) } }
        items(user.followedTeams.sorted()) { team -> SettingRow("⚽  $team", "folge ich", "") { app.store.toggleTeam(team) } }
    }
}

private fun guideLabel(source: GuideSource) = when (source) {
    GuideSource.OWN -> "Nur eigener"
    GuideSource.OWN_FIRST -> "Eigener zuerst, Anbieter ergänzt"
    GuideSource.PROVIDER_FIRST -> "Anbieter zuerst, eigener ergänzt"
    GuideSource.PROVIDER -> "Nur vom Anbieter"
}

/** Seite der Windows-Einstellungen öffnen. */
internal fun openWindowsPage(address: String) {
    if (TvMode.isWindows) runCatching { ProcessBuilder("explorer.exe", address).start() }.onFailure { de.ayutv.desktop.Log.warn("Windows-Einstellungen: ${it.message}") }
}

// ---------------------------------------------------------------- Kindersicherung

/** PIN festlegen, entsperren, wieder sperren. Gesperrt wird in der Senderliste (☰ auf einer Gruppe). */
@Composable
private fun ParentalSettings(app: AppState) {
    val user by app.store.user.collectAsState()
    var pin by remember { mutableStateOf("") }
    var info by remember { mutableStateOf<String?>(null) }
    val hasPin = user.parentalPin.isNotEmpty()
    fun enter() {
        info = when {
            !hasPin && pin.length < 4 -> "Bitte mindestens 4 Ziffern eingeben."
            !hasPin -> { app.store.setPin(pin); "PIN gespeichert. Jetzt Gruppen sperren: In Live TV ☰ oder Rechtsklick auf eine Gruppe → „Mit PIN sperren“." }
            !user.parentalUnlocked -> if (app.store.unlock(pin)) "Entsperrt." else app.store.pinRefusal()
            pin.isEmpty() -> "Zum Entfernen die PIN eingeben."
            app.store.removePin(pin) -> "PIN entfernt, Kindersicherung aus."
            else -> app.store.pinRefusal()
        }
        pin = ""
    }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Label(
            when {
                !hasPin -> "Keine PIN festgelegt – nichts ist gesperrt."
                user.parentalUnlocked -> "🔓 Entsperrt, bis die App beendet wird. ${user.lockedGroups.size} Gruppe(n) mit Sperre."
                else -> "🔒 Gesperrt: ${user.lockedGroups.size} Gruppe(n) sind ausgeblendet."
            },
            Type.body.copy(fontSize = 17.sp), maxLines = 2,
        )
        Label(
            "Gesperrte Gruppen verschwinden überall: Listen, TV-Guide, Suche und Umschalten. Sperren: In Live TV, Filmen oder Serien ☰ oder Rechtsklick " +
                "auf eine Gruppe → „Mit PIN sperren“. Beim Beenden der App wird automatisch wieder gesperrt.",
            Type.small, maxLines = 4,
        )
        Field(if (hasPin) "PIN" else "Neue PIN (mindestens 4 Ziffern)", pin, { v -> pin = v.filter(Char::isDigit).take(8) }, Modifier.width(320.dp), secret = true, onSubmit = ::enter)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            when {
                !hasPin -> TextButton("PIN festlegen", ::enter, primary = true)
                !user.parentalUnlocked -> TextButton("Entsperren", ::enter, primary = true)
                else -> {
                    TextButton("Wieder sperren", { app.store.relock(); info = "Wieder gesperrt." }, primary = true)
                    TextButton("PIN entfernen", ::enter)
                }
            }
        }
        info?.let { Label(it, Type.small.copy(fontSize = 14.sp, color = Palette.accent), maxLines = 3) }
        if (user.parentalUnlocked) user.lockedGroups.sorted().forEach { key ->
            val parts = key.split('|', limit = 3)
            val name = parts.getOrElse(2) { key }
            val kind = GroupKind.entries.firstOrNull { it.lockName == parts.firstOrNull() } ?: GroupKind.LIVE
            SettingRow("🔒  $name", "freigeben", kind.label) { app.store.setLocked(kind, name, lock = false) }
        }
    }
}

// ---------------------------------------------------------------- Fernbedienung, Maus und Tastatur (nur Windows)

private fun LazyListScope.controlsGroup(c: SettingsContext) {
    val input = c.app.input
    val source = input.source
    group(c, "controls", "Fernbedienung, Maus und Tastatur", source?.label ?: "", "Fire-TV-Fernbedienung koppeln und testen, alle Tasten auf einen Blick.") {
        row(
            "Fernbedienung am PC", input.lastPress ?: "keine Taste",
            when {
                !input.windowsAvailable -> "Die Erkennung der Fire-TV-Fernbedienung gibt es nur unter Windows. Pfeile und OK gehen trotzdem."
                input.problem != null -> "Erkennung nicht verfügbar: ${input.problem}. Pfeile und OK gehen trotzdem."
                source != null -> "✓ ${source.label} verbunden und erkannt. Rechts steht die zuletzt gedrückte Taste."
                else -> "Bereit. Drück eine Taste auf der Fernbedienung, rechts erscheint, was ankommt."
            },
        ) {}
        row(
            "Fire-TV-Fernbedienung koppeln", "",
            "Windows-Einstellungen → Bluetooth und Geräte → Gerät hinzufügen → Bluetooth; auf der Fernbedienung Home 10 Sekunden gedrückt halten, bis " +
                "„Amazon Fire TV Remote“ erscheint. OK öffnet die Seite.",
        ) { openWindowsPage("ms-settings:bluetooth") }
        row(
            "Tasten der Fernbedienung", "",
            "Wie auf dem Fire TV: Steuerkreuz und OK wählen (OK lange = Menü), ↩ Zurück, ⌂ Startseite, ☰ Menü, ⏯ Pause, ⏪/⏩ spulen (gehalten schneller). " +
                "Im Live-TV: ▲/▼ umschalten, OK Senderliste, ◀ letzter Sender, ▶ Stream-Info. Lautstärke und Ein/Aus steuern Windows bzw. den Fernseher.",
        ) {}
        row(
            "Tastatur", "",
            "Pfeiltasten wählen, Enter = OK (lange drücken = Menü), Kontextmenü-Taste = Menü, Rücktaste = Zurück, Esc = Vollbild verlassen, sonst Zurück, " +
                "F11 oder Alt+Enter = Vollbild. Im Bild: Bild ↑/↓ Sender, Ziffern Sendernummer, Leertaste Pause, +/− Lautstärke, M Ton aus, T/U Ton und " +
                "Untertitel, L Untertitel laden, G/H Untertitel früher/später, N nächste Folge, Umschalt+◀/▶ 1 Minute.",
        ) {}
        row(
            "Maus", "",
            "Klick wählt, Rechtsklick öffnet das Menü oder alle Werte einer Einstellung. Im Bild: Doppelklick = Vollbild, Mausrad = Lautstärke. Im Vollbild " +
                "erscheinen oben rechts Knöpfe zum Verkleinern und Schließen, sobald sich die Maus bewegt.",
        ) {}
    }
}

// ---------------------------------------------------------------- Profile (nur Windows)

private fun LazyListScope.profilesGroup(c: SettingsContext) {
    val app = c.app
    val profiles = app.store.profiles.value
    val current = app.store.profile.value
    group(c, "profiles", "Profile", profiles.firstOrNull { it.id == current }?.name.orEmpty(), "Eigene Favoriten, Gruppen, Verlauf und Erinnerungen für jede Person, auf Wunsch mit PIN.") {
        items(profiles, key = { "profile-${it.id}" }) { p ->
            SettingRow(
                "👤  ${p.name}" + if (p.pin.isNotEmpty()) "  🔒" else "", if (p.id == current) "aktiv" else "wechseln", "Rechtsklick oder ☰: umbenennen, PIN, löschen.",
                onMenu = {
                    c.menu(p.name, buildList {
                        add(MenuItem("Umbenennen") { c.show { NameDialog(app, "Profil umbenennen", p.name, { app.store.updateProfile(p.copy(name = it)) }, c::close) } })
                        add(MenuItem(if (p.pin.isEmpty()) "🔒 PIN festlegen" else "PIN entfernen") {
                            if (p.pin.isNotEmpty()) c.show {
                                PinDialog(app, "PIN von „${p.name}“ entfernen", { app.store.removeProfilePin(p.id, it) }, c::close) { app.store.profilePinRefusal(p.id) }
                            }
                            else c.show { NameDialog(app, "PIN für „${p.name}“ (Ziffern)", onDone = { pin ->
                                val digits = pin.filter(Char::isDigit)
                                if (digits.isEmpty()) app.toast("Bitte nur Ziffern eingeben") else app.store.setProfilePin(p.id, digits)
                            }, onDismiss = c::close) }
                        })
                        // Weg sind auch Favoriten, Gruppen und Verlauf: erst fragen.
                        if (p.id != 0L && p.id != current) add(MenuItem("Löschen") {
                            c.confirm("Profil „${p.name}“ mit seinen Favoriten, Gruppen und dem Verlauf löschen?", "Löschen") { app.store.deleteProfile(p.id) }
                        })
                    })
                },
            ) { if (!app.switchProfile(p.id)) c.show { PinDialog(app, "PIN für „${p.name}“", { app.switchProfile(p.id, it) }, c::close) { app.store.profilePinRefusal(p.id) } } }
        }
        row("＋ Profil anlegen", "", "Playlists und Einstellungen werden übernommen. Beim Start fragt DnA-TV dann, wer schaut.") {
            c.show { NameDialog(app, "Neues Profil", onDone = { app.store.createProfile(it) }, onDismiss = c::close) }
        }
    }
}
