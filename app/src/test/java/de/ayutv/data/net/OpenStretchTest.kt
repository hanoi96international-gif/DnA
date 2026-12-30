package de.ayutv.data.net

import de.ayutv.data.net.ProviderTls.withProviderTls
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Collections
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import kotlin.concurrent.thread

/** Wie weit ist ein Sender noch lesbar unterwegs, wo steht der Videoserver, und welcher VPN-Standort ist der nächste? */
class OpenStretchTest {
    private val servers = ArrayList<ServerSocket>()
    private val memory = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val http = OkHttpClient.Builder()
        .dns(object : Dns {
            override fun lookup(hostname: String) = listOf(InetAddress.getByAddress(hostname, InetAddress.getByName(if (hostname == VIDEO) VIDEO_IP else "127.0.0.1").address))
        })
        .proxy(java.net.Proxy.NO_PROXY).connectTimeout(2, TimeUnit.SECONDS).readTimeout(4, TimeUnit.SECONDS).withProviderTls().build()

    /** Kleiner Webserver; [answer]: Pfad → Status und Inhalt (bei 302 das Ziel). */
    private fun serve(tls: SSLContext? = null, ip: String = "127.0.0.1", answer: (String) -> Pair<Int, String>): Int {
        val address = InetAddress.getByName(ip)
        val socket = tls?.serverSocketFactory?.createServerSocket(0, 20, address) ?: ServerSocket(0, 20, address)
        servers += socket
        thread(isDaemon = true) {
            while (!socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: continue
                thread(isDaemon = true) {
                    runCatching {
                        client.use {
                            val lines = it.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                            val (method, path) = lines.readLine().split(' ')
                            while (lines.readLine().isNotEmpty()) Unit
                            val (code, body) = answer(path)
                            val head = "HTTP/1.1 $code X\r\nConnection: close\r\n" + if (code == 302) "Location: $body\r\nContent-Length: 0\r\n\r\n" else "Content-Type: video/mp2t\r\nContent-Length: ${body.toByteArray().size}\r\n\r\n"
                            it.getOutputStream().write((head + if (method == "HEAD" || code == 302) "" else body).toByteArray())
                        }
                    }
                }
            }
        }
        return socket.localPort
    }

    /** Wo das VPN gerade hinausgeht, und wie weit es von dort zum Videoserver ist. */
    private var exit = "Frankfurt"
    private val far = hashMapOf("Frankfurt" to 9.2, "Amsterdam" to 1.1, "Madrid" to 31.0)
    private val asked: MutableList<String> = Collections.synchronizedList(ArrayList())
    private var directoryDown = false
    private var url = ""

    private fun place(city: String, code: String, org: String) = """{"ip":"203.0.113.1","success":true,"country":"X","country_code":"$code","city":"$city","connection":{"asn":1,"org":"$org","isp":"Y"}}"""

    @Before fun start() {
        AppProxy.configure(ProxyConfig(), emptySet())
        remember()
        ProviderTls.pathEncrypted = { true }
        val directory = serve { path ->
            asked += path
            if (directoryDown) 429 to ""
            else 200 to when (path) {
                "/$VIDEO_IP" -> place("Amsterdam", "NL", "Rechenzentrum B.V.")
                "/" -> place(exit, mapOf("Frankfurt" to "DE", "Amsterdam" to "NL", "Madrid" to "ES").getValue(exit), "VPN GmbH")
                else -> """{"success":false}"""
            }
        }
        OpenStretch.directory = listOf("http://127.0.0.1:$directory/")
        OpenStretch.trace = "http://127.0.0.1:${serve { 200 to "fl=1\nip=203.0.113.1\nloc=DE\ncolo=FRA\n" }}/"
        OpenStretch.connect = { host, _, _ -> if (host == VIDEO) 20.0 + far.getValue(exit) else 20.0 }
        // Der Anbieter kann HTTPS, schickt die Sender aber von einem Server, der es nicht kann.
        val video = serve(ip = VIDEO_IP) { 200 to "GGG" }
        val redirect: (String) -> Pair<Int, String> = { path -> if ("/live/" in path) 302 to "http://$VIDEO:$video/token/1.ts" else 200 to "#EXTM3U" }
        val plain = serve(answer = redirect)
        val secure = serve(certificate, answer = redirect)
        url = "http://anbieter.example:$plain/get.php"
        ProviderTls.hint(url, secure)
        ProviderTls.learn(url)
        watch()
    }

