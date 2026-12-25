package de.ayutv.data.net

import okhttp3.Authenticator
import okhttp3.Interceptor
import java.io.IOException
import java.net.InetSocketAddress
import java.net.PasswordAuthentication
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

enum class ProxyMode(val label: String) {
    OFF("Aus"),
    ALL("Alle Verbindungen"),
    SELECTED("Nur ausgewählte Playlists"),
}

enum class ProxyType(val label: String) {
    HTTP("HTTP"),
    SOCKS5("SOCKS5"),
}

/** Welche Proxys DnA-TV nutzt, solange der Proxy an ist ([ProxyMode]). */
enum class ProxyRoute(val label: String) {
    FIRST("Nur Proxy 1"),
    SECOND("Nur Proxy 2"),
    /** Kette: DnA-TV → Proxy 1 → Proxy 2 → Anbieter ([ProxyChain]). */
    CHAIN("Proxy 1 + Proxy 2"),
}

/** Ein Proxy: Art, Adresse und Anmeldung. */
data class ProxyHop(
    val type: ProxyType = ProxyType.HTTP,
    val host: String = "",
    val port: Int = 0,
    val user: String = "",
    val password: String = "",
    /** „Proxy 1“ oder „Proxy 2“ (für Meldungen). */
    val name: String = "",
) {
    val complete: Boolean get() = host.isNotBlank() && port in 1..65535

    fun toProxy(): Proxy = Proxy(
        if (type == ProxyType.SOCKS5) Proxy.Type.SOCKS else Proxy.Type.HTTP,
        InetSocketAddress.createUnresolved(host.trim(), port),
    )

    /** Ohne Passwort (Protokolle, Fehlerberichte). */
    override fun toString(): String =
        (if (name.isNotEmpty()) "$name: " else "") + "${type.label} ${host.trim()}:$port" + if (user.isNotEmpty()) " mit Anmeldung" else ""
}

data class ProxyConfig(
    val mode: ProxyMode = ProxyMode.OFF,
    /** Proxy 1: Art, Adresse, Port, Anmeldung. */
    val type: ProxyType = ProxyType.HTTP,
    val host: String = "",
    val port: Int = 0,
    val user: String = "",
    val password: String = "",
    /** Playlists (IDs), deren Verbindungen über den Proxy laufen ([ProxyMode.SELECTED]). */
    val playlists: Set<Long> = emptySet(),
    /** Nur Proxy 1, nur Proxy 2 oder beide hintereinander. */
    val route: ProxyRoute = ProxyRoute.FIRST,
    /** Proxy 2. */
    val second: ProxyHop = ProxyHop(),
) {
    /** Proxy 1 (die Felder oben). */
    val first: ProxyHop get() = ProxyHop(type, host.trim(), port, user, password, "Proxy 1")

    /** Proxy 2. */
    val secondHop: ProxyHop get() = second.copy(host = second.host.trim(), name = "Proxy 2")

    /** Die Proxys des gewählten Wegs der Reihe nach: Proxy 1, Proxy 2 oder Proxy 1 → Proxy 2. */
    val hops: List<ProxyHop>
        get() = when (route) {
            ProxyRoute.FIRST -> listOf(first)
            ProxyRoute.SECOND -> listOf(secondHop)
            ProxyRoute.CHAIN -> listOf(first, secondHop)
        }

    /** Namen dazu: „Proxy 1“, „Proxy 2“. */
    val names: List<String> get() = hops.map { it.name }

    /** „Proxy 1“, „Proxy 2“ oder „Proxy 1 → Proxy 2“. */
    val label: String get() = names.joinToString(" → ")

    /** Alle Proxys des gewählten Wegs eingetragen (auch testbar, solange der Proxy aus ist). */
    val complete: Boolean get() = hops.all { it.complete }
    val active: Boolean get() = mode != ProxyMode.OFF && complete

    /** Die Kette ist in Betrieb: Verbindungen laufen über Proxy 1 und dann Proxy 2. */
    val chained: Boolean get() = active && route == ProxyRoute.CHAIN

    /** Der eine Proxy (nur Proxy 1 oder nur Proxy 2), null bei der Kette. */
    val single: ProxyHop? get() = hops.singleOrNull()

    /** Was für den gewählten Weg noch fehlt, z. B. „Proxy 2: Adresse und Port fehlen“; null = vollständig. */
    val missing: String?
        get() = names.zip(hops).filter { !it.second.complete }.map { it.first }
            .takeIf { it.isNotEmpty() }?.joinToString(" und ", postfix = ": Adresse und Port fehlen")

    /** Für OkHttp (ein Proxy; die Kette läuft über [ProxyChain.Relay]). */
    fun toProxy(): Proxy = hops.first().toProxy()
}

