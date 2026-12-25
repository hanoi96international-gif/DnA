package de.ayutv.data.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

/** WireGuard-Datei des VPN-Anbieters: Was daraus wird, darf keinen Weg am Tunnel vorbei lassen. */
class TunnelConfigTest {
    private val key = com.wireguard.crypto.KeyPair()
    private val peer = com.wireguard.crypto.KeyPair()
    private fun file(allowed: String = "0.0.0.0/0, ::/0", dns: String = "DNS = 10.2.0.1\n", endpoint: String = "Endpoint = vpn.example:51820\n") =
        "[Interface]\r\n# Name\r\nPrivateKey = ${key.privateKey.toBase64()}\nAddress = 10.2.0.2/32\n$dns\n[Peer]\nPublicKey = ${peer.publicKey.toBase64()}\nAllowedIPs = $allowed\n$endpoint"

    private fun app(text: String) = TunnelConfig.forApp(text, "de.ayutv") { assertEquals("vpn.example", it); InetAddress.getByAddress(byteArrayOf(203.toByte(), 0, 113, 7)) }

    private fun covers(routes: Collection<com.wireguard.config.InetNetwork>, ip: String): Boolean {
        val a = InetAddress.getByName(ip).address
        return routes.any { r ->
            val b = r.address.address
            b.size == a.size && (0 until r.mask).all { i -> (a[i / 8].toInt() shr (7 - i % 8) and 1) == (b[i / 8].toInt() shr (7 - i % 8) and 1) }
        }
    }

    @Test
    fun wholeInternetGoesThroughTheTunnelButNotTheHomeNetwork() {
        for (allowed in listOf("0.0.0.0/0, ::/0", "0.0.0.0/0", "0.0.0.0/1, 128.0.0.0/1")) {
            val config = app(file(allowed))
            val routes = config.peers.single().allowedIps
            for (ip in listOf("1.1.1.1", "8.8.8.8", "9.255.255.255", "11.0.0.1", "100.64.0.1", "172.15.0.1", "172.32.0.1", "192.167.1.1", "192.169.0.1", "223.255.255.254", "2001:db8::1"))
                assertTrue("$ip liefe am Tunnel vorbei", covers(routes, ip))
            for (ip in listOf("192.168.178.20", "10.0.0.5", "172.16.3.4", "169.254.1.1", "224.0.0.251", "255.255.255.255", "127.0.0.1"))
                assertFalse("$ip ist das Heimnetz", covers(routes, ip))
            // Namensdienst des VPN: auch bei privater Adresse durch den Tunnel.
            assertTrue(covers(routes, "10.2.0.1"))
            assertEquals(setOf("de.ayutv"), config.`interface`.includedApplications)
            assertEquals("203.0.113.7", config.peers.single().endpoint.get().host)
        }
    }

    @Test
    fun withoutItsOwnDnsThePublicOnesAreUsedThroughTheTunnel() {
        assertEquals(listOf("1.1.1.1", "8.8.8.8"), app(file(dns = "")).`interface`.dnsServers.map { it.hostAddress })
    }

    @Test
    fun saysWhatIsWrongWithTheFile() {
        assertNull(TunnelConfig.problem(file()))
        assertTrue("AllowedIPs" in TunnelConfig.problem(file("192.168.0.0/16"))!!)
        assertTrue("Endpoint" in TunnelConfig.problem(file(endpoint = ""))!!)
        assertTrue("keine WireGuard-Datei" in TunnelConfig.problem("client\ndev tun\nremote vpn.example 1194")!!)
        assertTrue("keine WireGuard-Datei" in TunnelConfig.problem("")!!)
        assertTrue("Schlüssel" in TunnelConfig.problem(file().replace(key.privateKey.toBase64(), "abc="))!!)
        // Nichts aus der Datei in der Meldung.
        assertFalse(key.privateKey.toBase64() in TunnelConfig.problem(file("quatsch")).orEmpty())
    }
}
