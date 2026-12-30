package de.ayutv.desktop.ui

import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import de.ayutv.data.net.AppProxy
import de.ayutv.data.net.OnlyEncrypted
import de.ayutv.data.net.OpenStretch
import de.ayutv.data.net.ProviderTls
import de.ayutv.data.net.ProxyCheck
import de.ayutv.data.net.ProxyMode
import de.ayutv.data.net.ProxyRoute
import de.ayutv.data.net.ProxySpeedTest
import de.ayutv.data.net.ProxyType
import de.ayutv.data.net.Shield
import de.ayutv.data.net.VpnGuard
import de.ayutv.desktop.data.Network
import de.ayutv.desktop.data.Playlist
import de.ayutv.desktop.data.ProxySettings
import de.ayutv.desktop.data.Recording
import de.ayutv.desktop.data.StorageCleaner
import de.ayutv.desktop.data.VpnPath
import de.ayutv.desktop.data.config
import de.ayutv.desktop.data.encryption
import de.ayutv.desktop.data.shield
import de.ayutv.desktop.data.withEncryption
import de.ayutv.desktop.data.withShield
import de.ayutv.desktop.update.Updater
import de.ayutv.ui.components.section
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant

internal fun LazyListScope.dataPage(c: SettingsContext) {
    val app = c.app
    val user = c.user
    shieldGroup(c)
    tunnelGroup(c)
    proxyGroup(c)
    switch(
        "Verschlüsselte Namensauflösung", user.secureDns || user.onlyEncrypted,
        "DNS über HTTPS: Welche Server DnA-TV anspricht (Anbieter, Untertitel, TV-Guide), sieht der Internetanbieter nicht mehr. Ist der Dienst nicht " +
            "erreichbar, gilt die normale Namensauflösung, mit „Nur verschlüsselt“ nie. Abgleich und Fernbedienung zwischen Handy, Windows und Fire TV sind immer verschlüsselt.",
    ) { c.update { it.copy(secureDns = !it.secureDns) }; app.applyProxy() }
    testsGroup(c)
    item { StorageRow(app) }
    item { VersionRow(app) }
    row(
        "Fehlerbericht", "Kopieren",
        "Kopiert das Protokoll (ohne Adressen und Zugangsdaten) in die Zwischenablage, zum Einfügen in eine Nachricht. Auf der Platte ist es verschlüsselt.",
    ) {
        val text = de.ayutv.desktop.Log.text()
        runCatching { java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection(text), null) }
            .onSuccess { app.toast("Protokoll kopiert (${text.lines().size} Zeilen)") }
            .onFailure { app.toast("Zwischenablage nicht erreichbar") }
    }
    item { PhoneRow(app) }
    syncGroup(c)
    recordingsGroup(c)
    switch(
        "Spuren löschen beim Schließen", user.wipeOnClose,
        "An: Sobald DnA-TV beendet wird, sind Protokoll und Absturzberichte weg. Einen Fehlerbericht also vorher kopieren. Playlists, Favoriten, Aufnahmen " +
            "und „Weiter schauen“ bleiben, verschlüsselt und nur mit deinem Windows-Konto auf diesem PC lesbar.",
    ) { c.update { it.copy(wipeOnClose = !it.wipeOnClose) } }
    row("Verlauf löschen", "", "Entfernt „Zuletzt gesehen“ und „Weiter schauen“.") {
        c.confirm("„Zuletzt gesehen“ und „Weiter schauen“ löschen?", "Löschen") { app.store.clearHistory(); app.toast("Verlauf gelöscht") }
    }
    item {
        Label(
            "DnA-TV ${Updater.installedVersion()} · Übersetzung: OPUS-MT (Universität Helsinki, CC BY 4.0) · Texterkennung: PaddleOCR (Apache 2.0) · " +
                "Untertitel: OpenSubtitles.com · Spracherkennung: Silero VAD (MIT) · Wiedergabe: FFmpeg (LGPL)\nDaten: ${app.store.dir.absolutePath}",
            Type.small, Modifier.padding(top = 20.dp), maxLines = 5,
        )
    }
}

// ---------------------------------------------------------------- Schutzschild