/**
 * Proxy nur für DnA-TV (keine VPN-App nötig): Alle Verbindungen laufen über den gemeinsamen OkHttp-Client,
 * dort entscheidet [selector] je Server, ob es über den Proxy geht. Bei „Nur ausgewählte Playlists“ sind das
 * die Server dieser Playlists und die, auf die sie weiterleiten (Lastverteiler der Anbieter). Geräte im
 * Heimnetz (Handy-Fernbedienung) laufen nie über den Proxy.
 *
 * Weg je nach [ProxyRoute]: nur Proxy 1, nur Proxy 2 oder beide als Kette – dann geht jede dieser Verbindungen über
 * Proxy 1 und dann Proxy 2 ([ProxyChain]); OkHttp spricht dafür den lokalen Eingang der Kette an.
 *
 * Fällt der Proxy aus, geht nichts heimlich direkt raus: OkHttp bekommt nur den Proxy als Weg, die Verbindung
 * scheitert, und [lastFailure] sagt dem Player, warum. Dasselbe gilt für jedes Glied der Kette.
 */
object AppProxy {
    @Volatile private var config: ProxyConfig? = null
    @Volatile private var hosts: Set<String> = emptySet()
    private val learned: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val loaded = CountDownLatch(1)
    /** Eingang der Kette (nur solange die Kette in Betrieb ist). */
    @Volatile private var relay: ProxyChain.Relay? = null

    /** [byProxy]: Liegt es am Proxy (dann sagt es auch der Player), oder schweigt nur der Server dahinter? */
    class Failure(val at: Long, val message: String, val byProxy: Boolean = true)

    /** Letzter Fehler am Proxy (nicht erreichbar, Anmeldung abgelehnt). */
    @Volatile var lastFailure: Failure? = null
        private set

    val current: ProxyConfig get() = config ?: ProxyConfig()

    /** Die Einstellungen sind da (auch „kein Proxy“ ist eine). */
    val configured: Boolean get() = config != null

    /** Neue Einstellungen; [playlistHosts] = Server der gewählten Playlists (nur bei [ProxyMode.SELECTED]). */
    fun configure(next: ProxyConfig, playlistHosts: Set<String>) {
        val changed = next != config
        hosts = playlistHosts.map { it.lowercase() }.toSet()
        if (changed) {
            learned.clear()
            lastFailure = null
        }
        config = next
        // Kette aus: Eingang schließen (laufende Verbindungen laufen über ihn zu Ende).
        if (!next.chained) synchronized(this) {
            relay?.close()
            relay = null
        }
        loaded.countDown()
    }

    /**
     * Weg über die Kette: der lokale Eingang ([ProxyChain.Relay]). Startet er nicht, ein Weg ins Leere – die
     * Verbindung scheitert, statt direkt rauszugehen.
     */
    private fun chainRoute(): Proxy {
        relay?.takeIf { it.isOpen }?.let { return it.proxy }
        synchronized(this) {
            relay?.takeIf { it.isOpen }?.let { return it.proxy }
            return try {
                ProxyChain.Relay({ current.takeIf { it.chained }?.hops.orEmpty() }) { fail(it) }.also { relay = it }.proxy
            } catch (e: IOException) {
                fail("Proxy-Kette startet nicht (${e.message ?: e.javaClass.simpleName})")
                NOWHERE
            }
        }
    }

