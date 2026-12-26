package de.ayutv.data.net

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import de.ayutv.Log
import de.ayutv.data.security.securePrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.io.IOException
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket

/** „Nur mit VPN senden“. */
enum class VpnGuard(val label: String) {
    /** Sobald hier einmal ein VPN lief, geht ohne VPN nichts mehr hinaus. */
    AUTO("Automatisch"),
    ON("Immer"),
    OFF("Aus"),
}

/**
 * Läuft die App gerade durch ein VPN des Geräts, und kommt eine Verbindung wirklich aus ihm? Android sagt das jeder App für sich: Nimmt die
 * VPN-App DnA-TV aus (Split-Tunneling), zählt es hier als „kein VPN“. Ein VPN im Router ist von hier aus nicht zu sehen.
 */
open class VpnWatch(context: Context) : AppProxy.Gate {
    protected val context: Context = context.applicationContext
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val started = SystemClock.elapsedRealtime()
    private var network: Network? = null
    private var vpn = false
    /**
     * Eigene Adressen im VPN, leer ohne VPN – nie die des WLANs. Bis 0.75.2 standen hier nach einem Ausfall dessen Adressen: Fiel das VPN genau
     * zwischen der Prüfung und dem Verbinden aus, nahm [source] sie als Absender, und der Verbindungsaufbau ging offen hinaus.
     */
    @Volatile private var addresses: Set<InetAddress> = emptySet()
    /** Alle Adressen im jetzigen Netz, ob VPN oder nicht. */
    private var linked: Set<InetAddress> = emptySet()
    /** Das Netz des VPN, solange es steht. */
    @Volatile private var tunnel: Network? = null
    @Volatile final override var nameServers: List<InetAddress> = emptyList()
        private set
    @Volatile private var downSince = started
    /** Seit wann Android das VPN zwar meldet, aber alles daran vorbeileitet; 0 = nicht der Fall. */
    @Volatile private var astraySince = 0L
    val active = MutableStateFlow(false)

    @Volatile override var required = false

