package de.ayutv.data.net

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket

class SecureNetTest {
    private val usual = SecureDns.resolvers
    private val usualCheck = SecureDns.checkMs

    @After fun tidy() {
        SecureDns.resolvers = usual
        SecureDns.checkMs = usualCheck
        SecureDns.plain = okhttp3.Dns.SYSTEM
        SecureDns.enabled = true
        SecureDns.allowed = null
        ProviderTls.onlyEncrypted = false
    }

    /** Namensdienst über HTTP; [answer]: gesuchter Name → Antwort. */
    private class Resolver(private val answer: (String) -> String) : AutoCloseable {
        private val socket = ServerSocket(0, 20, InetAddress.getByName("127.0.0.1"))
        val asked = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val url get() = "http://127.0.0.1:${socket.localPort}/dns-query"

        init {
            kotlin.concurrent.thread(isDaemon = true) {
                while (true) {
                    val c = runCatching { socket.accept() }.getOrNull() ?: break
                    runCatching {
                        c.use {
                            val lines = it.getInputStream().bufferedReader()
                            val name = lines.readLine().substringAfter("name=").substringBefore('&')
                            while (lines.readLine().isNotEmpty()) Unit
                            asked += name
                            val body = answer(name)
                            it.getOutputStream().write("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: ${body.length}\r\n\r\n$body".toByteArray())
                        }
                    }
                }
            }
        }

        override fun close() = socket.close()
    }

    private fun found(name: String, ip: String) = """{"Status":0,"Answer":[{"name":"$name","type":1,"TTL":300,"data":"$ip"}]}"""

    /** Ein toter Server in der Playlist: Früher fragte die App danach fünf Minuten lang jeden Namen lesbar beim Router. */
    @Test
    fun aDeadNameDoesNotSwitchTheEncryptionOff() {
        Resolver { if (it.startsWith("tot")) """{"Status":3}""" else if (it.startsWith("gestoert")) """{"Status":2}""" else found(it, "203.0.113.60") }.use { server ->
            SecureDns.resolvers = listOf(server.url, server.url, server.url)
            assertTrue(runCatching { SecureDns.lookup("tot.anbieter.example") }.isFailure)
            assertEquals("den Namen gibt es nicht: einmal fragen genügt", 1, server.asked.size)
            assertTrue(runCatching { SecureDns.lookup("gestoert.anbieter.example") }.isFailure)
            assertEquals("203.0.113.60", SecureDns.lookup("lebt.anbieter.example").single().hostAddress)
            assertTrue(SecureDns.lastPath, SecureDns.lastPath.startsWith("verschlüsselt"))
        }
    }

    /** „Nur verschlüsselt“: Schweigt der verschlüsselte Dienst, erfährt der Router trotzdem nie, welchen Anbieter die App sucht (bis 0.80.2 schon). */
    @Test
    fun onlyEncryptedNeverAsksForANameInTheOpen() {
        val open = java.util.concurrent.ConcurrentLinkedQueue<String>()
        SecureDns.plain = okhttp3.Dns { name -> open += name; listOf(InetAddress.getByAddress(name, byteArrayOf(203.toByte(), 0, 113, 9))) }
        val closed = ServerSocket(0).use { it.localPort }
        SecureDns.resolvers = listOf("http://127.0.0.1:$closed/dns-query")
        ProviderTls.onlyEncrypted = true
        // Auch wenn die Einstellung „Verschlüsselte Namensauflösung“ aus ist.
        for (on in listOf(true, false)) {
            SecureDns.enabled = on
            repeat(2) { n ->
                val problem = runCatching { SecureDns.lookup("still$n$on.anbieter.example") }.exceptionOrNull()
                assertTrue("$problem", problem is java.net.UnknownHostException && "offen fragt die App" in problem.message.orEmpty())
            }
        }
        assertTrue("offen gefragt: $open", open.isEmpty())
        // Der VPN-Server darf gefunden werden, sonst gäbe es gar kein VPN.
        SecureDns.allowed = "vpn.example"
        assertEquals("203.0.113.9", SecureDns.lookup("vpn.example").single().hostAddress)
        assertEquals(listOf("vpn.example"), open.toList())
        // Der Dienst ist wieder da: nach wenigen Sekunden, nicht erst nach fünf Minuten. Einen Namen nur mit IPv6 kennt er auch.
        Resolver { if (it.startsWith("sechs")) """{"Status":0,"Answer":[{"type":28,"TTL":300,"data":"2001:db8::7"}]}""" else found(it, "203.0.113.62") }.use { server ->
            SecureDns.resolvers = listOf(server.url)
            val until = System.currentTimeMillis() + 10_000
            val back = generateSequence { runCatching { SecureDns.lookup("wieder.anbieter.example") }.getOrNull() ?: emptyList<InetAddress>().also { Thread.sleep(200) } }
                .first { it.isNotEmpty() || System.currentTimeMillis() > until }
            assertEquals(listOf("203.0.113.62"), back.map { it.hostAddress })
            assertEquals(InetAddress.getByName("2001:db8::7"), SecureDns.lookup("sechs.anbieter.example").single().let { InetAddress.getByAddress(it.address) })
            assertEquals(1, open.size)
        }
        // Ohne „Nur verschlüsselt“ bleibt es, wie es war.
        ProviderTls.onlyEncrypted = false
        SecureDns.enabled = false
        assertEquals("203.0.113.9", SecureDns.lookup("offen.anbieter.example").single().hostAddress)
        assertEquals(2, open.size)
    }

