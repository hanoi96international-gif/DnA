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
    /** HTTP-Proxy, zu dem die Verbindung mit TLS verschlüsselt ist. */
    HTTPS("HTTPS (verschlüsselt)"),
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
    /** Auch Untertitel (OpenSubtitles) und Übersetzung (DeepL). Aus: diese beiden direkt, sie sehen dann die eigene Adresse. */
    val subtitles: Boolean = true,
    /** Auch die Videos. Aus: Der Player verbindet sich selbst direkt; hier steht es nur, damit [ProviderTls] den Weg richtig beurteilt. */
    val streams: Boolean = true,
    /** „Nur verschlüsselt“ mit VPN: auch einen Proxy benutzen, der nur offen spricht ([AppProxy.resting]). */
    val evenOpen: Boolean = false,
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

    /** Über den eigenen Eingang ([ProxyChain.Relay]): die Kette, und jeder verschlüsselte Proxy (den kann OkHttp nicht selbst). */
    val relayed: Boolean get() = active && (route == ProxyRoute.CHAIN || hops.any { it.type == ProxyType.HTTPS })

    /** Die eigene Leitung bis zum ersten Proxy ist verschlüsselt. */
    val encrypted: Boolean get() = active && hops.first().type == ProxyType.HTTPS

    /** Der letzte Proxy bekommt alles mit TLS: Nur sein Stück bis zum Server kann noch lesbar sein, auch wenn einer davor offen spricht. */
    val exitEncrypted: Boolean get() = active && hops.last().type == ProxyType.HTTPS

    /** Mindestens ein Proxy des Wegs spricht nur offen (HTTP, SOCKS5). */
    val open: Boolean get() = active && hops.any { it.type != ProxyType.HTTPS }

    /**
     * Gehört zu „Nur verschlüsselt“: Ein Proxy der Art HTTP oder SOCKS5 bekommt Anmeldung und Ziel offen, auch wenn der Inhalt über HTTPS läuft.
     * null: Das trifft auf keinen zu.
     */
    val openSignIn: String?
        get() = names.zip(hops).filter { it.second.type != ProxyType.HTTPS }.takeIf { active && it.isNotEmpty() }?.let { open ->
            "Achtung: " + open.joinToString(" und ") { "${it.first} (${it.second.type.label})" } + (if (open.size > 1) " bekommen" else " bekommt") +
                " deine Anmeldung und das Ziel jeder Verbindung lesbar. Ohne Ausnahme verschlüsselt ist es nur ohne Proxy oder mit der Art „HTTPS“."
        }

    /** Der eine Proxy (nur Proxy 1 oder nur Proxy 2), null bei der Kette. */
    val single: ProxyHop? get() = hops.singleOrNull()

    /** Was für den gewählten Weg noch fehlt, z. B. „Proxy 2: Adresse und Port fehlen“; null = vollständig. */
    val missing: String?
        get() = names.zip(hops).filter { !it.second.complete }.map { it.first }
            .takeIf { it.isNotEmpty() }?.joinToString(" und ", postfix = ": Adresse und Port fehlen")

    /** Für OkHttp (ein Proxy; die Kette läuft über [ProxyChain.Relay]). */
    fun toProxy(): Proxy = hops.first().toProxy()

    /** Erkennt den Weg ins Internet wieder, ohne ihn zu verraten: „direkt“ oder eine Prüfsumme (Proxys, wofür sie gelten; nie ein Passwort). */
    internal val fingerprint: String
        get() = if (mode == ProxyMode.OFF) "direkt" else java.security.MessageDigest.getInstance("SHA-256")
            .digest(listOf(mode, complete, ProxyCheck.key(hops), streams, if (mode == ProxyMode.SELECTED) playlists.sorted() else "").joinToString("|").toByteArray())
            .take(8).joinToString("") { "%02x".format(it) }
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
    /** Einstellung „Proxys ohne Verschlüsselung“ (Fire TV und Windows). */
    const val REST_TEXT = "HTTP und SOCKS5 übertragen offen. „Ruhen“: Läuft dein VPN, geht alles ohne Umweg über den Proxy. Der VPN-Server holt Sender und Filme direkt " +
        "beim Anbieter und verschlüsselt sie sofort; deine eigene Adresse sieht niemand. „Benutzen“: Listen und Abruf laufen verschlüsselt über den " +
        "Proxy. Videos ohne HTTPS holt trotzdem der VPN-Server, wenn der Anbieter ihn dort zulässt; sonst kommen sie über den Proxy und sind bis zum VPN lesbar. Nur nötig, wenn der Anbieter die Adresse deines VPN nicht zulässt. Mit „Durchgehend“ ruhen sie immer, mit der Art „HTTPS“ nie."

    @Volatile private var config: ProxyConfig? = null
    @Volatile private var hosts: Set<String> = emptySet()
    /** Ruhten die Proxys, als zuletzt jemand fragte ([sameWay])? */
    @Volatile private var rested = false

    /**
     * Die Proxys ruhen: „Nur verschlüsselt“ ist an, ohne VPN geht nichts hinaus, und mindestens einer spricht nur offen (HTTP, SOCKS5). Was der
     * Anbieter ohne HTTPS schickt, bekäme sonst zuerst der Proxy, und der gäbe es offen an den nächsten und an den VPN-Server weiter (Kurzbericht
     * 30.12.: Anbieter → Österreich → Frankreich → VPN). So holt es der VPN-Server selbst und verschlüsselt es sofort. Auch Anmeldung und Ziele
     * stehen dann nirgends mehr offen. Die eigene Adresse sieht weiter niemand: Dafür sorgt die Sperre des VPN ([Gate.required]).
     */
    val resting: Boolean get() = config?.let { rests(it, ProviderTls.level) } == true

    /** Ruhten sie mit diesen Einstellungen? Für die Anzeige, denn dort gelten sie einen Augenblick früher. Mit „Durchgehend“ hilft auch [ProxyConfig.evenOpen] nicht. */
    fun rests(c: ProxyConfig, level: OnlyEncrypted): Boolean =
        level != OnlyEncrypted.OFF && c.open && (!c.evenOpen || level == OnlyEncrypted.THROUGHOUT) && gate?.required == true

    /** „Durchgehend“, aber ohne VPN blieben nur Proxys, die offen übertragen: Dann geht gar nichts hinaus. Der Grund, null: Es darf. */
    private fun stoppedOpen(c: ProxyConfig, host: String?): String? =
        if (!ProviderTls.strict || !c.open || gate?.required == true || !wanted(c, host)) null
        else "${c.label} überträgt unverschlüsselt, und „Nur verschlüsselt“ steht auf „Durchgehend“. Schalte ein VPN ein oder nimm die Art „HTTPS“ (Einstellungen → Netz & Daten)"

    /** Darf die App [c] ausprobieren (Proxy-Prüfung, Speedtest)? Auch dabei ginge die Anmeldung offen hinaus. Der Grund, null: Ja. */
    internal fun notTried(c: ProxyConfig): String? =
        if (c.hops.all { it.type == ProxyType.HTTPS } || ProviderTls.level == OnlyEncrypted.OFF || !ProviderTls.strict && (c.evenOpen || gate?.required != true)) null
        else "${c.label} nicht geprüft: Seine Anmeldung ginge unverschlüsselt hinaus, und „Nur verschlüsselt“ ist an"

    /** Startet ein Sender oder Film nicht: Manche Anbieter lassen die Adressen von VPNs nicht zu. Bei wem die Proxys ruhen, der soll das wissen. */
    val restHint: String
        get() = if (!resting) "" else ". Lässt der Anbieter dein VPN nicht zu? Einstellungen → Netz & Daten → Proxy → „Proxys ohne Verschlüsselung“ auf „Benutzen“"

    /** Ruht der Proxy, über den Videos von [host] sonst liefen? */
    fun restsFor(host: String?): Boolean = resting && config?.let { it.active && it.streams && wanted(it, host) } == true

    /** Der Weg ist ein anderer als eben: Verbindungen von vorher nicht weiterverwenden. */
    @Volatile var onNewWay: () -> Unit = {}

    /** Ändert das VPN oder „Nur verschlüsselt“ etwas daran, ob die Proxys ruhen? Vor jeder Anfrage gefragt. */
    internal fun sameWay() {
        val now = resting
        if (now == rested) return
        synchronized(this) {
            if (now == rested) return
            rested = now
        }
        de.ayutv.player.dna.engine.VpnRefusal.forget()
        BesideWay.forget()
        config?.let { ProviderTls.wayIs(wayOf(it)) }
        if (config != null) onNewWay()
    }

    private fun wayOf(c: ProxyConfig) = if (rested) "vpn" else c.fingerprint
    private val learned: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val loaded = CountDownLatch(1)
    /** Eingang der Kette (nur solange die Kette in Betrieb ist). */
    @Volatile private var relay: ProxyChain.Relay? = null

    /** [byProxy]: Liegt es am Proxy (dann sagt es auch der Player), oder schweigt nur der Server dahinter? */
    class Failure(val at: Long, val message: String, val byProxy: Boolean = true, val byGate: Boolean = false)

    /**
     * Versuch, ob es auf einem Server („name:port“) HTTPS gibt ([ProviderTls]). Ein Nein ist da keine Störung: Sonst stand im Player und im
     * Bericht „Proxy 1 …: Verbindung abgelehnt“, obwohl der Sender einen ganz anderen Grund hatte.
     */
    internal class Trial {
        /** Die Antwort eines Proxys kommt manchmal erst, wenn der Versuch schon aufgegeben ist. */
        @Volatile var until = Long.MAX_VALUE
        /** Schon der Weg dorthin war gestört, der Versuch sagt also nichts über den Server. */
        @Volatile var wayBroken = false
        /** Aufgegeben, bevor alles geantwortet hatte: Was danach noch kommt, gehört dazu und ist keine Störung. */
        @Volatile var gaveUp = false
    }
    private val trials = ConcurrentHashMap<String, Trial>()

    internal inline fun <T> trying(host: String, port: Int, attempt: (Trial) -> T): T {
        trials.values.removeIf { it.until < System.currentTimeMillis() }
        val trial = Trial()
        trials["$host:$port"] = trial
        return try {
            attempt(trial).also { if (!trial.gaveUp) trials.remove("$host:$port", trial) }
        } finally {
            trial.until = System.currentTimeMillis() + 20_000
        }
    }

    /** Gehört der Fehler zu einem [Trial]? Dann nur dort vermerken. [late]: Es kann auch ein schon aufgegebener sein. */
    private fun onlyTrying(target: String, wayBroken: Boolean, late: Boolean = false): Boolean {
        val trial = trials[target]?.takeIf { it.until > if (late) System.currentTimeMillis() else Long.MAX_VALUE - 1 } ?: return false
        if (wayBroken) trial.wayBroken = true
        return true
    }

    /** Ziele („name:port“), zu denen ein Proxy die Verbindung ausdrücklich nicht zuließ, und wann. */
    private val denials = ConcurrentHashMap<String, Long>()

    /** Hat eben ein Proxy den Weg dorthin gesperrt? Aus der Fehlermeldung allein geht das nicht immer hervor. */
    internal fun denied(host: String, port: Int): Boolean = denials["$host:$port"]?.let { System.currentTimeMillis() - it < 15_000 } == true

    /** Letzter Fehler am Proxy (nicht erreichbar, Anmeldung abgelehnt). */
    @Volatile var lastFailure: Failure? = null
        private set

    val current: ProxyConfig get() = config ?: ProxyConfig()

    /** Die Einstellungen sind da (auch „kein Proxy“ ist eine). */
    val configured: Boolean get() = config != null

    /** Alles läuft über den Proxy: Dann fragt auch kein Test einen fremden Dienst mit der eigenen Adresse. */
    val hidesAddress: Boolean get() = config?.let { it.active && it.mode == ProxyMode.ALL } == true && !resting

    /** Neue Einstellungen; [playlistHosts] = Server der gewählten Playlists (nur bei [ProxyMode.SELECTED]). */
    fun configure(next: ProxyConfig, playlistHosts: Set<String>) {
        val changed = next != config
        hosts = playlistHosts.map { it.lowercase() }.toSet()
        if (changed) {
            learned.clear()
            de.ayutv.player.dna.engine.VpnRefusal.forget()
            BesideWay.forget()
            denials.clear()
            lastFailure = null
        }
        for (hop in listOf(next.first, next.secondHop)) de.ayutv.data.Redaction.name(hop.host, hop.name)
        config = next
        rested = resting
        ProviderTls.wayIs(wayOf(next))
        // Kette aus: Eingang schließen (laufende Verbindungen laufen über ihn zu Ende).
        if (!viaRelay(next)) synchronized(this) {
            relay?.close()
            relay = null
        }
        loaded.countDown()
    }

    /**
     * Über den eigenen Eingang? Immer bei [ProxyConfig.relayed]. Solange es durch ein VPN gehen soll, auch bei einem einzelnen SOCKS5-Proxy: Den
     * erreicht sonst Java selbst, ohne [sockets]. Riss das VPN während einer Anfrage ab, wiederholte OkHttp sie sofort, und der Proxy sah die
     * eigene Adresse.
     */
    private fun viaRelay(c: ProxyConfig): Boolean = c.relayed || c.active && c.single?.type == ProxyType.SOCKS5 && gate?.holds == true

    /**
     * Weg über die Kette: der lokale Eingang ([ProxyChain.Relay]). Startet er nicht, ein Weg ins Leere – die
     * Verbindung scheitert, statt direkt rauszugehen.
     */
    private fun chainRoute(): Proxy {
        relay?.takeIf { it.isOpen }?.let { return it.proxy }
        synchronized(this) {
            relay?.takeIf { it.isOpen }?.let { return it.proxy }
            return try {
                ProxyChain.Relay({ current.takeIf { it.active }?.hops.orEmpty() }) { target, e ->
                    if (e.beyond && (e.reason == ProxyChain.Reason.DENIED || e.reason == ProxyChain.Reason.PROTOCOL)) denials[target] = System.currentTimeMillis()
                    if (!onlyTrying(target, wayBroken = !e.beyond, late = true)) fail(e.message.orEmpty(), byProxy = !e.byTarget)
                }.also { relay = it }.proxy
            } catch (e: IOException) {
                fail("${if (current.chained) "Proxy-Kette" else current.label} startet nicht (${e.message ?: e.javaClass.simpleName})")
                NOWHERE
            }
        }
    }

    /**
     * Sperre, ohne die nichts hinausgeht: der VPN-Tunnel der App ([SecureTunnel]) oder das VPN des Geräts ([DeviceVpn]). Ist es gerade
     * nicht da, scheitert jede Verbindung ins Internet, statt offen mit der eigenen Adresse zu laufen. Das Heimnetz ist nicht betroffen.
     */
    interface Gate {
        /** Ohne den Tunnel geht nichts hinaus. */
        val required: Boolean
        /** Solange er steht, bleiben Verbindungen darin – auch wenn er (noch) nicht Pflicht ist, wie in den ersten Sekunden mit einem neuen VPN. */
        val holds: Boolean get() = required
        /** Steht der Tunnel in diesem Augenblick? */
        fun isUp(): Boolean
        /** Dasselbe, wartet aber kurz, wenn er gerade aufgebaut wird. */
        fun awaitUp(timeoutMs: Long): Boolean
        /** Kommt eine Verbindung mit dieser eigenen Adresse aus dem Tunnel? */
        fun covers(local: java.net.InetAddress?): Boolean
        /** Eigene Adresse im Tunnel für eine Verbindung zu [target]. null: Er führt nicht dorthin (manches VPN kann nur IPv4 und lässt IPv6 an sich vorbei). */
        fun source(target: java.net.InetAddress): java.net.InetAddress?
        /** Verbindung fest an den Tunnel binden: Reißt er ab, verlässt auch kein Paket von ihr mehr das Gerät. */
        fun hold(socket: java.net.Socket) = Unit
        fun hold(socket: java.net.DatagramSocket) = Unit
        /** Namensdienste hinter dem Tunnel. */
        val nameServers: List<java.net.InetAddress> get() = emptyList()
        val problem: String
    }

    @Volatile var gate: Gate? = null

    /** Vor dem Verbinden: ohne Tunnel gar nicht erst versuchen. */
    internal fun requireGate(host: String) {
        val g = gate?.takeIf { it.required } ?: return
        if (isLocal(host)) return
        if (g.awaitUp(GATE_WAIT_MS)) {
            // Es ist wieder da: Was jetzt noch scheitert, liegt nicht mehr daran.
            if (lastFailure?.byGate == true) lastFailure = null
            return
        }
        fail(g.problem, byGate = true)
        throw IOException(g.problem)
    }

    /**
     * Nach dem Verbinden, bevor etwas gesendet wird: Fiel der Tunnel genau dazwischen aus, liefe die Verbindung an ihm vorbei. [toLocal]: Sie
     * führt nur zu einem Proxy auf diesem Gerät (eigener Eingang, den Weg nach draußen hat [ProxyChain] geprüft) oder im Heimnetz.
     */
    internal fun checkGate(host: String, socket: java.net.Socket?, toLocal: Boolean = false) {
        val g = gate?.takeIf { it.required } ?: return
        if (isLocal(host) || (toLocal || g.covers(socket?.localAddress)) && g.isUp()) return
        runCatching { socket?.close() }
        fail(g.problem, byGate = true)
        throw IOException(g.problem)
    }

    /**
     * Jede Verbindung fragt unmittelbar vor dem Verbinden noch einmal die Sperre. Der [selector] allein genügt nicht: Wo „direkt“ eingestellt
     * ist oder eine Anfrage wiederholt wird, fragt ihn niemand, und einen Namen zu suchen dauert manchmal Sekunden. Absender ist immer die
     * Adresse des VPN: Fällt es genau jetzt aus, kommt über das WLAN keine Verbindung zustande.
     */
    val sockets: javax.net.SocketFactory = object : javax.net.SocketFactory() {
        override fun createSocket(): java.net.Socket = GatedSocket()
        override fun createSocket(host: String?, port: Int) = createSocket(find(host), port)
        override fun createSocket(host: java.net.InetAddress?, port: Int) = createSocket().apply { connect(InetSocketAddress(host, port)) }
        override fun createSocket(host: String?, port: Int, local: java.net.InetAddress?, localPort: Int) = createSocket(find(host), port, local, localPort)
        override fun createSocket(host: java.net.InetAddress?, port: Int, local: java.net.InetAddress?, localPort: Int) =
            createSocket().apply { bind(InetSocketAddress(local, localPort)); connect(InetSocketAddress(host, port)) }
        /** Auch der Name nie über das Gerät. */
        private fun find(host: String?) = SecureDns.lookup(host.orEmpty()).first()
    }

    private class GatedSocket : java.net.Socket(Proxy.NO_PROXY) {
        override fun connect(endpoint: SocketAddress?, timeout: Int) {
            val target = endpoint as? InetSocketAddress
            val host = target?.address?.hostAddress ?: target?.hostString.orEmpty()
            requireGate(host)
            val g = gate?.takeIf { it.holds && !isLocal(host) }
            if (g != null && target?.address != null) {
                val own = source(g, target.address)
                try {
                    bind(InetSocketAddress(own, 0))
                    g.hold(this)
                } catch (e: IOException) {
                    stopped(g, e)
                }
            }
            try {
                super.connect(endpoint, timeout)
            } catch (e: IOException) {
                // Fiel das VPN genau jetzt aus, liegt es nicht am Server.
                if (g != null && !g.isUp()) stopped(g, e)
                throw e
            }
            checkGate(host, this)
        }
    }

    /**
     * Mit welcher eigenen Adresse verlässt diese Verbindung das Gerät? Geht sie über den eigenen Eingang ([ProxyChain.Relay]), zählt dessen
     * Verbindung zum ersten Proxy. null: Das weiß die App nicht, etwa bei einem Proxy-Programm auf demselben Gerät.
     */
    internal fun ownAddress(socket: java.net.Socket): java.net.InetAddress? =
        socket.localAddress?.let { if (it.isLoopbackAddress) relay?.outside(socket.localPort) else it }

    /** UDP zum Namensdienst [server], nur durch das VPN, auch wenn dessen Adresse nach Heimnetz aussieht (das ist meistens so). */
    internal fun datagrams(server: InetSocketAddress): java.net.DatagramSocket {
        val g = gate ?: throw IOException("Kein VPN")
        val own = source(g, server.address)
        val socket = java.net.DatagramSocket(null as SocketAddress?)
        try {
            socket.bind(InetSocketAddress(own, 0))
            g.hold(socket)
            socket.connect(server)
            return socket
        } catch (e: IOException) {
            socket.close()
            stopped(g, e)
        }
    }

    private fun source(g: Gate, target: java.net.InetAddress): java.net.InetAddress =
        g.source(target) ?: IOException("Das VPN führt nicht zu dieser Adresse").let { e ->
            // Eben noch da, jetzt weg: Dann liegt es am Ausfall, nicht an der Adresse.
            if (g.isUp()) throw e else stopped(g, e)
        }

    private fun stopped(g: Gate, cause: IOException): Nothing {
        // Noch nicht Pflicht: nur dieser eine Versuch scheitert.
        if (!g.required) throw cause
        fail(g.problem, byGate = true)
        throw IOException(g.problem, cause)
    }

    private const val GATE_WAIT_MS = 15_000L

    /** Scheiterte die Wiedergabe von [url] eben daran, dass das VPN (oder der eigene Tunnel) weg ist? Dann ist am Sender oder Film nichts. */
    fun stoppedByGate(url: String?, now: Long = System.currentTimeMillis()): Boolean {
        val outside = url.orEmpty().startsWith("http", ignoreCase = true) && hostOf(url)?.let { !isLocal(it) } == true
        return outside && gate?.required == true && lastFailure?.let { it.byGate && now - it.at < 5_000 } == true
    }

    /** Fehlt gerade das VPN, ohne das nichts hinausgeht? Fragt nur nach, wartet nicht. */
    internal val gateClosed: Boolean get() = gate?.let { it.required && !it.isUp() } == true

    /** Dürfen Verbindungen gerade hinaus? Wartet kurz und stößt dabei den eigenen Tunnel an; nicht auf dem Haupt-Thread. */
    fun gateOpen(): Boolean = gate?.takeIf { it.required }?.awaitUp(GATE_WAIT_MS) ?: true

    /** Ein Proxy, den es nicht gibt, auf diesem Gerät: Verbindungen darüber scheitern sofort, ohne dass jemand nach einem Namen fragt. */
    private val NOWHERE = Proxy(Proxy.Type.SOCKS, InetSocketAddress(java.net.InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), 9))

    /** Läuft eine Verbindung zu [host] über den Proxy? */
    fun proxies(host: String?): Boolean {
        val c = config ?: return false
        return c.active && !resting && wanted(c, host)
    }

    /** Soll [host] nach den Einstellungen über den Proxy (auch wenn dort noch eine Angabe fehlt)? */
    private fun wanted(c: ProxyConfig, host: String?): Boolean {
        if (host.isNullOrBlank() || isLocal(host)) return false
        val h = host.lowercase()
        if (c.hops.any { h == it.host.lowercase() }) return false
        // Untertitel und Übersetzung am Proxy vorbei nur, wenn der Nutzer das so eingestellt hat (schneller bei einem langsamen Proxy).
        // Bis 0.74.9 gingen sie immer direkt: OpenSubtitles und DeepL kannten so die eigene Adresse samt Konto.
        if (!c.subtitles && isSubtitleService(h)) return false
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
            sameWay()
            // Ihr Name kann ab jetzt in jeder Fehlermeldung stehen: im Protokoll heißt der Server „Server 1“ usw.
            de.ayutv.data.Redaction.saw(uri?.host)
            return when {
                // Keine Einstellungen (dürfte nie vorkommen): lieber keine Verbindung als eine mit der eigenen Adresse.
                c == null -> listOf(if (isLocal(uri?.host.orEmpty())) Proxy.NO_PROXY else NOWHERE)
                runCatching { requireGate(uri?.host.orEmpty()) }.isFailure -> listOf(NOWHERE)
                // Proxy eingeschaltet, aber Adresse oder Port fehlen (etwa beim Durchschalten der Wege): sperren. Bis 0.74.9 ging bis dahin
                // alles direkt hinaus, mit der eigenen Adresse.
                c.mode != ProxyMode.OFF && !c.complete && wanted(c, uri?.host) -> {
                    fail(c.missing.orEmpty())
                    listOf(NOWHERE)
                }
                stoppedOpen(c, uri?.host) != null -> {
                    fail(stoppedOpen(c, uri?.host).orEmpty())
                    listOf(NOWHERE)
                }
                !proxies(uri?.host) || BesideWay.uses(uri?.scheme, uri?.host, uri?.port ?: -1) -> listOf(Proxy.NO_PROXY)
                viaRelay(c) -> listOf(chainRoute())
                else -> listOf(c.toProxy())
            }
        }

        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {
            // Selbst abgebrochen (Umschalten, Neustart des Streams): kein Fehler des Proxys. Sonst hieß es fälschlich
            // „Proxy nicht erreichbar (Socket closed)“, und der eigentliche Grund ging unter.
            val text = ioe?.message.orEmpty()
            // Gesperrt: Den Grund hat schon genannt, wer gesperrt hat.
            if (sa == NOWHERE.address()) return
            if (text.contains("closed", ignoreCase = true) || text.contains("canceled", ignoreCase = true) || ioe is java.io.InterruptedIOException && text.isEmpty()) return
            if (config?.active != true) return
            // In der Meldung steht nie der Server selbst, sondern „Anbieter 1“ (sie erscheint im Player und in Berichten).
            val target = uri?.host?.let(de.ayutv.data.Redaction::label)
            // OkHttp meldet hier auch, wenn die Verbindung stand und danach keine Antwort kam („timeout“). Bei SOCKS ist der Proxy
            // dann nachweislich da, und der Server dahinter schweigt – im Kurzbericht 23.12. stand trotzdem „Proxy 1 nicht
            // erreichbar (timeout)“, und im Player hieß es, man solle die Proxy-Einstellungen prüfen.
            val name = config?.label ?: "Proxy"
            // Beim Lesen laufen zwei gleich lange Uhren: OkHttp sagt „timeout“, die Verbindung selbst „Read timed out“ – wer zuerst
            // kommt, ist Zufall. Ein stummer Proxy meldet sich schon beim Verbinden („Connect timed out“).
            val silent = ioe is java.net.SocketTimeoutException && (text.equals("timeout", ignoreCase = true) || text.equals("Read timed out", ignoreCase = true))
            // „SOCKS: …“ ist eine Antwort des Proxys, er ist also erreichbar.
            val answered = text.startsWith("SOCKS")
            val address = uri?.let { "${it.host}:${if (it.port >= 0) it.port else if (it.scheme == "https") 443 else 80}" }
            if (address != null && onlyTrying(address, wayBroken = !answered && (ioe is java.net.ConnectException || text.contains("connect timed out", ignoreCase = true)))) return
            if (silent || text.startsWith("unexpected end of stream")) {
                if (config?.relayed == true || config?.single?.type == ProxyType.SOCKS5) fail("${target ?: "Das Ziel"} antwortet nicht ($name ist erreichbar)", byProxy = false)
                else fail("keine Antwort über $name" + (target?.let { " · Ziel $it" } ?: ""))
                return
            }
            // Kette: Der Eingang hat schon genau gemeldet, welcher Proxy scheiterte und warum.
            ProxyChain.relayAt(sa)?.let { r ->
                if (System.currentTimeMillis() - r.lastErrorAt > 15_000) {
                    fail("${if (config?.chained == true) "Proxy-Kette" else name}: keine Verbindung (${ioe?.message ?: "keine Antwort"})" + (target?.let { " · Ziel $it" } ?: ""))
                }
                return
            }
            // Kurzbericht 28.11. hieß es „Proxy nicht erreichbar (SOCKS: Connection not allowed by ruleset)“ – ohne Ziel war nicht zu sehen,
            // welcher Server (Anbieter, TV-Guide, Bilder, Updates) gesperrt ist.
            val there = target ?: "das Ziel"
            fun says(answer: String) = answered && text.contains(answer, ignoreCase = true)
            when {
                says("not allowed by ruleset") -> fail("$name sperrt das Ziel ${target ?: "?"} (Regel des Proxys)")
                says("connection refused") -> fail("$there lehnt die Verbindung ab ($name ist erreichbar)", byProxy = false)
                says("ttl expired") -> fail("$there antwortet nicht ($name ist erreichbar)", byProxy = false)
                says("unreachable") || says("general failure") -> fail("$name erreicht $there nicht")
                says("authentication failed") -> fail("$name lehnt die Anmeldung ab (Benutzer oder Passwort falsch)")
                says("no acceptable methods") -> fail("$name verlangt eine Anmeldung (Benutzer und Passwort eintragen)")
                else -> fail("$name nicht erreichbar (${ioe?.message ?: "keine Antwort"})" + (target?.let { " · Ziel $it" } ?: ""))
            }
        }
    }

    /**
     * Verbindet zu [host] auf genau dem Weg, den auch jede Anfrage nähme (Proxys, VPN, Sperren), und sendet dem Server nichts. [find]:
     * Namensauflösung, falls es direkt hinausgeht.
     */
    internal fun reach(host: String, port: Int, timeoutMs: Int, find: (String) -> List<java.net.InetAddress>): java.net.Socket {
        val c = config ?: throw IOException("Einstellungen noch nicht geladen")
        if (c.mode != ProxyMode.OFF && !c.complete && wanted(c, host)) throw IOException(c.missing.orEmpty())
        stoppedOpen(c, host)?.let { throw IOException(it) }
        if (proxies(host)) return ProxyChain.open(c.hops, host, port, timeoutMs, timeoutMs)
        return reachDirect(host, port, timeoutMs, find)
    }

    /** Kommt der VPN-Server bei [host] selbst an ([BesideWay])? Gesendet wird nichts. */
    internal fun reachBeside(host: String, port: Int, timeoutMs: Int): java.net.Socket = reachDirect(host, port, timeoutMs, SecureDns::lookup)

    private fun reachDirect(host: String, port: Int, timeoutMs: Int, find: (String) -> List<java.net.InetAddress>): java.net.Socket {
        requireGate(host)
        val plain = host.trim('[', ']')
        val addresses = ProxyChain.literal(host)?.let { listOf(java.net.InetAddress.getByAddress(plain, it)) } ?: find(plain)
        var failure: IOException? = null
        for (address in addresses) {
            val socket = sockets.createSocket()
            try {
                return socket.apply { connect(InetSocketAddress(address, port), timeoutMs) }
            } catch (e: IOException) {
                runCatching { socket.close() }
                failure = e
            }
        }
        throw failure ?: java.net.UnknownHostException(plain)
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
        sameWay()
        // Bei aktivem Proxy: identifizierenden User-Agent durch einen generischen ersetzen
        // (OpenSubtitles verlangt die Kennung der App und lehnt Anfragen ohne sie ab; sie ist bei allen gleich).
        if (c != null && c.active && proxies(request.url.host) && !isSubtitleService(request.url.host)) {
            val ua = request.header("User-Agent")
            if (ua == null || ua.contains("DnATV", ignoreCase = true) || ua.contains("ExoPlayer", ignoreCase = true)) {
                request = request.newBuilder()
                    .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")
                    .build()
            }
        }
        val route = chain.connection()?.route()
        checkGate(request.url.host, chain.connection()?.socket(), toLocal = (route?.proxy?.address() as? InetSocketAddress)?.let { isLocal(it.hostString) } == true)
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

    private fun fail(message: String, byProxy: Boolean = true, byGate: Boolean = false) {
        // Ohne VPN scheitert auch jeder Proxy. Schuld ist dann das VPN: Darauf wartet der Player, bei einem Proxy gäbe er auf.
        val closed = gate?.takeIf { !byGate && it.required && !it.isUp() }
        // Der Player zeigt es auf dem Bildschirm: Die Meldungen des Systems nennen Server und Adressen.
        lastFailure = Failure(System.currentTimeMillis(), closed?.problem ?: de.ayutv.data.Redaction.apply(message), byProxy || closed != null, byGate || closed != null)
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

    /** OpenSubtitles (Suche, Anmeldung, Downloads) und DeepL. */
    fun isSubtitleService(host: String): Boolean {
        val h = host.lowercase()
        return SUBTITLE_SERVICES.any { h == it || h.endsWith(".$it") }
    }

    private val SUBTITLE_SERVICES = listOf("opensubtitles.com", "opensubtitles.org", "deepl.com")

    /** Heimnetz und Gerät selbst: nie über den Proxy (Handy-Fernbedienung, Übersetzung per Handy, Sender des Kabelrouters). */
    fun isLocal(host: String): Boolean {
        val h = host.lowercase().trim('[', ']').trimEnd('.')
        if (':' in h) return h == "::1" || h.startsWith("fe80") || h.startsWith("fc") || h.startsWith("fd")
        if (isHomeName(h)) return true
        val parts = h.split('.').map { it.toIntOrNull() ?: return false }
        if (parts.size != 4 || parts.any { it !in 0..255 }) return false
        val (a, b) = parts[0] to parts[1]
        return a == 10 || a == 127 || (a == 192 && b == 168) || (a == 172 && b in 16..31) || (a == 169 && b == 254) || a == 0
    }

    /**
     * Name, den nur das Heimnetz kennt: ohne Punkt („nas“), mit einer Endung, die es im Internet nicht gibt, oder ein Router. „.box“ allein
     * genügt nicht: Das ist inzwischen eine gewöhnliche Endung im Internet, solche Server gingen sonst an Proxy und VPN vorbei.
     */
    internal fun isHomeName(name: String): Boolean {
        val h = name.lowercase().trimEnd('.')
        // Eine Zahl ohne Punkt ist kein Name, sondern eine anders geschriebene Adresse.
        if ('.' !in h) return h.any { it in 'a'..'z' } && !h.startsWith("0x") && ':' !in h
        return HOME_NAMES.any { h == it || h.endsWith(".$it") }
    }

    private val HOME_NAMES = listOf(
        "local", "lan", "home", "internal", "intranet", "localdomain", "localhost", "home.arpa",
        "fritz.box", "fritz.nas", "fritz.repeater", "myfritz.box", "easy.box", "o2.box", "kabel.box", "connect.box", "congstar.box", "speedport.ip", "vodafone.station",
    )
}