private fun LazyListScope.shieldGroup(c: SettingsContext) {
    val parts = Shield.parts(c.user.shield, c.ways)
    fun set(change: (Shield.Choice) -> Shield.Choice) {
        c.update { it.withShield(change(it.shield)) }
        c.app.applyProxy()
    }
    item(key = de.ayutv.ui.components.Sections.keyOf("shield")) {
        SettingRow(
            if (c.app.settingsGroup == "shield") "Schutzschild  ▾" else "Schutzschild  ›", Shield.label(parts),
            "Alles, was DnA-TV zum Schutz kann, auf einen Blick, mit einer Taste für alles.", focusRequester = c.first,
        ) { c.sections.toggle("shield") }
    }
    section(c.sections, "shield") {
        Shield.raised(c.user.shield, parts)?.let { full ->
            row(
                "Alles einschalten", "${parts.count { it.fix != null }} noch aus",
                parts.filter { it.fix != null }.joinToString(", ", postfix = ". Kein Sender hört dadurch auf.") { it.title },
            ) { set { full } }
        }
        items(parts, key = { "shield-${it.title}" }) { part ->
            SettingRow((if (part.good) "✓  " else "○  ") + part.title, part.value, part.text) { part.fix?.let(::set) }
        }
        row("✓  Immer an", "", Shield.ALWAYS) {}
    }
}

// ---------------------------------------------------------------- VPN und Verschlüsselung

private fun LazyListScope.tunnelGroup(c: SettingsContext) {
    val app = c.app
    val user = c.user
    item(key = de.ayutv.ui.components.Sections.keyOf("tunnel")) {
        val vpn = runningVpn()
        SettingRow(
            if (app.settingsGroup == "tunnel") "VPN-Tunnel & Verschlüsselung  ▾" else "VPN-Tunnel & Verschlüsselung  ›", if (vpn?.name != null) "VPN läuft" else "",
            "Läuft ein VPN, was passiert, wenn es ausfällt, und ob dein Anbieter verschlüsselt sendet.",
        ) { c.sections.toggle("tunnel") }
    }
    section(c.sections, "tunnel") {
        item {
            val vpn = runningVpn()
            SettingRow(
                "Nur mit VPN senden", user.vpnGuard.label,
                when {
                    vpn == null -> ""
                    vpn.name != null -> "Auf diesem PC läuft gerade ein VPN (${vpn.name}). "
                    vpn.way != null -> "Auf diesem PC läuft gerade kein VPN, die Verbindung geht über „${vpn.way}“ (ein VPN im Router erkennt die App nicht). "
                    else -> "Auf diesem PC läuft gerade kein VPN (eines im Router erkennt die App nicht). "
                } + when (user.vpnGuard) {
                    VpnGuard.AUTO -> "Automatisch: Lief hier einmal ein VPN, etwa NordVPN oder CyberGhost, sendet DnA-TV nur noch mit VPN. Fällt es aus, wartet die App, statt offen mit deiner eigenen Adresse weiterzumachen."
                    VpnGuard.ON -> "Immer: Ohne VPN auf diesem PC sendet DnA-TV nichts."
                    VpnGuard.OFF -> "Aus: Fällt dein VPN aus, macht DnA-TV offen mit deiner eigenen Adresse weiter."
                },
                onMenu = { c.menu("Nur mit VPN senden", VpnGuard.entries.map { g -> MenuItem((if (g == user.vpnGuard) "✓  " else "") + g.label) { guard(c, g) } }) },
            ) { guard(c, VpnGuard.entries[(user.vpnGuard.ordinal + 1) % VpnGuard.entries.size]) }
        }
        item {
            val vpn = runningVpn()
            SettingRow(
                "VPN-Tunnel (WireGuard)", if (vpn?.name != null) "Nicht nötig" else "WireGuard-App",
                if (vpn?.name != null) "Dein VPN läuft schon und verschlüsselt auch DnA-TV."
                else "Unter Windows übernimmt das die kostenlose WireGuard-App: Sie nimmt dieselbe Datei (.conf) wie der VPN-Tunnel auf dem Fire TV. DnA-TV erkennt sie von selbst.",
            ) {}
        }
        items(c.playlists, key = { "tls-${it.id}" }) { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { ProviderRow(app, it) } }
        choice(
            c, "Nur verschlüsselt", OnlyEncrypted.entries, user.encryption, { it.label },
            when (user.encryption) {
                OnlyEncrypted.OFF -> "Aus: HTTPS, wo es geht, sonst wie bisher."
                OnlyEncrypted.ON -> "An: Unverschlüsselt geht nichts mehr hinaus. Läuft ein VPN, spielt auch ein Anbieter ohne HTTPS weiter: bis zum VPN-Server verschlüsselt, danach lesbar. Wie kurz dieses Stück wird, bestimmt der Standort deines VPNs (siehe „Offenes Stück“)."
                OnlyEncrypted.THROUGHOUT -> "Durchgehend: Auch hinter dem VPN geht nichts ohne HTTPS hinaus. Das sperrt nur, es verschlüsselt nicht mehr als „An“: Kann der Server eines Senders oder Films kein HTTPS und findet die App keinen anderen Weg zu ihm, spielt er nicht."
            } + user.proxy.config().openSignIn?.takeIf { user.onlyEncrypted && !AppProxy.rests(user.proxy.config(), user.encryption) }?.let { " $it" }.orEmpty(),
        ) { v -> c.update { it.withEncryption(v) }; app.applyProxy() }
    }
}

