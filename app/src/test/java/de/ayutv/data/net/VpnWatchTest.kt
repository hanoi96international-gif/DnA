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
    private class Gate(override val required: Boolean, val up: Boolean, val own: String?, override val holds: Boolean = required) : AppProxy.Gate {
        override fun isUp() = up
        override fun awaitUp(timeoutMs: Long) = up
        override fun covers(local: InetAddress?) = own != null && local?.hostAddress == own
        override fun source(target: InetAddress) = own?.takeIf { target is java.net.Inet4Address }?.let(InetAddress::getByName)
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

    /** Der letzte Halt vor jeder Verbindung: ohne VPN nicht einmal ein Verbindungsaufbau, und kein IPv6 an einem VPN vorbei, das nur IPv4 kann. */
    @Test fun everySocketAsksRightBeforeItConnects() {
        fun connect(vararg address: Int) = runCatching {
            AppProxy.sockets.createSocket().use { it.connect(java.net.InetSocketAddress(InetAddress.getByAddress(ByteArray(address.size) { i -> address[i].toByte() }), 9), 5_000) }
        }.exceptionOrNull()?.message
        AppProxy.gate = Gate(required = true, up = false, own = null)
        val start = System.currentTimeMillis()
        assertEquals("VPN ist aus", connect(203, 0, 113, 50))
        assertTrue(System.currentTimeMillis() - start < 1_000)
        AppProxy.gate = Gate(required = true, up = true, own = "10.9.0.2")
        assertEquals("Das VPN führt nicht zu dieser Adresse", connect(0x20, 0x01, 0x0d, 0xb8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1))
        // Die Adresse des VPN ist schon vom Gerät verschwunden, gemeldet ist es noch nicht.
        assertEquals("VPN ist aus", connect(203, 0, 113, 50))
        assertTrue(AppProxy.stoppedByGate("http://203.0.113.50/"))
        java.net.ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            AppProxy.gate = Gate(required = true, up = false, own = null)
            assertTrue("das Gerät selbst", AppProxy.sockets.createSocket("127.0.0.1", server.localPort).use { it.isConnected })
        }
    }

    /** Das VPN fällt genau zwischen der Prüfung und dem Verbinden aus: nichts geht hinaus, und schuld ist das VPN, nicht die Adresse. */
    @Test fun aDropRightAfterTheCheckIsStillADrop() {
        AppProxy.gate = object : AppProxy.Gate {
            override val required = true
            override fun isUp() = false
            override fun awaitUp(timeoutMs: Long) = true
            override fun covers(local: InetAddress?) = false
            override fun source(target: InetAddress): InetAddress? = null
            override val problem = "VPN ist aus"
        }
        val target = java.net.InetSocketAddress(InetAddress.getByName("203.0.113.50"), 9)
        assertEquals("VPN ist aus", runCatching { AppProxy.sockets.createSocket().use { it.connect(target, 5_000) } }.exceptionOrNull()?.message)
        assertTrue(AppProxy.stoppedByGate("http://203.0.113.50/"))
        assertEquals("VPN ist aus", runCatching { AppProxy.datagrams(target).close() }.exceptionOrNull()?.message)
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

    /** Nicht die Meldung von Android zählt, sondern der Weg, den eine Verbindung gerade nähme. */
    @Test fun theWayRightNowCounts() {
        val own = java.net.DatagramSocket().use { it.connect(java.net.InetSocketAddress(InetAddress.getByName("192.0.2.1"), 9)); it.localAddress }
        org.junit.Assume.assumeTrue("Rechner ohne Netz", !own.isAnyLocalAddress)
        assertTrue(VpnWatch.routed(setOf(own)))
        assertTrue("diese Adresse hat hier niemand", !VpnWatch.routed(setOf(InetAddress.getByName("10.9.0.2"))))
        assertTrue(!VpnWatch.routed(emptySet()))
        // Eine Verbindung aus dem VPN, das eben ausfiel: keine Anfrage mehr darüber, auch nicht über den Eingang der Kette.
        java.net.ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            Socket("127.0.0.1", server.localPort).use { socket ->
                AppProxy.gate = Gate(required = true, up = false, own = "127.0.0.1")
                assertTrue(runCatching { AppProxy.checkGate("anbieter.example", null, toLocal = true) }.isFailure)
                assertTrue(runCatching { AppProxy.checkGate("anbieter.example", socket) }.isFailure)
                AppProxy.gate = Gate(required = true, up = true, own = "10.9.0.2")
                AppProxy.checkGate("anbieter.example", null, toLocal = true)
            }
        }
    }

    /** Mit Proxy dahinter (so läuft es beim Nutzer): Schuld ist trotzdem das VPN, sonst wartet der Player nicht darauf, sondern gibt auf. */
    @Test fun theVpnIsToBlameAlsoWithAProxy() {
        val http = okhttp3.OkHttpClient.Builder().proxySelector(AppProxy.selector).socketFactory(AppProxy.sockets).build()
        AppProxy.gate = Gate(required = true, up = false, own = null)
        try {
            for (type in ProxyType.entries) {
                AppProxy.configure(ProxyConfig(mode = ProxyMode.ALL, type = type, host = "203.0.113.51", port = 1080, user = "a", password = "b"), emptySet())
                val start = System.currentTimeMillis()
                val error = runCatching { http.newCall(okhttp3.Request.Builder().url("http://anbieter.example/1").build()).execute() }.exceptionOrNull()
                assertTrue("$type: $error", error is IOException)
                assertTrue("$type hat es draußen versucht", System.currentTimeMillis() - start < 2_000)
                assertEquals("$type", "VPN ist aus", AppProxy.recentFailure())
                assertTrue("$type", AppProxy.stoppedByGate("http://anbieter.example/1"))
            }
        } finally {
            AppProxy.configure(ProxyConfig(), emptySet())
        }
    }

    /** Einen SOCKS5-Proxy erreicht Java sonst selbst und fragt dabei niemanden: Mit Pflicht-VPN geht es darum über den Eingang der App. */
    @Test fun aSocksProxyIsNeverReachedWithoutAsking() {
        fun ownEntry(type: ProxyType): Boolean {
            AppProxy.configure(ProxyConfig(mode = ProxyMode.ALL, type = type, host = "203.0.113.51", port = 1080), emptySet())
            return ProxyChain.relayAt(AppProxy.selector.select(java.net.URI("http://anbieter.example/1")).single().address()) != null
        }
        try {
            AppProxy.gate = Gate(required = true, up = true, own = "10.9.0.2")
            assertTrue(ownEntry(ProxyType.SOCKS5))
            assertTrue("OkHttp nimmt dafür schon geprüfte Verbindungen", !ownEntry(ProxyType.HTTP))
            AppProxy.gate = null
            assertTrue("ohne Pflicht wie bisher", !ownEntry(ProxyType.SOCKS5))
        } finally {
            AppProxy.configure(ProxyConfig(), emptySet())
        }
    }

    /** Die Meldung steht im Player auf dem Bildschirm und landet auf Fotos. */
    @Test fun messagesNameNoServerAndNoAddress() {
        try {
            AppProxy.configure(ProxyConfig(mode = ProxyMode.ALL, type = ProxyType.SOCKS5, host = "proxy.anbieter-a.example", port = 1080), emptySet())
            AppProxy.selector.connectFailed(
                java.net.URI("http://strom.anbieter-b.example/1"), java.net.InetSocketAddress.createUnresolved("proxy.anbieter-a.example", 1080),
                IOException("failed to connect to proxy.anbieter-a.example/203.0.113.51 (port 1080) from /198.51.100.7 (port 40000) after 10000ms"),
            )
            val shown = AppProxy.recentFailure()!!
            assertTrue(shown, shown.startsWith("Proxy 1 nicht erreichbar") && listOf("anbieter-a", "anbieter-b", "203.0", "198.51").none { it in shown })
        } finally {
            AppProxy.configure(ProxyConfig(), emptySet())
        }
    }

    /** Die ersten Sekunden mit einem VPN, das die App noch nicht kennt: Pflicht ist es noch nicht, aber was hinausgeht, bleibt darin. */
    @Test fun theFirstSecondsStayInsideANewVpn() {
        fun connect(vararg address: Int) = runCatching {
            AppProxy.sockets.createSocket().use { it.connect(java.net.InetSocketAddress(InetAddress.getByAddress(ByteArray(address.size) { i -> address[i].toByte() }), 9), 1_000) }
        }.exceptionOrNull()
        AppProxy.gate = Gate(required = false, up = true, own = "10.9.0.2", holds = true)
        assertEquals("Das VPN führt nicht zu dieser Adresse", connect(0x20, 0x01, 0x0d, 0xb8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1)?.message)
        // Die Adresse des VPN gibt es hier nicht: Dieser Versuch scheitert, gesperrt ist danach nichts.
        assertTrue(connect(203, 0, 113, 50) is IOException)
        assertTrue(AppProxy.gateOpen() && !AppProxy.stoppedByGate("http://203.0.113.50/"))
        try {
            AppProxy.configure(ProxyConfig(mode = ProxyMode.ALL, type = ProxyType.SOCKS5, host = "203.0.113.51", port = 1080), emptySet())
            assertTrue("auch zum Proxy", ProxyChain.relayAt(AppProxy.selector.select(java.net.URI("http://anbieter.example/1")).single().address()) != null)
        } finally {
            AppProxy.configure(ProxyConfig(), emptySet())
        }
    }

    @Test fun switchedOffItChangesNothing() {
        AppProxy.gate = Gate(required = false, up = false, own = null)
        AppProxy.requireGate("anbieter.example")
        AppProxy.checkGate("anbieter.example", null)
    }
}