    fun start() {
        runCatching {
            look()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) connectivity.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = note(network)
                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) = note(network, caps = networkCapabilities)
                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = note(network, links = linkProperties)
                override fun onLost(network: Network) = note(null)
            }) else {
                // Bis Android 8 nennt diese Meldung immer das Netz unter dem VPN. Darum bei jeder Änderung selbst fragen, welches gerade gilt.
                val any = NetworkRequest.Builder().removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
                connectivity.registerNetworkCallback(any, object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) = look()
                    override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) = look()
                    override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = look()
                    override fun onLost(network: Network) = look()
                })
            }
        }.onFailure { Log.w(TAG, "VPN beobachten", it) }
    }

    private fun look() {
        val now = connectivity.activeNetwork
        note(now, now?.let(connectivity::getNetworkCapabilities), now?.let(connectivity::getLinkProperties))
    }

    @Synchronized
    private fun note(network: Network?, caps: NetworkCapabilities? = null, links: LinkProperties? = null) {
        if (network != this.network) {
            // Anderer Weg: Was über den alten bekannt war, gilt nicht mehr. Android meldet Art und Adressen gleich danach.
            this.network = network
            vpn = false
            addresses = emptySet()
            linked = emptySet()
            tunnel = null
            dropOld(null)
            if (network != null && caps == null && links == null) return
        }
        caps?.let { vpn = it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) }
        // Vor den Adressen: Wer sie sieht, findet auch das Netz dazu.
        tunnel = this.network.takeIf { vpn }
        links?.let {
            nameServers = if (vpn) it.dnsServers else emptyList()
            linked = it.linkAddresses.map { a -> a.address }.toSet()
        }
        addresses = if (vpn) linked else emptySet()
        // Die VPN-App hat neu verbunden, etwa mit einem anderen Server.
        links?.let { if (vpn) runCatching { NetworkInterface.getByName(it.interfaceName)?.index }.getOrNull()?.let(::dropOld) }
        val up = vpn && addresses.isNotEmpty()
        // Neues Netz, und erst eine der beiden Angaben ist da: noch kein Urteil.
        if (!up && vpn || up == active.value) return
        val gone = SystemClock.elapsedRealtime() - downSince
        if (!up) downSince = SystemClock.elapsedRealtime()
        astraySince = 0
        active.value = up
        changed(up, gone)
    }

    /** [goneMs]: wie lange es davor weg war (nur bei [up]). */
    protected open fun changed(up: Boolean, goneMs: Long) = Unit

    /** Android meldet das VPN, leitet aber alles daran vorbei. */
    protected open fun astray() = Unit

    /**
     * Bis Android einen Ausfall meldet, vergeht ein Augenblick, und genau dann baut der Player neu auf: Er nähme sofort den Weg über das WLAN,
     * mit der eigenen Adresse. Manchmal kommt die Meldung nie: Baut eine VPN-App ab und sofort wieder auf, zeigt Android (11) weiter „VPN“, hat
     * aber keinen Weg mehr dorthin. Darum zählt nicht nur die Meldung, sondern der Weg, den eine Verbindung in diesem Augenblick nähme.
     */
    override fun isUp(): Boolean {
        if (!active.value) return false
        if (routed(addresses)) { astraySince = 0; return true }
        if (astraySince == 0L) { astraySince = SystemClock.elapsedRealtime(); astray() }
        return false
    }

    /** Schon länger so (ein gewöhnlicher Ausfall ist nach einem Augenblick gemeldet)? */
    val isAstray: Boolean get() = active.value && astraySince.let { it != 0L && SystemClock.elapsedRealtime() - it > 3_000 }

    /** Wartet nur, solange es sich lohnt: nach dem Einschalten des Geräts und kurz nach einem Aussetzer. Danach sofort „nein“. */
    override fun awaitUp(timeoutMs: Long): Boolean {
        if (isUp()) return true
        val now = SystemClock.elapsedRealtime()
        val patience = patience(now - started, now - maxOf(downSince, astraySince))
        return patience > 0 && runBlocking { withTimeoutOrNull(patience) { while (!isUp()) delay(50) } } != null
    }

    override fun covers(local: InetAddress?): Boolean = local != null && vpn && local in addresses

    override fun source(target: InetAddress): InetAddress? = source(addresses, target)

    /** Eine Verbindung im Tunnel. Bis Android 9 schließt [access] sie, sobald es aufgeräumt wird: Darum lebt es so lange wie sie. */
    private class Held(val device: Int, val access: ParcelFileDescriptor)
    private val held = java.util.WeakHashMap<Closeable, Held>()

    /**
     * Fest an den Tunnel, solange die Verbindung besteht. Sonst schickte der Kernel, was gerade unterwegs ist, über das WLAN, sobald der Weg
     * hinein fehlt: beim Ausfall, und jedes Mal, wenn die VPN-App neu verbindet (ihre Adresse ist dann schon wieder da, der Weg noch nicht).
     * Absender wäre zwar die Adresse des VPN, aber der Router zu Hause ersetzt sie durch die eigene.
     */
    override fun hold(socket: Socket) = hold(socket, socket.localAddress) { ParcelFileDescriptor.fromSocket(socket) }
    override fun hold(socket: DatagramSocket) = hold(socket, socket.localAddress) { ParcelFileDescriptor.fromDatagramSocket(socket) }

    private fun hold(socket: Closeable, own: InetAddress, open: () -> ParcelFileDescriptor?) {
        try {
            val device = NetworkInterface.getByInetAddress(own)?.index ?: throw IOException("Kein VPN")
            val access = open() ?: throw IOException("Schon geschlossen")
            synchronized(held) { held[socket] = Held(device, access) }
            try {
                // Nie über einen Router: In den Tunnel geht es ohne, ins Internet an ihm vorbei nur mit.
                if (routerless(device)) avoidRouters(access)
                // Nur im Mobilfunk gibt es oft keinen. Dort hält das Netz des VPN, und ab Linux 5.7 darf eine App auch an die Schnittstelle binden.
                runCatching { tunnel?.bindSocket(access.fileDescriptor) }
                runCatching { Os.setsockoptInt(access.fileDescriptor, OsConstants.SOL_SOCKET, SO_BINDTOIFINDEX, device) }
            } finally {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) access.close()
            }
        } catch (e: Exception) {
            throw e as? IOException ?: IOException(e)
        }
    }

    /** Tunnel und ob es ohne Router hineingeht. So legt Android den Weg an; wäre es auf einem Gerät anders, ginge sonst gar nichts mehr hinaus. */
    @Volatile private var checked: Pair<Int, Boolean>? = null

    private fun routerless(device: Int): Boolean {
        checked?.let { (tunnel, result) -> if (tunnel == device) return result }
        val own = addresses
        if (routed(own, direct = true)) { checked = device to true; return true }
        // Kein Weg heißt meistens nur, dass die VPN-App gerade neu verbindet. Erst wenn es mit Router geht und ohne immer noch nicht, liegt es am Gerät.
        if (!routed(own) || routed(own, direct = true)) return true
        Log.w(TAG, "In dieses VPN geht es nur über einen Router")
        checked = device to false
        return false
    }

    /** Durch einen früheren Tunnel kommt nichts mehr an: gleich schließen, statt zu warten, bis es abläuft. [device]: der jetzige, null = keiner. */
    private fun dropOld(device: Int?) {
        val old = synchronized(held) { held.filterValues { it.device != device }.keys.toList().onEach(held::remove) }
        old.forEach { runCatching { it.close() } }
    }

    override val problem: String get() = (if (isAstray) "Dein VPN ist an, leitet aber nichts weiter. Bitte in der VPN-App neu verbinden" else "Dein VPN ist aus. Ohne VPN sendet DnA-TV nichts") +
        " (Einstellungen → Netz & Daten → Nur mit VPN senden)"

    companion object {
        private const val TAG = "AyuVpn"
        private const val SO_DONTROUTE = 5
        private const val SO_BINDTOIFINDEX = 62
        /** VPN-Apps verbinden sich nach dem Einschalten des Sticks erst nach einer Weile. */
        private const val AT_START_MS = 60_000L
        private const val AFTER_LOSS_MS = 20_000L

        internal fun patience(sinceStart: Long, sinceLoss: Long): Long = maxOf(AT_START_MS - sinceStart, AFTER_LOSS_MS - sinceLoss, 0)

        /**
         * Ginge eine Verbindung ins Internet jetzt mit einer dieser eigenen Adressen hinaus, also durch das VPN? (UDP „verbinden“ sendet
         * nichts, das System wählt dabei nur den Weg.) Mehrere Ziele, denn manche VPN-App nimmt einzelne Adressen aus. [direct]: ohne Router.
         */
        internal fun routed(own: Set<InetAddress>, direct: Boolean = false): Boolean {
            if (own.isEmpty()) return false
            return (if (own.any { it is Inet4Address }) ANYWHERE else ANYWHERE_V6).any { target ->
                // Etwa zu viele offene Dateien: sagt nichts über das VPN.
                val probe = try { DatagramSocket() } catch (_: Exception) { return true }
                probe.use {
                    fun found(): Boolean { it.connect(InetSocketAddress(InetAddress.getByAddress(target), 9)); return it.localAddress in own }
                    runCatching { if (direct) ParcelFileDescriptor.fromDatagramSocket(it).use { access -> avoidRouters(access); found() } else found() }.getOrDefault(false)
                }
            }
        }

        private fun avoidRouters(access: ParcelFileDescriptor) = Os.setsockoptInt(access.fileDescriptor, OsConstants.SOL_SOCKET, SO_DONTROUTE, 1)

        private val ANYWHERE = listOf(byteArrayOf(192.toByte(), 0, 2, 1), byteArrayOf(9, 9, 9, 9), byteArrayOf(8, 8, 8, 8))
        private val ANYWHERE_V6 = listOf(byteArrayOf(0x26, 0x20, 0, 0xfe.toByte(), 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xfe.toByte()))

        /** Die eigene Adresse unter [own], mit der es zu [target] geht (IPv4 oder IPv6). */
        internal fun source(own: Set<InetAddress>, target: InetAddress): InetAddress? =
            own.firstOrNull { !it.isLinkLocalAddress && (it is Inet6Address) == (target is Inet6Address) }
    }
}