private fun guard(c: SettingsContext, choice: VpnGuard) {
    c.update { it.copy(vpnGuard = choice) }
    c.app.applyProxy()
}

/** [name]: Netzwerkadapter des VPNs (null = keines erkannt), [way]: worüber die Verbindung sonst geht. */
private class Vpn(val name: String?, val way: String?)

/** Wer das VPN einschaltet, während die Seite offen ist, sieht es gleich ([VpnPath]). */
@Composable
private fun runningVpn(): Vpn? = produceState<Vpn?>(null) {
    while (true) {
        value = withContext(Dispatchers.IO) { Vpn(VpnPath.vpn(), VpnPath.way()) }
        delay(3_000)
    }
}.value

/** Wie verschlüsselt der Anbieter einer Playlist sendet. Was noch offen ist, prüft die Zeile selbst, etwa nach einem Wechsel des Proxys. */
@Composable
private fun ProviderRow(app: AppState, playlist: Playlist) {
    val proxy = app.store.user.value.proxy
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var status by remember { mutableStateOf<ProviderTls.Status?>(null) }
    var checking by remember { mutableStateOf(false) }
    var search by remember { mutableStateOf(false) }
    suspend fun look(searching: Boolean = false, ask: suspend (List<String>) -> ProviderTls.Status) = withContext(Dispatchers.IO) {
        checking = true
        search = searching
        try {
            status = ask(app.encryptionSource.streams(playlist.id))
        } finally {
            checking = false
        }
    }
    /** Alles neu, und ein ganz verschlüsselter Weg für die Videos. */
    suspend fun recheck() = look(searching = true) { streams ->
        // Wer die Seite verlässt, startet vielleicht gleich einen Sender: Die Suche belegte ihm sonst die eine Verbindung.
        val job = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
        // Erst nach dem HTTPS-Port fragen, den der Anbieter nennt: Er gilt meist auch für die Server mit den Videos.
        runCatching { app.sync.account(playlist) }
        val samples = app.encryptionSource.samples(playlist.id)
        ProviderTls.recheck(playlist.url, streams, samples.urls, samples.agent) { job?.isActive == false }
    }
    LaunchedEffect(playlist.url, proxy) {
        look { ProviderTls.status(playlist.url, it) }
        if (status?.state == ProviderTls.State.UNKNOWN || status?.state == ProviderTls.State.UNREACHABLE) look { ProviderTls.check(playlist.url, it) }
        // Hat die Suche nebenbei (EncryptionSearch) noch nichts ergeben, dann jetzt: Der Nutzer sieht ja nach. Nicht, solange etwas läuft:
        // Mancher Anbieter erlaubt nur eine Verbindung.
        else if (ProviderTls.worthSearching(playlist.url) && app.playing == null) recheck()
    }
    val shown = status
    SettingRow(
        "Verbindung zu ${playlist.name}",
        if (checking) (if (search) "sucht einen verschlüsselten Weg …" else "prüft …") else shown?.label.orEmpty(),
        ProviderTls.explain(shown.takeIf { !checking }),
    ) {
        if (!checking) scope.launch { recheck() }
    }
    if (shown != null && !checking) StretchRow(app, playlist, shown)
}

