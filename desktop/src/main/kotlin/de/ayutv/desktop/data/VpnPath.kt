package de.ayutv.desktop.data

import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.platform.win32.Rasapi32
import com.sun.jna.platform.win32.WinRas
import com.sun.jna.ptr.IntByReference
import de.ayutv.desktop.Log
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap

/**
 * Läuft auf dem PC ein VPN, und geht eine Verbindung wirklich hindurch? Dann ist sie bis zum VPN-Server verschlüsselt, und „Nur
 * verschlüsselt“ lässt sie zu, auch wenn der Anbieter kein HTTPS kann. Bis 0.75.4 galt das nur auf dem Fire TV.
 *
 * Windows sagt keiner App, was ein VPN ist. Es nennt aber den Netzwerkadapter jeder Verbindung („WireGuard Tunnel“, „TAP-NordVPN Windows
 * Adapter V9“) und die VPNs, die es selbst aufgebaut hat ([dialed]). Kennt die App den Adapter nicht, zählt er nicht als VPN: lieber
 * einmal zu viel gesperrt als lesbar gesendet.
 */
object VpnPath {
    private class Adapter(val name: String, val vpn: Boolean, val readAt: Long)
    private val adapters = ConcurrentHashMap<InetAddress, Adapter>()

    /** Für Tests austauschbar: Name des Adapters mit dieser eigenen Adresse. */
    @Volatile internal var adapterOf: (InetAddress) -> String? = { NetworkInterface.getByInetAddress(it)?.run { displayName ?: name } }
    /** Mit welcher eigenen Adresse ginge es jetzt zu diesem Ziel? Gesendet wird dabei nichts. */
    @Volatile internal var wayTo: (InetAddress) -> InetAddress? = { target ->
        DatagramSocket().use { it.connect(InetSocketAddress(target, 9)); it.localAddress?.takeIf { own -> !own.isAnyLocalAddress } }
    }
    /** VPNs, die Windows selbst gerade aufgebaut hat (IKEv2, L2TP, SSTP). Ihr Adapter heißt so, wie der Nutzer die Verbindung genannt hat. */
    @Volatile internal var dialed: () -> Set<String> = ::dialedByWindows

    /** Der Adapter, über den gerade alles ins Internet geht; null ohne Netz oder wenn nicht alles denselben Weg nimmt. */
    private fun adapter(): Adapter? = ANYWHERE.map { target -> ownFor(InetAddress.getByAddress(target))?.let(::adapterWith) }.distinctBy { it?.name }.singleOrNull()

    private fun ownFor(target: InetAddress): InetAddress? = runCatching { wayTo(target) }.getOrNull()

    /** Sein Name. */
    fun way(): String? = adapter()?.name

    /** Das VPN, durch das gerade alles geht; null ohne VPN. */
    fun vpn(): String? = adapter()?.takeIf { it.vpn }?.name

    /** Verlässt eine Verbindung mit dieser eigenen Adresse den PC durch ein VPN? */
    fun carries(own: InetAddress?): Boolean = own != null && adapterWith(own)?.vpn == true

    /** Die eigene Adresse im VPN für eine Verbindung zu [target]; null: Dorthin führt es nicht (manches VPN kann nur IPv4). */
    fun source(target: InetAddress): InetAddress? = ownFor(target)?.takeIf(::carries)

    /** Nach dem Namen zu fragen dauert unter Windows einige Millisekunden, und gefragt wird vor jeder Verbindung. */
    private fun adapterWith(own: InetAddress): Adapter? {
        val now = System.nanoTime()
        adapters[own]?.takeIf { now - it.readAt < KEEP_NS }?.let { return it }
        val name = runCatching { adapterOf(own) }.getOrNull()
        if (name == null) {
            adapters -= own
            return null
        }
        return Adapter(name, isVpn(name) || name in dialed(), now).also { adapters[own] = it }
    }

    internal fun isVpn(adapter: String): Boolean = VPN.containsMatchIn(adapter) && !OPEN.containsMatchIn(adapter)

    internal fun forget() = adapters.clear()

    @Volatile private var toldDialed = false

    internal fun dialedByWindows(): Set<String> {
        if (!Platform.isWindows()) return emptySet()
        return try {
            val bytes = IntByReference(0)
            val count = IntByReference(0)
            // Zuerst nur fragen, wie viele es sind.
            Rasapi32.INSTANCE.RasEnumConnections(null, bytes, count)
            if (count.value <= 0) return emptySet()
            @Suppress("UNCHECKED_CAST")
            val list = WinRas.RASCONN().toArray(count.value) as Array<WinRas.RASCONN>
            for (c in list) c.dwSize = c.size()
            bytes.value = list[0].size() * list.size
            val result = Rasapi32.INSTANCE.RasEnumConnections(list, bytes, count)
            if (result != 0) return emptySet()
            list.take(count.value).filter { Native.toString(it.szDeviceType).equals("vpn", ignoreCase = true) }.mapTo(HashSet()) { Native.toString(it.szEntryName) }
        } catch (e: Throwable) {
            // Auch ein LinkageError: Ohne den Einwahldienst von Windows gibt es solche VPNs nicht.
            if (!toldDialed) Log.warn("VPN von Windows nicht abfragbar: ${e.javaClass.simpleName}: ${e.message}")
            toldDialed = true
            emptySet()
        }
    }

    private const val KEEP_NS = 5_000_000_000L
    /** Je ein Ziel aus der unteren und der oberen Hälfte aller Adressen: Manches VPN teilt sie auf, manches nimmt nur einzelne Netze. */
    private val ANYWHERE = listOf(byteArrayOf(9, 9, 9, 9), byteArrayOf(192.toByte(), 0, 2, 1))
    private val VPN = Regex(
        """vpn|wireguard|wintun|nordlynx|\btap-|\btun\b|\btunnel\b|openconnect|anyconnect|cisco secure client|pangp|fortinet|tailscale|warp|windscribe|mullvad|surfshark|cyberghost|private internet access""",
        RegexOption.IGNORE_CASE,
    )
    /** Tunnel von Windows selbst, die nichts verschlüsseln (IPv6 über IPv4), und die Netze virtueller Maschinen. */
    private val OPEN = Regex("""teredo|isatap|6to4|6in4|ip-https|pseudo|hyper-v|virtualbox|vmware""", RegexOption.IGNORE_CASE)
}