    private fun watch() = http.newCall(Request.Builder().url(url.replace("get.php", "live/wer/geheim/1.ts")).build()).execute().use { assertEquals("GGG", it.body.string()) }

    private fun remember() = ProviderTls.start(http, object : ProviderTls.Memory {
        override fun all() = HashMap(memory)
        override fun put(key: String, value: String?) { if (value == null) memory.remove(key) else memory[key] = value }
    })

    @After fun stop() {
        servers.forEach { it.close() }
        OpenStretch.connect = real
        OpenStretch.directory = realDirectory
        OpenStretch.trace = realTrace
        ProviderTls.onlyEncrypted = false
        ProviderTls.throughout = false
        ProviderTls.pathEncrypted = { false }
        ProviderTls.clock = System::currentTimeMillis
        ProviderTls.forget()
    }

    @Test
    fun itNamesThePlaceAndTheBestLocationOfTheVpn() {
        assertTrue(OpenStretch.due(url))
        assertNull(OpenStretch.measure(http, url))
        assertEquals("9 ms · nicht weit", OpenStretch.value(url))
        val first = OpenStretch.explain(url)
        assertTrue(first, "deinem VPN-Server (Frankfurt am Main)" in first)
        assertTrue(first, "Der Videoserver steht laut Verzeichnis in Amsterdam, Niederlande (Betreiber: Rechenzentrum B.V.)." in first)
        assertTrue(first, "Kürzer wird es mit einem VPN-Standort in oder nahe Amsterdam" in first)
        assertFalse(first, "Gemessen:" in first)
        // Gerade erst gemessen: Von selbst misst die App dann nicht noch einmal.
        val before = asked.size
        assertNull(OpenStretch.measure(http, url, again = false))
        assertEquals(before, asked.size)

        exit = "Amsterdam"
        assertNull(OpenStretch.measure(http, url))
        assertEquals("1 ms · ganz nah", OpenStretch.value(url))
        val near = OpenStretch.explain(url)
        assertTrue(near, "Kürzer geht es kaum. Gemessen: Amsterdam 1 ms · Frankfurt am Main 9 ms. OK misst neu." in near)

        exit = "Madrid"
        assertNull(OpenStretch.measure(http, url))
        assertEquals("31 ms · weit weg", OpenStretch.value(url))
        val away = OpenStretch.explain(url)
        assertTrue(away, "Am kürzesten war es mit Amsterdam (1 ms): Stelle dein VPN wieder darauf." in away)
        // Wo der Videoserver steht, wird nur einmal gefragt.
        assertEquals("$asked", 1, asked.count { it == "/$VIDEO_IP" })

        // Der Bericht nennt keine Orte und keinen Betreiber.
        assertEquals("offenes Stück 31 ms, am kürzesten von 3 Standorten 1 ms (ein Videoserver)", OpenStretch.report(url))
    }

    /** Auf dem Fire TV beendet Android die App oft, während der Nutzer in der VPN-App den Standort wechselt. */
    @Test
    fun theComparisonSurvivesARestart() {
        OpenStretch.measure(http, url)
        val kept = HashMap(memory)
        ProviderTls.forget()
        memory.putAll(kept)
        remember()
        assertEquals("9 ms · nicht weit", OpenStretch.value(url))
        assertTrue(OpenStretch.matters(url))
        exit = "Amsterdam"
        assertNull(OpenStretch.measure(http, url))
        assertTrue(OpenStretch.explain(url), "Gemessen: Amsterdam" in OpenStretch.explain(url))
    }