/**
 * Das Stück vom Videoserver bis zum VPN-Server, solange dort etwas lesbar ist ([OpenStretch]). Gemessen wird gleich beim Hinsehen und immer, wenn das
 * Fenster wieder nach vorn kommt: Dann hat der Nutzer vielleicht gerade in der VPN-App einen anderen Standort gewählt.
 */
@Composable
private fun StretchRow(app: AppState, playlist: Playlist, status: ProviderTls.Status) {
    val front = androidx.compose.ui.platform.LocalWindowInfo.current.isWindowFocused
    var row by remember(playlist.url) { mutableStateOf<Pair<String, String>?>(null) }
    var measuring by remember { mutableStateOf(false) }
    suspend fun look(again: Boolean) = withContext(Dispatchers.IO) {
        val url = playlist.url
        val streams = app.encryptionSource.streams(playlist.id)
        fun show(problem: String? = null) {
            row = if (!OpenStretch.matters(url, streams)) null
            else (if (problem != null) "nicht gemessen" else OpenStretch.value(url)) to listOfNotNull(problem, OpenStretch.explain(url, streams)).joinToString(" ")
        }
        show()
        if (!(if (again) OpenStretch.matters(url, streams) else OpenStretch.due(url, streams))) return@withContext
        measuring = true
        try {
            show(OpenStretch.measure(Network.http, url, streams, again))
        } finally {
            measuring = false
        }
    }
    LaunchedEffect(playlist.url, status, front) { if (front) look(again = false) }
    row?.let { (value, text) ->
        SettingRow("Offenes Stück zu ${playlist.name}", if (measuring) "misst …" else value, text) { if (!measuring) app.scope.launch { look(again = true) } }
    }
}

// ---------------------------------------------------------------- Proxy

/** „Aus“ oder der eingestellte Weg. */
private fun choiceLabel(proxy: ProxySettings) = if (proxy.mode == "OFF") ProxyMode.OFF.label else proxy.config().route.label

