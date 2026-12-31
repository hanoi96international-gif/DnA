package de.ayutv.data.setup

import de.ayutv.Log
import de.ayutv.AppContainer
import de.ayutv.data.AppSettings
import de.ayutv.data.db.PlaylistEntity
import de.ayutv.data.db.PlaylistType
import de.ayutv.data.net.HomeNetwork
import de.ayutv.data.repo.XtreamClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.Semaphore
import java.net.InetAddress
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.SecureRandom

/**
 * Einrichtung per Handy: Der Fire TV öffnet im Heimnetz eine kleine Webseite. Dort fügt man
 * API-Schlüssel und Playlists bequem per Kopieren & Einfügen ein, statt sie mit der Fernbedienung
 * zu tippen. Läuft nur, solange die Einstellungen offen sind, und nur mit der angezeigten PIN. Alles zwischen Handy und Fernseher
 * ist verschlüsselt ([LocalLink]): Passwörter, Schlüssel und Sicherungen gingen früher lesbar durchs WLAN.
 */
class PhoneSetupServer(private val container: AppContainer) {
    data class State(val url: String? = null, val lastSaved: String? = null, val error: String? = null) {
        /** Zum Abtippen: Adresse ohne PIN, die Seite fragt danach. */
        val address: String? get() = url?.substringBefore("/#")
        val pin: String? get() = url?.substringAfter("/#")
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private var scope: CoroutineScope? = null
    private var socket: ServerSocket? = null
    @Volatile
    private var pin = newPin()
    private val failures = AtomicInteger()
    private val clients = Semaphore(MAX_CLIENTS)

    private fun newPin() = (100_000 + SecureRandom().nextInt(900_000)).toString()

    private fun rotatePin() {
        pin = newPin()
        failures.set(0)
        _state.value = _state.value.copy(url = _state.value.url?.substringBeforeLast('#')?.let { "$it#$pin" })
    }

