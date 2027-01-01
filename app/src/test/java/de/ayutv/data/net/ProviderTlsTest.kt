package de.ayutv.data.net

import de.ayutv.data.net.ProviderTls.withProviderTls
import kotlinx.coroutines.launch
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.security.KeyStore
import java.util.Collections
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/** HTTPS zum Anbieter: von selbst, sobald er es kann, und nie so, dass deshalb etwas nicht mehr spielt. */
class ProviderTlsTest {
    private val servers = ArrayList<Server>()
    private val memory = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val http = OkHttpClient.Builder()
        .dns(object : Dns { override fun lookup(hostname: String) =
            // Die Server mit den Videos stehen woanders als der Anbieter selbst.
            listOf(InetAddress.getByAddress(hostname, InetAddress.getByName(if (hostname in ELSEWHERE) OTHER_IP else "127.0.0.1").address)) })
        .proxy(java.net.Proxy.NO_PROXY).connectTimeout(2, TimeUnit.SECONDS).readTimeout(4, TimeUnit.SECONDS)
        .withProviderTls().build()

    /** Kleiner Webserver; [answer]: Pfad → Status, Inhaltstyp, Inhalt (bei 302 das Ziel). [onHead]: was er vor der Antwort auf eine Probe tut, true = auflegen. */
    private inner class Server(
        tls: SSLContext?, ip: String = "127.0.0.1", at: Int = 0, private val onHead: () -> Boolean = { false },
        private val answer: (String) -> Triple<Int, String, String>,
    ) {
        constructor(tls: SSLContext?, answer: (String) -> Triple<Int, String, String>) : this(tls, "127.0.0.1", answer = answer)

        private val socket: ServerSocket = InetAddress.getByName(ip).let { tls?.serverSocketFactory?.createServerSocket(at, 20, it) ?: ServerSocket(at, 20, it) }
        val port get() = socket.localPort
        val seen: MutableList<String> = Collections.synchronizedList(ArrayList())

        init {
            servers += this
            kotlin.concurrent.thread(isDaemon = true) {
                while (!socket.isClosed) {
                    val c = runCatching { socket.accept() }.getOrNull() ?: continue
                    kotlin.concurrent.thread(isDaemon = true) {
                        runCatching {
                            c.use {
                                val lines = c.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                                val first = lines.readLine()
                                // Ein TLS-Handschlag ist nichts Lesbares, auch wenn seine Zufallsbytes einmal ein Leerzeichen und eine Leerzeile enthalten.
                                if (!first.endsWith(" HTTP/1.1")) return@use
                                val (method, path) = first.split(' ')
                                while (lines.readLine().isNotEmpty()) Unit
                                if (method != "HEAD") seen += path else if (onHead()) return@use
                                val (code, type, body) = answer(path)
                                val head = "HTTP/1.1 $code X\r\nConnection: close\r\nContent-Type: $type\r\n" + if (code == 302) "Location: $body\r\nContent-Length: 0\r\n\r\n" else "Content-Length: ${body.length}\r\n\r\n"
                                c.getOutputStream().write((head + if (method == "HEAD" || code == 302) "" else body).toByteArray(Charsets.ISO_8859_1))
                            }
                        }
                    }
                }
            }
        }

        fun close() = socket.close()
    }

    /** Das System sucht nur für den ersten einen freien Port. Hat ihn unter der zweiten Adresse gerade ein anderes Programm, beide noch einmal. */
    private fun onSamePort(one: () -> Server, other: (port: Int) -> Server): Pair<Server, Server> {
        repeat(20) {
            val a = one()
            try { return a to other(a.port) } catch (_: java.net.BindException) { a.close() }
        }
        error("20-mal kein Port frei, der unter beiden Adressen geht")
    }

    private val panel: (String) -> Triple<Int, String, String> = { path ->
        if (".php" in path) Triple(200, "text/html", "{\"user_info\":{}}") else Triple(200, "video/mp2t", "GGG")
    }

    @Before fun start() {
        AppProxy.configure(ProxyConfig(), emptySet())
        ProviderTls.start(http, object : ProviderTls.Memory {
            override fun all() = HashMap(memory)
            override fun put(key: String, value: String?) { if (value == null) memory.remove(key) else memory[key] = value }
        })
    }

    @After fun stop() {
        servers.forEach { it.close() }
        AppProxy.gate = null
        ProviderTls.silentMs = 4_000
        ProviderTls.pauseMs = 1_500
        ProviderTls.onlyEncrypted = false
        ProviderTls.throughout = false
        ProviderTls.pathEncrypted = { false }
        ProviderTls.insideVpn = { ProviderTls.pathEncrypted() }
        ProviderTls.clock = System::currentTimeMillis
        ProviderTls.forget()
    }

    private fun get(url: String): Pair<Int, String> = http.newCall(Request.Builder().url(url).build()).execute().use { it.code to it.body.string() }
    private fun list(server: Server, host: String = "anbieter.example") = "http://$host:${server.port}/player_api.php?username=klartext"
    private fun video(server: Server, host: String = "anbieter.example", number: Int = 1) = "http://$host:${server.port}/live/klartext/geheim/$number.ts"
    /** Nur der Port: [ProviderTls.hint] fragt sonst gleich nach. */
    @Suppress("UNCHECKED_CAST")
    private fun hintOnly(url: String, port: Int) {
        val hints = ProviderTls::class.java.getDeclaredField("hints").apply { isAccessible = true }.get(ProviderTls) as MutableMap<String, Int>
        hints[java.net.URI(url).let { "${it.host}:${it.port}" }] = port
    }
    private fun logo(server: Server) = "http://anbieter.example:${server.port}/logos/1.png"
    private val picture = Triple(200, "image/png", "PNG")

    @Test
    fun everythingGoesEncryptedWhenTheProviderCan() {
        val plain = Server(null, panel)
        val secure = Server(first, panel)
        ProviderTls.hint(list(plain), secure.port)
        assertEquals(200 to "{\"user_info\":{}}", get(list(plain)))
        assertEquals(200 to "GGG", get(video(plain)))
        assertEquals(listOf("/player_api.php?username=klartext", "/live/klartext/geheim/1.ts"), secure.seen)
        assertTrue("lesbar gesendet: ${plain.seen}", plain.seen.isEmpty())
        assertEquals(ProviderTls.State.SELF_SIGNED, ProviderTls.state(list(plain)))
        // Nach einem Neustart gleich richtig, ohne neue Probe.
        val kept = HashMap(memory)
        ProviderTls.forget()
        memory.putAll(kept)
        start()
        get(video(plain))
        assertEquals(3, secure.seen.size)
        assertTrue(plain.seen.isEmpty())
    }

    @Test
    fun anotherServiceOnThatPortChangesNothing() {
        val plain = Server(null, panel)
        val other = Server(first) { Triple(200, "text/html", "<!DOCTYPE html><html>Router</html>") }
        ProviderTls.hint(list(plain), other.port)
        repeat(3) { assertEquals("{\"user_info\":{}}", get(list(plain)).second) }
        repeat(3) { assertEquals("GGG", get(video(plain)).second) }
        // Je einmal versucht, danach nicht mehr.
        assertEquals(2, other.seen.size)
        assertEquals(6, plain.seen.size)
        assertEquals(ProviderTls.State.PLAIN, ProviderTls.state(list(plain)))
    }

    @Test
    fun videosMayStayPlainWhileListsAreEncrypted() {
        val plain = Server(null, panel)
        val secure = Server(first) { if (".php" in it) panel(it) else Triple(404, "text/plain", "") }
        ProviderTls.hint(list(plain), secure.port)
        repeat(2) { get(list(plain)); assertEquals("GGG", get(video(plain)).second) }
        assertTrue("Zugangsdaten der Listen lesbar", plain.seen.none { ".php" in it })
        assertEquals(ProviderTls.State.LISTS_ONLY, ProviderTls.state(list(plain)))
    }

    @Test
    fun realErrorsAreNotBlamedOnHttps() {
        val plain = Server(null) { Triple(403, "text/plain", "") }
        val secure = Server(first) { Triple(403, "text/plain", "") }
        ProviderTls.hint(list(plain), secure.port)
        ProviderTls.learn(list(plain))
        assertEquals(403, get(video(plain)).first)
        assertEquals(403, get(video(plain)).first)
        assertEquals(ProviderTls.State.SELF_SIGNED, ProviderTls.state(list(plain)))
    }

    @Test
    fun providerWithoutHttpsWorksAsBefore() {
        val plain = Server(null, panel)
        assertEquals("{\"user_info\":{}}", get(list(plain)).second)
        assertEquals("GGG", get(video(plain)).second)
        assertEquals(ProviderTls.State.PLAIN, ProviderTls.state(list(plain)))
    }

    @Test
    fun onlyEncryptedBlocksInsteadOfSendingReadable() {
        val plain = Server(null, panel)
        ProviderTls.onlyEncrypted = true
        val error = runCatching { get(list(plain)) }.exceptionOrNull()
        assertTrue("$error", error is IOException && "Nur verschlüsselt" in error.message!!)
        assertFalse("Server im Klartext in der Meldung", "anbieter.example" in error!!.message!!)
        assertTrue(plain.seen.isEmpty())
        // Durch den VPN-Tunnel ist der Weg selbst verschlüsselt.
        ProviderTls.pathEncrypted = { true }
        assertEquals(200, get(list(plain)).first)
    }