private fun LazyListScope.proxyGroup(c: SettingsContext) {
    val proxy = c.user.proxy
    val config = proxy.config()
    val on = config.mode != ProxyMode.OFF
    val route = config.route
    val rests = AppProxy.rests(config, c.user.encryption)
    fun set(change: (ProxySettings) -> ProxySettings) {
        c.state.proxyEdits++
        c.update { it.copy(proxy = change(it.proxy)) }
        c.app.applyProxy()
    }
    group(
        c, "proxy", "Proxy", choiceLabel(proxy) + if (rests) " (ruht)" else "",
        "Eigene IP nur für DnA-TV, z. B. aus einem anderen Land: aus, nur Proxy 1, nur Proxy 2 oder beide hintereinander (doppelter Schutz) – mit Art, " +
            "Adresse und Anmeldung.",
    ) {
        row(
            "Proxy", choiceLabel(proxy) + if (rests) " (ruht)" else "",
            when {
                rests -> "Ruht, solange „Nur verschlüsselt“ an ist: DnA-TV → VPN-Server → Anbieter, ohne Umweg über den Proxy (siehe „Proxys ohne Verschlüsselung“)."
                !on -> "Alles läuft direkt. OK wechselt: Nur Proxy 1 → Nur Proxy 2 → Proxy 1 + Proxy 2 → Aus."
                route == ProxyRoute.CHAIN ->
                    "Doppelter Schutz: DnA-TV → Proxy 1 → Proxy 2 → Anbieter. Der Anbieter sieht nur die IP von Proxy 2, Proxy 2 nur die von Proxy 1 – deine " +
                        "eigene IP kennt allein Proxy 1. Beide Proxys müssen Tunnel erlauben (SOCKS5 immer, HTTP-Proxys meist). Jedes Datenpaket läuft über " +
                        "zwei Proxys: Ping höher, für 4K beide schnell genug wählen (Proxy-Speedtest)."
                else -> "DnA-TV → ${config.label} → Anbieter: Der Anbieter sieht die IP von ${config.label}."
            } + " Nur DnA-TV läuft über den Proxy, andere Programme und die Handy-Fernbedienung nicht. Fällt ein Proxy aus, spielt die App nicht heimlich " +
                "ohne ihn weiter, sondern meldet es.",
        ) { set(ProxySettings::nextChoice) }
        if (on && c.user.onlyEncrypted && config.open) row(
            "Proxys ohne Verschlüsselung", if (proxy.evenOpen) "Benutzen" else "Ruhen", AppProxy.REST_TEXT,
        ) { set { it.copy(evenOpen = !it.evenOpen) } }
        if (on) row(
            "Gilt für", config.mode.label,
            "Alle Verbindungen oder nur die ausgewählten Playlists (deren Server laufen über den Proxy, der Rest direkt).",
        ) { set(ProxySettings::nextScope) }
        // Immer beide eintragbar (auch vorbereiten, solange der andere Weg gewählt ist).
        for (n in 1..2) {
            val used = when (route) {
                ProxyRoute.FIRST -> n == 1
                ProxyRoute.SECOND -> n == 2
                ProxyRoute.CHAIN -> true
            }
            note(
                "Proxy $n" + when {
                    !on -> ""
                    !used -> " – gerade nicht genutzt"
                    route == ProxyRoute.CHAIN -> if (n == 1) " – erstes Glied (sieht deine IP)" else " – zweites Glied (Ausgang zum Anbieter)"
                    else -> " – in Betrieb"
                },
                if (on && used) Palette.accent else Palette.secondary, bold = true, key = "proxy-hop-$n",
            )
            val type = runCatching { ProxyType.valueOf(if (n == 1) proxy.type else proxy.type2) }.getOrDefault(ProxyType.HTTP)
            choice(
                c, "Art Proxy $n", ProxyType.entries, type, { it.label },
                "Steht beim Anbieter des Proxys in den Zugangsdaten. „HTTPS“ verschlüsselt den Weg bis zum Proxy, HTTP und SOCKS5 nicht. Das muss dein " +
                    "Proxy-Anbieter ausdrücklich anbieten (oft auf einem anderen Port, mit Namen statt IP). Ob dein TV-Anbieter verschlüsselt sendet, hat " +
                    "damit nichts zu tun: Das nimmt die App mit jeder Art von selbst.",
            ) { v -> set { if (n == 1) it.copy(type = v.name) else it.copy(type2 = v.name) } }
            fields {
                SavingField("Proxy $n: Adresse (IP oder Name)", if (n == 1) proxy.host else proxy.host2, Modifier.weight(2f)) { v -> set { if (n == 1) it.copy(host = v.trim()) else it.copy(host2 = v.trim()) } }
                SavingField("Port", (if (n == 1) proxy.port else proxy.port2).takeIf { it > 0 }?.toString().orEmpty(), Modifier.weight(1f)) { v ->
                    val port = v.filter(Char::isDigit).take(5).toIntOrNull() ?: 0
                    set { if (n == 1) it.copy(port = port) else it.copy(port2 = port) }
                }
            }
            fields {
                SavingField("Benutzer Proxy $n (falls verlangt)", if (n == 1) proxy.user else proxy.user2, Modifier.weight(1f)) { v -> set { if (n == 1) it.copy(user = v.trim()) else it.copy(user2 = v.trim()) } }
                SavingField("Passwort", if (n == 1) proxy.password else proxy.password2, Modifier.weight(1f), secret = true) { v -> set { if (n == 1) it.copy(password = v) else it.copy(password2 = v) } }
            }
            // Unter dem letzten Proxy, der gerade benutzt wird.
            if (on && n == (if (route == ProxyRoute.FIRST) 1 else 2)) c.state.proxyVerdict?.let { (ok, text) ->
                note(text, if (ok) Palette.accent else Palette.live, key = "proxy-verdict")
            }
        }
        if (config.mode == ProxyMode.ALL) switch(
            "Untertitel über den Proxy", proxy.subtitles,
            "An: Auch OpenSubtitles und DeepL sehen nur die Adresse des Proxys. Aus: Diese beiden laden direkt. Das ist schneller, wenn der Proxy langsam " +
                "ist, aber sie sehen dann deine eigene Adresse.",
        ) { set { it.copy(subtitles = !it.subtitles) } }
        if (config.mode == ProxyMode.SELECTED) {
            note("Über den Proxy laufen (OK schaltet um):")
            items(c.playlists, key = { "proxy-${it.id}" }) { p ->
                val chosen = p.id in proxy.playlists
                SettingRow(p.name, if (chosen) "über Proxy" else "direkt", "") { set { it.copy(playlists = if (chosen) it.playlists - p.id else it.playlists + p.id) } }
            }
            if (c.playlists.isNotEmpty() && c.playlists.none { it.id in proxy.playlists }) note("Noch keine Playlist gewählt: Bis dahin geht alles direkt.", Palette.live)
        }
        if (on) config.missing?.let { note("$it: Bis dahin ist die Verbindung gesperrt, damit nichts mit deiner eigenen Adresse hinausgeht.", Palette.live) }
    }
}

