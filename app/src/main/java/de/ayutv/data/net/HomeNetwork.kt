package de.ayutv.data.net

import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Eigene Adresse im Heimnetz: für die Fernbedienung und Einrichtung per Handy, das Übersetzen über ein zweites Gerät und die Übertragung zum
 * Fernseher. Läuft ein VPN (NordVPN liegt auf dem Stick), hat das Gerät noch eine private Adresse, die des Tunnels: Die darf es nie sein, unter
 * ihr erreicht das Handy niemanden. Ohne Android-Klassen, die Windows-App nutzt dasselbe.
 */
object HomeNetwork {
    /** Netzwerke im Haus mit ihrer IPv4-Adresse, das wahrscheinlichste zuerst. */
    fun interfaces(): List<Pair<NetworkInterface, Inet4Address>> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { runCatching { it.isUp && !it.isLoopback && !it.isPointToPoint && !it.isVirtual }.getOrDefault(false) }
            .mapNotNull { ni -> ni.inetAddresses.toList().filterIsInstance<Inet4Address>().firstOrNull { it.isSiteLocalAddress }?.let { ni to it } }
            .mapNotNull { found -> rank(found.first.name, found.first.displayName, found.second.hostAddress.orEmpty())?.let { it to found } }
            .sortedBy { it.first }.map { it.second }
    }.getOrDefault(emptyList())

    fun address(): String? = interfaces().firstOrNull()?.second?.hostAddress

    /** Je kleiner, desto eher ist es das Heimnetz; null: ganz sicher nicht (Tunnel, Mobilfunk). */
    internal fun rank(name: String, display: String?, address: String): Int? {
        val short = name.lowercase()
        val long = display.orEmpty().lowercase()
        if (MOBILE_OR_TUNNEL.any(short::startsWith) || TUNNEL.containsMatchIn(long)) return null
        return when {
            // Wi-Fi Direct (Fernbedienungen und Bildübertragung) und Netze, die nur in diesem Rechner bestehen: nur, wenn sonst nichts da ist.
            short.startsWith("p2p") || VIRTUAL.containsMatchIn(long) -> 4
            HOME.any(short::startsWith) -> 0
            else -> 2
        } + if (address.startsWith("192.168.")) 0 else 1
    }

    /** „wireless“: So nennt Java unter Windows das WLAN seit Version 21. */
    private val HOME = listOf("wlan", "eth", "en", "wireless")
    private val MOBILE_OR_TUNNEL = listOf("tun", "tap", "ppp", "wg", "ipsec", "utun", "rmnet", "ccmni", "pdp")
    /** So heißen die Adapter der VPN-Programme unter Windows. */
    private val TUNNEL = Regex("""vpn|nordlynx|wireguard|wintun|tunnel|\btap\b|tap-""")
    private val VIRTUAL = Regex("""virtual|hyper-v|vethernet|vmware|bluetooth|wsl""")
}