    /** Unter Windows hält nichts die Verbindungen im VPN fest: Es zählt jede einzelne, unmittelbar bevor etwas gesendet wird. */
    @Test
    fun aConnectionBesideTheVpnIsStillBlocked() {
        val plain = Server(null, panel)
        ProviderTls.onlyEncrypted = true
        ProviderTls.pathEncrypted = { true }
        val asked = Collections.synchronizedList(ArrayList<InetAddress?>())
        ProviderTls.insideVpn = { asked += it; true }
        val own = InetAddress.getByName("127.83.17.6")
        fun ask() = http.newBuilder().socketFactory(object : javax.net.SocketFactory() {
            override fun createSocket() = java.net.Socket().apply { bind(java.net.InetSocketAddress(own, 0)) }
            override fun createSocket(host: String?, port: Int) = throw IOException()
            override fun createSocket(host: InetAddress?, port: Int) = throw IOException()
            override fun createSocket(host: String?, port: Int, local: InetAddress?, localPort: Int) = throw IOException()
            override fun createSocket(host: InetAddress?, port: Int, local: InetAddress?, localPort: Int) = throw IOException()
        }).build().newCall(Request.Builder().url(video(plain)).build()).execute().use { it.code to it.body.string() }
        assertEquals(200 to "GGG", ask())
        assertEquals(1, plain.seen.size)

        ProviderTls.insideVpn = { false }
        val problem = runCatching { ask() }.exceptionOrNull()?.message.orEmpty()
        assertTrue(problem, "geht am VPN vorbei" in problem)
        assertEquals("Trotzdem gesendet", 1, plain.seen.size)
        assertTrue("$asked", asked.isNotEmpty())
    }

    @Test
    fun redirectsToAnotherServerAreEncryptedToo() {
        val target = Server(null, OTHER_IP, answer = panel)
        val targetTls = Server(second, OTHER_IP, answer = panel)
        val redirect: (String) -> Triple<Int, String, String> = { if (".php" in it) panel(it) else Triple(302, "text/plain", "http://verteiler.example:${target.port}/live/token/1.ts") }
        val plain = Server(null, redirect)
        val secure = Server(first, redirect)
        ProviderTls.hint(list(plain), secure.port)
        ProviderTls.learn(list(plain))
        ProviderTls.hint(video(target, "verteiler.example"), targetTls.port)
        ProviderTls.learn(video(target, "verteiler.example"))
        assertEquals("GGG", get(video(plain)).second)
        assertEquals(listOf("/live/token/1.ts"), targetTls.seen)
        assertTrue(plain.seen.isEmpty() && target.seen.isEmpty())
        // Lehnt der Verteiler über HTTPS ab, beginnt die Anfrage von vorn (die Marke in seiner Adresse kann verbraucht sein).
        targetTls.close()
        val broken = Server(second, OTHER_IP) { Triple(500, "text/plain", "") }
        ProviderTls.forget()
        ProviderTls.hint(list(plain), secure.port + 0)
        ProviderTls.learn(list(plain))
        ProviderTls.hint(video(target, "verteiler.example"), broken.port)
        ProviderTls.learn(video(target, "verteiler.example"))
        assertEquals("GGG", get(video(plain)).second)
        assertEquals(1, broken.seen.size)
        assertEquals(1, target.seen.size)
        // Schuld ist nur er: Die Adresse davor trägt Benutzername und Passwort, sie geht weiter nur verschlüsselt hinaus. Und das steht auch da.
        assertTrue("lesbar: ${plain.seen}", plain.seen.isEmpty())
        val status = ProviderTls.status(list(plain))
        assertEquals("$status", ProviderTls.State.LISTS_ONLY, status.state)
        assertTrue("$status", "anderen Server" in status.detail)
        assertFalse("$status", ".example" in status.toString())
    }

    @Test
    fun foreignCertificatesCountOnlyWhereItWouldBePlainOtherwise() {
        val secure = Server(first, panel)
        // Ein https-Dienst mit ungültigem Zertifikat bleibt abgelehnt.
        assertTrue(runCatching { get("https://dienst.example:${secure.port}/") }.exceptionOrNull() is IOException)
        // Der Anbieter wechselt sein eigenes Zertifikat: mit „Nur verschlüsselt“ auffallen, sonst neu merken.
        val plain = Server(null, panel)
        ProviderTls.hint(list(plain), secure.port)
        get(list(plain))
        val port = secure.port
        secure.close()
        // Der Port ist erst frei, wenn der wartende Server-Thread wirklich zu Ende ist.
        val until = System.currentTimeMillis() + 5_000
        var next: ServerSocket? = null
        while (next == null) next = try {
            second.serverSocketFactory.createServerSocket(port, 20, InetAddress.getByName("127.0.0.1"))
        } catch (e: java.net.BindException) {
            if (System.currentTimeMillis() > until) throw e
            Thread.sleep(10)
            null
        }
        val socket: ServerSocket = next
        kotlin.concurrent.thread(isDaemon = true) {
            while (!socket.isClosed) runCatching {
                socket.accept().use { c ->
                    val r = c.getInputStream().bufferedReader(); r.readLine(); while (r.readLine().isNotEmpty()) Unit
                    c.getOutputStream().write("HTTP/1.1 200 X\r\nConnection: close\r\nContent-Length: 2\r\n\r\n{}".toByteArray())
                }
            }
        }
        http.connectionPool.evictAll()
        ProviderTls.onlyEncrypted = true
        assertTrue(runCatching { get(list(plain)) }.exceptionOrNull() is IOException)
        assertTrue(plain.seen.isEmpty())
        ProviderTls.onlyEncrypted = false
        assertEquals("{}", get(list(plain)).second)
        assertTrue(plain.seen.isEmpty())
        socket.close()
    }

    /** Senderlogos über HTTPS, Videos nur ohne: Das Logo durfte früher für beides bürgen, und kein Sender lief mehr an. */
    @Test
    fun aLogoProvesNothingAboutVideos() {
        val plain = Server(null) { if (it.endsWith(".png")) picture else panel(it) }
        val secure = Server(first) { if (it.endsWith(".png")) picture else if (".php" in it) panel(it) else Triple(404, "text/plain", "") }
        ProviderTls.hint(list(plain), secure.port)
        get(list(plain))
        repeat(2) { assertEquals("PNG", get(logo(plain)).second) }
        repeat(2) { assertEquals("GGG", get(video(plain)).second) }
        assertTrue("Logos bleiben verschlüsselt: ${plain.seen}", plain.seen.none { it.endsWith(".png") })
        assertEquals(ProviderTls.State.LISTS_ONLY, ProviderTls.state(list(plain)))
    }

    /** Gemerkt von 0.75.0, vielleicht nur wegen eines Logos: Ein Nein wird einmal nachgeprüft. */
    @Test
    fun aProofFromTheOldVersionIsChecked() {
        val plain = Server(null) { if ("tot" in it) Triple(404, "text/plain", "") else panel(it) }
        val secure = Server(first) { if (".php" in it) panel(it) else Triple(404, "text/plain", "") }
        ProviderTls.hint(list(plain), secure.port)
        get(list(plain))
        val way = "anbieter.example:${plain.port} video"
        memory[way] = "ok"
        start()
        // Den Sender gibt es auch ohne HTTPS nicht: Es bleibt dabei, und dieselbe Adresse geht nicht noch einmal lesbar hinaus.
        repeat(3) { assertEquals(404, get("http://anbieter.example:${plain.port}/live/klartext/geheim/tot.ts").first) }
        assertEquals(1, plain.seen.size)
        assertEquals("ok", memory[way])
        assertEquals("GGG", get(video(plain)).second)
        assertTrue(memory[way], memory[way]!!.startsWith("nein"))
    }

    /** Kam schon ein Video über HTTPS, ist ein Nein ein Nein: Die Adresse eines toten Senders geht nie lesbar hinaus. */
    @Test
    fun aDeadChannelIsNeverSentReadable() {
        val plain = Server(null, panel)
        val secure = Server(first) { if (it.endsWith("/1.ts")) panel(it) else Triple(404, "text/plain", "") }
        ProviderTls.hint(video(plain), secure.port)
        ProviderTls.learn(video(plain))
        assertEquals("GGG", get(video(plain)).second)
        for (number in 2..5) assertEquals(404, get(video(plain, number = number)).first)
        assertTrue("lesbar: ${plain.seen}", plain.seen.isEmpty())
        assertEquals("ok video", memory["anbieter.example:${plain.port} video"])
        // Auch nach einem Neustart.
        start()
        assertEquals(404, get(video(plain, number = 6)).first)
        assertTrue("lesbar: ${plain.seen}", plain.seen.isEmpty())
    }

    /** Wegschalten, solange nichts kommt: Es wartet nie jemand bis zum Ende, also fiel auch nie auf, dass es an HTTPS liegt. */
    @Test
    fun silenceUntilTheUserSwitchesIsComparedToo() {
        val silent = java.util.concurrent.CountDownLatch(1)
        val plain = Server(null, panel)
        val secure = Server(first) { if (".ts" in it) silent.await(20, TimeUnit.SECONDS); panel(it) }
        ProviderTls.silentMs = 200
        ProviderTls.hint(video(plain), secure.port)
        ProviderTls.learn(video(plain))
        fun switchAway(after: Long) {
            val call = http.newCall(Request.Builder().url(video(plain)).build())
            val waiting = kotlin.concurrent.thread { runCatching { call.execute().close() } }
            Thread.sleep(after)
            call.cancel()
            waiting.join(5_000)
        }
        repeat(3) { switchAway(80) }
        assertTrue("schnell weitergezappt sagt nichts", plain.seen.isEmpty())
        repeat(2) { switchAway(500) }
        assertTrue("noch nichts lesbar: ${plain.seen}", plain.seen.isEmpty())
        assertEquals("GGG", get(video(plain)).second)
        assertEquals(1, plain.seen.size)
        silent.countDown()
    }

    /** „Nur verschlüsselt“: Ein Aussetzer beim ersten Versuch hieß einen Tag lang „kann kein HTTPS“. */
    @Test
    fun oneFailureWithOnlyEncryptedIsNotRemembered() {
        val plain = Server(null, panel)
        val secure = Server(first) { if (".ts" in it) throw IOException("Aussetzer") else panel(it) }
        ProviderTls.onlyEncrypted = true
        ProviderTls.hint(list(plain), secure.port)
        get(list(plain))
        val error = runCatching { get(video(plain)) }.exceptionOrNull()
        assertFalse("$error", "kann kein HTTPS" in error!!.message.orEmpty())
        runCatching { get(video(plain)) }
        assertEquals("jedes Mal wieder über HTTPS", 2, secure.seen.count { ".ts" in it })
        assertTrue(plain.seen.isEmpty())
        assertEquals(ProviderTls.State.SELF_SIGNED, ProviderTls.state(list(plain)))
    }

