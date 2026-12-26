package de.ayutv.desktop.data

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress

class VpnPathTest {
    private val realAdapter = VpnPath.adapterOf
    private val realWay = VpnPath.wayTo
    private val realDialed = VpnPath.dialed
    private val wlan = InetAddress.getByName("192.168.1.20")
    private val tunnel = InetAddress.getByName("10.5.0.2")

    @Before fun fresh() = VpnPath.forget()

    @After fun reset() {
        VpnPath.adapterOf = realAdapter
        VpnPath.wayTo = realWay
        VpnPath.dialed = realDialed
        VpnPath.forget()
    }

    /** VPNs, die Windows selbst aufbaut, heißen so, wie der Nutzer sie genannt hat. */
    @Test
    fun aVpnBuiltByWindowsItselfCounts() {
        VpnPath.adapterOf = { mapOf(wlan to "Intel(R) Wi-Fi 6 AX201 160MHz", tunnel to "Arbeit")[it] }
        VpnPath.wayTo = { tunnel }
        assertNull(VpnPath.vpn())
        assertEquals("Arbeit", VpnPath.way())
        VpnPath.forget()
        VpnPath.dialed = { setOf("Arbeit") }
        assertEquals("Arbeit", VpnPath.vpn())
        assertTrue(VpnPath.carries(tunnel))
        assertFalse(VpnPath.carries(wlan))
    }

    @Test
    fun theSenderIsTheAddressInsideTheVpn() {
        VpnPath.adapterOf = { mapOf(wlan to "Intel(R) Wi-Fi 6 AX201 160MHz", tunnel to "NordLynx Tunnel")[it] }
        VpnPath.wayTo = { if (it is java.net.Inet4Address) tunnel else wlan }
        assertEquals(tunnel, VpnPath.source(InetAddress.getByName("203.0.113.9")))
        assertNull("IPv6 ginge daran vorbei", VpnPath.source(InetAddress.getByName("2001:db8::1")))
        VpnPath.wayTo = { throw java.net.SocketException("Network is unreachable") }
        assertNull(VpnPath.source(InetAddress.getByName("203.0.113.9")))
    }

    @Test
    fun onlyRealVpnsCount() {
        for (name in listOf(
            "WireGuard Tunnel", "WireGuard Tunnel #2", "NordLynx Tunnel", "TAP-NordVPN Windows Adapter V9", "TAP-Windows Adapter V9", "OpenVPN Data Channel Offload",
            "Wintun Userspace Tunnel", "ProtonVPN Tunnel", "Mullvad Tunnel", "ExpressVPN TUN Driver", "Tailscale Tunnel", "Cloudflare WARP Interface Tunnel",
            "Cisco AnyConnect Virtual Miniport Adapter for Windows x64", "Windscribe VPN",
        )) assertTrue(name, VpnPath.isVpn(name))
        for (name in listOf(
            "Intel(R) Wi-Fi 6 AX201 160MHz", "Realtek PCIe GbE Family Controller", "Hyper-V Virtual Ethernet Adapter", "Microsoft Hyper-V Network Adapter",
            "VirtualBox Host-Only Ethernet Adapter", "VMware Virtual Ethernet Adapter for VMnet8", "Teredo Tunneling Pseudo-Interface", "Microsoft ISATAP Adapter",
            "Microsoft 6to4 Adapter", "Microsoft Wi-Fi Direct Virtual Adapter", "Bluetooth Device (Personal Area Network)", "WAN Miniport (PPPOE)", "Software Loopback Interface 1",
            "Tapo USB Adapter", "Tunstall Ethernet",
        )) assertFalse(name, VpnPath.isVpn(name))
    }

    @Test
    fun theVpnCountsOnlyIfEverythingGoesThroughIt() {
        VpnPath.adapterOf = { mapOf(wlan to "Intel(R) Wi-Fi 6 AX201 160MHz", tunnel to "NordLynx Tunnel")[it] }
        VpnPath.wayTo = { tunnel }
        assertEquals("NordLynx Tunnel", VpnPath.vpn())
        // Aus: Es geht wieder über das WLAN.
        VpnPath.wayTo = { wlan }
        assertNull(VpnPath.vpn())
        assertEquals("Intel(R) Wi-Fi 6 AX201 160MHz", VpnPath.way())
        // Es nimmt nur einen Teil aller Adressen, der Rest geht daran vorbei.
        VpnPath.wayTo = { if (it.address[0] in 0..127) tunnel else wlan }
        assertNull(VpnPath.vpn())
        // Kein Netz.
        VpnPath.wayTo = { null }
        assertNull(VpnPath.vpn())
        VpnPath.wayTo = { throw java.net.SocketException("Network is unreachable") }
        assertNull(VpnPath.vpn())
    }

    @Test
    fun everyConnectionIsJudgedByItsOwnAddress() {
        var asked = 0
        VpnPath.adapterOf = { asked++; mapOf(wlan to "Intel(R) Wi-Fi 6 AX201 160MHz", tunnel to "WireGuard Tunnel")[it] }
        assertTrue(VpnPath.carries(tunnel))
        assertFalse(VpnPath.carries(wlan))
        assertFalse(VpnPath.carries(null))
        // Unbekannte Adresse, etwa weil das VPN eben ausging: gesperrt.
        assertFalse(VpnPath.carries(InetAddress.getByName("203.0.113.9")))
        assertEquals(3, asked)
        // Der Name wird nicht vor jeder Verbindung neu erfragt.
        repeat(20) { assertTrue(VpnPath.carries(tunnel)) }
        assertEquals(3, asked)
    }

    /** Mit einem echten VPN dieses Rechners (Umgebung DNA_VPN: der erwartete Name). Läuft nur von Hand, einmal mit WireGuard unter Windows. */
    @Test
    fun aRealVpnIsRecognised() {
        val expected = System.getenv("DNA_VPN")
        assumeTrue("Hier läuft kein VPN", !expected.isNullOrEmpty())
        assertEquals(expected, VpnPath.vpn())
        assertTrue(VpnPath.carries(realWay(InetAddress.getByAddress(byteArrayOf(9, 9, 9, 9)))))
        // Diese Adresse führt am VPN vorbei.
        assertFalse(VpnPath.carries(realWay(InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8)))))
    }

    /** Mit den echten Adaptern dieses Rechners: Sein Weg ins Internet hat einen Namen, und der ist kein VPN. */
    @Test
    fun thisComputerAnswersToo() {
        assumeTrue("Rechner ohne Netz", runCatching { realWay(InetAddress.getByAddress(byteArrayOf(9, 9, 9, 9))) }.getOrNull() != null)
        assertTrue(VpnPath.way().orEmpty().isNotEmpty())
        assertFalse(VpnPath.carries(InetAddress.getLoopbackAddress()))
    }
}