    @Synchronized fun start() {
        if (scope != null) return
        // Ein fehlerhafter oder abgebrochener Browser-Aufruf darf nie die App beenden.
        val newScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e -> Log.w(TAG, "Setup-Client", e) })
        scope = newScope
        newScope.launch {
            val ip = HomeNetwork.address()
            // Nur im Heimnetz lauschen (nicht auf allen Schnittstellen).
            val bind = ip?.let { InetAddress.getByName(it) }
            val server = runCatching { ServerSocket(PORT, 8, bind) }.recoverCatching { ServerSocket(0, 8, bind) }.getOrElse {
                _state.value = State(error = "Einrichtung per Handy nicht möglich: ${it.message}")
                return@launch
            }
            // Einstellungen schon wieder zu, ehe der Anschluss offen war: Er bliebe sonst belegt, solange die App läuft.
            val wanted = synchronized(this@PhoneSetupServer) { (scope === newScope).also { if (it) socket = server } }
            if (!wanted) {
                runCatching { server.close() }
                return@launch
            }
            _state.value = State(url = ip?.let { "http://$it:${server.localPort}/#$pin" }, error = if (ip == null) "Kein WLAN/LAN gefunden" else null)
            while (true) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                if (!clients.tryAcquire()) {
                    runCatching { client.close() }
                    continue
                }
                launch {
                    try {
                        client.use { handle(it) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "Anfrage verworfen", e)
                    } finally {
                        clients.release()
                    }
                }
            }
        }
    }

    @Synchronized fun stop() {
        runCatching { socket?.close() }
        socket = null
        scope?.cancel()
        scope = null
    }

    private suspend fun handle(client: Socket) {
        client.soTimeout = 15_000
        val input = BufferedInputStream(client.getInputStream())
        val requestLine = readLine(input) ?: return
        val (method, path) = requestLine.split(' ').let { (it.getOrNull(0) ?: "") to (it.getOrNull(1) ?: "") }
        var length = 0
        while (true) {
            val header = readLine(input) ?: return
            if (header.isEmpty()) break
            if (header.startsWith("Content-Length:", ignoreCase = true)) {
                length = header.substringAfter(':').trim().toIntOrNull()?.coerceIn(0, MAX_BODY) ?: 0
            }
        }
        // Das Symbol fragt jeder Browser von sich aus ab.
        val reply = if (path == "/favicon.ico") LinkEndpoint.Reply(404, "text/plain", ByteArray(0)) else {
            endpoint.answer(method, path, ByteArray(length).also { readFully(input, it) }) { delay(1_000) }
        }
        runCatching {
            client.getOutputStream().apply {
                write(LinkEndpoint.head(reply))
                write(reply.bytes)
                flush()
            }
        }.onFailure { Log.w(TAG, "Antwort fehlgeschlagen", it) }
    }

    /** Nur mit der PIN; nach wenigen falschen Versuchen gilt eine neue. */
    private val link = LocalLink.Server(
        secret = { name -> if (name == LocalLink.PIN) pin.toByteArray() else null },
        failed = { if (failures.incrementAndGet() > MAX_FAILURES) rotatePin() },
    )
    /** Erst wenn ein Handy anfragt: Die Einstellungen legen den Server bei jedem Öffnen an, auf dem Hauptfaden. */
    private val endpoint by lazy {
        LinkEndpoint(link, LinkPage.html("DnA-TV einrichten", STYLE, "<p>Verbinden …</p>", SCRIPT), SCRIPT) { request ->
            failures.set(0)
            dispatch(request)
        }
    }

    private fun proxyType(value: String?) = de.ayutv.data.net.ProxyType.entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: de.ayutv.data.net.ProxyType.HTTP

    private fun proxyTypes(current: de.ayutv.data.net.ProxyType) = de.ayutv.data.net.ProxyType.entries.joinToString("") {
        "<option value=${it.name.lowercase()}${if (it == current) " selected" else ""}>${it.label}</option>"
    }

    /** Eine (entschlüsselte) Anfrage der Seite beantworten. */
    private suspend fun dispatch(request: LocalLink.Server.Request): LocalLink.Answer = when (request.path) {
        "/" -> LocalLink.Answer(200, page(container.settings.current(), null) + guideReport())
        "/save" -> LocalLink.Answer(200, save(parseForm(request.text)).let { page(container.settings.current(), it) } + guideReport())
        "/report.txt" -> LocalLink.Answer(200, de.ayutv.data.Diagnostics.build(container.context, container))
        "/report" -> LocalLink.Answer(
            200,
            "<h1>Kurzbericht</h1><p>Fehlende TV-Guide-Sender, Ruckler und Neuverbindungen mit Grund, Datenrate, WLAN und Proxy der " +
                "letzten 48 Stunden. Ohne Passwörter und Zugangsdaten. Kopieren und in den Chat mit Claude einfügen.</p>" +
                "<p><button type=button data-copy=k>Kurzbericht kopieren</button></p>" +
                "<textarea id=k readonly rows=24>${esc(de.ayutv.data.Diagnostics.build(container.context, container, short = true))}</textarea>" +
                "<p>Vollständiger Fehlerbericht mit Systemprotokoll: <a href=\"#\" data-save=\"/report.txt\" data-name=\"dna-tv-fehlerbericht.txt\">als Datei laden</a></p>" +
                "<p><a href=\"#\" data-open=\"/\">Zurück</a></p>",
        )
        "/backup" -> {
            val password = parseForm(request.text)["backup_password"].orEmpty()
            runCatching { Backup(container).create(password) }.fold(
                { LocalLink.Answer(200, it) },
                { LocalLink.Answer(400, it.message ?: "Sicherung nicht möglich") },
            )
        }
        "/restore" -> {
            // Erste Zeile: Passwort (kodiert), danach die Datei.
            val password = request.text.substringBefore('\n').let { URLDecoder.decode(it, "UTF-8") }.ifEmpty { null }
            // Im Bereich der App: Wer währenddessen die Einstellungen verlässt, bräche sonst mitten im Einspielen ab.
            val line = runCatching { container.scope.async { Backup(container).restore(request.text.substringAfter('\n'), password) }.await() }
                .fold({ KeyCheck.Line(true, it) }, { KeyCheck.Line(false, it.message ?: "Sicherung konnte nicht eingespielt werden") })
            _state.value = _state.value.copy(lastSaved = (if (line.ok) "✓ " else "✗ ") + line.text)
            LocalLink.Answer(200, page(container.settings.current(), listOf(line)) + guideReport())
        }
        else -> LocalLink.Answer(404, "")
    }

    /** Übernimmt nur ausgefüllte Felder: Leere Felder lassen gespeicherte Werte unverändert. */
    private suspend fun save(form: Map<String, String>): List<KeyCheck.Line> {
        fun field(name: String) = form[name]?.trim().orEmpty()
        val tunnel = field("wg_config")
        val tunnelProblem = if (tunnel.isEmpty()) null else de.ayutv.data.net.TunnelConfig.problem(tunnel)
        container.settings.update { current ->
            var next = current
            field("os_key").takeIf { it.isNotEmpty() }?.let { next = next.copy(openSubtitlesKey = it) }
            field("os_user").takeIf { it.isNotEmpty() }?.let { next = next.copy(openSubtitlesUser = it) }
            form["os_password"]?.takeIf { it.isNotEmpty() }?.let { next = next.copy(openSubtitlesPassword = it) }
            // DeepL: mit Schlüssel gleich als Übersetzer einstellen.
            field("deepl_key").takeIf { it.isNotEmpty() }?.let {
                next = next.copy(deeplKey = it, translationProvider = de.ayutv.data.TranslationProvider.DEEPL)
            }
            // VPN-Tunnel: Eine brauchbare neue Datei schaltet ihn gleich ein.
            // Läuft schon ein anderes VPN, nur speichern: Android lässt nur eines zu, der Tunnel würde es abschalten.
            tunnel.takeIf { it.isNotEmpty() && tunnelProblem == null }?.let { next = next.copy(tunnelConfig = it, tunnelOn = next.tunnelOn || !de.ayutv.data.net.DeviceVpn.foreign) }
            if (form["wg_off"] == "1") next = next.copy(tunnelOn = false)
            // Proxy 1 und Proxy 2: Adresse und Port zusammen, Zugangsdaten nur wenn ausgefüllt.
            val wasOff = next.proxyMode == de.ayutv.data.net.ProxyMode.OFF
            val new1 = field("proxy_host").isNotEmpty()
            val new2 = field("proxy2_host").isNotEmpty()
            field("proxy_host").takeIf { it.isNotEmpty() }?.let { hostPort ->
                val (host, typed) = de.ayutv.data.net.AppProxy.hostAndPort(hostPort)
                val port = typed ?: field("proxy_port").toIntOrNull() ?: next.proxyPort
                next = next.copy(
                    proxyHost = host,
                    proxyPort = port,
                    proxyType = proxyType(form["proxy_type"]),
                )
            }
            field("proxy_user").takeIf { it.isNotEmpty() }?.let { next = next.copy(proxyUser = it) }
            form["proxy_password"]?.takeIf { it.isNotEmpty() }?.let { next = next.copy(proxyPassword = it) }
            field("proxy2_host").takeIf { it.isNotEmpty() }?.let { hostPort ->
                val (host, typed) = de.ayutv.data.net.AppProxy.hostAndPort(hostPort)
                val port = typed ?: next.proxy2Port
                next = next.copy(
                    proxy2Host = host,
                    proxy2Port = port,
                    proxy2Type = proxyType(form["proxy2_type"]),
                )
            }
            field("proxy2_user").takeIf { it.isNotEmpty() }?.let { next = next.copy(proxy2User = it) }
            form["proxy2_password"]?.takeIf { it.isNotEmpty() }?.let { next = next.copy(proxy2Password = it) }
            // Weg: aus, nur Proxy 1, nur Proxy 2 oder beide. War der Proxy aus und bleibt die Auswahl auf „Aus“, schaltet eine
            // neu eingetragene Adresse ihn ein (nur Proxy 1, nur Proxy 2 oder – mit beiden Adressen – die Kette).
            val picked = form["proxy_route"]
            if (picked == "off" && !wasOff) {
                next = next.copy(proxyMode = de.ayutv.data.net.ProxyMode.OFF)
            } else {
                val route = when (picked) {
                    "first" -> de.ayutv.data.net.ProxyRoute.FIRST
                    "second" -> de.ayutv.data.net.ProxyRoute.SECOND
                    "chain" -> de.ayutv.data.net.ProxyRoute.CHAIN
                    else -> if (!wasOff) null else when {
                        new1 && new2 -> de.ayutv.data.net.ProxyRoute.CHAIN
                        new1 -> de.ayutv.data.net.ProxyRoute.FIRST
                        new2 -> de.ayutv.data.net.ProxyRoute.SECOND
                        else -> null
                    }
                }
                if (route != null) next = next.copy(
                    proxyRoute = route,
                    proxyMode = if (wasOff) next.proxyScope.takeIf { it != de.ayutv.data.net.ProxyMode.OFF } ?: de.ayutv.data.net.ProxyMode.ALL else next.proxyMode,
                )
            }
            next
        }
        val lines = mutableListOf<KeyCheck.Line>()
        if (tunnel.isNotEmpty()) lines += when {
            tunnelProblem != null -> KeyCheck.Line(false, "VPN-Tunnel: $tunnelProblem")
            !container.settings.current().tunnelOn ->
                KeyCheck.Line(true, "VPN-Tunnel gespeichert, aber nicht eingeschaltet" +
                    if (de.ayutv.data.net.DeviceVpn.foreign) ": Auf dem Fernseher läuft schon ein VPN, das auch DnA-TV schützt" else "")
            de.ayutv.data.net.SecureTunnel.permission(container.context) != null ->
                KeyCheck.Line(true, "VPN-Tunnel gespeichert. Jetzt am Fernseher erlauben: Einstellungen → Netz & Daten → VPN-Tunnel. Bis dahin ist die Verbindung gesperrt")
            else -> KeyCheck.Line(true, "VPN-Tunnel gespeichert und eingeschaltet")
        }
        val m3u = field("m3u_url")
        if (m3u.isNotEmpty()) {
            val entity = PlaylistEntity(name = field("m3u_name").ifEmpty { "Playlist" }, type = PlaylistType.M3U, url = m3u, epgUrl = field("epg_url").ifEmpty { null })
            val known = container.playlists.findSame(entity)
            val id = container.playlists.add(entity)
            container.scope.launch { container.playlists.sync(id) }
            lines += KeyCheck.Line(true, if (known != null) "Playlist „${known.name}“ gibt es schon – aktualisiert, eigene Gruppen bleiben" else "Playlist hinzugefügt, wird jetzt geladen")
        }
        val server = field("xt_server")
        if (server.isNotEmpty()) {
            val normalized = XtreamClient.normalizeServer(server)
            val error = container.playlists.verifyXtream(normalized, field("xt_user"), field("xt_password"))
            if (error == null) {
                val entity = PlaylistEntity(
                    name = field("xt_name").ifEmpty { "Xtream" },
                    type = PlaylistType.XTREAM,
                    url = normalized,
                    username = field("xt_user"),
                    password = field("xt_password"),
                )
                val known = container.playlists.findSame(entity)
                val id = container.playlists.add(entity)
                container.scope.launch { container.playlists.sync(id) }
                lines += KeyCheck.Line(true, if (known != null) "Xtream-Zugang „${known.name}“ gibt es schon – aktualisiert, eigene Gruppen bleiben" else "Xtream-Zugang hinzugefügt, wird jetzt geladen")
            } else {
                lines += KeyCheck.Line(false, "Xtream: $error")
            }
        }
        lines += KeyCheck.run(container.http, container.settings.current())
        _state.value = _state.value.copy(lastSaved = lines.joinToString("\n") { (if (it.ok) "✓ " else "✗ ") + it.text })
        return lines
    }

    private fun page(settings: AppSettings, report: List<KeyCheck.Line>?): String {
        fun status(set: Boolean) = if (set) "<span class=ok>gespeichert</span>" else "<span class=no>fehlt</span>"
        val result = report?.joinToString("") { "<li class=${if (it.ok) "ok" else "no"}>${if (it.ok) "✓" else "✗"} ${esc(it.text)}</li>" }
            ?.let { "<h2>Ergebnis</h2><ul>$it</ul>" }.orEmpty()
        return """
            <h1>DnA-TV einrichten</h1>
            $result
            <form data-post="/save">
            <h2>Untertitel aus dem Internet (optional): OpenSubtitles ${status(settings.openSubtitlesApiKey.isNotBlank())}</h2>
            <p>Untertitel für fast jeden Film in fast jeder Sprache (auch automatisch übersetzte).
            Kostenloses Konto auf <a href="https://www.opensubtitles.com" target=_blank>opensubtitles.com</a> anlegen,
            dann <a href="https://www.opensubtitles.com/consumers" target=_blank>opensubtitles.com/consumers</a> →
            „New consumer“ → Name z. B. „DnA-TV“ → API-Key kopieren.</p>
            <label>API-Key<input name=os_key autocomplete=off placeholder="${if (settings.openSubtitlesApiKey.isNotBlank()) "gespeichert – zum Ändern neu einfügen" else "API-Key einfügen"}"></label>
            <label>Benutzername (empfohlen: 20 statt 5 Downloads pro Tag)<input name=os_user autocomplete=username value="${esc(settings.openSubtitlesUser)}"></label>
            <label>Passwort<input name=os_password type=password autocomplete=current-password placeholder="${if (settings.openSubtitlesPassword.isNotEmpty()) "gespeichert" else ""}"></label>

            <p>Übersetzen braucht nichts davon: DnA-TV übersetzt vorhandene Untertitel direkt auf dem Fire TV.
            OpenSubtitles liefert Untertitel für Filme, die selbst keine haben.</p>

            <h2>Übersetzen über DeepL (empfohlen für den Fire TV Stick) ${status(settings.deeplKey.isNotBlank())}</h2>
            <p>Schnell und in besserer Qualität als auf dem Gerät. Kostenloses Konto „DeepL API Free“ auf
            <a href="https://www.deepl.com/pro-api" target=_blank>deepl.com/pro-api</a> anlegen (500.000 Zeichen im Monat frei),
            dann unter „API-Schlüssel“ den Schlüssel kopieren (endet auf <b>:fx</b>). Mit dem Speichern wird DeepL als Übersetzer eingestellt.</p>
            <label>DeepL-API-Schlüssel<input name=deepl_key autocomplete=off placeholder="${if (settings.deeplKey.isNotBlank()) "gespeichert – nur zum Ändern ausfüllen" else "…:fx"}"></label>

            <h2>VPN-Tunnel nur für DnA-TV (WireGuard, optional) ${status(settings.tunnelOn && settings.tunnelConfig.isNotBlank())}</h2>
            <p>Verschlüsselt alles, was DnA-TV ins Internet schickt, auch den Weg zum Proxy: Dein Internetanbieter sieht nur noch den VPN-Server,
            der Proxy statt deiner Adresse die des VPN-Servers. Du brauchst dafür ein VPN, das WireGuard anbietet. Dort im Konto unter
            „WireGuard“ oder „Manuelle Einrichtung“ eine Konfiguration (Datei mit der Endung .conf) erzeugen und hier auswählen. Ohne den Tunnel
            geht danach nichts mehr hinaus. ${if (de.ayutv.data.net.DeviceVpn.foreign) "<b>Auf dem Fernseher läuft schon ein VPN: Dann brauchst du das hier nicht.</b> Es kann nur eines laufen." else ""}</p>
            <label>Datei auswählen<input type=file data-into=wg></label>
            <label>oder ihren Inhalt einfügen<textarea id=wg name=wg_config rows=6 autocomplete=off spellcheck=false placeholder="${if (settings.tunnelConfig.isNotBlank()) "gespeichert – nur zum Ändern ausfüllen" else "[Interface] …"}"></textarea></label>
            ${if (settings.tunnelOn) "<label>Tunnel<select name=wg_off><option value=0 selected>An</option><option value=1>Aus</option></select></label>" else ""}

            <h2>Proxy nur für DnA-TV (optional) ${status(settings.proxyMode != de.ayutv.data.net.ProxyMode.OFF && settings.proxyConfig.complete)}</h2>
            <p>Zugangsdaten vom Proxy-Anbieter. Weg: nur Proxy 1, nur Proxy 2 oder beide hintereinander – doppelter Schutz:
            DnA-TV → Proxy 1 → Proxy 2 → Anbieter, der Anbieter sieht nur die IP von Proxy 2, deine eigene IP kennt allein
            Proxy 1 (beide Proxys müssen Tunnel erlauben: SOCKS5 immer, HTTP-Proxys meist). Steht der Weg auf „Aus“, schaltet
            eine neu eingetragene Adresse den Proxy gleich ein. Auf einzelne Playlists einschränken: am Fernseher unter
            Einstellungen → Netz &amp; Daten → Proxy.</p>
            <label>Weg<select name=proxy_route>${
                listOf("off" to "Aus", "first" to "Nur Proxy 1", "second" to "Nur Proxy 2", "chain" to "Proxy 1 + Proxy 2").joinToString("") { (value, label) ->
                    val current = when {
                        settings.proxyMode == de.ayutv.data.net.ProxyMode.OFF -> "off"
                        settings.proxyRoute == de.ayutv.data.net.ProxyRoute.SECOND -> "second"
                        settings.proxyRoute == de.ayutv.data.net.ProxyRoute.CHAIN -> "chain"
                        else -> "first"
                    }
                    "<option value=$value${if (value == current) " selected" else ""}>$label</option>"
                }
            }</select></label>
            <p><b>Proxy 1</b></p>
            <label>Art<select name=proxy_type>${proxyTypes(settings.proxyType)}</select></label>
            <label>Adresse:Port<input name=proxy_host autocomplete=off placeholder="${if (settings.proxyHost.isNotBlank()) esc(settings.proxyHost + ":" + settings.proxyPort) else "z. B. 203.0.113.5:8080"}"></label>
            <label>Benutzer<input name=proxy_user autocomplete=off value="${esc(settings.proxyUser)}"></label>
            <label>Passwort<input name=proxy_password type=password autocomplete=off placeholder="${if (settings.proxyPassword.isNotEmpty()) "gespeichert" else ""}"></label>
            <p><b>Proxy 2</b></p>
            <label>Art<select name=proxy2_type>${proxyTypes(settings.proxy2Type)}</select></label>
            <label>Adresse:Port<input name=proxy2_host autocomplete=off placeholder="${if (settings.proxy2Host.isNotBlank()) esc(settings.proxy2Host + ":" + settings.proxy2Port) else "z. B. 198.51.100.7:1080"}"></label>
            <label>Benutzer<input name=proxy2_user autocomplete=off value="${esc(settings.proxy2User)}"></label>
            <label>Passwort<input name=proxy2_password type=password autocomplete=off placeholder="${if (settings.proxy2Password.isNotEmpty()) "gespeichert" else ""}"></label>

            <h2>Playlist hinzufügen (optional)</h2>
            <label>Name<input name=m3u_name placeholder="z. B. Mein Anbieter"></label>
            <label>M3U-Adresse<input name=m3u_url type=url placeholder="http://…/get.php?…"></label>
            <label>EPG-Adresse (optional, sonst automatisch; mehrere mit Komma)<input name=epg_url type=text inputmode=url></label>
            <p>oder Xtream Codes:</p>
            <label>Name<input name=xt_name></label>
            <label>Server<input name=xt_server placeholder="http://server:port"></label>
            <label>Benutzername<input name=xt_user autocomplete=off></label>
            <label>Passwort<input name=xt_password autocomplete=off></label>

            <button>Speichern und prüfen</button>
            </form>

            <h2>Sicherung</h2>
            <p>Playlists, Favoriten, ausgeblendete Gruppen, gefolgte Vereine und alle Einstellungen in einer Datei, mit allen
            Zugangsdaten. Damit ist ein neuer Fire TV in einer Minute eingerichtet. Die Datei ist mit dem Passwort verschlüsselt –
            ohne Passwort kann sie niemand lesen, auch du nicht: gut merken. Die Kindersicherung wird nicht mitgesichert.</p>
            <form data-save="/backup" data-name="dna-tv-sicherung-${java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.GERMANY).format(java.util.Date())}.json">
            <label>Passwort für die Sicherung (mindestens ${Backup.MIN_PASSWORD} Zeichen)<input name=backup_password type=password required minlength=${Backup.MIN_PASSWORD} autocomplete=new-password></label>
            <button>⬇ Sicherung herunterladen</button>
            </form>
            <form data-upload="/restore">
            <label>Sicherung einspielen<input name=backup type=file accept=".json,application/json" required></label>
            <label>Passwort (falls vergeben)<input name=backup_password type=password autocomplete=current-password></label>
            <button>Sicherung einspielen</button>
            </form>
            <p><a href="#" data-open="/report">Kurzbericht anzeigen</a></p>
        """.trimIndent()
    }

    /** Welche Sender kein Programm haben, je Playlist und Gruppe: zum Kopieren und Weitergeben an den Support. */
    private suspend fun guideReport(): String {
        val parts = container.db.playlists().all().filter { it.enabled }.mapNotNull { playlist ->
            val status = container.playlists.epgStatus(playlist.id) ?: return@mapNotNull null
            val sources = status.sources.joinToString(", ") { "${it.first}: ${it.second}" }
            val text = buildString {
                append("TV-Guide ${playlist.name}: ${status.withGuide} von ${status.total} Sendern ($sources)\n")
                append("Ohne Programm (${status.total - status.withGuide}):\n")
                for ((group, entries) in status.missingInGroups.groupBy({ it.first }, { it.second })) {
                    append("\n[${group.ifEmpty { "Ohne Gruppe" }}] (${entries.size})\n")
                    entries.forEach { append(it).append('\n') }
                }
            }
            "<h3>${esc(playlist.name)}: ${status.withGuide} von ${status.total} Sendern mit Programm</h3>" +
                "<textarea readonly rows=14>${esc(text)}</textarea>"
        }
        if (parts.isEmpty()) return ""
        return "<h2>TV-Guide: Sender ohne Programm</h2><p>Alles markieren, kopieren und an den Support schicken, " +
            "dann lässt sich die Zuordnung gezielt verbessern. Ausgeblendete Gruppen zählen nicht mit.</p>" + parts.joinToString("")
    }

    private fun readLine(input: InputStream): String? {
        val out = StringBuilder()
        while (true) {
            val c = input.read()
            if (c == -1) return if (out.isEmpty()) null else out.toString()
            if (c == '\n'.code) return out.toString().trimEnd('\r')
            if (out.length > 8192) throw IOException("Zeile zu lang")
            out.append(c.toChar())
        }
    }

    private fun readFully(input: InputStream, target: ByteArray) {
        var read = 0
        while (read < target.size) {
            val n = input.read(target, read, target.size - read)
            if (n < 0) break
            read += n
        }
    }

    private fun parseForm(body: String): Map<String, String> = body.split('&').mapNotNull { pair ->
        val name = pair.substringBefore('=', "").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        val key = runCatching { URLDecoder.decode(name, "UTF-8") }.getOrNull() ?: return@mapNotNull null
        val value = runCatching { URLDecoder.decode(pair.substringAfter('=', ""), "UTF-8") }.getOrNull() ?: return@mapNotNull null
        key to value
    }.toMap()

    private fun esc(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private companion object {
        private const val STYLE = """body{font-family:system-ui,sans-serif;background:#0d0f14;color:#e8eaf0;margin:0 auto;max-width:640px;padding:16px}
h1{color:#8fb4ff}h2{font-size:1.05em;margin-top:28px}p{color:#aab0bd;line-height:1.45}a{color:#8fb4ff}
label{display:block;margin:10px 0;color:#c8ccd6}input,select{display:block;width:100%;box-sizing:border-box;margin-top:4px;padding:12px;
border-radius:8px;border:1px solid #333a48;background:#171a22;color:#fff;font-size:16px}
textarea{width:100%;box-sizing:border-box;padding:10px;border-radius:8px;border:1px solid #333a48;background:#171a22;color:#fff;font-size:13px}
button{margin:24px 0 40px;width:100%;padding:14px;border:0;border-radius:10px;background:#4f7cff;color:#fff;font-size:17px}
button:disabled{opacity:.5}.ok{color:#5fd38d}.no{color:#ff8a7a}ul{padding-left:18px;line-height:1.6}"""

        /** Formulare und Verweise der Seite gehen über die verschlüsselte Verbindung; Dateien entstehen erst im Browser. */
        private const val SCRIPT = """
(function(){
var box=document.getElementById('dna');
function show(a){box.innerHTML=Dna.text(a);window.scrollTo(0,0)}
function fail(e){var p=document.createElement('p');p.className='no';p.textContent=e.message;box.insertBefore(p,box.firstChild);window.scrollTo(0,0)}
function open(path,body){return Dna.call(path,body).then(show)}
function save(path,body,name){return Dna.call(path,body).then(function(a){
  if(a.code!==200)throw new Error(Dna.text(a));
  var l=document.createElement('a');l.href=URL.createObjectURL(new Blob([a.bytes],{type:'application/octet-stream'}));l.download=name;
  document.body.appendChild(l);l.click();l.remove();setTimeout(function(){URL.revokeObjectURL(l.href)},60000)
})}
function fields(f){return new URLSearchParams(new FormData(f)).toString()}
document.addEventListener('submit',function(e){
  var f=e.target,d=f.dataset;if(!d.post&&!d.save&&!d.upload)return;
  e.preventDefault();var b=f.querySelector('button'),job;b.disabled=true;
  if(d.post)job=open(d.post,fields(f));
  else if(d.save)job=save(d.save,fields(f),d.name);
  else job=f.elements.backup.files[0].text().then(function(t){return open(d.upload,encodeURIComponent(f.elements.backup_password.value)+'\n'+t)});
  job.catch(fail).finally(function(){b.disabled=false})
});
document.addEventListener('change',function(e){
  var t=e.target,i=(t.dataset||{}).into;if(i&&t.files&&t.files[0])t.files[0].text().then(function(x){document.getElementById(i).value=x})
});
document.addEventListener('click',function(e){
  var t=e.target,d=t.dataset||{};
  if(d.open){e.preventDefault();open(d.open).catch(fail)}
  else if(d.save&&t.tagName==='A'){e.preventDefault();save(d.save,'',d.name).catch(fail)}
  else if(d.copy){
    var k=document.getElementById(d.copy),ok=false;k.readOnly=false;k.focus();k.select();k.setSelectionRange(0,1e7);
    try{ok=document.execCommand('copy')}catch(x){}k.readOnly=true;k.blur();
    t.textContent=ok?'Kopiert ✓ – jetzt in den Chat einfügen':'Bitte ins Feld tippen, lange drücken → Alles auswählen → Kopieren'
  }
});
open('/').catch(fail)
})();
"""
        const val TAG = "PhoneSetup"
        const val PORT = 8095
        /** Groß genug für eine Sicherung mit vielen Favoriten. */
        const val MAX_BODY = 8 * 1024 * 1024
        const val MAX_CLIENTS = 4
        const val MAX_FAILURES = 5
    }
}
