package de.ayutv.data.net

import android.content.Context
import android.content.Intent
import android.os.Build
import com.wireguard.android.backend.BackendException
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.BadConfigException
import com.wireguard.config.Config
import com.wireguard.config.InetEndpoint
import com.wireguard.config.InetNetwork
import com.wireguard.config.Interface
import com.wireguard.config.Peer
import de.ayutv.Log
import de.ayutv.data.Redaction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress

/**
 * VPN-Tunnel (WireGuard) nur für DnA-TV: Alles, was die App ins Internet schickt, verlässt das Gerät verschlüsselt und geht zuerst
 * zum VPN-Server – auch der Weg zum Proxy. Wer die Leitung mitliest (WLAN, Router, Internetanbieter), sieht nur noch verschlüsselte
 * Pakete an diesen einen Server. Der Proxy sieht statt der eigenen Adresse die des VPN-Servers, der IPTV-Anbieter die des Proxys.
 *
 * Es ist die Umsetzung der WireGuard-Entwickler (über den VPN-Dienst von Android): ChaCha20-Poly1305, Schlüsseltausch mit
 * Curve25519, alle zwei Minuten neue Schlüssel – aufgezeichneter Verkehr lässt sich auch mit dem privaten Schlüssel nicht
 * nachträglich lesen.
 *
 * Fällt der Tunnel aus, geht nichts an ihm vorbei ([AppProxy.Gate]): Neue Verbindungen werden abgewiesen, und jede bestehende wird
 * vor dem Senden daran geprüft, ob sie aus dem Tunnel kommt. Nur das Heimnetz (Handy-Fernbedienung, Fernseher) läuft direkt. Andere
 * Apps auf dem Gerät sind nicht betroffen.
 */
object SecureTunnel : AppProxy.Gate, Tunnel {
    enum class State(val label: String) {
        OFF("Aus"),
        CONNECTING("verbindet …"),
        UP("An"),
        PERMISSION("Erlaubnis fehlt"),
        SILENT("VPN-Server antwortet nicht"),
        FAILED("Fehler"),
        /** Android lässt nur ein VPN zu. Läuft schon eines (oder schaltet der Nutzer eines ein), gilt das, statt es zu verdrängen. */
        OTHER("Anderes VPN läuft"),
    }

    val state = MutableStateFlow(State.OFF)
    @Volatile var detail: String = ""
        private set

    /** Vor Android 8 fehlen der Bibliothek Funktionen des Systems. */
    val supported: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O

    @Volatile override var required: Boolean = false
        private set
    @Volatile private var addresses: Set<InetAddress> = emptySet()
    @Volatile private var up = false
    private var wanted = ""
    private var running = ""
    private var backend: GoBackend? = null
    private lateinit var context: Context
    private lateinit var scope: CoroutineScope
    /** Nach jedem Wechsel: alte Verbindungen nicht weiterverwenden. */
    private var changed: () -> Unit = {}
    private val lock = Mutex()
    private var watch: Job? = null

    override fun getName() = "DnA-TV"

    override fun onStateChange(newState: Tunnel.State) {
        // „Oben“ meldet erst [start], wenn der Weg wirklich umgestellt ist.
        if (newState != Tunnel.State.DOWN) return
        up = false
        if (required && state.value == State.UP) {
            // Eine andere VPN-App hat übernommen, oder jemand hat die Verbindung in den Einstellungen des Geräts getrennt. Erst abwarten,
            // welches von beiden: Schon die Frage nach der Erlaubnis nähme dem anderen VPN die Verbindung wieder weg.
            state.value = State.CONNECTING
            Log.w(TAG, "Tunnel vom System beendet")
            scope.launch { delay(3_000); start() }
        }
    }

    fun install(context: Context, scope: CoroutineScope, changed: () -> Unit) {
        this.context = context.applicationContext
        this.scope = scope
        this.changed = changed
        AppProxy.gate = NetGate
        ProviderTls.pathEncrypted = { NetGate.required || AppProxy.current.encrypted }
    }