    @Test
    fun itOnlyShowsWhereALocationHelps() {
        // Ohne VPN ist der ganze Weg lesbar, das steht schon bei der Verbindung.
        ProviderTls.pathEncrypted = { false }
        assertFalse(OpenStretch.matters(url))
        ProviderTls.pathEncrypted = { true }
        assertTrue(OpenStretch.matters(url))
        // Kann der Videoserver es doch, gibt es kein offenes Stück mehr.
        val tls = serve(certificate, VIDEO_IP) { 200 to "GGG" }
        val end = ProviderTls.openServers(url, emptyList()).single()
        ProviderTls.hint("http://$end/", tls)
        ProviderTls.check("http://$end/")
        assertFalse(OpenStretch.matters(url))
        assertTrue(OpenStretch.measure(http, url)!!.startsWith("Hier gibt es gerade nichts"))
    }

    @Test
    fun aProviderWithOneServerCountsItself() {
        val only = serve { 200 to "GGG" }
        val address = "http://anbieter.example:$only/live/wer/geheim/1.ts"
        ProviderTls.learn(address)
        assertEquals(listOf("anbieter.example:$only"), ProviderTls.openServers(address, emptyList()))
    }

    @Test
    fun withThroughoutItSaysWhatOnWouldMean() {
        ProviderTls.onlyEncrypted = true
        ProviderTls.throughout = true
        assertNull(OpenStretch.measure(http, url))
        assertTrue(OpenStretch.explain(url), OpenStretch.explain(url).startsWith("„Durchgehend“ sperrt Sender ohne HTTPS. Mit „An“ wäre nur dieses Stück lesbar"))
    }

    @Test
    fun wrongNumbersAreNotShown() {
        // Manches VPN sagt schon auf dem Gerät selbst „verbunden“.
        OpenStretch.connect = { _, _, _ -> 0.2 }
        assertTrue(OpenStretch.measure(http, url)!!.startsWith("Die Entfernung ließ sich gerade nicht messen"))
        assertEquals("", OpenStretch.value(url))
        assertTrue("Den Ort weiß die App trotzdem", "Amsterdam" in OpenStretch.explain(url))
        // Der Standort wechselt mitten in der Messung.
        var times = 0
        OpenStretch.connect = { host, _, _ -> if (++times == 5) exit = "Madrid"; if (host == VIDEO) 29.0 else 20.0 }
        assertTrue(OpenStretch.measure(http, url)!!.startsWith("Dein VPN hat gerade den Standort gewechselt"))
        assertEquals("", OpenStretch.value(url))
        // Der Videoserver antwortet nicht.
        OpenStretch.connect = { host, _, _ -> if (host == VIDEO) null else 20.0 }
        assertTrue(OpenStretch.measure(http, url)!!.startsWith("Die Entfernung ließ sich"))
    }

    /** Einen VPN-Server teilen sich viele, und die Verzeichnisse beantworten je Adresse nur eine begrenzte Zahl von Fragen am Tag. */
    @Test
    fun withoutADirectoryTheCountryIsStillKnown() {
        directoryDown = true
        assertNull(OpenStretch.measure(http, url))
        assertEquals("9 ms · nicht weit", OpenStretch.value(url))
        val text = OpenStretch.explain(url)
        assertTrue(text, "deinem VPN-Server (Deutschland)" in text && "Probiere andere Standorte" in text)
        assertFalse(text, "laut Verzeichnis" in text)
    }

    /** Die Messung selbst: Sie verbindet wirklich, sendet aber nichts. */
    @Test
    fun measuringSendsNothing() {
        val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).also { servers += it }
        assertTrue(real("127.0.0.1", server.localPort, http)!! > 0)
        server.accept().use { it.soTimeout = 2_000; assertEquals(-1, it.getInputStream().read()) }
        server.close()
        assertNull(real("127.0.0.1", server.localPort, http))
    }

    private companion object {
        const val VIDEO = "video.example"
        const val VIDEO_IP = "127.83.17.6"
        val certificate: SSLContext by lazy { ProviderTlsTest.selfSigned("anbieter.example") }
        val real = OpenStretch.connect
        val realDirectory = OpenStretch.directory
        val realTrace = OpenStretch.trace
    }
}