// ---------------------------------------------------------------- Prüfen & Testen

private fun LazyListScope.testsGroup(c: SettingsContext) {
    val app = c.app
    val config = c.user.proxy.config()
    group(c, "tests", "Prüfen & Testen", "", "Zugänge, DeepL, Übersetzer, Proxy, Speedtest und IP-Adresse.") {
        test(c, "Zugänge prüfen", "Testet den OpenSubtitles-Zugang sofort.", "Prüfe …") { app.checkOpenSubtitles() }
        if (c.user.deeplKey.isNotBlank()) test(c, "DeepL prüfen", "Prüft den Schlüssel und zeigt, wie viel vom Monatskontingent schon verbraucht ist.", "prüft …") { app.checkDeepL() }
        test(c, "Übersetzer testen", "Übersetzt einen Satz auf diesem PC und misst die Zeit.", "Läuft … (beim ersten Mal wird das Modell geladen, ca. 110 MB)") { app.testTranslator() }
        item {
            var running by remember { mutableStateOf(false) }
            var result by remember { mutableStateOf<ProxyCheck.Result?>(null) }
            fun check(proxy: de.ayutv.desktop.data.ProxySettings) {
                running = true
                app.scope.launch {
                    result = runCatching { ProxyCheck.run(Network.http, proxy.config(), askSecure = true) }.getOrNull()
                    running = false
                }
            }
            SettingRow(
                "Proxy testen", if (running) "prüft …" else if (result == null) "Jetzt prüfen" else if (result?.ok == true) "✓" else "✗",
                result?.takeIf { !running }?.summary()
                    ?: ("Zeigt, mit welcher IP und aus welchem Land der PC ${if (AppProxy.hidesAddress) "" else "direkt und "}über ${config.label} zu sehen ist." +
                        (if (config.route == ProxyRoute.CHAIN) " Bei Proxy 1 + Proxy 2: über Proxy 1 allein und über die ganze Kette (Proxy 2 allein nie – er soll deine IP nicht sehen)." else "") +
                        (if (config.hops.any { it.type != ProxyType.HTTPS }) " Sucht dabei auch, ob deine Proxys HTTPS können." else "")),
            ) { if (!running) check(c.user.proxy) }
            result?.takeIf { it.canSecure && !running }?.let { found ->
                SettingRow("Proxys auf HTTPS umstellen", "Jetzt umstellen", ProxyCheck.SECURE_TEXT) {
                    val next = c.user.proxy.secured(found)
                    app.store.updateUser { it.copy(proxy = it.proxy.secured(found)) }
                    app.applyProxy()
                    // Gleich noch einmal, jetzt auf dem neuen Weg.
                    check(next)
                }
            }
        }
        if (config.complete) {
            val ways = (if (AppProxy.hidesAddress) emptyList() else listOf("direkt")) + ProxyCheck.plan(config).map { "über ${it.first}" }
            item {
                var phase by remember { mutableStateOf<String?>(null) }
                var result by remember { mutableStateOf(ProxySpeedTest.last?.summary()) }
                SettingRow(
                    "Proxy-Speedtest", phase?.let { "misst $it" } ?: "Jetzt messen",
                    result ?: ("Misst Ping und Geschwindigkeit nacheinander ${ways.joinToString(", ")}, je etwa 10 Sekunden über eine Verbindung wie bei einem " +
                        "Videostream – so ist zu sehen, welcher Proxy bremst. Verbraucht bis zu ${ways.size * 150} MB, vorher die Wiedergabe beenden."),
                ) {
                    if (phase != null) return@SettingRow
                    phase = "…"
                    app.scope.launch {
                        result = ProxySpeedTest.run(Network.http, config) { phase = it }.summary()
                        phase = null
                    }
                }
            }
        }
        test(
            c, "Meine IP-Adresse",
            "Zeigt, mit welcher IP und aus welchem Land der PC im Internet zu sehen ist." + if (AppProxy.hidesAddress) " Alles läuft über den Proxy, deshalb fragt auch dieser Test nie direkt." else "",
            "prüft …",
        ) {
            val check = ProxyCheck.run(Network.http, config)
            if (config.active) check.summary() else "Direkt: " + (check.direct?.label ?: "nicht ermittelt") + "\nProxy: aus"
        }
    }
}

