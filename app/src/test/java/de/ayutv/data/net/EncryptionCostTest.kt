package de.ayutv.data.net

import de.ayutv.data.net.ProviderTls.withProviderTls
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import kotlin.concurrent.thread

/**
 * „Der Fehler ist erst seit der ganzen Verschlüsselung dazugekommen“, „‚An‘ und ‚Durchgehend‘ funktionieren nicht“ (31.12.): Was kostet das Öffnen eines
 * Senders, wenn die App nach HTTPS sucht? Nachgestellt ist der Anbieter des Nutzers: Alles läuft über Proxy 1 (SOCKS5) in einem VPN. Der Hauptserver kann
 * HTTPS, verteilt die Sender auf acht Video-Server ohne HTTPS (443, 8443 und 25463 schweigen) und antwortet nicht auf die Frage, ob er ein Video selbst
 * schickt (Kurzbericht 30.12.).
 */
class EncryptionCostTest {
    private val memory = ConcurrentHashMap<String, String>()
    private val closing = CopyOnWriteArrayList<AutoCloseable>()
    /** Verbindungen, die der Proxy aufbauen sollte: „server:port“. */
    private val asked = CopyOnWriteArrayList<String>()
    /** Anfragen, wie sie bei den Servern ankamen: „server:port /pfad“. */
    private val seen = CopyOnWriteArrayList<String>()
    /** Video-Server, die gerade nicht antworten. */
    private val dead: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private fun listen(tls: SSLContext?, serve: (Socket) -> Unit): Int {
        val local = InetAddress.getByName("127.0.0.1")
        val server = tls?.serverSocketFactory?.createServerSocket(0, 50, local) ?: ServerSocket(0, 50, local)
        closing += AutoCloseable { server.close() }
        thread(isDaemon = true) {
            while (true) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                closing += AutoCloseable { socket.close() }
                thread(isDaemon = true) { runCatching { serve(socket) } }
            }
        }
        return server.localPort
    }

    private fun web(name: String, tls: SSLContext? = null, answer: (String) -> String?): Int = listen(tls) { socket ->
        val lines = socket.getInputStream().bufferedReader()
        val (method, path) = lines.readLine().split(' ')
        while (lines.readLine().isNotEmpty()) Unit
        if (method != "HEAD") seen += "$name $path"
        val text = answer(path) ?: return@listen Thread.sleep(60_000)
        socket.getOutputStream().write(text.toByteArray())
        socket.close()
    }

    private val panel: (String) -> String? = { path ->
        when {
            ".php" in path -> "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 2\r\n\r\n{}"
            "/live/klartext/" in path -> path.substringAfterLast('/').substringBefore('.').toInt().let { n ->
                "HTTP/1.1 302 Found\r\nLocation: http://video${n % 8}.example/live/play/marke$n/$n\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            }
            path == "/" -> "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            mainHasVideos -> VIDEO
            else -> null
        }
    }
    @Volatile private var mainHasVideos = false

    /** Proxy 1. Was er nicht kennt, darauf kommt nie eine Antwort. */
    private fun proxy(doors: Map<String, Int>): Int = listen(null) { client ->
        val input = DataInputStream(client.getInputStream())
        input.readUnsignedByte()
        input.readFully(ByteArray(input.readUnsignedByte()))
        client.getOutputStream().write(byteArrayOf(5, 0))
        input.readFully(ByteArray(3))
        val host = if (input.readUnsignedByte() == 3) String(ByteArray(input.readUnsignedByte()).also(input::readFully))
        else ByteArray(4).also(input::readFully).joinToString(".") { (it.toInt() and 0xFF).toString() }
        val target = "$host:${input.readUnsignedShort()}"
        asked += target
        val door = doors[target]?.takeIf { host !in dead } ?: return@listen Thread.sleep(60_000)
        val server = Socket("127.0.0.1", door)
        closing += AutoCloseable { server.close() }
        client.getOutputStream().write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
        thread(isDaemon = true) { runCatching { input.copyTo(server.getOutputStream(), 1024) } }
        runCatching { server.getInputStream().copyTo(client.getOutputStream(), 1024) }
        client.close()
    }

    private val http = OkHttpClient.Builder().proxySelector(AppProxy.selector).socketFactory(AppProxy.sockets).connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS).withProviderTls().build()

    private fun restart() = ProviderTls.start(http, object : ProviderTls.Memory {
        override fun all() = HashMap(memory)
        override fun put(key: String, value: String?) { if (value == null) memory.remove(key) else memory[key] = value }
    })

    @Before fun start() {
        java.net.Authenticator.setDefault(AppProxy.socksAuthenticator)
        ProviderTls.forget()
        val doors = mapOf("anbieter.example:80" to web("anbieter:80", answer = panel), "anbieter.example:443" to web("anbieter:443", tls, panel)) +
            (0..7).associate { n -> "video$n.example:80" to web("video$n") { VIDEO } }
        AppProxy.configure(ProxyConfig(mode = ProxyMode.ALL, type = ProxyType.SOCKS5, host = "127.0.0.1", port = proxy(doors)), emptySet())
        restart()
        ProviderTls.pathEncrypted = { true }
        AppProxy.gate = vpn
        // Die Playlist ist geladen: Der Hauptserver kann HTTPS.
        assertEquals("{}", get(LIST))
        assertTrue("$seen", seen.all { it.startsWith("anbieter:443 ") })
        seen.clear(); asked.clear()
    }

    @After fun stop() {
        closing.forEach { runCatching { it.close() } }
        ProviderTls.onlyEncrypted = false
        ProviderTls.throughout = false
        ProviderTls.pathEncrypted = { false }
        ProviderTls.silentMs = 4_000
        ProviderTls.settleMs = 20_000
        ProviderTls.pauseMs = 1_500
        ProviderTls.clock = System::currentTimeMillis
        ProviderTls.forget()
        AppProxy.gate = null
        AppProxy.configure(ProxyConfig(), emptySet())
    }

    /** Das VPN des Geräts, wie beim Nutzer: Ohne es geht nichts hinaus, und jede Verbindung zum Proxy läuft darin. */
    private val vpn = object : AppProxy.Gate {
        override val required = true
        override val problem = "Kein VPN"
        override fun isUp() = true
        override fun awaitUp(timeoutMs: Long) = true
        override fun covers(local: InetAddress?) = true
        override fun source(target: InetAddress): InetAddress? = InetAddress.getByName("127.0.0.1")
    }

    private fun get(url: String): String = http.newCall(Request.Builder().url(url).build()).execute().use { it.body.string() }
    private fun channel(n: Int) = "http://anbieter.example/live/klartext/geheim/$n.ts"

    /** Öffnet den Sender und sagt, wie lange es dauerte. Wer länger als [patience] davorsitzt, schaltet weg (-1). */
    private fun open(n: Int, patience: Long = 6_000): Long {
        val call = http.newCall(Request.Builder().url(channel(n)).build())
        val began = System.nanoTime()
        val leave = thread(isDaemon = true) { runCatching { Thread.sleep(patience); call.cancel() } }
        val text = runCatching { call.execute().use { it.body.string() } }.getOrNull()
        leave.interrupt()
        return if (text == "GGG") (System.nanoTime() - began) / 1_000_000 else -1
    }

    /** Verbindungen zu den Video-Servern, die nichts mit dem Sender selbst zu tun haben. */
    private fun knocks() = asked.filter { it.startsWith("video") && !it.endsWith(":80") }

    /** „An“ mit VPN: Jeder Sender geht auf, auch von einem Video-Server, den die App noch nie sah, und mit genau so vielen Anfragen wie bei „Aus“. */
    @Test
    fun withOnEveryChannelOpensLikeWithOff() {
        val off = (0..3).map { open(it) }
        val plain = seen.toList()
        seen.clear()
        ProviderTls.forget()
        restart()
        get(LIST)
        seen.clear()
        ProviderTls.onlyEncrypted = true
        val on = (0..3).map { open(it) }
        assertEquals("dieselben Anfragen, aus: $off ms, an: $on ms", plain, seen.toList())
        // Beim allerersten Video-Server wartet sie kurz, ob er HTTPS kann. Für die übrigen weiß sie es dann.
        assertTrue("aus: $off ms, an: $on ms", on.first() in 0..2_500 && on.drop(1).all { it in 0..700 })
    }

    /** Die Video-Server eines Anbieters sind gleich eingerichtet: Zwei Neins genügen, auch nach einem Neustart. Vorher klopfte die App bei jedem an, stündlich. */
    @Test
    fun twoServersSpeakForTheOthers() = twoServersSpeakForTheOthers(withVpn = true)

    /** Ohne VPN spricht Java selbst mit dem Proxy. Schweigt der zu einem Port, war das nicht von einem gestörten Proxy zu unterscheiden. */
    @Test
    fun twoServersSpeakForTheOthersWithoutVpnToo() = twoServersSpeakForTheOthers(withVpn = false)

    private fun twoServersSpeakForTheOthers(withVpn: Boolean) {
        if (!withVpn) AppProxy.gate = null
        ProviderTls.onlyEncrypted = withVpn
        ProviderTls.settleMs = 0
        for (n in 0..7) assertTrue("Sender $n", open(n) >= 0)
        waitIdle()
        val first = knocks()
        assertTrue("$first", first.map { it.substringBefore(':') }.toSet().size <= 2)
        val kept = HashMap(memory)
        ProviderTls.forget()
        memory.putAll(kept)
        restart()
        ProviderTls.clock = { System.currentTimeMillis() + 26 * 3_600_000L }
        for (n in 8..15) assertTrue("Sender $n", open(n) >= 0)
        waitIdle()
        assertEquals("nach einem Neustart am nächsten Tag", first, knocks())
        assertEquals(ProviderTls.State.LISTS_ONLY, ProviderTls.state(LIST))
        val text = ProviderTls.status(LIST).detail
        assertTrue(text, "Dort geht es nicht: Port " in text && "443/8443/25463: keine Antwort" in text)
        // Damit steht auch fest, dass mit „Durchgehend“ nichts von ihm spielte (Einstellungen, Schutzschild, Kurzbericht).
        assertTrue(ProviderTls.neverEncrypted(LIST))
        assertTrue(Shield.way("A", LIST, emptyList()).never)
        // Nach ein paar Tagen fragt sie wieder: Anbieter stellen um.
        ProviderTls.clock = { System.currentTimeMillis() + 5 * 24 * 3_600_000L }
        assertTrue(open(16) >= 0)
        waitIdle()
        assertTrue(knocks().size > first.size)
    }

    /** Bei „Aus“ gehört die Leitung beim Öffnen ganz dem Sender. Nach HTTPS fragt die App erst, wenn er eine Weile läuft. */
    @Test
    fun withOffNothingElseHappensWhileAChannelOpens() {
        for (n in 0..3) assertTrue("Sender $n", open(n) in 0..1_500)
        Thread.sleep(1_000)
        assertEquals(emptyList<String>(), knocks())
    }

    /**
     * Ein Video-Server ist tot, und der Zuschauer schaltet dreimal weg. Der Hauptserver hat jedes Mal geantwortet: Er gilt nicht als stumm, und seine
     * Adressen (mit Benutzername und Passwort) gehen weiter nur über HTTPS hinaus.
     */
    @Test
    fun aDeadVideoServerIsNotBlamedOnTheMainServer() {
        ProviderTls.silentMs = 200
        for (n in 0..1) assertTrue(open(n) >= 0)
        dead += "video5.example"
        repeat(5) { assertEquals(-1, open(5 + 8 * it, patience = 500)) }
        for (n in 2..3) assertTrue("Sender $n", open(n) >= 0)
        assertEquals("lesbar: $seen", emptyList<String>(), seen.filter { it.startsWith("anbieter:80 ") })
        assertEquals(ProviderTls.State.LISTS_ONLY, ProviderTls.state(LIST))
    }

    /**
     * Die Suche nach einem verschlüsselten Weg öffnet Sender mit dem Zugang des Nutzers, und der erlaubt eine Verbindung. Ein Ergebnis gilt deshalb für den
     * ganzen Anbieter. Vorher begann sie bei jedem neuen Video-Server von vorn, sobald 15 s niemand eine Taste drückte.
     */
    @Test
    fun oneSearchAnswersForAllServers() {
        ProviderTls.pauseMs = 0
        assertTrue(open(0) >= 0)
        assertTrue(ProviderTls.worthSearching(LIST))
        assertTrue(ProviderTls.searchQuietly(LIST, emptyList(), listOf(0, 1, 2).map(::channel), "Test", { false }))
        assertFalse(ProviderTls.worthSearching(LIST))
        val signals = ProviderTls.wanted.value
        for (n in 3..7) {
            assertTrue(open(n) >= 0)
            assertFalse("Sender $n", ProviderTls.worthSearching(LIST))
        }
        assertEquals("niemand weckt die Suche", signals, ProviderTls.wanted.value)
    }

    /**
     * Der Hauptserver sprang bei der Suche ein, schickt inzwischen aber nur noch einen Ersatzfilm, obwohl der Zugang frei ist. Dann kommt der Sender wieder
     * vom Video-Server.
     */
    @Test
    fun aDetourToASubstituteFilmEnds() {
        ProviderTls.pauseMs = 0
        assertTrue(open(0) >= 0)
        mainHasVideos = true
        assertTrue(ProviderTls.searchQuietly(LIST, emptyList(), listOf(0).map(::channel), "Test", { false }))
        seen.clear()
        assertTrue(open(8) >= 0)
        assertEquals(listOf("anbieter:443 /live/klartext/geheim/8.ts", "anbieter:443 /live/play/marke8/8"), seen.toList())
        ProviderTls.notTheChannel(channel(8))
        seen.clear()
        assertTrue(open(8) >= 0)
        assertEquals(listOf("anbieter:443 /live/klartext/geheim/8.ts", "video0 /live/play/marke8/8"), seen.toList())
    }

    private fun waitIdle() {
        val until = System.nanoTime() + 60_000_000_000
        while (!ProviderTls.idle && System.nanoTime() < until) Thread.sleep(20)
    }

    companion object {
        private const val LIST = "http://anbieter.example/player_api.php?username=klartext&password=geheim"
        private const val VIDEO = "HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nContent-Length: 3\r\nConnection: close\r\n\r\nGGG"
        private lateinit var tls: SSLContext
        @BeforeClass @JvmStatic fun certificate() { tls = ProviderTlsTest.selfSigned("anbieter.example") }
    }
}