/**
 * Notschalter für das VPN, das auf dem Gerät läuft (NordVPN, CyberGhost …): Fällt es aus, sendet DnA-TV nichts mehr, statt offen mit
 * der eigenen Adresse weiterzumachen. Auf dem Fire TV Stick können das nicht alle VPN-Apps selbst.
 *
 * Ohne Zutun des Nutzers ([VpnGuard.AUTO]): Lief hier einmal ein VPN, gilt die Sperre von da an, auch nach einem Neustart.
 */
object DeviceVpn : AppProxy.Gate {
    private lateinit var watch: Watch
    private lateinit var scope: CoroutineScope
    private lateinit var context: Context
    private val prefs by lazy { context.securePrefs("vpn") }
    @Volatile private var guard: VpnGuard? = null
    @Volatile private var known = false
    @Volatile private var interruptions = 0
    /** Es geht wieder hinaus. War es länger gesperrt, holt die App nach, was in der Zeit nicht ging. */
    private var back: (catchUp: Boolean) -> Unit = {}

    val active: MutableStateFlow<Boolean> get() = watch.active
    /** Läuft ein fremdes VPN (nicht der eigene Tunnel)? */
    val foreign: Boolean get() = watch.active.value && SecureTunnel.state.value.let { it == SecureTunnel.State.OFF || it == SecureTunnel.State.OTHER }
    /** Sperre greift gerade: Hinweis für die Startseite, null = keiner. */
    val blocking = MutableStateFlow<String?>(null)
    private var notice: Job? = null