/** Zeile, die beim Auswählen etwas prüft und das Ergebnis an die Stelle der Beschreibung setzt. */
private fun LazyListScope.test(c: SettingsContext, title: String, description: String, busy: String, run: suspend () -> String) = item {
    var running by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    SettingRow(title, if (running) "prüft …" else if (result == null) "Jetzt prüfen" else "", if (running) busy else result ?: description) {
        if (running) return@SettingRow
        running = true
        c.app.scope.launch {
            result = runCatching { run() }.getOrElse { "✗ ${de.ayutv.data.net.NetError.tell(it)}" }
            running = false
        }
    }
}

// ---------------------------------------------------------------- Speicher, Version, Handy

@Composable
private fun StorageRow(app: AppState) {
    var usage by remember { mutableStateOf<String?>(null) }
    var cleaned by remember { mutableStateOf<String?>(null) }
    suspend fun look() { usage = withContext(Dispatchers.IO) { StorageCleaner.usage(app.store.dir, app.recorder.folder) } }
    LaunchedEffect(Unit) { look() }
    SettingRow(
        "Speicher", "Aufräumen",
        (usage ?: "wird ermittelt …") + "\nAufräumen: löscht geladene Updates, Untertitel, die 60 Tage niemand gebraucht hat, und Übersetzungsmodelle nach 30 Tagen ohne " +
            "Benutzung. Das macht die App auch von selbst." + (cleaned?.let { "\nZuletzt: $it" } ?: ""),
    ) {
        app.scope.launch {
            cleaned = "räumt auf …"
            cleaned = app.cleanStorage()
            look()
        }
    }
}

@Composable
private fun VersionRow(app: AppState) {
    val updater = app.updater
    SettingRow(
        "App-Version ${updater.currentVersion}",
        when (val s = updater.state) {
            Updater.State.Idle -> "Nach Updates suchen"
            Updater.State.Checking -> "Suche …"
            Updater.State.UpToDate -> "Aktuell"
            is Updater.State.Available -> "${s.release.version} installieren"
            is Updater.State.Downloading -> "lädt ${s.percent} %"
            is Updater.State.Failed -> s.message
        },
        "Neue Versionen kommen direkt von GitHub. Der Installer ersetzt die App, Playlists und Einstellungen bleiben. Bei der ZIP-Fassung den Installer nehmen oder die neue ZIP entpacken.",
    ) {
        when (val s = updater.state) {
            is Updater.State.Available -> app.installUpdate(s.release)
            is Updater.State.Downloading, Updater.State.Checking -> Unit
            else -> app.scope.launch { updater.check(force = true) }
        }
    }
}