    /** Einstellungen übernehmen (beim Start, bevor irgendetwas hinausgeht, und bei jeder Änderung). */
    fun configure(on: Boolean, text: String) {
        val next = if (on && supported && text.isNotBlank()) text else ""
        if (next == wanted) return
        wanted = next
        required = next.isNotEmpty()
        if (required && state.value != State.UP) state.value = State.CONNECTING
        scope.launch { start() }
    }

    /** Erneut versuchen (App wieder im Vordergrund, Erlaubnis erteilt). */
    fun retry() {
        if (required && state.value != State.UP) scope.launch { start() }
    }

    /**
     * Frage des Systems, ob die App ein VPN aufbauen darf (einmalig); null = schon erlaubt. Läuft das VPN einer anderen App, wird nicht gefragt:
     * War der Tunnel hier früher einmal erlaubt, schaltet Android jenes schon beim Fragen ab.
     */
    fun permission(context: Context): Intent? = if (otherVpn()) null else runCatching { GoBackend.VpnService.prepare(context) }.getOrNull()

    /** Läuft ein VPN, das nicht unseres ist? Es verschlüsselt DnA-TV genauso. */
    private fun otherVpn(): Boolean = !up && DeviceVpn.active.value && addresses.none(DeviceVpn::covers)

    override fun isUp(): Boolean = if (state.value == State.OTHER) DeviceVpn.isUp() else up && VpnWatch.routed(addresses)

    override fun awaitUp(timeoutMs: Long): Boolean {
        if (isUp()) return true
        val now = state.value
        // Gescheitert, oder das andere VPN ist gerade ausgefallen: Der Aufbau beginnt gleich, darauf warten. Zuerst merken, dann anstoßen –
        // andersherum stünde hier noch „verbindet“, wenn er längst fertig ist, und niemand stieße ihn wieder an.
        if (now == State.FAILED || now == State.OTHER) state.compareAndSet(now, State.CONNECTING)
        if (now != State.CONNECTING) retry()
        return runBlocking { withTimeoutOrNull(timeoutMs) { state.first { it != State.CONNECTING } } } != null && isUp()
    }

    override fun covers(local: InetAddress?): Boolean =
        if (state.value == State.OTHER) DeviceVpn.covers(local) else up && local != null && local in addresses

    override fun source(target: InetAddress): InetAddress? =
        if (state.value == State.OTHER) DeviceVpn.source(target) else VpnWatch.source(addresses, target)

    override fun hold(socket: java.net.Socket) = DeviceVpn.hold(socket)

    override fun hold(socket: java.net.DatagramSocket) = DeviceVpn.hold(socket)

    override val nameServers: List<InetAddress> get() = DeviceVpn.nameServers

    override val problem: String
        get() = "VPN-Tunnel: ${if (state.value == State.UP) "gerade unterbrochen" else state.value.label}. Ohne ihn geht nichts hinaus (Einstellungen → Netz & Daten)"

