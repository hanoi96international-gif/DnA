package de.ayutv.data.net

import de.ayutv.data.net.ProviderTls.withProviderTls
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
        .dns(object : Dns { override fun lookup(hostname: String) = listOf(InetAddress.getByAddress(hostname, byteArrayOf(127, 0, 0, 1))) })
        .proxy(java.net.Proxy.NO_PROXY).connectTimeout(2, TimeUnit.SECONDS).readTimeout(4, TimeUnit.SECONDS)
        .withProviderTls().build()

    /** Kleiner Webserver; [answer]: Pfad → Status, Inhaltstyp, Inhalt (bei 302 das Ziel). */
    private inner class Server(tls: SSLContext?, private val answer: (String) -> Triple<Int, String, String>) {
        private val socket: ServerSocket = tls?.serverSocketFactory?.createServerSocket(0, 20, InetAddress.getByName("127.0.0.1")) ?: ServerSocket(0, 20, InetAddress.getByName("127.0.0.1"))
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
                                val (method, path) = lines.readLine().split(' ')
                                while (lines.readLine().isNotEmpty()) Unit
                                if (method != "HEAD") seen += path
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

    private val panel: (String) -> Triple<Int, String, String> = { path ->
        if (".php" in path) Triple(200, "text/html", "{\"user_info\":{}}") else Triple(200, "video/mp2t", "GGG")
    }

    @Before fun start() = ProviderTls.start(http, object : ProviderTls.Memory {
        override fun all() = HashMap(memory)
        override fun put(key: String, value: String?) { if (value == null) memory.remove(key) else memory[key] = value }
    })

    @After fun stop() {
        servers.forEach { it.close() }
        ProviderTls.onlyEncrypted = false
        ProviderTls.pathEncrypted = { false }
        ProviderTls.forget()
    }

    private fun get(url: String): Pair<Int, String> = http.newCall(Request.Builder().url(url).build()).execute().use { it.code to it.body.string() }
    private fun list(server: Server, host: String = "anbieter.example") = "http://$host:${server.port}/player_api.php?username=klartext"
    private fun video(server: Server, host: String = "anbieter.example") = "http://$host:${server.port}/live/klartext/geheim/1.ts"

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

    @Test
    fun redirectsToAnotherServerAreEncryptedToo() {
        val target = Server(null, panel)
        val targetTls = Server(second, panel)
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
        val broken = Server(second) { Triple(500, "text/plain", "") }
        ProviderTls.forget()
        ProviderTls.hint(list(plain), secure.port + 0)
        ProviderTls.learn(list(plain))
        ProviderTls.hint(video(target, "verteiler.example"), broken.port)
        ProviderTls.learn(video(target, "verteiler.example"))
        assertEquals("GGG", get(video(plain)).second)
        assertEquals(1, broken.seen.size)
        assertEquals(1, target.seen.size)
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

    companion object {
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