@Composable
private fun PhoneRow(app: AppState) {
    val address = app.remoteAddress
    var pin by remember(address) { mutableStateOf(if (address != null) app.remote.pin() else "") }
    SettingRow(
        "Handy als Fernbedienung", onOff(address != null),
        if (address != null) "Auf dem Handy den Code scannen oder $address im Browser öffnen (gleiches WLAN), PIN $pin. OK schaltet aus."
        else "Steuert DnA-TV vom Handy aus (gleiches WLAN, nur mit PIN): Pfeile, OK, Zurück, Lautstärke, Sender suchen, Text eingeben. Keine App nötig.",
    ) { app.setPhoneRemote(address == null) }
    if (address != null) Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        QrCode("$address/#$pin")
        SettingRow("Neue PIN", pin, "Mit einer neuen PIN müssen sich alle Handys neu anmelden.", Modifier.weight(1f)) { pin = app.remote.newPin() }
    }
}

// ---------------------------------------------------------------- Abgleich und Aufnahmen (nur Windows)

private fun LazyListScope.syncGroup(c: SettingsContext) {
    val app = c.app
    val user = c.user
    group(
        c, "sync", "Abgleich mit dem Fire TV", if (user.autoSync) "alle 30 Minuten" else if (user.syncDevice.isNotEmpty()) "gekoppelt" else "",
        "Favoriten, Verlauf, eigene und ausgeblendete Gruppen zwischen PC und Fire TV gleich halten, verschlüsselt im Heimnetz.",
    ) {
        note("Adresse und PIN zeigt der Fire TV: Einstellungen → Netz & Daten → Handy als Fernbedienung.")
        fields {
            SavingField("Adresse des Fire TV (z. B. http://192.168.178.40:8096)", user.syncAddress, Modifier.weight(2f)) { v -> c.update { it.copy(syncAddress = v.trim()) } }
            SavingField(if (user.syncDevice.isNotEmpty()) "PIN (gekoppelt ✓)" else "PIN", user.syncPin, Modifier.weight(1f)) { v -> c.update { it.copy(syncPin = v.filter(Char::isLetterOrDigit).take(12)) } }
        }
        row("Jetzt abgleichen", "", app.deviceSyncStatus ?: "Führt beide Geräte zusammen: Neues kommt dazu, der neuere Stand gewinnt.") {
            if (!app.fireTv.ready) app.toast("Bitte Adresse und PIN des Fire TV eintragen") else app.scope.launch { app.syncDevices() }
        }
        switch("Automatisch abgleichen", user.autoSync, "Alle 30 Minuten, solange DnA-TV läuft.") { c.update { it.copy(autoSync = !it.autoSync) } }
    }
}

private fun LazyListScope.recordingsGroup(c: SettingsContext) {
    val app = c.app
    val list = c.user.recordings.sortedByDescending { it.start }
    group(
        c, "recordings", "Aufnahmen", if (list.isEmpty()) "keine" else "${list.size}",
        "Aufnehmen: im TV-Guide eine Sendung öffnen → „Aufnehmen“, im Bild ☰ → „Diese Sendung aufnehmen“. Jede laufende Aufnahme braucht beim Anbieter eine weitere Verbindung.",
    ) {
        row("Ordner", "Öffnen", app.recorder.folder.absolutePath) {
            runCatching { app.recorder.folder.mkdirs(); java.awt.Desktop.getDesktop().open(app.recorder.folder) }.onFailure { app.toast("Der Ordner lässt sich nicht öffnen") }
        }
        items(list, key = { "rec-${it.channelKey}-${it.start}" }) { r ->
            val remove = { askRemoveRecording(app, r, { c.show(it) }, c::close) }
            SettingRow(
                "${r.channelName}: ${r.title}",
                when (r.state) {
                    Recording.PLANNED -> "geplant ${DATE_TIME.format(Instant.ofEpochMilli(r.start))}"
                    Recording.RUNNING -> "⏺ läuft"
                    Recording.DONE -> "fertig"
                    else -> "fehlgeschlagen"
                },
                if (r.state == Recording.DONE) "OK spielt ab, Rechtsklick oder ☰ löscht." else if (r.state == Recording.RUNNING) "OK beendet die Aufnahme." else "OK löscht.",
                onMenu = remove,
            ) { if (r.state == Recording.DONE) app.playRecording(r) else remove() }
        }
    }
}
