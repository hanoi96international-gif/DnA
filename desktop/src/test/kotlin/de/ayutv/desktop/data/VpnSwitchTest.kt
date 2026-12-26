package de.ayutv.desktop.data

import de.ayutv.data.net.AppProxy
import de.ayutv.data.net.VpnGuard
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files

/** Der Notschalter auf dem PC: ohne das verlangte VPN geht nichts hinaus, und danach läuft alles von selbst weiter. */
class VpnSwitchTest {
    private val realAdapter = VpnPath.adapterOf
    private val realWay = VpnPath.wayTo
    private val wlan = InetAddress.getByName("192.168.1.20")
    private val tunnel = InetAddress.getByName("10.5.0.2")
    private val memory = File(Files.createTempDirectory("dna-vpn").toFile(), "vpn.txt")

    @Before fun fresh() {
        VpnSwitch.reset()
        VpnPath.forget()
        VpnPath.adapterOf = { mapOf(wlan to "Intel(R) Wi-Fi 6 AX201 160MHz", tunnel to "NordLynx Tunnel")[it] }
        vpn(false)
    }

    @After fun tidy() {
        VpnPath.adapterOf = realAdapter
        VpnPath.wayTo = realWay
        VpnPath.forget()
        VpnSwitch.reset()
    }

    private fun vpn(on: Boolean) { VpnPath.wayTo = { if (on) tunnel else wlan } }

    /** Anwählen, ohne dass jemand antwortet: Die Adresse gibt es nur in Beispielen. */
    private fun connect(): String? = runCatching {
        AppProxy.sockets.createSocket().use { it.connect(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(203.toByte(), 0, 113, 50)), 9), 300) }
    }.exceptionOrNull()?.message

    @Test
    fun whoNeverHadAVpnNoticesNothing() {
        VpnSwitch.configure(VpnGuard.AUTO, memory)
        assertEquals(VpnSwitch.Event.NONE, VpnSwitch.look(0))
        assertEquals(VpnSwitch.Event.NONE, VpnSwitch.look(60_000))
        assertFalse(VpnSwitch.required || VpnSwitch.holds || VpnSwitch.blocking.value || AppProxy.gateClosed)
        assertFalse(memory.exists())
    }

    @Test
    fun aVpnIsLearnedAndMissedAfterwards() {
        VpnSwitch.configure(VpnGuard.AUTO, memory)
        VpnSwitch.look(0)
        vpn(true)
        assertEquals(VpnSwitch.Event.CHANGED, VpnSwitch.look(1_000))
        // Noch nicht Pflicht, aber was hinausgeht, bleibt schon darin.
        assertTrue(VpnSwitch.holds && !VpnSwitch.required)
        VpnSwitch.look(1_000 + VpnSwitch.LEARN_MS)
        assertTrue(VpnSwitch.required && memory.exists())

        vpn(false)
        assertEquals(VpnSwitch.Event.CHANGED, VpnSwitch.look(20_000))
        assertTrue(AppProxy.gateClosed)
        assertFalse("ein kurzer Aussetzer stört niemanden", VpnSwitch.blocking.value)
        VpnSwitch.look(20_000 + VpnSwitch.NOTICE_MS)
        assertTrue(VpnSwitch.blocking.value)
        vpn(true)
        assertEquals(VpnSwitch.Event.BACK, VpnSwitch.look(30_000))
        assertFalse(VpnSwitch.blocking.value || AppProxy.gateClosed)

        // Nach einem Neustart weiß die App es noch.
        VpnSwitch.reset()
        vpn(false)
        VpnSwitch.configure(VpnGuard.AUTO, memory)
        assertTrue(VpnSwitch.required && AppProxy.gateClosed)
    }

    @Test
    fun aShortGlimpseIsNotAVpn() {
        VpnSwitch.configure(VpnGuard.AUTO, memory)
        VpnSwitch.look(0)
        vpn(true)
        VpnSwitch.look(1_000)
        vpn(false)
        VpnSwitch.look(4_000)
        VpnSwitch.look(60_000)
        assertFalse(VpnSwitch.required || memory.exists())
    }

    @Test
    fun withoutTheVpnNothingLeavesThePc() {
        VpnSwitch.configure(VpnGuard.ON, memory)
        // Es fehlt schon länger: gleich Bescheid statt 15 Sekunden Stillstand.
        VpnSwitch.look(System.nanoTime() / 1_000_000 - 60_000)
        val start = System.nanoTime()
        assertEquals(VpnSwitch.PROBLEM, connect())
        assertTrue("sofort", System.nanoTime() - start < 2_000_000_000)
        assertTrue(AppProxy.stoppedByGate("http://anbieter.example/live/1.ts"))
        // Geräte im Heimnetz erreicht die App weiter (Handy, Fernseher, Sicherung vom Fire TV).
        java.net.ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            AppProxy.sockets.createSocket(InetAddress.getLoopbackAddress(), server.localPort).close()
        }
    }

    @Test
    fun ifTheVpnFailsWhileConnectingTheWlanIsNotUsed() {
        VpnSwitch.configure(VpnGuard.ON, memory)
        vpn(true)
        VpnSwitch.look(0)
        // Die Adresse des VPN gibt es hier nicht (mehr): Statt mit einer anderen verbindet sich die App gar nicht.
        assertTrue(connect().orEmpty().isNotEmpty())
        // Eine Verbindung mit der Adresse des WLAN zählt nicht, auch wenn das VPN läuft.
        assertTrue(VpnSwitch.covers(tunnel))
        assertFalse(VpnSwitch.covers(wlan))
        assertEquals(tunnel, VpnSwitch.source(InetAddress.getByAddress(byteArrayOf(203.toByte(), 0, 113, 50))))
    }

    @Test
    fun onRequestItGoesOnWithoutTheVpn() {
        VpnSwitch.configure(VpnGuard.ON, memory)
        VpnSwitch.look(0)
        VpnSwitch.look(10_000)
        assertTrue(VpnSwitch.blocking.value)
        VpnSwitch.waive()
        assertFalse(VpnSwitch.blocking.value || VpnSwitch.required || AppProxy.gateClosed)
        assertEquals("jetzt nachladen", VpnSwitch.Event.BACK, VpnSwitch.look(11_000))
        // Dieselbe Einstellung noch einmal übernehmen (etwa beim Ändern des Proxys) ändert daran nichts.
        VpnSwitch.configure(VpnGuard.ON, memory)
        assertFalse(VpnSwitch.required)
        // Läuft das VPN wieder, gilt die Sperre von selbst wieder.
        vpn(true)
        VpnSwitch.look(12_000)
        vpn(false)
        VpnSwitch.look(13_000)
        assertTrue(VpnSwitch.required && AppProxy.gateClosed)
    }

    @Test
    fun turnedOffAndBackToAutomaticItLearnsAgain() {
        memory.writeText("1")
        VpnSwitch.configure(VpnGuard.AUTO, memory)
        assertTrue(VpnSwitch.required)
        VpnSwitch.configure(VpnGuard.OFF, memory)
        assertFalse(VpnSwitch.required || VpnSwitch.holds)
        VpnSwitch.configure(VpnGuard.AUTO, memory)
        assertFalse("ohne laufendes VPN keine Sperre mehr", VpnSwitch.required || memory.exists())
    }
}