    /** [waive]: „Dieses Mal ohne VPN“. */
    @Volatile private var waived = false

    override val required: Boolean get() = !waived && when (guard) {
        VpnGuard.ON -> true
        VpnGuard.AUTO -> known
        VpnGuard.OFF, null -> false
    }

    /** Die ersten Sekunden mit einem VPN, das die App noch nicht kennt ([learn]): Pflicht ist es noch nicht, aber was hinausgeht, bleibt darin. */
    override val holds: Boolean get() = required || guard == VpnGuard.AUTO && watch.isUp()

    private class Watch(context: Context) : VpnWatch(context) {
        override fun changed(up: Boolean, goneMs: Long) = DeviceVpn.changed(up, goneMs)
        override fun astray() = show()
    }

    fun install(context: Context, scope: CoroutineScope, back: (catchUp: Boolean) -> Unit) {
        this.context = context.applicationContext
        this.scope = scope
        this.back = back
        watch = Watch(context)
        watch.start()
    }

    /** Einstellung übernehmen, bevor irgendetwas hinausgeht, und bei jeder Änderung. */
    fun configure(next: VpnGuard) {
        val before = guard
        if (before == next) return show()
        // Von Hand zurück auf „Automatisch“: neu lernen. Sonst bliebe die Sperre, obwohl hier längst kein VPN mehr läuft.
        if (before == null) known = prefs.getBoolean(KNOWN, false) else if (next == VpnGuard.AUTO) remember(foreign && watch.isUp())
        guard = next
        waived = false
        if (watch.active.value) learn()
        show()
    }

    /**
     * Auf Wunsch trotzdem weiter, solange das VPN aus ist. Läuft wieder eines oder startet die App neu, gilt die Sperre von selbst wieder: Wer
     * bei einem Ausfall einmal weiterschauen will, soll nicht beim nächsten ahnungslos mit der eigenen Adresse dastehen.
     */
    fun waive() {
        waived = true
        Log.w("AyuVpn", "Auf Wunsch dieses Mal ohne VPN")
        show()
        back(true)
        // Nicht jede Rückkehr meldet Android (siehe [VpnWatch.isUp]).
        scope.launch {
            while (waived && !watch.isUp()) delay(3_000)
            waived = false
        }
    }

    private fun remember(value: Boolean) {
        known = value
        prefs.edit().putBoolean(KNOWN, value).apply()
    }

    private fun changed(up: Boolean, goneMs: Long) {
        if (up) {
            waived = false
            learn()
            back(goneMs > 15_000 && required)
        } else {
            interruptions++
            // Der eigene Tunnel hatte dem anderen VPN den Vortritt gelassen: jetzt ist er dran.
            if (SecureTunnel.state.value == SecureTunnel.State.OTHER) SecureTunnel.retry()
            Log.w("AyuVpn", if (required) "VPN weg, Verbindungen gesperrt" else "VPN weg")
        }
        show()
    }

