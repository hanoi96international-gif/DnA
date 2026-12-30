package de.ayutv.data.net

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue

/** Gewöhnliche Namensabfrage bei verlangtem VPN: nur durch das VPN, nie über das Gerät. */
class TunnelDnsTest {
    private val home = InetAddress.getByName("127.0.0.1")

    private inner class Gate(val up: Boolean) : AppProxy.Gate {
        override val required = true
        override fun isUp() = up
        override fun awaitUp(timeoutMs: Long) = up
        override fun covers(local: InetAddress?) = up
        override fun source(target: InetAddress) = home.takeIf { up }
        override val nameServers = listOf(home)
        override val problem = "VPN ist aus"
    }

    private val usual = SecureDns.resolvers

    @After fun tidy() {
        AppProxy.gate = null
        SecureDns.enabled = true
        SecureDns.resolvers = usual
        ProviderTls.onlyEncrypted = false
        ProviderTls.throughout = false
        TunnelDns.port = 53
    }

    /** Kopf und Frage, dahinter [records] mit [count] Einträgen. */
    private fun message(id: Int, code: Int, count: Int, records: ByteArray = ByteArray(0)): ByteArray {
        val question = byteArrayOf(4, 'l'.code.toByte(), 'i'.code.toByte(), 'n'.code.toByte(), 'e'.code.toByte(), 2, 't'.code.toByte(), 'v'.code.toByte(), 0, 0, 1, 0, 1)
        return ByteBuffer.allocate(12 + question.size + records.size).putShort(id.toShort()).putShort((0x8180 or code).toShort())
            .putShort(1).putShort(count.toShort()).putInt(0).put(question).put(records).array()
    }

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    @Test fun readsAddressesAndTheShortestLifetime() {
        // Erst ein anderer Name (Typ 5) für den gesuchten, dann zwei Adressen; Namen als Verweis auf die Frage.
        val alias = bytes(0xc0, 12, 0, 5, 0, 1, 0, 0, 0, 30, 0, 5, 2, 'c'.code, 'd'.code, 0xc0, 17)
        val first = bytes(0xc0, 38, 0, 1, 0, 1, 0, 0, 1, 44, 0, 4, 203, 0, 113, 50)
        val second = bytes(0xc0, 38, 0, 1, 0, 1, 0, 0, 0, 120, 0, 4, 203, 0, 113, 51)
        val (addresses, ttl) = TunnelDns.answer(7, "line.tv", message(7, 0, 3, alias + first + second))
        assertEquals(listOf("203.0.113.50", "203.0.113.51"), addresses.map { it.hostAddress })
        assertEquals("line.tv", addresses[0].hostName)
        assertEquals(120, ttl)
    }

    @Test fun refusesWhatIsNoAnswer() {
        fun problem(message: ByteArray) = runCatching { TunnelDns.answer(7, "line.tv", message) }.exceptionOrNull()
        assertTrue("den Namen gibt es nicht", problem(message(7, 3, 0)) is UnknownHostException)
        assertTrue("keine IPv4-Adresse", problem(message(7, 0, 0)) is UnknownHostException)
        assertTrue("andere Frage", problem(message(8, 0, 0)).let { it != null && it !is UnknownHostException })
        assertTrue("Störung beim Dienst", problem(message(7, 2, 0)).let { it != null && it !is UnknownHostException })
        assertTrue("abgeschnitten", problem(message(7, 0, 1, bytes(0xc0, 12, 0, 1))) != null)
    }

    @Test fun withAVpnTheDeviceIsNeverAsked() {
        val asked = ConcurrentLinkedQueue<String>()
        DatagramSocket(0, home).use { server ->
            kotlin.concurrent.thread(isDaemon = true) {
                while (true) {
                    val packet = DatagramPacket(ByteArray(600), 600)
                    if (runCatching { server.receive(packet) }.isFailure) break
                    val question = packet.data.copyOf(packet.length)
                    val name = StringBuilder()
                    var at = 12
                    while (question[at] > 0) { name.append(String(question, at + 1, question[at].toInt())).append('.'); at += question[at] + 1 }
                    asked += "$name"
                    // Das erste Paket geht verloren.
                    if (asked.size == 1) continue
                    val answer = question + bytes(0xc0, 12, 0, 1, 0, 1, 0, 0, 0, 60, 0, 4, 203, 0, 113, 50)
                    ByteBuffer.wrap(answer).putShort(2, 0x8180.toShort()).putShort(6, 1)
                    server.send(DatagramPacket(answer, answer.size, packet.socketAddress))
                }
            }
            TunnelDns.port = server.localPort
            SecureDns.enabled = false
            AppProxy.gate = Gate(up = true)
            repeat(2) { assertEquals(listOf("203.0.113.50"), SecureDns.lookup("line.anbieter.example").map { it.hostAddress }) }
            assertEquals("noch einmal gefragt, danach aus dem Gedächtnis", List(2) { "line.anbieter.example." }, asked.toList())
            AppProxy.gate = Gate(up = false)
            assertEquals("VPN ist aus", runCatching { SecureDns.lookup("anders.anbieter.example") }.exceptionOrNull()?.message)
            assertEquals("ohne VPN fragt niemand", 2, asked.size)
            // „Durchgehend“: Auch durch das VPN geht keine lesbare Frage. Mit „An“ schon, dort ist sie bis zum VPN-Server verschlüsselt.
            AppProxy.gate = Gate(up = true)
            SecureDns.resolvers = emptyList()
            ProviderTls.onlyEncrypted = true
            ProviderTls.throughout = true
            assertTrue(runCatching { SecureDns.lookup("streng.anbieter.example") }.exceptionOrNull() is UnknownHostException)
            assertEquals("lesbar hinter dem VPN: $asked", 2, asked.size)
            ProviderTls.throughout = false
            assertEquals("203.0.113.50", SecureDns.lookup("streng.anbieter.example").single().hostAddress)
        }
    }
}
