package de.ayutv.data.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Unter welcher Adresse erreicht das Handy dieses Gerät? Bei laufendem VPN gibt es mehrere private. */
class HomeNetworkTest {
    private fun best(vararg networks: Triple<String, String, String>): String? =
        networks.mapNotNull { (name, display, address) -> HomeNetwork.rank(name, display, address)?.let { it to address } }.minByOrNull { it.first }?.second

    /** Der Stick mit NordVPN: Der Tunnel hat eine 10er-Adresse und steht je nach Android zuerst in der Liste. */
    @Test
    fun theVpnAddressIsNeverUsed() {
        assertEquals("192.168.178.40", best(Triple("tun0", "tun0", "10.5.0.2"), Triple("wlan0", "wlan0", "192.168.178.40")))
        assertEquals("10.0.0.23", best(Triple("wg0", "wg0", "10.100.0.2"), Triple("wlan0", "wlan0", "10.0.0.23")))
        assertNull(best(Triple("tun0", "tun0", "10.5.0.2"), Triple("rmnet_data0", "rmnet_data0", "10.21.4.9")))
    }

    /** Windows: Die Adapter der VPN-Programme verrät nur ihr Name, dazu kommen Netze virtueller Maschinen mit 192.168er-Adressen. */
    @Test
    fun theHomeNetworkOfAPcIsFound() {
        val nord = Triple("eth7", "NordLynx Tunnel", "10.5.0.2")
        val tap = Triple("eth5", "TAP-NordVPN Windows Adapter V9", "10.8.1.4")
        val box = Triple("eth3", "VirtualBox Host-Only Ethernet Adapter", "192.168.56.1")
        assertEquals("192.168.2.10", best(nord, tap, box, Triple("wlan2", "Intel(R) Wi-Fi 6 AX201 160MHz", "192.168.2.10")))
        assertEquals("10.0.0.5", best(nord, box, Triple("wireless_32768", "Intel(R) Wi-Fi 6 AX201 160MHz", "10.0.0.5")))
        // Mit Hyper-V hängt auch der echte Anschluss an einem virtuellen Adapter: besser der als keiner.
        assertEquals("192.168.2.11", best(nord, Triple("eth9", "Hyper-V Virtual Ethernet Adapter #2", "192.168.2.11")))
    }

    /** Wi-Fi Direct (Fernbedienung, Bildübertragung) liegt neben dem WLAN und führt nicht zum Handy. */
    @Test
    fun wifiDirectComesLast() {
        assertEquals("172.16.0.8", best(Triple("p2p-wlan0-0", "p2p-wlan0-0", "192.168.49.1"), Triple("wlan0", "wlan0", "172.16.0.8")))
    }
}