    /** Gibt es nicht (Endung .invalid): Verbindungen darüber scheitern sicher. */
    private val NOWHERE = Proxy(Proxy.Type.SOCKS, InetSocketAddress.createUnresolved("proxy-kette.invalid", 9))

    /** Läuft eine Verbindung zu [host] über den Proxy? */
    fun proxies(host: String?): Boolean {
        val c = config ?: return false
        if (!c.active || host.isNullOrBlank() || isLocal(host)) return false
        val h = host.lowercase()
        if (c.hops.any { h == it.host.lowercase() }) return false
        // Untertitel und Übersetzung nie über den Proxy: Er ist für den IPTV-Anbieter da. Über ihn dauerte jede Suche,
        // jeder Download und jede DeepL-Zeile länger, und bei Zeitüberschreitungen am Proxy (Kurzbericht 21.11.) kamen
        // die Untertitel erst nach Minuten oder gar nicht.
        if (isSubtitleService(h)) return false
        return when (c.mode) {
            ProxyMode.OFF -> false
            ProxyMode.ALL -> true
            ProxyMode.SELECTED -> h in hosts || h in learned
        }
    }

    /** Für OkHttp: der Proxy als einziger Weg (kein Ausweichen auf direkt) oder direkt. */
    val selector: ProxySelector = object : ProxySelector() {
        override fun select(uri: URI?): List<Proxy> {
            // Gleich nach dem Start: auf die Einstellungen warten, damit nichts vorher direkt rausgeht. Sie kommen immer
            // (auch bei einem Fehler, siehe AppContainer), auf einem beschäftigten Stick aber nicht unbedingt in 5 Sekunden.
            if (config == null) runCatching { loaded.await(30, TimeUnit.SECONDS) }
            val c = config
            return when {
                c == null || !proxies(uri?.host) -> listOf(Proxy.NO_PROXY)
                c.chained -> listOf(chainRoute())
                else -> listOf(c.toProxy())
            }
        }

        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {
            // Selbst abgebrochen (Umschalten, Neustart des Streams): kein Fehler des Proxys. Sonst hieß es fälschlich
            // „Proxy nicht erreichbar (Socket closed)“, und der eigentliche Grund ging unter.
            val text = ioe?.message.orEmpty()
            if (text.contains("closed", ignoreCase = true) || text.contains("canceled", ignoreCase = true) || ioe is java.io.InterruptedIOException && text.isEmpty()) return
            if (config?.active != true) return
            val target = uri?.host?.lowercase()
            // OkHttp meldet hier auch, wenn die Verbindung stand und danach keine Antwort kam („timeout“). Bei SOCKS ist der Proxy
            // dann nachweislich da, und der Server dahinter schweigt – im Kurzbericht 23.12. stand trotzdem „Proxy 1 nicht
            // erreichbar (timeout)“, und im Player hieß es, man solle die Proxy-Einstellungen prüfen.
            val name = config?.label ?: "Proxy"
            // Beim Lesen laufen zwei gleich lange Uhren: OkHttp sagt „timeout“, die Verbindung selbst „Read timed out“ – wer zuerst
            // kommt, ist Zufall. Ein stummer Proxy meldet sich schon beim Verbinden („Connect timed out“).
            val silent = ioe is java.net.SocketTimeoutException && (text.equals("timeout", ignoreCase = true) || text.equals("Read timed out", ignoreCase = true))
            if (silent || text.startsWith("unexpected end of stream")) {
                if (config?.chained == true || config?.single?.type == ProxyType.SOCKS5) fail("${target ?: "Das Ziel"} antwortet nicht ($name ist erreichbar)", byProxy = false)
                else fail("keine Antwort über $name" + (target?.let { " · Ziel $it" } ?: ""))
                return
            }
            // Kette: Der Eingang hat schon genau gemeldet, welcher Proxy scheiterte und warum.
            ProxyChain.relayAt(sa)?.let { r ->
                if (System.currentTimeMillis() - r.lastErrorAt > 15_000) {
                    fail("Proxy-Kette: keine Verbindung (${ioe?.message ?: "keine Antwort"})" + (target?.let { " · Ziel $it" } ?: ""))
                }
                return
            }
            // SOCKS-Antwort 2: Der Proxy ist erreichbar, lässt aber dieses Ziel nicht zu (Regel beim Proxy-Anbieter).
            // Kurzbericht 28.11. hieß das „Proxy nicht erreichbar (SOCKS: Connection not allowed by ruleset)“ – ohne
            // Ziel war nicht zu sehen, welcher Server (Anbieter, TV-Guide, Bilder, Updates) gesperrt ist.
            if (text.contains("not allowed by ruleset", ignoreCase = true)) {
                fail("$name sperrt das Ziel ${target ?: "?"} (Regel des Proxys)")
            } else {
                fail("$name nicht erreichbar (${ioe?.message ?: "keine Antwort"})" + (target?.let { " · Ziel $it" } ?: ""))
            }
        }
    }