    /** Kurz kein Netz: Sobald der Dienst wieder antwortet, geht es verschlüsselt weiter, nicht erst nach fünf Minuten. */
    @Test
    fun encryptionComesBackByItself() {
        val closed = ServerSocket(0).use { it.localPort }
        SecureDns.checkMs = 0
        SecureDns.resolvers = listOf("http://127.0.0.1:$closed/dns-query")
        assertTrue(runCatching { SecureDns.lookup("eins.wieder.example") }.isFailure)
        Resolver { found(it, "203.0.113.61") }.use { server ->
            SecureDns.resolvers = listOf(server.url)
            // Diese eine Abfrage wartet nicht darauf, stößt das Nachsehen aber an.
            runCatching { SecureDns.lookup("zwei.wieder.example") }
            val until = System.currentTimeMillis() + 5_000
            while (server.asked.isEmpty() && System.currentTimeMillis() < until) Thread.sleep(20)
            val address = generateSequence { Thread.sleep(20); runCatching { SecureDns.lookup("drei.wieder.example") }.getOrNull() ?: emptyList() }
                .first { it.isNotEmpty() || System.currentTimeMillis() > until }
            assertEquals(listOf("203.0.113.61"), address.map { it.hostAddress })
        }
    }

    @Test
    fun readsDnsOverHttpsAnswer() {
        // Cloudflare/Google-JSON: CNAME (Typ 5) überspringen, IPv4 (Typ 1) nehmen, kürzeste Gültigkeit
        val body = """{"Status":0,"Answer":[
            {"name":"img.example.com","type":5,"TTL":600,"data":"cdn.example.net."},
            {"name":"cdn.example.net","type":1,"TTL":120,"data":"93.184.216.34"},
            {"name":"cdn.example.net","type":1,"TTL":300,"data":"93.184.216.35"}
        ]}"""
        assertEquals(listOf("93.184.216.34", "93.184.216.35") to 120, SecureDns.parseAnswer(body))
        // Name unbekannt (NXDOMAIN) und Störung beim Server des Namens: Der Dienst selbst hat geantwortet. Nur eine kaputte Antwort ist keine.
        assertSame(SecureDns.NO_SUCH_NAME, SecureDns.parseAnswer("""{"Status":3}"""))
        assertEquals(emptyList<String>(), SecureDns.parseAnswer("""{"Status":2}""")?.first)
        assertNull(SecureDns.parseAnswer("kaputt"))
        assertNull(SecureDns.parseAnswer("{}"))
        assertEquals(emptyList<String>() to 300, SecureDns.parseAnswer("""{"Status":0}"""))
    }

    @Test
    fun homeNetworkNamesStayLocal() {
        listOf("fritz.box", "nas.fritz.box", "nas.local", "router", "192.168.178.1", "tv.lan", "::1", "speedport.ip", "geraet.home.arpa").forEach {
            assertEquals(it, true, SecureDns.isLocal(it))
        }
        // „.box“ ist auch eine Endung im Internet: So ein Anbieter wurde früher offen beim Router erfragt.
        listOf("epgshare01.online", "api.opensubtitles.com", "line.anbieter.tv", "line.anbieter.box", "fritz.box.example.com").forEach {
            assertEquals(it, false, SecureDns.isLocal(it))
        }
    }

    @Test
    fun knownServicesAlwaysHttps() {
        assertEquals("https://image.tmdb.org/t/p/w500/a.jpg", HttpsUpgrade.upgrade("http://image.tmdb.org/t/p/w500/a.jpg".toHttpUrl()).toString())
        assertEquals("https://upload.wikimedia.org/x.png", HttpsUpgrade.upgrade("http://upload.wikimedia.org/x.png".toHttpUrl()).toString())
        // IPTV-Anbieter ohne HTTPS: unverändert (sonst bliebe der Stream stehen)
        val provider = "http://line.anbieter.tv:8080/live/u/p/1.ts".toHttpUrl()
        assertEquals(provider, HttpsUpgrade.upgrade(provider))
        // Ähnlicher Name, aber anderer Dienst: unverändert
        val lookalike = "http://image.tmdb.org.evil.example/x.jpg".toHttpUrl()
        assertEquals(lookalike, HttpsUpgrade.upgrade(lookalike))
    }
}