    private suspend fun start(): Unit = withContext(Dispatchers.IO) {
        lock.withLock {
            val text = wanted
            if (up && text == running) return@withLock
            watch?.cancel()
            try {
                val backend = backend ?: GoBackend(context).also { backend = it }
                if (text.isEmpty()) {
                    if (running.isNotEmpty()) backend.setState(this@SecureTunnel, Tunnel.State.DOWN, null)
                    running = ""
                    addresses = emptySet()
                    detail = ""
                    state.value = State.OFF
                    changed()
                    return@withLock
                }
                if (otherVpn()) {
                    if (state.value != State.OTHER) {
                        Log.i(TAG, "Ein anderes VPN läuft, das gilt")
                        state.value = State.OTHER
                        changed()
                    }
                    return@withLock
                }
                if (permission(context) != null) {
                    state.value = State.PERMISSION
                    return@withLock
                }
                state.value = State.CONNECTING
                // Erst abbauen, dann den Server suchen: Durch einen Tunnel, der nicht mehr antwortet, fände ihn niemand.
                up = false
                if (backend.getState(this@SecureTunnel) == Tunnel.State.UP) {
                    backend.setState(this@SecureTunnel, Tunnel.State.DOWN, null)
                    // Erst wenn Android das bemerkt hat, wieder aufbauen: Sonst hält es den neuen Tunnel für den alten und legt keinen Weg hinein.
                    withTimeoutOrNull(3_000) { DeviceVpn.active.first { !it } }
                }
                val config = TunnelConfig.forApp(text, context.packageName) { host ->
                    SecureDns.allowed = host
                    SecureDns.lookup(host).firstOrNull { it is java.net.Inet4Address } ?: SecureDns.lookup(host).first()
                }
                addresses = config.`interface`.addresses.map { it.address }.toSet()
                backend.setState(this@SecureTunnel, Tunnel.State.UP, config)
                // „Verbunden“ heißt noch nicht umgeleitet: Android stellt die Wege danach um, bis dahin ginge alles am Tunnel vorbei.
                val until = System.currentTimeMillis() + 10_000
                while (!VpnWatch.routed(addresses)) {
                    if (System.currentTimeMillis() > until) throw java.io.IOException("Android leitet die Verbindung nicht um")
                    delay(20)
                }
                // Gleich danach beendet Android alle Verbindungen der App, auch ganz neue. Erst wenn es das neue Netz meldet, ist das vorbei.
                val settled = System.currentTimeMillis() + 3_000
                while (addresses.none(DeviceVpn::covers) && System.currentTimeMillis() < settled) delay(20)
                up = true
                running = text
                detail = ""
                changed()
                state.value = State.UP
                Log.i(TAG, "Tunnel steht")
                watch = scope.launch { watch(backend) }
            } catch (e: Exception) {
                state.value = if ((e as? BackendException)?.reason == BackendException.Reason.VPN_NOT_AUTHORIZED) State.PERMISSION else State.FAILED
                detail = Redaction.apply(TunnelConfig.explain(e))
                Log.w(TAG, "Tunnel", e)
            }
        }
    }

    /** Antwortet der Server? Schweigt er länger, neu aufbauen: Seine Adresse kann sich geändert haben. */
    private suspend fun watch(backend: GoBackend) {
        var silent = 0
        while (true) {
            delay(if (silent == 0) 20_000 else 10_000)
            val stats = runCatching { backend.getStatistics(this) }.getOrNull() ?: continue
            val last = stats.peers().maxOfOrNull { stats.peer(it)?.latestHandshakeEpochMillis() ?: 0L } ?: 0L
            val fresh = System.currentTimeMillis() - last < HANDSHAKE_MS
            lastHandshake = last
            if (fresh) {
                silent = 0
                if (state.value == State.SILENT) state.value = State.UP
            } else if (++silent >= 2) {
                state.value = State.SILENT
                if (silent % 6 == 0) {
                    running = ""
                    scope.launch { start() }
                    return
                }
            }
        }
    }

    @Volatile private var lastHandshake = 0L

    /** Für Einstellungen und Bericht (ohne Server und Adresse). */
    fun describe(): String = when {
        !required -> "Aus"
        detail.isNotEmpty() -> "${state.value.label}: $detail"
        state.value == State.UP -> "An, alles läuft verschlüsselt durch den Tunnel"
        state.value == State.OTHER -> "Ein anderes VPN läuft und verschlüsselt auch DnA-TV. Der Tunnel übernimmt, sobald es aus ist"
        else -> "${state.value.label}, bis dahin ist die Verbindung gesperrt"
    }

    private const val TAG = "AyuTunnel"
    /** WireGuard erneuert die Schlüssel alle zwei Minuten; nach drei gelten sie nicht mehr. */
    private const val HANDSHAKE_MS = 190_000L
}