    /** HTTP-Proxy mit Anmeldung (Antwort 407). Bei der Kette meldet sich [ProxyChain] selbst an. */
    val authenticator = Authenticator { _, response ->
        val c = config ?: return@Authenticator null
        val hop = c.single ?: return@Authenticator null
        if (response.code != 407) return@Authenticator null
        if (hop.user.isEmpty()) {
            fail("${c.label} verlangt eine Anmeldung (Benutzer und Passwort eintragen)")
            return@Authenticator null
        }
        // Schon mit Anmeldung abgelehnt: falsche Zugangsdaten, nicht endlos wiederholen.
        if (response.request.header("Proxy-Authorization") != null && response.challenges().none { it.scheme == "OkHttp-Preemptive" }) {
            fail("${c.label} lehnt die Anmeldung ab (Benutzer oder Passwort falsch)")
            return@Authenticator null
        }
        response.request.newBuilder().header("Proxy-Authorization", basic(hop)).build()
    }

    /**
     * Netzwerk-Interceptor: meldet sich bei einfachem HTTP über einen HTTP-Proxy gleich an (sonst kostet jedes
     * Video-Stück eine abgelehnte Anfrage) und merkt sich Weiterleitungen gewählter Playlists auf andere Server.
     */
    val interceptor = Interceptor { chain ->
        var request = chain.request()
        val c = config
        // Bei aktivem Proxy: identifizierenden User-Agent durch einen generischen ersetzen
        if (c != null && c.active && proxies(request.url.host)) {
            val ua = request.header("User-Agent")
            if (ua == null || ua.contains("DnATV", ignoreCase = true) || ua.contains("ExoPlayer", ignoreCase = true)) {
                request = request.newBuilder()
                    .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")
                    .build()
            }
        }
        val route = chain.connection()?.route()
        val hop = c?.single
        if (hop != null && hop.user.isNotEmpty() && route?.proxy?.type() == Proxy.Type.HTTP && !request.isHttps &&
            request.header("Proxy-Authorization") == null
        ) {
            request = request.newBuilder().header("Proxy-Authorization", basic(hop)).build()
        }
        val response = chain.proceed(request)
        if (c?.mode == ProxyMode.SELECTED && response.isRedirect && proxies(request.url.host)) {
            response.header("Location")?.let { request.url.resolve(it)?.host }?.let { target ->
                if (!isLocal(target)) learned += target.lowercase()
            }
        }
        if (route?.proxy?.type() == Proxy.Type.HTTP && response.code == 407) fail("${c?.label ?: "Proxy"} lehnt die Anmeldung ab (Benutzer oder Passwort falsch)")
        response
    }

