package de.ayutv.data.net

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import de.ayutv.Log
import de.ayutv.data.security.securePrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress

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

    /** Wartet nur, solange es sich lohnt: nach dem Einschalten des Geräts und kurz nach einem Aussetzer. Danach sofort „nein“. */
    override fun awaitUp(timeoutMs: Long): Boolean {
        if (active.value) return true
        val now = SystemClock.elapsedRealtime()
        val patience = patience(now - started, now - downSince)
        return patience > 0 && runBlocking { withTimeoutOrNull(patience) { active.first { it } } } != null
    }

    override fun covers(local: InetAddress?): Boolean = local != null && vpn && local in addresses

    override val problem: String get() = "Dein VPN ist aus. Ohne VPN sendet DnA-TV nichts (Einstellungen → Netz & Daten → Nur mit VPN senden)"

    companion object {
        private const val TAG = "AyuVpn"
        /** VPN-Apps verbinden sich nach dem Einschalten des Sticks erst nach einer Weile. */
        private const val AT_START_MS = 60_000L
        private const val AFTER_LOSS_MS = 20_000L

        internal fun patience(sinceStart: Long, sinceLoss: Long): Long = maxOf(AT_START_MS - sinceStart, AFTER_LOSS_MS - sinceLoss, 0)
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
        if (before == null) known = prefs.getBoolean(KNOWN, false) else if (next == VpnGuard.AUTO) remember(foreign)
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
            if (known || !foreign || SecureTunnel.required) return@launch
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

    override fun awaitUp(timeoutMs: Long) = watch.awaitUp(timeoutMs)
    override fun covers(local: InetAddress?) = watch.covers(local)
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
    override fun awaitUp(timeoutMs: Long) = current.awaitUp(timeoutMs)
    override fun covers(local: InetAddress?) = current.covers(local)
    override val problem: String get() = current.problem
}