    private fun learn() {
        if (known) return
        scope.launch {
            // Nicht vom eigenen Tunnel, und nicht von einem VPN, das nur kurz aufblitzt.
            delay(LEARN_MS)
            // Und wirklich mit dem ganzen Internet darin: Werbeblocker geben sich auch als VPN aus, leiten aber nur die Namensabfragen um.
            if (known || !foreign || !watch.isUp() || SecureTunnel.required) return@launch
            Log.i("AyuVpn", "VPN erkannt, ab jetzt nur noch mit VPN")
            remember(true)
            show()
        }
    }

    @Synchronized
    private fun show() {
        notice?.cancel()
        notice = scope.launch {
            // Beim Einschalten des Geräts und bei einem kurzen Aussetzer nicht gleich melden.
            if (blocked() && withTimeoutOrNull(20_000) { while (blocked()) delay(500) } == null) {
                if (watch.isAstray) Log.w("AyuVpn", "VPN an, aber ohne Weg dorthin, Verbindungen gesperrt")
                blocking.value = if (watch.isAstray) "Dein VPN ist an, leitet aber nichts weiter. Verbinde es in der VPN-App neu, bis dahin sendet DnA-TV nichts."
                else "Dein VPN ist aus. Bis es wieder läuft, sendet DnA-TV nichts."
                // Dass der Weg wieder da ist, meldet Android nicht immer: selbst nachsehen.
                while (blocked()) delay(2_000)
            }
            blocking.value = null
        }
    }

    private fun blocked() = required && !SecureTunnel.required && !watch.isUp()

    override fun isUp() = watch.isUp()
    override fun awaitUp(timeoutMs: Long) = watch.awaitUp(timeoutMs)
    override fun covers(local: InetAddress?) = watch.covers(local)
    override fun source(target: InetAddress) = watch.source(target)
    override fun hold(socket: Socket) = watch.hold(socket)
    override fun hold(socket: DatagramSocket) = watch.hold(socket)
    override val nameServers: List<InetAddress> get() = watch.nameServers
    override val problem: String get() = watch.problem

    /** VPN-Apps auf diesem Gerät: Name und wie man sie öffnet. */
    fun apps(context: Context): List<Pair<String, Intent>> = runCatching {
        val pm = context.packageManager
        pm.queryIntentServices(Intent("android.net.VpnService"), 0).map { it.serviceInfo.packageName }.distinct().filter { it != context.packageName }.mapNotNull { name ->
            val open = pm.getLeanbackLaunchIntentForPackage(name) ?: pm.getLaunchIntentForPackage(name) ?: return@mapNotNull null
            pm.getApplicationLabel(pm.getApplicationInfo(name, 0)).toString() to open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }.getOrDefault(emptyList())

    /** Für Einstellungen und Bericht. */
    fun describe(): String = when {
        watch.isAstray -> "an, leitet aber nichts weiter (in der VPN-App neu verbinden)"
        foreign -> "läuft"
        watch.active.value -> "eigener Tunnel"
        required -> "aus, DnA-TV sendet nichts, bis es wieder läuft"
        waived -> "aus, auf Wunsch dieses Mal ohne"
        else -> "keins erkannt"
    } + if (interruptions > 0) ", seit dem Start $interruptions-mal ausgefallen" else ""

    private const val KNOWN = "known"
    private const val LEARN_MS = 5_000L
}

/** Welche Sperre gilt: der eigene Tunnel, wenn er eingeschaltet ist, sonst das VPN des Geräts. */
object NetGate : AppProxy.Gate {
    private val current: AppProxy.Gate get() = if (SecureTunnel.required) SecureTunnel else DeviceVpn
    override val required: Boolean get() = current.required
    override val holds: Boolean get() = current.holds
    override fun isUp() = current.isUp()
    override fun awaitUp(timeoutMs: Long) = current.awaitUp(timeoutMs)
    override fun covers(local: InetAddress?) = current.covers(local)
    override fun source(target: InetAddress) = current.source(target)
    override fun hold(socket: Socket) = current.hold(socket)
    override fun hold(socket: DatagramSocket) = current.hold(socket)
    override val nameServers: List<InetAddress> get() = current.nameServers
    override val problem: String get() = current.problem
}