    /** SOCKS5 mit Anmeldung: Java fragt die Zugangsdaten über den systemweiten Authenticator ab. */
    val socksAuthenticator = object : java.net.Authenticator() {
        override fun getPasswordAuthentication(): PasswordAuthentication? {
            // Eingang der Kette auf diesem Gerät: dessen zufällige Anmeldung.
            if (requestingProtocol?.startsWith("SOCKS", ignoreCase = true) == true) {
                ProxyChain.credentialsFor(requestingHost, requestingSite, requestingPort)?.let { return it }
            }
            val hop = config?.single ?: return null
            if (hop.type != ProxyType.SOCKS5 || hop.user.isEmpty()) return null
            if (requestingProtocol?.startsWith("SOCKS", ignoreCase = true) != true) return null
            if (!requestingHost.equals(hop.host, ignoreCase = true)) return null
            return PasswordAuthentication(hop.user, hop.password.toCharArray())
        }
    }

    /** Fehler in der letzten halben Minute (für die Meldung im Player). */
    fun recentFailure(now: Long = System.currentTimeMillis()): String? =
        lastFailure?.takeIf { it.byProxy && now - it.at < 30_000 }?.message

    private fun fail(message: String, byProxy: Boolean = true) {
        lastFailure = Failure(System.currentTimeMillis(), message, byProxy)
    }

    private fun basic(hop: ProxyHop) = okhttp3.Credentials.basic(hop.user, hop.password)

    /** Verbindungen, die gerade über die Kette laufen (für die Stream-Info); null = Kette nicht in Betrieb. */
    fun chainTunnels(): Int? = relay?.takeIf { it.isOpen && current.chained }?.tunnels

    /** Eingetippte Proxy-Adresse zerlegen: „host:port“, auch mit „http://“ oder „socks5://“ davor; Port null = nicht genannt. */
    fun hostAndPort(typed: String): Pair<String, Int?> {
        val address = typed.trim().substringAfter("://").trimEnd('/')
        return address.substringBeforeLast(':').trim() to address.substringAfterLast(':', "").trim().toIntOrNull()
    }

    /** Server einer Adresse (ohne Port und Zugangsdaten), klein geschrieben; null bei Unsinn. */
    fun hostOf(url: String?): String? {
        val text = url?.trim().orEmpty()
        if (text.isEmpty()) return null
        val withScheme = if ("://" in text) text else "http://$text"
        val afterScheme = withScheme.substringAfter("://")
        val authority = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#').substringAfterLast('@')
        val host = if (authority.startsWith("[")) authority.substringAfter('[').substringBefore(']') else authority.substringBefore(':')
        return host.lowercase().takeIf { it.isNotBlank() }
    }

    /** Heimnetz und Gerät selbst: nie über den Proxy (Handy-Fernbedienung, Übersetzung per Handy). */
    /** OpenSubtitles (Suche, Anmeldung, Downloads) und DeepL. */
    fun isSubtitleService(host: String): Boolean {
        val h = host.lowercase()
        return SUBTITLE_SERVICES.any { h == it || h.endsWith(".$it") }
    }

    private val SUBTITLE_SERVICES = listOf("opensubtitles.com", "opensubtitles.org", "deepl.com")

    fun isLocal(host: String): Boolean {
        val h = host.lowercase().trim('[', ']')
        if (h == "localhost" || h.endsWith(".local") || h.endsWith(".lan") || h.endsWith(".home") || h.endsWith(".fritz.box")) return true
        if (':' in h) return h == "::1" || h.startsWith("fe80") || h.startsWith("fc") || h.startsWith("fd")
        val parts = h.split('.').map { it.toIntOrNull() ?: return false }
        if (parts.size != 4 || parts.any { it !in 0..255 }) return false
        val (a, b) = parts[0] to parts[1]
        return a == 10 || a == 127 || (a == 192 && b == 168) || (a == 172 && b in 16..31) || (a == 169 && b == 254) || a == 0
    }
}
