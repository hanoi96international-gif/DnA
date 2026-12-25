package de.ayutv.data.net

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import de.ayutv.Log
import de.ayutv.data.security.securePrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress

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
    @Volatile private var addresses: Set<InetAddress> = emptySet()
    @Volatile private var downSince = started
    val active = MutableStateFlow(false)

    @Volatile override var required = false

    fun start() {
        runCatching {
            connectivity.activeNetwork?.let { n -> connectivity.getNetworkCapabilities(n)?.let { note(n, caps = it) }; connectivity.getLinkProperties(n)?.let { note(n, links = it) } }
            connectivity.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = note(network)
                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) = note(network, caps = networkCapabilities)
                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = note(network, links = linkProperties)
                override fun onLost(network: Network) = note(null)
            })
        }.onFailure { Log.w(TAG, "VPN beobachten", it) }
    }

    @Synchronized
    private fun note(network: Network?, caps: NetworkCapabilities? = null, links: LinkProperties? = null) {
        if (network != this.network) {
            // Anderer Weg: Was über den alten bekannt war, gilt nicht mehr. Android meldet Art und Adressen gleich danach.
            this.network = network
            vpn = false
            addresses = emptySet()
            if (network != null && caps == null && links == null) return
        }
        caps?.let { vpn = it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) }
        links?.let { addresses = it.linkAddresses.map { a -> a.address }.toSet() }
        val up = vpn && addresses.isNotEmpty()
        // Neues Netz, und erst eine der beiden Angaben ist da: noch kein Urteil.
        if (!up && vpn || up == active.value) return
        val gone = SystemClock.elapsedRealtime() - downSince
        if (!up) downSince = SystemClock.elapsedRealtime()
        active.value = up
        changed(up, gone)
    }

    /** [goneMs]: wie lange es davor weg war (nur bei [up]). */
    protected open fun changed(up: Boolean, goneMs: Long) = Unit

    /**
     * Bis Android einen Ausfall meldet, vergeht ein Augenblick, und genau dann baut der Player neu auf: Er nähme sofort den Weg über das WLAN,
     * mit der eigenen Adresse. Darum zählt nicht nur die Meldung, sondern der Weg, den eine Verbindung in diesem Augenblick nähme.
     */
    override fun isUp(): Boolean = active.value && routed(addresses)

    /** Wartet nur, solange es sich lohnt: nach dem Einschalten des Geräts und kurz nach einem Aussetzer. Danach sofort „nein“. */
    override fun awaitUp(timeoutMs: Long): Boolean {
        if (isUp()) return true
        val now = SystemClock.elapsedRealtime()
        // Noch „an“, aber der Weg fehlt schon: eben erst ausgefallen.
        val patience = patience(now - started, if (active.value) 0 else now - downSince)
        return patience > 0 && runBlocking { withTimeoutOrNull(patience) { while (!isUp()) delay(50) } } != null
    }

    override fun covers(local: InetAddress?): Boolean = local != null && vpn && local in addresses

    override fun source(target: InetAddress): InetAddress? = source(addresses, target)

    override fun hold(socket: java.net.Socket) = pin(socket)

    override val problem: String get() = "Dein VPN ist aus. Ohne VPN sendet DnA-TV nichts (Einstellungen → Netz & Daten → Nur mit VPN senden)"

    companion object {
        private const val TAG = "AyuVpn"
        /** VPN-Apps verbinden sich nach dem Einschalten des Sticks erst nach einer Weile. */
        private const val AT_START_MS = 60_000L
        private const val AFTER_LOSS_MS = 20_000L

        internal fun patience(sinceStart: Long, sinceLoss: Long): Long = maxOf(AT_START_MS - sinceStart, AFTER_LOSS_MS - sinceLoss, 0)

        /**
         * Ginge eine Verbindung ins Internet jetzt mit einer dieser eigenen Adressen hinaus, also durch das VPN? (UDP „verbinden“ sendet
         * nichts, das System wählt dabei nur den Weg.) Mehrere Ziele, denn manche VPN-App nimmt einzelne Adressen aus.
         */
        internal fun routed(own: Set<InetAddress>): Boolean {
            if (own.isEmpty()) return false
            return (if (own.any { it is Inet4Address }) ANYWHERE else ANYWHERE_V6).any { target ->
                // Etwa zu viele offene Dateien: sagt nichts über das VPN.
                val probe = try { DatagramSocket() } catch (_: Exception) { return true }
                probe.use { runCatching { it.connect(InetSocketAddress(InetAddress.getByAddress(target), 9)); it.localAddress in own }.getOrDefault(false) }
            }
        }

        private val ANYWHERE = listOf(byteArrayOf(192.toByte(), 0, 2, 1), byteArrayOf(9, 9, 9, 9), byteArrayOf(8, 8, 8, 8))
        private val ANYWHERE_V6 = listOf(byteArrayOf(0x26, 0x20, 0, 0xfe.toByte(), 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xfe.toByte()))

        /**
         * Ab Linux 5.7 darf jede App ihre Verbindung an eine Schnittstelle binden. Ohne das schickt der Kernel, was beim Abreißen noch
         * unterwegs war, über das WLAN erneut (Absender ist die Adresse des VPN, eine Antwort kommt nie an). Ältere Kernel lehnen ab.
         */
        internal fun pin(socket: java.net.Socket) {
            if (!pinning) return
            val result = runCatching {
                val tunnel = java.net.NetworkInterface.getByInetAddress(socket.localAddress) ?: return
                android.os.ParcelFileDescriptor.fromSocket(socket).use { Os.setsockoptInt(it.fileDescriptor, OsConstants.SOL_SOCKET, SO_BINDTOIFINDEX, tunnel.index) }
            }
            if ((result.exceptionOrNull() as? ErrnoException)?.errno.let { it == OsConstants.EPERM || it == OsConstants.ENOPROTOOPT }) pinning = false
        }

        @Volatile private var pinning = true
        private const val SO_BINDTOIFINDEX = 62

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
    /** War das VPN lange weg, holt die App danach nach, was in der Zeit nicht ging. */
    private var back: (long: Boolean) -> Unit = {}

    val active: MutableStateFlow<Boolean> get() = watch.active
    /** Läuft ein fremdes VPN (nicht der eigene Tunnel)? */
    val foreign: Boolean get() = watch.active.value && SecureTunnel.state.value.let { it == SecureTunnel.State.OFF || it == SecureTunnel.State.OTHER }
    /** Sperre greift gerade: für den Hinweis auf der Startseite. */
    val blocking = MutableStateFlow(false)

    override val required: Boolean get() = when (guard) {
        VpnGuard.ON -> true
        VpnGuard.AUTO -> known
        VpnGuard.OFF, null -> false
    }

    private class Watch(context: Context) : VpnWatch(context) {
        override fun changed(up: Boolean, goneMs: Long) = DeviceVpn.changed(up, goneMs)
    }

    fun install(context: Context, scope: CoroutineScope, back: (long: Boolean) -> Unit) {
        this.context = context.applicationContext
        this.scope = scope
        this.back = back
        watch = Watch(context)
        watch.start()
    }

    /** Einstellung übernehmen, bevor irgendetwas hinausgeht, und bei jeder Änderung. */
    fun configure(next: VpnGuard) {
        val before = guard
        if (before == next) return
        // Von Hand zurück auf „Automatisch“: neu lernen. Sonst bliebe die Sperre, obwohl hier längst kein VPN mehr läuft.
        if (before == null) known = prefs.getBoolean(KNOWN, false) else if (next == VpnGuard.AUTO) remember(foreign && watch.isUp())
        guard = next
        if (watch.active.value) learn()
        show()
    }

    private fun remember(value: Boolean) {
        known = value
        prefs.edit().putBoolean(KNOWN, value).apply()
    }

    private fun changed(up: Boolean, goneMs: Long) {
        if (up) {
            learn()
            back(goneMs > 15_000)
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

    private fun show() {
        val now = required && !SecureTunnel.required && !watch.active.value
        if (!now) { blocking.value = false; return }
        // Beim Einschalten des Geräts und bei einem kurzen Aussetzer nicht gleich melden.
        scope.launch {
            watch.awaitWhilePatient()
            if (required && !SecureTunnel.required && !watch.active.value) blocking.value = true
        }
    }

    private suspend fun VpnWatch.awaitWhilePatient() { withTimeoutOrNull(20_000) { active.first { it } } }

    override fun isUp() = watch.isUp()
    override fun awaitUp(timeoutMs: Long) = watch.awaitUp(timeoutMs)
    override fun covers(local: InetAddress?) = watch.covers(local)
    override fun source(target: InetAddress) = watch.source(target)
    override fun hold(socket: java.net.Socket) = watch.hold(socket)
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
        foreign -> "läuft"
        watch.active.value -> "eigener Tunnel"
        required -> "aus, DnA-TV sendet nichts, bis es wieder läuft"
        else -> "keins erkannt"
    } + if (interruptions > 0) ", seit dem Start $interruptions-mal ausgefallen" else ""

    private const val KNOWN = "known"
    private const val LEARN_MS = 5_000L
}

/** Welche Sperre gilt: der eigene Tunnel, wenn er eingeschaltet ist, sonst das VPN des Geräts. */
object NetGate : AppProxy.Gate {
    private val current: AppProxy.Gate get() = if (SecureTunnel.required) SecureTunnel else DeviceVpn
    override val required: Boolean get() = current.required
    override fun isUp() = current.isUp()
    override fun awaitUp(timeoutMs: Long) = current.awaitUp(timeoutMs)
    override fun covers(local: InetAddress?) = current.covers(local)
    override fun source(target: InetAddress) = current.source(target)
    override fun hold(socket: java.net.Socket) = current.hold(socket)
    override val problem: String get() = current.problem
}
