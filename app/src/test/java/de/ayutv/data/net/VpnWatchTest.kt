package de.ayutv.data.net

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.Socket

/** Sperre ohne VPN: wie lange gewartet wird, und dass wirklich nichts daran vorbeigeht. */
class VpnWatchTest {
    private class Gate(override val required: Boolean, val up: Boolean, val own: String?) : AppProxy.Gate {
        override fun awaitUp(timeoutMs: Long) = up
        override fun covers(local: InetAddress?) = own != null && local?.hostAddress == own
        override val problem = "VPN ist aus"
    }

    @After fun tidy() { AppProxy.gate = null }

    @Test fun waitsAfterStartAndAfterALossButNotForever() {
        assertEquals("gleich nach dem Start: bis die VPN-App verbunden ist", 60_000L, VpnWatch.patience(0, 0))
        assertEquals("kurzer Aussetzer", 15_000L, VpnWatch.patience(600_000, 5_000))
        assertEquals("lange aus: sofort Bescheid", 0L, VpnWatch.patience(600_000, 21_000))
    }

    @Test fun withoutVpnNothingLeavesTheHomeNetwork() {
        AppProxy.gate = Gate(required = true, up = false, own = null)
        assertTrue(runCatching { AppProxy.requireGate("anbieter.example") }.exceptionOrNull() is IOException)
        assertTrue(AppProxy.recentFailure()!!.contains("VPN"))
        AppProxy.requireGate("192.168.1.20")
    }

    @Test fun aConnectionBesideTheVpnIsClosedBeforeAnythingIsSent() {
        java.net.ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            Socket("127.0.0.1", server.localPort).use { socket ->
                AppProxy.gate = Gate(required = true, up = true, own = "10.9.0.2")
                assertTrue(runCatching { AppProxy.checkGate("anbieter.example", socket) }.isFailure)
                assertTrue(socket.isClosed)
            }
            Socket("127.0.0.1", server.localPort).use { socket ->
                AppProxy.gate = Gate(required = true, up = true, own = "127.0.0.1")
                AppProxy.checkGate("anbieter.example", socket)
                assertTrue(!socket.isClosed)
            }
        }
    }

    /** Der Player wartet dann auf das VPN, statt Sender oder Film für gestört zu halten. */
    @Test fun playbackKnowsThatOnlyTheVpnIsMissing() {
        AppProxy.gate = Gate(required = true, up = false, own = null)
        assertTrue(runCatching { AppProxy.requireGate("anbieter.example") }.isFailure)
        assertTrue(AppProxy.stoppedByGate("http://anbieter.example:80/movie/1.mkv"))
        assertTrue("eigene Aufnahme", !AppProxy.stoppedByGate("file:///data/aufnahme.ts"))
        assertTrue("im Heimnetz", !AppProxy.stoppedByGate("http://192.168.1.20:8080/film.mkv"))
        assertTrue("länger her", !AppProxy.stoppedByGate("http://anbieter.example/1", System.currentTimeMillis() + 6_000))
        assertTrue(!AppProxy.gateOpen())
        AppProxy.gate = Gate(required = true, up = true, own = "10.9.0.2")
        assertTrue(AppProxy.gateOpen())
        // Wieder da, und der Anbieter lehnt ab: Das ist ein gewöhnlicher Fehler mit Pausen, sonst fragte die App ohne Pause nach.
        AppProxy.requireGate("anbieter.example")
        assertTrue(!AppProxy.stoppedByGate("http://anbieter.example/1") && AppProxy.recentFailure() == null)
        AppProxy.gate = null
        assertTrue("ohne Sperre", AppProxy.gateOpen() && !AppProxy.stoppedByGate("http://anbieter.example/1"))
    }

    @Test fun switchedOffItChangesNothing() {
        AppProxy.gate = Gate(required = false, up = false, own = null)
        AppProxy.requireGate("anbieter.example")
        AppProxy.checkGate("anbieter.example", null)
    }
}