    /** Das VPN ist weg: Über HTTPS sagt das nichts, der bewährte Weg bleibt. */
    @Test
    fun aMissingVpnIsNotBlamedOnHttps() {
        val works = java.util.concurrent.atomic.AtomicBoolean(true)
        val plain = Server(null, panel)
        val secure = Server(first) { if (works.get()) panel(it) else throw IOException("abgerissen") }
        ProviderTls.hint(video(plain), secure.port)
        ProviderTls.learn(video(plain))
        assertEquals("GGG", get(video(plain)).second)
        works.set(false)
        AppProxy.gate = object : AppProxy.Gate {
            override val required = true
            override val problem = "Kein VPN"
            override fun isUp() = false
            override fun awaitUp(timeoutMs: Long) = false
            override fun covers(local: InetAddress?) = false
            override fun source(target: InetAddress): InetAddress? = null
        }
        repeat(5) { assertTrue(runCatching { get(video(plain)) }.isFailure) }
        AppProxy.gate = null
        works.set(true)
        assertEquals("GGG", get(video(plain)).second)
        assertTrue("lesbar: ${plain.seen}", plain.seen.isEmpty())
    }

    /** Der Anbieter nennt seinen Port, während die Suche auf den üblichen Ports schon läuft: Der Hinweis zählt trotzdem. */
    @Test
    fun aPortNamedDuringTheProbeStillCounts() {
        val plain = Server(null, panel)
        val secure = Server(first, panel)
        val searching = java.util.concurrent.CountDownLatch(1)
        val named = java.util.concurrent.CountDownLatch(1)
        val slow = http.newBuilder().dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                searching.countDown()
                named.await(3, TimeUnit.SECONDS)
                return listOf(InetAddress.getByAddress(hostname, byteArrayOf(127, 0, 0, 1)))
            }
        }).build()
        ProviderTls.start(slow, object : ProviderTls.Memory {
            override fun all() = emptyMap<String, String>()
            override fun put(key: String, value: String?) = Unit
        })
        val probe = kotlin.concurrent.thread { ProviderTls.learn(list(plain)) }
        assertTrue(searching.await(3, TimeUnit.SECONDS))
        ProviderTls.hint(list(plain), secure.port)
        named.countDown()
        probe.join(10_000)
        assertEquals(200 to "{\"user_info\":{}}", get(list(plain)))
        assertEquals(1, secure.seen.size)
        assertTrue(plain.seen.isEmpty())
    }

    /** Jedes Nein galt früher einen Tag. Oft war nur die vorige Verbindung noch nicht zu, und dann blieben Videos bis zum nächsten Tag lesbar. */
    @Test
    fun aRefusalIsRetriedSoonAndThenLessOften() {
        val works = java.util.concurrent.atomic.AtomicBoolean(false)
        val plain = Server(null, panel)
        val secure = Server(first) { if (".php" in it || works.get()) panel(it) else Triple(404, "text/plain", "") }
        var offset = 0L
        ProviderTls.clock = { System.currentTimeMillis() + offset }
        ProviderTls.hint(list(plain), secure.port)
        get(list(plain))
        fun tries() = secure.seen.count { ".ts" in it }
        fun later(minutes: Int) { offset += minutes * 60_000L; repeat(2) { assertEquals("GGG", get(video(plain)).second) } }
        later(0)
        assertEquals(1, tries())
        assertEquals(ProviderTls.State.LISTS_ONLY, ProviderTls.state(list(plain)))
        later(9)
        assertEquals("nach 9 Minuten noch nicht", 1, tries())
        later(2)
        assertEquals("nach 11 Minuten", 2, tries())
        later(30)
        assertEquals("das zweite Mal erst nach einer Stunde", 2, tries())
        later(31)
        assertEquals(3, tries())
        later(120)
        assertEquals("das dritte Mal erst nach einem Tag", 3, tries())
        works.set(true)
        later(24 * 60)
        assertEquals("und dann bleibt es dabei", 5, tries())
        assertEquals(ProviderTls.State.SELF_SIGNED, ProviderTls.state(list(plain)))
        assertEquals("", ProviderTls.status(list(plain)).detail)
    }

    /** Der HTTPS-Port schweigt gerade nur: Das ist kein „kann kein HTTPS“ und gilt auch keinen Tag. */
    @Test
    fun silenceDuringTheProbeIsNotAVerdictForADay() {
        val plain = Server(null, panel)
        val silent = ServerSocket(0, 20, InetAddress.getByName("127.0.0.1"))
        var offset = 0L
        ProviderTls.clock = { System.currentTimeMillis() + offset }
        ProviderTls.hint(list(plain), silent.localPort)
        assertEquals("{\"user_info\":{}}", get(list(plain)).second)
        val status = ProviderTls.status(list(plain))
        assertEquals("$status", ProviderTls.State.NO_ANSWER, status.state)
        val port = silent.localPort
        silent.close()
        val until = System.currentTimeMillis() + 5_000
        var socket: ServerSocket? = null
        while (socket == null) socket = try { first.serverSocketFactory.createServerSocket(port, 20, InetAddress.getByName("127.0.0.1")) } catch (e: java.net.BindException) {
            if (System.currentTimeMillis() > until) throw e
            Thread.sleep(10); null
        }
        val back: ServerSocket = socket
        kotlin.concurrent.thread(isDaemon = true) {
            while (!back.isClosed) runCatching {
                back.accept().use {
                    it.getInputStream().read(ByteArray(2_000))
                    it.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                }
            }
        }
        offset = 61 * 60_000L
        assertEquals(ProviderTls.State.SELF_SIGNED, ProviderTls.check(list(plain)).state)
        back.close()
    }

    /** SOCKS5-Proxy, der vor jeder Antwort [slowMs] braucht. Namen gelten als dieser Rechner. */
    private inner class SlowProxy(private val slowMs: Long) : AutoCloseable {
        private val socket = ServerSocket(0, 20, InetAddress.getByName("127.0.0.1"))
        val port get() = socket.localPort

        init {
            kotlin.concurrent.thread(isDaemon = true) {
                while (!socket.isClosed) {
                    val c = runCatching { socket.accept() }.getOrNull() ?: continue
                    kotlin.concurrent.thread(isDaemon = true) {
                        runCatching {
                            val input = java.io.DataInputStream(c.getInputStream())
                            input.readByte(); input.readFully(ByteArray(input.readUnsignedByte()))
                            Thread.sleep(slowMs)
                            c.getOutputStream().write(byteArrayOf(5, 0))
                            input.readFully(ByteArray(3))
                            when (input.readUnsignedByte()) { 1 -> input.readFully(ByteArray(4)); 4 -> input.readFully(ByteArray(16)); else -> input.readFully(ByteArray(input.readUnsignedByte())) }
                            val port = input.readUnsignedShort()
                            Thread.sleep(slowMs)
                            val target = runCatching { java.net.Socket("127.0.0.1", port) }.getOrNull()
                            c.getOutputStream().write(byteArrayOf(5, if (target == null) 5 else 0, 0, 1, 0, 0, 0, 0, 0, 0))
                            if (target == null) return@runCatching
                            kotlin.concurrent.thread(isDaemon = true) { runCatching { target.getInputStream().copyTo(c.getOutputStream()) }; runCatching { c.close() } }
                            c.getInputStream().copyTo(target.getOutputStream())
                            target.close()
                        }
                        runCatching { c.close() }
                    }
                }
            }
        }

        override fun close() = socket.close()
    }

    /**
     * Zwei langsame Proxys hintereinander: Schon das Verbinden dauert länger, als die erste Probe wartet. Bis 0.75.4 hieß es dann „keine Antwort“,
     * und die Videos blieben lesbar, obwohl ihr Server HTTPS kann.
     */
    @Test
    fun aSlowWayIsNotMistakenForAServerWithoutHttps() {
        val plain = Server(null, panel)
        val secure = Server(first, panel)
        java.net.Authenticator.setDefault(AppProxy.socksAuthenticator)
        SlowProxy(900).use { one -> SlowProxy(900).use { two ->
            AppProxy.configure(
                ProxyConfig(ProxyMode.ALL, ProxyType.SOCKS5, "127.0.0.1", one.port, route = ProxyRoute.CHAIN, second = ProxyHop(ProxyType.SOCKS5, "127.0.0.1", two.port)),
                emptySet(),
            )
            try {
                val slow = http.newBuilder().proxy(null).proxySelector(AppProxy.selector).connectTimeout(10, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS).build()
                ProviderTls.start(slow, object : ProviderTls.Memory {
                    override fun all() = HashMap(memory)
                    override fun put(key: String, value: String?) { if (value == null) memory.remove(key) else memory[key] = value }
                })
                hintOnly(list(plain), secure.port)
                ProviderTls.learn(list(plain))
                val status = ProviderTls.status(list(plain))
                assertEquals("$status", ProviderTls.State.SELF_SIGNED, status.state)
                slow.newCall(Request.Builder().url(video(plain)).build()).execute().use { assertEquals("GGG", it.body.string()) }
                assertTrue("lesbar: ${plain.seen}", plain.seen.isEmpty())
            } finally {
                AppProxy.configure(ProxyConfig(), emptySet())
            }
        } }
    }

    /** Wer neu prüfen lässt, bekommt es gründlich: auch seltene Ports, und in den Einstellungen steht, wo überall gefragt wurde. */
    @Test
    fun recheckingAlsoTriesRarePorts() {
        val plain = Server(null, answer = panel)
        ProviderTls.learn(list(plain))
        val before = ProviderTls.status(list(plain))
        assertEquals("$before", ProviderTls.State.PLAIN, before.state)
        assertFalse("$before", "9443" in before.detail)
        val none = ProviderTls.recheck(list(plain))
        assertEquals("$none", ProviderTls.State.PLAIN, none.state)
        assertTrue("$none", "Port 443/8443 und 8 weitere: der HTTPS-Port ist zu" in none.detail)
        val secure = Server(first, at = 9443, answer = panel)
        val status = ProviderTls.recheck(list(plain))
        assertEquals("$status", ProviderTls.State.SELF_SIGNED, status.state)
        assertEquals("GGG", get(video(plain)).second)
        assertTrue("lesbar: ${plain.seen}", plain.seen.isEmpty())
        assertEquals(1, secure.seen.size)
    }

    /** Ein Nein von 0.75.0 trägt keinen Grund und keinen Weg: Nach dem Update wird einmal neu geprüft. */
    @Test
    fun aRefusalFromTheOldVersionIsForgotten() {
        val plain = Server(null, panel)
        val secure = Server(first, panel)
        ProviderTls.hint(list(plain), secure.port)
        get(list(plain))
        val key = memory.keys.first { memory.getValue(it).startsWith("tls") }
        memory["$key video"] = "nein ${System.currentTimeMillis() + 86_400_000}"
        start()
        assertEquals(null, memory["$key video"])
        assertEquals("GGG", get(video(plain)).second)
        assertTrue("lesbar: ${plain.seen}", plain.seen.isEmpty())
    }

    /** Der Verteiler schickt zu einem Server, den die App noch nicht kennt. Ohne „Nur verschlüsselt“ wartet niemand auf die Probe. */
    @Test
    fun aNewVideoServerIsNotReportedAsPlainOnceItIsKnown() {
        val end = Server(null, OTHER_IP, answer = panel)
        val endTls = Server(second, OTHER_IP, answer = panel)
        val redirect: (String) -> Triple<Int, String, String> = { if (".php" in it) panel(it) else Triple(302, "text/plain", "http://verteiler.example:${end.port}/live/token/1.ts") }
        val plain = Server(null, redirect)
        ProviderTls.hint(list(plain), Server(first, redirect).port)
        ProviderTls.learn(list(plain))
        // Noch unbekannt: Das erste Video kommt lesbar, und das steht auch da.
        assertEquals("GGG", get(video(plain)).second)
        assertEquals(1, end.seen.size)
        val before = ProviderTls.status(list(plain))
        assertEquals("$before", ProviderTls.State.LISTS_ONLY, before.state)
        assertTrue("$before", "anderen Server" in before.detail)
        // Die Probe zeigt, dass er es kann: Ab jetzt stimmt „Videos nicht“ nicht mehr, auch ohne neuen Sender und nach einem Neustart.
        ProviderTls.hint(video(end, "verteiler.example"), endTls.port)
        ProviderTls.learn(video(end, "verteiler.example"))
        assertEquals(ProviderTls.State.SELF_SIGNED, ProviderTls.state(list(plain)))
        val kept = HashMap(memory)
        ProviderTls.forget()
        memory.putAll(kept)
        start()
        assertEquals(ProviderTls.State.SELF_SIGNED, ProviderTls.state(list(plain)))
        assertEquals("GGG", get(video(plain)).second)
        assertEquals(1, end.seen.size)
        assertEquals(1, endTls.seen.size)
        assertEquals("", ProviderTls.status(list(plain)).detail)
    }

    /** „Nur verschlüsselt“ mit VPN: Schon das erste Video von einem neuen Server wartet kurz auf die Probe. */
    @Test
    fun theFirstVideoOfANewServerWaitsForTheProbe() {
        ProviderTls.onlyEncrypted = true
        ProviderTls.pathEncrypted = { true }
        val end = Server(null, OTHER_IP, answer = panel)
        val endTls = Server(second, OTHER_IP, answer = panel)
        val redirect: (String) -> Triple<Int, String, String> = { if (".php" in it) panel(it) else Triple(302, "text/plain", "http://verteiler.example:${end.port}/live/token/1.ts") }
        val plain = Server(null, redirect)
        ProviderTls.hint(list(plain), Server(first, redirect).port)
        ProviderTls.learn(list(plain))
        // Den Port nennt sonst niemand; die Probe selbst fragt erst nach dem ersten Abruf.
        hintOnly(video(end, "verteiler.example"), endTls.port)
        assertEquals("GGG", get(video(plain)).second)
        assertTrue("lesbar: ${end.seen}", end.seen.isEmpty())
        assertEquals(listOf("/live/token/1.ts"), endTls.seen)
        assertEquals(ProviderTls.State.SELF_SIGNED, ProviderTls.state(list(plain)))
        // Schweigt der HTTPS-Port, spielt es nach kurzer Zeit trotzdem.
        val mute = ServerSocket(0, 20, InetAddress.getByName(OTHER_IP))
        val other = Server(null, OTHER_IP, answer = panel)
        hintOnly(video(other, "stumm.example"), mute.localPort)
        val started = System.nanoTime()
        assertEquals("GGG", get(video(other, "stumm.example")).second)
        val ms = (System.nanoTime() - started) / 1_000_000
        mute.close()
        assertTrue("$ms ms", ms in 1_300..2_600)
    }

    /** OK in den Einstellungen fragt auch den Server, von dem die Videos zuletzt kamen, und sagt, woran es dort liegt. */
    @Test
    fun recheckingAlsoAsksTheVideoServer() {
        val end = Server(null, OTHER_IP, answer = panel)
        val redirect: (String) -> Triple<Int, String, String> = { if (".php" in it) panel(it) else Triple(302, "text/plain", "http://verteiler.example:${end.port}/live/token/1.ts") }
        val plain = Server(null, redirect)
        ProviderTls.hint(list(plain), Server(first, redirect).port)
        ProviderTls.learn(list(plain))
        get(video(plain))
        val status = ProviderTls.recheck(list(plain))
        assertEquals("$status", ProviderTls.State.LISTS_ONLY, status.state)
        assertTrue("$status", "Dort geht es nicht: Port " in status.detail && "443/8443" in status.detail)
        assertFalse("$status", ".example" in status.toString() || "127.0" in status.toString())
        // Mit VPN ist auch das Übrige nicht ganz lesbar, und so steht es dann da.
        ProviderTls.pathEncrypted = { true }
        assertEquals("Listen ganz verschlüsselt, Videos bis zum VPN-Server", status.label)
        ProviderTls.pathEncrypted = { false }
        // Gemerkt von 0.75.2, noch ohne den Server: Wie es jetzt ist, zeigt der nächste Sender. Bis 0.75.4 stand so lange „Videos nicht“ da.
        val use = memory.entries.first { " offen" in it.value }.key
        memory[use] = "ok video offen"
        val kept = HashMap(memory)
        ProviderTls.forget()
        memory.putAll(kept)
        start()
        val old = ProviderTls.status(list(plain))
        assertEquals("$old", ProviderTls.State.SELF_SIGNED, old.state)
        assertTrue("$old", "nächste Sender" in old.detail)
        assertEquals("GGG", get(video(plain)).second)
        assertEquals(ProviderTls.State.LISTS_ONLY, ProviderTls.state(list(plain)))
    }

    /** Hauptserver mit HTTPS, der Videos zu einem Server ohne HTTPS weiterschickt; was es bei ihm selbst gibt, sagt [own] (null: auch das geht dorthin). */
    private inner class Panel(tokenized: Boolean = true, own: (String) -> Triple<Int, String, String>?) {
        val end = Server(null, OTHER_IP, answer = panel)
        /** Auf so einen verteilt der Anbieter die Sender ab Nummer 20. */
        val second = Server(null, OTHER_IP, answer = panel)
        private val answer: (String) -> Triple<Int, String, String> = { path ->
            val number = path.substringAfterLast('/')
            val to = if ((number.substringBefore('.').toIntOrNull() ?: 0) >= 20) second else end
            if (".php" in path) panel(path) else own(path)
                ?: Triple(302, "text/plain", "http://verteiler.example:${to.port}" + if (tokenized) "/live/marke/$number" else path)
        }
        val plain = Server(null, answer = answer)
        val secure = Server(first, answer = answer)

        init {
            ProviderTls.pauseMs = 0
            ProviderTls.pathEncrypted = { true }
            ProviderTls.hint(list(plain), secure.port)
            get(list(plain))
            assertEquals("GGG", get(video(plain)).second)
            assertEquals(ProviderTls.State.LISTS_ONLY, ProviderTls.state(list(plain)))
        }

        val readable get() = end.seen.size + second.seen.size + plain.seen.size

        /** „Neu prüfen“ mit diesen Sendern. Dabei darf nichts lesbar hinausgehen. */
        fun search(numbers: List<Int> = listOf(1, 2, 3)): ProviderTls.Status {
            val before = readable
            val status = ProviderTls.recheck(list(plain), channels = numbers.map { video(plain, number = it) }, agent = "Test")
            assertEquals("lesbar: ${plain.seen} ${end.seen} ${second.seen}", before, readable)
            assertFalse("$status", ".example" in status.toString())
            return status
        }
    }

    /** Der Server mit den Videos kann kein HTTPS, der Hauptserver schickt sie unter derselben Adresse aber auch selbst: Dann kommen sie von dort. */
    /**
     * Auf die Frage nach „/“ verweist mancher Server über HTTPS auf seine Adresse ohne HTTPS. War dorthin alles gesperrt („Durchgehend“), fragte die
     * App deshalb bis 0.80.2 gleich noch einmal, ob er HTTPS kann, bekam denselben Verweis und so weiter, bis der Speicher dafür voll war.
     */
    @Test
    fun aServerThatPointsBackToPlainIsAskedOnlyOnce() {
        val asked = java.util.concurrent.atomic.AtomicInteger()
        lateinit var plain: Server
        val answer: (String) -> Triple<Int, String, String> = { path ->
            if (path != "/") panel(path) else { asked.incrementAndGet(); Triple(302, "", "http://anbieter.example:${plain.port}/") }
        }
        plain = Server(null, answer)
        val secure = Server(first, answer)
        ProviderTls.onlyEncrypted = true
        ProviderTls.throughout = true
        hintOnly(list(plain), secure.port)
        assertEquals(200 to "GGG", get(video(plain)))
        assertEquals("Fragen", 1, asked.get())
        assertEquals(200 to "{\"user_info\":{}}", get(list(plain)))
        assertTrue("lesbar gesendet: ${plain.seen}", plain.seen.isEmpty())
    }

    @Test
    fun videosComeFromTheMainServerIfTheOtherCannotDoHttps() {
        var has = true
        val it = Panel { path -> if ("/marke/" in path && has) Triple(200, "video/mp2t", "GGG") else null }
        assertTrue(ProviderTls.worthSearching(list(it.plain)))
        assertEquals(ProviderTls.State.SELF_SIGNED, it.search().state)
        val before = it.end.seen.size
        assertEquals("GGG", get(video(it.plain, number = 7)).second)
        // Auch nach einem Neustart.
        val kept = HashMap(memory)
        ProviderTls.forget()
        assertTrue("$memory", memory.isEmpty() || memory.keys.none { ".example" in it })
        memory.putAll(kept)
        start()
        assertEquals("GGG", get(video(it.plain, number = 8)).second)
        assertEquals("lesbar: ${it.end.seen}", before, it.end.seen.size)
        assertEquals(ProviderTls.State.SELF_SIGNED, ProviderTls.state(list(it.plain)))
        // Gibt es sie dort nicht mehr, spielt es wieder wie vorher, und so steht es auch da.
        has = false
        repeat(2) { n -> assertEquals("GGG", get(video(it.plain, number = 9 + n)).second) }
        assertEquals(before + 2, it.end.seen.size)
        assertEquals(ProviderTls.State.LISTS_ONLY, ProviderTls.state(list(it.plain)))
    }

    /** Verteilt der Anbieter auf mehrere Server, springt der Hauptserver auch für die ein, die bei der Suche nicht dabei waren. */
    @Test
    fun theMainServerStepsInForNewVideoServersToo() {
        val it = Panel { path -> if ("/marke/" in path && !path.endsWith("/21.ts")) Triple(200, "video/mp2t", "GGG") else if ("/marke/" in path) Triple(404, "text/plain", "") else null }
        assertEquals(ProviderTls.State.SELF_SIGNED, it.search().state)
        val before = it.readable
        assertEquals("GGG", get(video(it.plain, number = 20)).second)
        assertEquals("lesbar: ${it.second.seen}", before, it.readable)
        assertTrue("$memory", memory.values.count { way -> way.startsWith("umweg") } == 2)
        // Hat er einen Sender nicht, kommt er wie bisher, beim nächsten Mal ohne den Versuch.
        assertEquals("GGG", get(video(it.plain, number = 21)).second)
        val asked = it.secure.seen.size
        assertEquals("GGG", get(video(it.plain, number = 21)).second)
        assertEquals(asked + 1, it.secure.seen.size)
        assertEquals(before + 2, it.readable)
        // Für die übrigen springt er weiter ein.
        assertEquals("GGG", get(video(it.plain, number = 22)).second)
        assertEquals("lesbar: ${it.second.seen}", before + 2, it.readable)
    }

    /** Mehrere Videoserver, und einer davon kann HTTPS: Das steht da, und kann er für die übrigen einspringen, tut er es. */
    @Test
    fun aServerWithHttpsStepsInForTheOthers() {
        var stepsIn = false
        val able = Server(first, OTHER_IP) { path -> if (stepsIn || path.endsWith("/30.ts")) Triple(200, "video/mp2t", "GGG") else Triple(404, "text/plain", "") }
        val it = Panel { path -> if ("/klartext/" in path && path.endsWith("/30.ts")) Triple(302, "text/plain", "https://verteiler.example:${able.port}/live/marke/30.ts") else if ("/marke/" in path) Triple(404, "text/plain", "") else null }
        val part = it.search(listOf(1, 2, 30))
        assertEquals("$part", ProviderTls.State.LISTS_ONLY, part.state)
        assertTrue("$part", part.detail.startsWith("bei einem Teil der Sender: ") && Regex("""Geprüft am \d\d\.\d\d\.: 3 Sender und Filme von 2 Servern, einer kommt ganz verschlüsselt""") in part.detail)
        stepsIn = true
        assertEquals(ProviderTls.State.SELF_SIGNED, it.search(listOf(1, 2, 30)).state)
        val before = it.readable
        assertEquals("GGG", get(video(it.plain, number = 3)).second)
        assertEquals("lesbar: ${it.end.seen}", before, it.readable)
    }

    /** Läuft gerade kein Sender, sagt die Suche nichts darüber, ob es einen Weg gibt. */
    @Test
    fun aSearchWithDeadChannelsSaysNothing() {
        var dead = false
        val it = Panel { path -> if (!dead) null else Triple(404, "text/plain", "") }
        dead = true
        val status = it.search()
        assertEquals("$status", ProviderTls.State.LISTS_ONLY, status.state)
        assertFalse("$status", "Hauptserver" in status.detail)
        // Und in den Einstellungen sucht es nicht bei jedem Öffnen von vorn.
        assertFalse(ProviderTls.worthSearching(list(it.plain)))
        // Ein toter Sender davor stört nicht.
        dead = false
        val other = Panel { path -> if (path.endsWith("/2.ts")) Triple(404, "text/plain", "") else if ("/marke/" in path) Triple(200, "video/mp2t", "GGG") else null }
        assertEquals(ProviderTls.State.SELF_SIGNED, other.search(listOf(2, 3)).state)
    }

    /** Ein Sender, der gerade nirgends läuft, beendet den Umweg nicht. */
    @Test
    fun aDeadChannelDoesNotEndTheDetour() {
        val it = Panel { path -> if ("/marke/" !in path) null else if ("/5.ts" in path) Triple(404, "text/plain", "") else Triple(200, "video/mp2t", "GGG") }
        it.search()
        ProviderTls.onlyEncrypted = true
        ProviderTls.throughout = true
        runCatching { get(video(it.plain, number = 5)) }
        val before = it.end.seen.size
        assertEquals("GGG", get(video(it.plain, number = 6)).second)
        assertEquals(before, it.end.seen.size)
    }

    /** Nur die HLS-Fassung kommt ganz verschlüsselt: Mit „Nur verschlüsselt“ spielen die Sender dann so. */
    @Test
    fun channelsPlayAsHlsIfOnlyThatIsEncrypted() {
        ProviderTls.onlyEncrypted = true
        val list = "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\n/hls/a.ts\n#EXTINF:6,\n/hls/b.ts\n"
        val it = Panel { path ->
            when {
                path.endsWith(".m3u8") -> Triple(200, "application/vnd.apple.mpegurl", list)
                "/hls/" in path -> Triple(200, "video/mp2t", "GGG")
                else -> null
            }
        }
        val channel = video(it.plain)
        assertEquals(channel, ProviderTls.playable(channel))
        assertEquals(ProviderTls.State.SELF_SIGNED, it.search().state)
        assertEquals(channel.replace(".ts", ".m3u8"), ProviderTls.playable(channel))
        val before = it.end.seen.size
        assertEquals(list, get(ProviderTls.playable(channel)).second)
        assertEquals("GGG", get("http://anbieter.example:${it.plain.port}/hls/b.ts").second)
        assertEquals(ProviderTls.State.SELF_SIGNED, ProviderTls.state(list(it.plain)))
        assertEquals(before, it.end.seen.size)
        // Einen Sender gibt es so nicht, oder Verschlüsselung ist nicht verlangt: wie gewohnt.
        ProviderTls.noHls(channel)
        assertEquals(channel, ProviderTls.playable(channel))
        ProviderTls.onlyEncrypted = false
        assertEquals(video(it.plain, number = 2), ProviderTls.playable(video(it.plain, number = 2)))
    }

    /** Eine verschlüsselte HLS-Liste nützt nichts, wenn die Bilder darin lesbar kommen. Bis 0.80.0 stand dann „verschlüsselt“ da. */
    @Test
    fun anEncryptedListWithPlainPiecesIsNotEncrypted() {
        val pieces = Server(null, OTHER_IP, answer = panel)
        val it = Panel { path ->
            if (path.endsWith(".m3u8")) Triple(200, "application/x-mpegurl", "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\nhttp://stumm.example:${pieces.port}/hls/a.ts\n") else null
        }
        ProviderTls.onlyEncrypted = true
        val status = it.search()
        assertEquals("$status", ProviderTls.State.LISTS_ONLY, status.state)
        assertTrue("lesbar: ${pieces.seen}", pieces.seen.isEmpty())
        get(video(it.plain).replace(".ts", ".m3u8"))
        assertEquals(ProviderTls.State.LISTS_ONLY, ProviderTls.state(list(it.plain)))
    }

    /** Es gibt keinen Weg: Dann steht da, was versucht wurde, wer mitlesen kann und ob die Zugangsdaten dabei sind. */
    @Test
    fun ifThereIsNoEncryptedWayItSaysSo() {
        val hidden = Panel { null }
        ProviderTls.onlyEncrypted = true
        val status = hidden.search()
        assertEquals("$status", ProviderTls.State.LISTS_ONLY, status.state)
        val text = ProviderTls.explain(status)
        assertTrue(text, "Auch über den Hauptserver und als HLS kommen sie nicht verschlüsselt" in text && "Passwort stehen dabei nicht offen da" in text)
        assertTrue(text, Regex("""Geprüft am \d\d\.\d\d\.: 3 Sender und Filme von einem Server, keiner kommt ganz verschlüsselt\.""") in text)
        assertTrue(text, "443/8443 und " in text && text.endsWith("Ganz schließen kann das nur der Anbieter, kürzer wird es mit einem VPN-Standort in seiner Nähe. OK prüft neu."))
        assertFalse(ProviderTls.worthSearching(list(hidden.plain)))
        val open = Panel(tokenized = false) { null }
        assertTrue(ProviderTls.explain(open.search()), "mit Benutzername und Passwort in der Adresse" in ProviderTls.explain(open.search()))
        // Videos ohne HTTPS können auch die Proxys lesen.
        AppProxy.configure(ProxyConfig(ProxyMode.ALL, host = "192.0.2.1", port = 1080), emptySet())
        val proxied = ProviderTls.explain(ProviderTls.Status(status.state, status.detail, proxied = true))
        assertTrue(proxied, "danach ist das lesbar, auch für deinen Proxy." in proxied)
    }

    /** „Nur verschlüsselt“ ist an, und der Videoserver kann es nicht: Schon der erste Sender kommt vom Hauptserver, ohne dass jemand etwas prüfen lässt. */
    @Test
    fun theFirstBlockedVideoAlreadyComesFromTheMainServer() {
        val it = Panel { path -> if ("/marke/" in path) Triple(200, "video/mp2t", "GGG") else null }
        val before = it.readable
        ProviderTls.onlyEncrypted = true
        ProviderTls.throughout = true
        assertEquals("GGG", get(video(it.plain, number = 2)).second)
        assertEquals("ganz verschlüsselt", ProviderTls.arrival(video(it.plain, number = 2)))
        assertEquals(ProviderTls.State.SELF_SIGNED, ProviderTls.state(list(it.plain)))
        // Von da an ohne Umschweife: eine Anfrage beim Hauptserver für die Weiterleitung, eine für das Video.
        val asked = it.secure.seen.size
        assertEquals("GGG", get(video(it.plain, number = 3)).second)
        assertEquals(asked + 2, it.secure.seen.size)
        assertEquals("lesbar: ${it.end.seen}", before, it.readable)
    }

    /** Hat auch der Hauptserver sie nicht, ist der Versuch nach zwei Sendern vorbei. Der Grund steht so da, dass der Player ihn zeigen kann. */
    @Test
    fun aVideoThatStaysBlockedSaysWhy() {
        val it = Panel { null }
        val before = it.readable
        ProviderTls.onlyEncrypted = true
        ProviderTls.throughout = true
        fun problem(number: Int): Pair<String, Int> {
            val asked = it.secure.seen.size
            return runCatching { get(video(it.plain, number = number)) }.exceptionOrNull()?.message.orEmpty() to it.secure.seen.size - asked
        }
        val (text, first) = problem(2)
        assertEquals("Versuch beim Hauptserver", 2, first)
        assertEquals("beim selben Sender nur einmal", 1, problem(2).second)
        problem(3)
        assertEquals("nach zwei Sendern nicht mehr", 1, problem(4).second)
        assertEquals("lesbar: ${it.end.seen}", before, it.readable)
        assertTrue(text, "kann kein HTTPS, und „Nur verschlüsselt“ steht auf „Durchgehend“" in text)
        for (wrapped in listOf(text, "Stream nicht erreichbar ($text)", "HLS nicht abspielbar ($text)", "Datei lässt sich nicht lesen ($text)"))
            assertEquals(text, ProviderTls.blocked(wrapped))
        assertTrue(ProviderTls.blockedForGood(text))
        assertEquals(null, ProviderTls.blocked("Stream nicht erreichbar (HTTP 404)"))
        assertEquals(null, ProviderTls.blocked(null))
        assertFalse(ProviderTls.hasWay(video(it.plain, number = 2)))
    }

    /**
     * Kurzbericht 30.12., Durchgehend: Der Hauptserver kann HTTPS, schweigt aber auf die Frage, ob er das Video selbst schickt. Bis 0.80.2 galt danach er
     * als stumm, und schon seine eigene Adresse – mit Benutzername und Passwort – ging lesbar hinaus.
     */
    @Test
    fun aSilentDetourIsNotBlamedOnTheMainServer() {
        val it = Panel { path -> if ("/marke/" in path) { Thread.sleep(1_500); null } else null }
        ProviderTls.silentMs = 200
        ProviderTls.onlyEncrypted = true
        ProviderTls.throughout = true
        fun watchAndLeave(number: Int): String {
            val call = http.newCall(Request.Builder().url(video(it.plain, number = number)).build())
            val leave = kotlin.concurrent.thread { Thread.sleep(700); call.cancel() }
            return runCatching { call.execute().use { r -> r.body.string() } }.exceptionOrNull()?.message.orEmpty().also { leave.join() }
        }
        // Zweimal vor einem schwarzen Bild gestanden und weggeschaltet.
        watchAndLeave(2)
        watchAndLeave(3)
        val plain = it.plain.seen.size
        // Beim selben Sender gleich noch einmal: ohne den stummen Umweg, und sofort mit dem Grund.
        val start = System.nanoTime()
        val reason = runCatching { get(video(it.plain, number = 2)) }.exceptionOrNull()?.message.orEmpty()
        assertTrue("${(System.nanoTime() - start) / 1_000_000} ms", System.nanoTime() - start < 1_000_000_000)
        assertTrue(reason, ProviderTls.blocked(reason)?.let(ProviderTls::blockedForGood) == true)
        assertEquals("über das VPN liefe es", "VPN-Server", ProviderTls.wouldPlayOn(video(it.plain, number = 2)))
        // Zurück auf „An“: Es spielt, und zum Hauptserver geht weiter alles über HTTPS.
        ProviderTls.throughout = false
        assertEquals(null, ProviderTls.wouldPlayOn(video(it.plain, number = 2)))
        repeat(4) { n -> assertEquals("GGG", get(video(it.plain, number = 2 + n)).second) }
        assertEquals("Benutzername und Passwort lesbar: ${it.plain.seen}", plain, it.plain.seen.size)
        assertEquals(ProviderTls.State.LISTS_ONLY, ProviderTls.state(list(it.plain)))
        assertFalse("${ProviderTls.status(list(it.plain))}", "umgeschaltet" in ProviderTls.status(list(it.plain)).detail)
    }

    /** Lief bei der Suche nebenbei gerade kein Sender, sucht die App für einen Zuschauer, der davorsteht, trotzdem gleich noch einmal. */
    @Test
    fun aWaitingViewerIsWorthAnotherSearch() {
        var off = false
        val it = Panel { path -> if ("/marke/" in path) null else if (off && "/live/" in path) Triple(404, "text/plain", "") else null }
        val channels = listOf(video(it.plain, number = 1))
        off = true
        assertTrue(ProviderTls.searchQuietly(list(it.plain), emptyList(), channels, "Test", { false }))
        assertFalse(ProviderTls.worthSearching(list(it.plain)))
        assertTrue(ProviderTls.worthSearching(list(it.plain), waiting = true))
        assertFalse("noch nichts erwiesen", ProviderTls.hopeless(video(it.plain)))
        off = false
        assertTrue(ProviderTls.searchQuietly(list(it.plain), emptyList(), channels, "Test", { false }, waiting = true))
        assertFalse("jetzt ist es beantwortet", ProviderTls.worthSearching(list(it.plain), waiting = true))
        assertTrue("Ein anderer Sender von dort hilft auch nicht", ProviderTls.hopeless(video(it.plain)))
    }

    /** Kam ein Video lesbar, sucht die App von selbst. Was dabei herauskam, gilt auch nach einem Neustart, aber nicht für immer: Anbieter stellen um. */
    @Test
    fun theAppSearchesByItselfAndAgainAfterAFewDays() {
        var has = false
        val signals = ProviderTls.wanted.value
        val it = Panel { path -> if ("/marke/" in path && has) Triple(200, "video/mp2t", "GGG") else null }
        assertTrue("Nach dem ersten lesbaren Video will sie suchen", ProviderTls.wanted.value > signals)
        val before = it.readable
        val channels = listOf(1, 2, 3).map { n -> video(it.plain, number = n) }
        fun search(stopped: () -> Boolean = { false }) = ProviderTls.searchQuietly(list(it.plain), emptyList(), channels, "Test", stopped)
        // Jemand startet einen Sender: sofort Schluss, und die Frage bleibt offen.
        ProviderTls.pauseMs = 3_000
        val start = System.nanoTime()
        assertFalse(search { true })
        assertTrue("${(System.nanoTime() - start) / 1_000_000} ms", System.nanoTime() - start < 2_000_000_000)
        assertTrue(ProviderTls.worthSearching(list(it.plain)))
        ProviderTls.pauseMs = 0
        assertTrue(search())
        assertFalse(ProviderTls.worthSearching(list(it.plain)))
        val kept = HashMap(memory)
        ProviderTls.forget()
        memory.putAll(kept)
        start()
        assertFalse("nach einem Neustart", ProviderTls.worthSearching(list(it.plain)))
        assertTrue("${ProviderTls.status(list(it.plain))}", "keiner kommt ganz verschlüsselt" in ProviderTls.status(list(it.plain)).detail)
        // Als HLS sucht sie erst, wenn Verschlüsselung verlangt ist: Dann ist wieder etwas offen.
        val asked = ProviderTls.wanted.value
        ProviderTls.onlyEncrypted = true
        assertTrue(ProviderTls.worthSearching(list(it.plain)) && ProviderTls.wanted.value > asked)
        assertTrue(search())
        assertFalse(ProviderTls.worthSearching(list(it.plain)))
        ProviderTls.clock = { System.currentTimeMillis() + 3 * 86_400_000L + 60_000 }
        assertTrue("nach drei Tagen", ProviderTls.worthSearching(list(it.plain)))
        has = true
        assertTrue(search())
        assertEquals("GGG", get(video(it.plain, number = 4)).second)
        assertEquals("lesbar: ${it.end.seen}", before, it.readable)
        assertEquals(ProviderTls.State.SELF_SIGNED, ProviderTls.state(list(it.plain)))
    }

    /**
     * Kurzbericht 30.12.: In den Einstellungen lief „sucht einen verschlüsselten Weg …“, der Nutzer startete einen Sender, und die Suche fragte weiter.
     * Der Anbieter erlaubt eine Verbindung und schickte statt des Senders schwarze Ersatzfilme.
     */
    @Test
    fun aViewerEndsTheSearchFromTheSettingsAtOnce() {
        val it = Panel { null }
        val channels = (1..8).map { n -> video(it.plain, number = n) }
        val before = ProviderTls.state(list(it.plain))
        fun asked() = it.secure.seen.count { "/live/" in it }
        val start = asked()
        // Jede Frage der Suche braucht so lange, dass sie sicher noch läuft.
        ProviderTls.pauseMs = 60_000
        var status: ProviderTls.Status? = null
        val search = kotlin.concurrent.thread { status = ProviderTls.recheck(list(it.plain), channels = channels, agent = "Test") }
        val until = System.nanoTime() + 20_000_000_000
        while (asked() == start && System.nanoTime() < until) Thread.sleep(20)
        assertTrue("Die Suche läuft", asked() > start && search.isAlive)
        assertEquals("GGG", get(video(it.plain, number = 9)).second)
        search.join(3_000)
        assertFalse("Sie macht Platz", search.isAlive)
        val then = asked()
        Thread.sleep(500)
        assertEquals("Danach fragt sie nichts mehr", then, asked())
        assertEquals("Es bleibt, wie es war", before, status?.state)
        assertTrue("und offen: Sie sucht weiter, wenn niemand schaut", ProviderTls.worthSearching(list(it.plain)))
        // Seite verlassen: Auch dann bleibt alles, wie es war.
        val known = HashMap(memory)
        ProviderTls.recheck(list(it.plain), channels = channels, agent = "Test") { true }
        assertEquals(known, HashMap(memory))
    }

    /** Dieselbe Suche, wie Fire TV und Windows sie nebenbei laufen lassen, und während ein Zuschauer vor einem gesperrten Sender wartet. */
    @Test
    fun theSearchRunsWhenNobodyWatches() = kotlinx.coroutines.runBlocking {
        // Unter der Adresse, zu der er weiterleitet, hat der Hauptserver nichts. Erst ein anderer Server mit HTTPS hat die Videos.
        val able = Server(first, OTHER_IP) { Triple(200, "video/mp2t", "GGG") }
        val panel = Panel { path -> if ("/klartext/" in path && path.endsWith("/30.ts")) Triple(302, "text/plain", "https://verteiler.example:${able.port}/live/marke/30.ts") else if ("/marke/" in path) Triple(404, "text/plain", "") else null }
        val before = panel.readable
        val source = object : EncryptionSearch.Source {
            val steps: MutableList<String> = Collections.synchronizedList(ArrayList())
            override suspend fun providers(): List<EncryptionSearch.Provider> {
                steps += "gelesen"
                return listOf(EncryptionSearch.Provider(1, list(panel.plain), emptyList()))
            }
            override suspend fun samples(id: Long) = EncryptionSearch.Samples(listOf(2, 30).map { video(panel.plain, number = it) }, "Test")
            override fun busy() = false
            override fun quietMs(): Long = 1_000L.also { steps += "ruhig" }
        }
        val log = Collections.synchronizedList(ArrayList<String>())
        val search = EncryptionSearch(source, quietMs = 200, pauseMs = 200, checkMs = 20) { log += it }
        // Der Zuschauer wartet auf Sender 4.
        ProviderTls.onlyEncrypted = true
        ProviderTls.throughout = true
        val channel = video(panel.plain, number = 4)
        assertTrue(runCatching { get(channel) }.isFailure)
        assertFalse("weggeschaltet", search.now(channel) { true })
        assertTrue("$log", search.now(channel) { false })
        assertEquals("GGG", get(channel).second)
        assertEquals("lesbar: ${panel.end.seen}", before, panel.readable)
        assertFalse("schon gefunden", search.now(channel) { false })
        // Und nebenbei, nach einem Neustart ohne das Gefundene.
        val kept = memory.filterKeys { "verteiler" !in it && !it.endsWith(" stand") && !it.endsWith(" gesamt") } + ("anbieter.example:${panel.plain.port} video" to "ok video offen verteiler.example:${panel.end.port}")
        ProviderTls.forget()
        memory.putAll(kept)
        start()
        assertTrue(ProviderTls.worthSearching(list(panel.plain)))
        source.steps.clear()
        val job = launch { search.run() }
        kotlinx.coroutines.withTimeout(20_000) { while (ProviderTls.worthSearching(list(panel.plain))) kotlinx.coroutines.delay(50) }
        job.cancel()
        assertFalse("Ein Server kann es: „Durchgehend“ hat hier Sinn", ProviderTls.neverEncrypted(list(panel.plain)))
        assertTrue("Erst warten, dann die Playlists lesen: ${source.steps}", source.steps.first() == "ruhig" && "gelesen" in source.steps)
        assertEquals("GGG", get(video(panel.plain, number = 5)).second)
        assertEquals("lesbar: ${panel.end.seen}", before, panel.readable)
        assertFalse("$log", log.any { ".example" in it })
    }

    /**
     * Die Suche belegt den Zugang, und viele erlauben nur eine Verbindung. Sie beginnt deshalb erst, wenn lange niemand etwas tat, hört bei der ersten
     * Taste auf und fängt dann nicht gleich wieder an. Bis 0.80.5: nach 15 s im Menü, nach jeder Unterbrechung 30 s später von vorn.
     */
    @Test
    fun theSearchKeepsOutOfTheWay() = kotlinx.coroutines.runBlocking {
        val panel = Panel { null }
        fun asked() = panel.secure.seen.count { "/live/" in it }
        var usedAt = System.nanoTime()
        var busy = false
        val source = object : EncryptionSearch.Source {
            override suspend fun providers() = listOf(EncryptionSearch.Provider(1, list(panel.plain), emptyList()))
            override suspend fun samples(id: Long) = EncryptionSearch.Samples((1..8).map { video(panel.plain, number = it) }, "Test")
            override fun busy() = busy
            override fun quietMs() = (System.nanoTime() - usedAt) / 1_000_000
        }
        assertTrue(ProviderTls.worthSearching(list(panel.plain)))
        // Jede Frage braucht so lange, dass die Suche bei der Taste sicher noch läuft.
        ProviderTls.pauseMs = 60_000
        val before = asked()
        val job = launch(kotlinx.coroutines.Dispatchers.IO) { EncryptionSearch(source, quietMs = 600, pauseMs = 1_500, checkMs = 20) { }.run() }
        suspend fun until(what: String, check: () -> Boolean) = kotlinx.coroutines.withTimeoutOrNull(10_000) { while (!check()) kotlinx.coroutines.delay(10) } ?: error(what)
        // Jemand blättert: alle 200 ms eine Taste.
        repeat(6) { kotlinx.coroutines.delay(200); usedAt = System.nanoTime() }
        assertEquals("beim Blättern", before, asked())
        until("Die Suche beginnt nicht") { asked() > before }
        assertTrue("erst nach der Ruhe", source.quietMs() >= 600)
        // Eine Taste: Schluss, und eine ganze Weile Ruhe.
        busy = true
        usedAt = System.nanoTime()
        kotlinx.coroutines.delay(700)
        busy = false
        val stopped = asked()
        kotlinx.coroutines.delay(1_000)
        assertEquals("gleich wieder von vorn", stopped, asked())
        until("Sie kommt nie wieder") { asked() > stopped }
        job.cancel()
        // Und so lange ist es auf Fire TV, Handy und Windows.
        assertTrue(EncryptionSearch.QUIET_MS >= 5 * 60_000 && EncryptionSearch.PAUSE_MS >= 30 * 60_000)
    }

    /** In der Stream-Info steht, wie das Bild selbst ankam. Bei HLS zählen die Stücke, auch wenn sie erst in einer Unterliste stehen. */
    @Test
    fun theStreamInfoSaysHowTheVideoArrives() {
        val pieces = Server(null, OTHER_IP, answer = panel)
        val it = Panel { path ->
            when {
                path.endsWith("/8.m3u8") -> Triple(200, "application/x-mpegurl", "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\n/hls/klein.m3u8\n")
                path.endsWith("/klein.m3u8") -> Triple(200, "application/x-mpegurl", "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\nhttp://stumm.example:${pieces.port}/hls/a.ts\n")
                path.endsWith("/9.ts") -> Triple(200, "video/mp2t", "GGG")
                else -> null
            }
        }
        assertEquals(null, ProviderTls.arrival(video(it.plain, number = 9)))
        assertEquals(null, ProviderTls.arrival("http://192.168.1.5/film.mkv"))
        assertEquals(null, ProviderTls.arrival(null))
        get(video(it.plain, number = 9))
        assertEquals("ganz verschlüsselt", ProviderTls.arrival(video(it.plain, number = 9)))
        assertEquals("bis zum VPN-Server verschlüsselt", ProviderTls.arrival(video(it.plain)))
        // Bekommt der letzte Proxy alles mit TLS, reicht die Verschlüsselung bis dorthin, auch wenn einer davor offen spricht. Andersherum nicht.
        val secure = ProxyConfig(ProxyMode.ALL, ProxyType.HTTPS, "eins.example", 443)
        val open = secure.copy(type = ProxyType.SOCKS5, route = ProxyRoute.CHAIN, second = ProxyHop(ProxyType.HTTPS, "zwei.example", 443))
        for ((config, label) in listOf(
            secure to "bis zum Proxy verschlüsselt", open to "bis Proxy 2 verschlüsselt", open.copy(streams = false) to "bis zum VPN-Server verschlüsselt",
            open.copy(type = ProxyType.HTTPS, second = ProxyHop(ProxyType.HTTP, "zwei.example", 80)) to "bis zum VPN-Server verschlüsselt",
        )) {
            AppProxy.configure(config, emptySet())
            assertEquals("$config", label, ProviderTls.arrival(video(it.plain)))
        }
        AppProxy.configure(ProxyConfig(), emptySet())
        ProviderTls.pathEncrypted = { false }
        assertEquals("nicht verschlüsselt", ProviderTls.arrival(video(it.plain)))
        val hls = video(it.plain, number = 8).replace(".ts", ".m3u8")
        get(hls)
        get("http://anbieter.example:${it.plain.port}/hls/klein.m3u8")
        assertEquals("nicht verschlüsselt", ProviderTls.arrival(hls))
    }

    /** „Durchgehend“: Auch mit VPN spielt nichts, was dahinter lesbar wäre, und in den Einstellungen steht, warum. */
    @Test
    fun throughoutBlocksEvenInsideAVpn() {
        ProviderTls.onlyEncrypted = true
        ProviderTls.throughout = true
        ProviderTls.pathEncrypted = { true }
        val end = Server(null, OTHER_IP, answer = panel)
        val redirect: (String) -> Triple<Int, String, String> = { if (".php" in it) panel(it) else Triple(302, "text/plain", "http://verteiler.example:${end.port}/live/token/1.ts") }
        val plain = Server(null, redirect)
        val secure = Server(first, redirect)
        ProviderTls.hint(list(plain), secure.port)
        assertEquals("die Liste kommt über HTTPS", 200, get(list(plain)).first)
        repeat(4) {
            val problem = runCatching { get(video(plain)) }.exceptionOrNull()?.message.orEmpty()
            assertTrue(problem, "Durchgehend" in problem && "verteiler" !in problem)
        }
        assertTrue("lesbar: ${plain.seen} ${end.seen}", plain.seen.isEmpty() && end.seen.isEmpty())
        val status = ProviderTls.status(list(plain))
        assertEquals("$status", ProviderTls.State.LISTS_ONLY, status.state)
        assertEquals(ProviderTls.State.LISTS_ONLY.label, status.label)
        assertTrue("$status", "Dort geht es nicht" in status.detail)
        assertTrue(ProviderTls.meaning(status), "Durchgehend" in ProviderTls.meaning(status) && "Mit „An“ läuft es über dein VPN" in ProviderTls.meaning(status))
        // Kann der Server mit den Videos es doch, läuft alles.
        val endTls = Server(second, OTHER_IP, answer = panel)
        hintOnly(video(end, "verteiler.example"), endTls.port)
        assertEquals(ProviderTls.State.SELF_SIGNED, ProviderTls.recheck(list(plain)).state)
        assertEquals("GGG", get(video(plain)).second)
        assertTrue("lesbar: ${plain.seen} ${end.seen}", plain.seen.isEmpty() && end.seen.isEmpty())
        // Zurück auf „An“: Das VPN genügt wieder.
        ProviderTls.throughout = false
        val other = Server(null, panel)
        assertEquals("GGG", get(video(other)).second)
    }

    /** Der HTTPS-Port, den der Anbieter nennt, gilt meist auch für seine Server mit den Videos. Bis 0.75.3 fragte die App dort nur 443 und 8443. */
    @Test
    fun thePortOfTheProviderAlsoCountsForItsVideoServers() {
        ProviderTls.onlyEncrypted = true
        val end = Server(null, OTHER_IP, answer = panel)
        val redirect: (String) -> Triple<Int, String, String> = { if (".php" in it) panel(it) else Triple(302, "text/plain", "http://verteiler.example:${end.port}/live/token/1.ts") }
        val plain = Server(null, answer = redirect)
        val (secure, endTls) = onSamePort({ Server(first, answer = redirect) }) { port -> Server(second, OTHER_IP, port, answer = panel) }
        ProviderTls.hint(list(plain), secure.port)
        assertEquals("GGG", get(video(plain)).second)
        assertTrue("lesbar: ${plain.seen} ${end.seen}", plain.seen.isEmpty() && end.seen.isEmpty())
        assertEquals(1, endTls.seen.size)
        assertEquals(ProviderTls.State.SELF_SIGNED, ProviderTls.state(list(plain)))
        // Gemerkt aus der Zeit davor, als er noch als „kann es nicht“ galt: „Neu prüfen“ findet ihn, auch gleich nach einem Neustart.
        val kept = HashMap(memory).apply {
            keys.removeAll { "verteiler" in it }
            put("verteiler.example:${end.port}", "nein ${Long.MAX_VALUE} SILENT 1 0 keine Antwort")
            put("anbieter.example:${plain.port} video", "ok video offen verteiler.example:${end.port}")
        }
        ProviderTls.forget()
        assertTrue("$memory", memory.none { ".example" in it.key })
        memory.putAll(kept)
        start()
        assertEquals(ProviderTls.State.LISTS_ONLY, ProviderTls.state(list(plain)))
        val status = ProviderTls.recheck(list(plain))
        assertEquals("$status", ProviderTls.State.SELF_SIGNED, status.state)
        // Auch ohne „Neu prüfen“: Es genügt, dass der Anbieter den Port beim nächsten Laden der Playlist nennt (Windows kannte ihn bis 0.75.3 nie).
        ProviderTls.forget()
        memory.putAll(kept.filterKeys { !it.endsWith(" port") })
        start()
        assertEquals(ProviderTls.State.LISTS_ONLY, ProviderTls.state(list(plain)))
        ProviderTls.hint(list(plain), secure.port)
        val until = System.currentTimeMillis() + 10_000
        while (!ProviderTls.idle && System.currentTimeMillis() < until) Thread.sleep(20)
        assertEquals(ProviderTls.State.SELF_SIGNED, ProviderTls.state(list(plain)))
        assertEquals("GGG", get(video(plain)).second)
        assertTrue("lesbar: ${plain.seen} ${end.seen}", plain.seen.isEmpty() && end.seen.isEmpty())
    }

    /** Viele Videoserver legen auf, wenn jemand nur nach „/“ fragt. Die Verschlüsselung stand da schon. */
    @Test
    fun aServerThatOnlyAnswersToVideosCanDoHttpsToo() {
        val plain = Server(null, answer = panel)
        val secure = Server(first, onHead = { true }, answer = panel)
        ProviderTls.hint(list(plain), secure.port)
        assertEquals("GGG", get(video(plain)).second.also { get(list(plain)) })
        assertEquals("GGG", get(video(plain)).second)
        assertTrue("${secure.seen}", secure.seen.any { ".ts" in it })
        // Schweigt er, wartet nur, wem unverschlüsselt ohnehin nichts bleibt.
        val quiet = Server(null, answer = panel)
        val quietTls = Server(first, onHead = { Thread.sleep(6_000); true }, answer = panel)
        ProviderTls.hint(list(quiet), quietTls.port)
        ProviderTls.learn(list(quiet))
        get(list(quiet))
        assertEquals(1, quiet.seen.size)
        ProviderTls.onlyEncrypted = true
        ProviderTls.recheck(list(quiet))
        assertEquals("GGG", get(video(quiet)).second)
        assertEquals(1, quiet.seen.size)
        assertEquals(1, quietTls.seen.size)
    }

    /** M3U-Playlists: Die Sender liegen oft auf ganz anderen Servern als die Liste. Dass die verschlüsselt kommt, sagt über sie nichts. */
    @Test
    fun aPlaylistIsOnlyEncryptedIfItsChannelsAreToo() {
        val plain = Server(null, panel)
        val secure = Server(first, panel)
        val other = Server(null, panel)
        val channel = "http://sender.example:${other.port}/live/1.ts"
        ProviderTls.hint(list(plain), secure.port)
        val before = ProviderTls.check(list(plain), listOf(channel))
        assertEquals("$before", ProviderTls.State.LISTS_ONLY, before.state)
        // Adressen, die schon mit https:// beginnen, sind immer verschlüsselt – außer, der Anbieter schickt dann woandershin.
        assertEquals(ProviderTls.State.ENCRYPTED, ProviderTls.state("https://sender.example/live/1.ts"))
        assertEquals(ProviderTls.State.SELF_SIGNED, ProviderTls.status(list(plain), listOf("https://sender.example/live/1.ts")).state)
    }

    /** Was in den Einstellungen und im Kurzbericht steht: nie eine Adresse, und solange etwas lesbar ist, was das heißt. */
    @Test
    fun theStatusSaysWhatItMeans() {
        val plain = Server(null, panel)
        assertEquals(ProviderTls.State.UNKNOWN, ProviderTls.state(list(plain)))
        assertEquals("", ProviderTls.meaning(ProviderTls.status(list(plain))))
        val status = ProviderTls.check(list(plain))
        assertFalse("$status", "example" in status.toString() || "127.0" in status.toString())
        assertTrue(ProviderTls.meaning(status), "ganzen Weg lesbar" in ProviderTls.meaning(status))
        ProviderTls.onlyEncrypted = true
        assertTrue(ProviderTls.meaning(status), "gesperrt" in ProviderTls.meaning(status))
        ProviderTls.pathEncrypted = { true }
        assertTrue(ProviderTls.meaning(status), "VPN" in ProviderTls.meaning(status))
        // Der Server ist weg: Dann ist das zu sagen und nicht „kann kein HTTPS“.
        plain.close()
        val until = System.currentTimeMillis() + 5_000
        while (runCatching { java.net.Socket("127.0.0.1", plain.port).close() }.isSuccess && System.currentTimeMillis() < until) Thread.sleep(10)
        val gone = ProviderTls.recheck(list(plain))
        assertEquals("$gone", ProviderTls.State.UNREACHABLE, gone.state)
        assertFalse("$gone", "example" in gone.toString() || "127.0" in gone.toString())
    }

    companion object {
        /** Nicht 127.0.0.2: Auf manchen Testrechnern von GitHub lauscht dort auf 443 ein Dienst („outbound-proxy“), und 443 muss hier zu sein (26.12.). */
        private const val OTHER_IP = "127.83.17.5"
        private val ELSEWHERE = setOf("verteiler.example", "stumm.example")
        private lateinit var first: SSLContext
        private lateinit var second: SSLContext

        /** Selbst ausgestelltes Zertifikat, wie es viele Anbieter haben (hier jedes Mal frisch erzeugt). */
        fun selfSigned(name: String): SSLContext = serving(certificate(name))

        fun serving(store: KeyStore): SSLContext = SSLContext.getInstance("TLS").apply {
            init(KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, "nurfuertests".toCharArray()) }.keyManagers, null, null)
        }

        fun certificate(name: String): KeyStore {
            val file = File.createTempFile("tls", ".p12").also { it.delete() }
            val tool = File(System.getProperty("java.home"), "bin/keytool").path
            val done = ProcessBuilder(tool, "-genkeypair", "-alias", "a", "-keyalg", "EC", "-dname", "CN=$name", "-ext", "SAN=dns:$name", "-storetype", "PKCS12", "-keystore", file.path, "-storepass", "nurfuertests")
                .redirectErrorStream(true).start()
            val output = done.inputStream.bufferedReader().readText()
            check(done.waitFor() == 0) { output }
            val store = KeyStore.getInstance("PKCS12").apply { file.inputStream().use { load(it, "nurfuertests".toCharArray()) } }
            file.delete()
            return store
        }

        @BeforeClass @JvmStatic fun certificates() {
            first = selfSigned("eigenes")
            second = selfSigned("anderes")
        }

        @AfterClass @JvmStatic fun reset() = ProviderTls.forget()
    }
}