/** Die Datei vom VPN-Anbieter prüfen und für die App zurechtlegen. */
object TunnelConfig {
    /** null = in Ordnung, sonst was daran fehlt. */
    fun problem(text: String): String? = try {
        build(text, "de.ayutv") { InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 1)) }
        null
    } catch (e: Exception) {
        explain(e)
    }

    fun explain(e: Throwable): String = when (e) {
        is BadConfigException -> when (e.reason) {
            BadConfigException.Reason.MISSING_SECTION, BadConfigException.Reason.UNKNOWN_SECTION, BadConfigException.Reason.SYNTAX_ERROR,
            BadConfigException.Reason.UNKNOWN_ATTRIBUTE -> "Das ist keine WireGuard-Datei (sie beginnt mit [Interface])"
            BadConfigException.Reason.INVALID_KEY -> "Ein Schlüssel in der Datei ist unvollständig"
            else -> "In der Datei stimmt „${e.location.name}“ nicht"
        }
        is IllegalArgumentException -> e.message.orEmpty()
        is BackendException -> "das Gerät lässt den Tunnel nicht zu (${e.reason.name})"
        is java.net.UnknownHostException -> "der VPN-Server ist nicht zu finden (Internet da?)"
        else -> e.message ?: e.javaClass.simpleName
    }

    fun forApp(text: String, app: String, resolve: (String) -> InetAddress): Config = build(text, app, resolve)

    /**
     * Aus der Datei werden Schlüssel, Adressen und Server übernommen, nicht die Wege: Durch den Tunnel geht immer das ganze Internet
     * (IPv4 und IPv6), nur das Heimnetz nicht. Nur diese App, und immer mit einem Namensdienst hinter dem Tunnel.
     */
    private fun build(text: String, app: String, resolve: (String) -> InetAddress): Config {
        val given = Config.parse(text.replace("\uFEFF", "").replace("\r\n", "\n").byteInputStream())
        val peer = given.peers.firstOrNull { p -> p.allowedIps.any { it.mask <= 1 && it.address is java.net.Inet4Address } }
            ?: throw IllegalArgumentException("Diese Datei leitet nicht alles durch den Tunnel (AllowedIPs = 0.0.0.0/0 fehlt)")
        val endpoint = peer.endpoint.orElse(null) ?: throw IllegalArgumentException("In der Datei fehlt der Server (Endpoint)")
        val address = resolve(endpoint.host.trim('[', ']'))
        val literal = if (address is java.net.Inet6Address) "[${address.hostAddress!!.substringBefore('%')}]" else address.hostAddress!!
        val dns = given.`interface`.dnsServers.ifEmpty { FALLBACK_DNS.map { InetAddress.getByAddress(it) }.toSet() }
        val inside = Interface.Builder().setKeyPair(given.`interface`.keyPair).addAddresses(given.`interface`.addresses).addDnsServers(dns).includeApplication(app)
        given.`interface`.mtu.ifPresent { inside.setMtu(it) }
        val routes = publicRoutes() + "::/0" + dns.filterIsInstance<java.net.Inet4Address>().filter { AppProxy.isLocal(it.hostAddress!!) }.map { "${it.hostAddress}/32" }
        val outside = Peer.Builder().setPublicKey(peer.publicKey).setEndpoint(InetEndpoint.parse("$literal:${endpoint.port}"))
            .setPersistentKeepalive(peer.persistentKeepalive.orElse(25)).addAllowedIps(routes.map(InetNetwork::parse))
        peer.preSharedKey.ifPresent { outside.setPreSharedKey(it) }
        return Config.Builder().setInterface(inside.build()).addPeer(outside.build()).build()
    }

    private val FALLBACK_DNS = listOf(byteArrayOf(1, 1, 1, 1), byteArrayOf(8, 8, 8, 8))

    /** Heimnetz und das Gerät selbst: bleibt außerhalb. */
    private val HOME = listOf("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "169.254.0.0/16", "127.0.0.0/8", "224.0.0.0/3")

    /** Alle IPv4-Netze außer [HOME]. */
    internal fun publicRoutes(): List<String> {
        fun parse(net: String): Pair<Long, Int> = net.split('/').let { (ip, len) -> ip.split('.').fold(0L) { a, p -> a * 256 + p.toLong() } to len.toInt() }
        val holes = HOME.map(::parse)
        val out = ArrayList<String>()
        fun split(base: Long, len: Int) {
            val size = 1L shl (32 - len)
            val inside = holes.filter { (b, l) -> b < base + size && base < b + (1L shl (32 - l)) }
            when {
                inside.isEmpty() -> out += listOf(24, 16, 8, 0).joinToString(".") { (base shr it and 255).toString() } + "/$len"
                inside.any { (_, l) -> l <= len } -> Unit
                else -> { split(base, len + 1); split(base + size / 2, len + 1) }
            }
        }
        split(0, 0)
        return out
    }
}
