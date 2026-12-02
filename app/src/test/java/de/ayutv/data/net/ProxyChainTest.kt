package de.ayutv.data.net

import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class ProxyChainTest {
    private val closing = ArrayList<AutoCloseable>()

    @Before
    fun authenticator() = java.net.Authenticator.setDefault(AppProxy.socksAuthenticator)

    @After
    fun reset() {
        AppProxy.configure(ProxyConfig(), emptySet())
        closing.forEach { runCatching { it.close() } }
    }

    private fun <T : AutoCloseable> T.closeLater(): T = also { closing += it }

    @Test
    fun configNeedsBothProxies() {
        val first = ProxyConfig(ProxyMode.ALL, ProxyType.HTTP, "p1.example", 8080)
        assertFalse(first.chained)
        assertEquals(1, first.hops.size)
        // Kette an, Proxy 2 fehlt: nur Proxy 1, mit Hinweis.
        val missing = first.copy(chain = true)
        assertFalse(missing.chained)
        assertTrue(missing.secondMissing)
        assertEquals(listOf(first.first), missing.hops)
        val both = missing.copy(second = ProxyHop(ProxyType.SOCKS5, " p2.example ", 1080, "u", "geheim"))
        assertTrue(both.chained)
        assertFalse(both.secondMissing)
        assertEquals(listOf("p1.example", "p2.example"), both.hops.map { it.host })
        // Proxy aus: nicht in Betrieb, aber testbar.
        assertFalse(both.copy(mode = ProxyMode.OFF).chained)
        assertTrue(both.copy(mode = ProxyMode.OFF).chainComplete)
        // Kein Passwort in Texten.
        assertFalse(both.second.toString().contains("geheim"))
    }

    @Test
    fun literalAddresses() {
        assertEquals(4, ProxyChain.literal("203.0.113.5")?.size)
        assertEquals(16, ProxyChain.literal("[2001:db8::1]")?.size)
        assertNull(ProxyChain.literal("proxy.example"))
        assertNull(ProxyChain.literal("300.1.1.1"))
        assertNull(ProxyChain.literal("cafe.example"))
    }

    @Test
    fun httpThenSocksReachesTargetByName() {
        val target = Target().closeLater()
        val p2 = FakeProxy(ProxyType.SOCKS5, "u2", "pw2", mapOf("provider.example" to target.port)).closeLater()
        val p1 = FakeProxy(ProxyType.HTTP, "u1", "pw1", mapOf("proxy2.example" to p2.port)).closeLater()
        val hops = listOf(ProxyHop(ProxyType.HTTP, "127.0.0.1", p1.port, "u1", "pw1"), ProxyHop(ProxyType.SOCKS5, "proxy2.example", p2.port, "u2", "pw2"))
        ProxyChain.open(hops, "provider.example", 80).use { socket ->
            socket.getOutputStream().write("GET /live/1.ts HTTP/1.1\r\nHost: provider.example\r\n\r\n".toByteArray())
            assertTrue(socket.getInputStream().readBytes().decodeToString().endsWith("stream"))
        }
        // Proxy 1 sieht nur Proxy 2, erst Proxy 2 das Ziel (als Namen: keine Namensauflösung auf dem Gerät).
        assertEquals(listOf("proxy2.example:${p2.port}"), p1.targets)
        assertEquals(listOf("provider.example:80"), p2.targets)
        assertEquals(listOf("GET /live/1.ts HTTP/1.1"), target.requests)
    }

    @Test
    fun okHttpRunsThroughBothProxies() {
        val target = Target().closeLater()
        val p2 = FakeProxy(ProxyType.HTTP, "u2", "pw2", mapOf("provider.example" to target.port)).closeLater()
        val p1 = FakeProxy(ProxyType.SOCKS5, null, null, mapOf("203.0.113.7" to p2.port)).closeLater()
        AppProxy.configure(
            ProxyConfig(
                ProxyMode.ALL, ProxyType.SOCKS5, "127.0.0.1", p1.port,
                chain = true, second = ProxyHop(ProxyType.HTTP, "203.0.113.7", 8080, "u2", "pw2"),
            ),
            emptySet(),
        )
        val routes = AppProxy.selector.select(URI("http://provider.example/live/u/p/1.ts"))
        // Nur der Eingang der Kette, nie direkt dahinter.
        assertEquals(1, routes.size)
        assertEquals(Proxy.Type.SOCKS, routes[0].type())
        assertTrue((routes[0].address() as InetSocketAddress).address.isLoopbackAddress)
        // Heimnetz bleibt direkt.
        assertEquals(listOf(Proxy.NO_PROXY), AppProxy.selector.select(URI("http://192.168.1.5:8096/play")))

        val client = client()
        repeat(2) {
            client.newCall(Request.Builder().url("http://provider.example/live/u/p/1.ts").build()).execute().use { response ->
                assertEquals(200, response.code)
                assertEquals("stream", response.body.string())
            }
        }
        assertTrue(p1.targets.all { it == "203.0.113.7:8080" })
        assertTrue(p2.targets.all { it == "provider.example:80" })
        assertEquals(2, target.requests.size)
        assertNull(AppProxy.recentFailure())
    }

    @Test
    fun largeStreamArrivesIntact() {
        // Wie ein Videostream: mehrere MB am Stück durch beide Proxys, Byte für Byte gleich.
        val size = 6 * 1024 * 1024
        val target = Target(body = ByteArray(size) { (it * 31 + it / 4096).toByte() }).closeLater()
        val p2 = FakeProxy(ProxyType.SOCKS5, null, null, mapOf("provider.example" to target.port)).closeLater()
        val p1 = FakeProxy(ProxyType.HTTP, null, null, mapOf("proxy2.example" to p2.port)).closeLater()
        AppProxy.configure(
            ProxyConfig(ProxyMode.ALL, ProxyType.HTTP, "127.0.0.1", p1.port, chain = true, second = ProxyHop(ProxyType.SOCKS5, "proxy2.example", 1080)),
            emptySet(),
        )
        client().newCall(Request.Builder().url("http://provider.example/movie/1.mkv").build()).execute().use { response ->
            val bytes = response.body.bytes()
            assertEquals(size, bytes.size)
            assertTrue(bytes.indices.all { bytes[it] == (it * 31 + it / 4096).toByte() })
        }
    }

    @Test
    fun wrongPasswordAtSecondProxyIsNamed() {
        val target = Target().closeLater()
        val p2 = FakeProxy(ProxyType.SOCKS5, "u2", "richtig", mapOf("provider.example" to target.port)).closeLater()
        val p1 = FakeProxy(ProxyType.HTTP, null, null, mapOf("proxy2.example" to p2.port)).closeLater()
        AppProxy.configure(
            ProxyConfig(ProxyMode.ALL, ProxyType.HTTP, "127.0.0.1", p1.port, chain = true, second = ProxyHop(ProxyType.SOCKS5, "proxy2.example", 1080, "u2", "falsch")),
            emptySet(),
        )
        try {
            client().newCall(Request.Builder().url("http://provider.example/x").build()).execute().close()
            fail("Verbindung darf nicht zustande kommen")
        } catch (_: IOException) {
        }
        assertEquals("Proxy 2 lehnt die Anmeldung ab (Benutzer oder Passwort falsch)", AppProxy.recentFailure())
        // Nichts ging am Proxy vorbei zum Ziel.
        assertTrue(target.requests.isEmpty())
    }

    @Test
    fun firstProxyDownIsNamed() {
        val unused = ServerSocket(0).let { s -> s.localPort.also { s.close() } }
        try {
            ProxyChain.open(listOf(ProxyHop(ProxyType.HTTP, "127.0.0.1", unused), ProxyHop(ProxyType.HTTP, "proxy2.example", 3128)), "provider.example", 80)
            fail("Proxy 1 ist nicht da")
        } catch (e: ProxyChain.ChainException) {
            assertEquals(1, e.hop)
            assertTrue(e.message!!, e.message!!.startsWith("Proxy 1 nicht erreichbar"))
        }
    }

    @Test
    fun blockedTargetAndWrongTypeAreNamed() {
        val p2 = FakeProxy(ProxyType.HTTP, null, null, emptyMap(), deny = setOf("provider.example")).closeLater()
        val p1 = FakeProxy(ProxyType.SOCKS5, null, null, mapOf("proxy2.example" to p2.port)).closeLater()
        val hops = listOf(ProxyHop(ProxyType.SOCKS5, "127.0.0.1", p1.port), ProxyHop(ProxyType.HTTP, "proxy2.example", 3128))
        val denied = runCatching { ProxyChain.open(hops, "provider.example", 80) }.exceptionOrNull() as ProxyChain.ChainException
        assertEquals(2, denied.hop)
        assertEquals(ProxyChain.Reason.DENIED, denied.reason)
        assertTrue(denied.message!!, denied.message!!.contains("das Ziel provider.example"))
        // HTTP-Proxy als SOCKS5 eingetragen: Er wartet stumm auf eine Zeile.
        val wrong = runCatching {
            ProxyChain.open(listOf(ProxyHop(ProxyType.SOCKS5, "127.0.0.1", p2.port)), "provider.example", 80, handshakeTimeoutMs = 1_000)
        }.exceptionOrNull()
        assertEquals("Proxy 1 antwortet nicht wie ein SOCKS5-Proxy (Art prüfen)", wrong?.message)
        // SOCKS5-Proxy als HTTP eingetragen: Er trennt sofort.
        val wrongHttp = runCatching { ProxyChain.open(listOf(ProxyHop(ProxyType.HTTP, "127.0.0.1", p1.port)), "provider.example", 80) }.exceptionOrNull()
        assertTrue(wrongHttp?.message.orEmpty(), wrongHttp?.message.orEmpty().contains("Art HTTP richtig?"))
    }

    @Test
    fun relayRefusesOtherApps() {
        val relay = ProxyChain.Relay({ listOf(ProxyHop(ProxyType.HTTP, "127.0.0.1", 9)) }).closeLater()
        // Ohne Anmeldung (oder mit falscher) baut der Eingang nichts auf: keine offene Proxy-Tür auf dem Gerät.
        Socket(Proxy.NO_PROXY).use { s ->
            s.connect(relay.proxy.address(), 2_000)
            s.soTimeout = 2_000
            s.getOutputStream().write(byteArrayOf(5, 1, 0))
            val reply = DataInputStream(s.getInputStream())
            assertEquals(5, reply.readUnsignedByte())
            assertEquals(0xFF, reply.readUnsignedByte())
        }
        Socket(Proxy.NO_PROXY).use { s ->
            s.connect(relay.proxy.address(), 2_000)
            s.soTimeout = 2_000
            val out = s.getOutputStream()
            out.write(byteArrayOf(5, 1, 2))
            val reply = DataInputStream(s.getInputStream())
            assertEquals(5, reply.readUnsignedByte())
            assertEquals(2, reply.readUnsignedByte())
            out.write(byteArrayOf(1, 3) + "dna".toByteArray() + byteArrayOf(4) + "test".toByteArray())
            assertEquals(1, reply.readUnsignedByte())
            assertEquals(1, reply.readUnsignedByte())
        }
        assertNotNull(ProxyChain.credentialsFor("127.0.0.1", null, relay.port))
        assertNull(ProxyChain.credentialsFor("203.0.113.5", null, relay.port))
    }

    @Test
    fun proxyCheckComparesFirstProxyAndChain() {
        val result = ProxyCheck.Result(
            direct = ProxyCheck.Seen("1.1.1.1", "Deutschland (DE)"),
            proxied = ProxyCheck.Seen("3.3.3.3", "Türkiye (TR)"),
            error = null,
            chain = true,
            first = ProxyCheck.Seen("2.2.2.2", "Niederlande (NL)"),
        )
        val text = result.summary()
        assertTrue(text, text.contains("Über Proxy 1: Niederlande (NL) · 2.2.2.2"))
        assertTrue(text, text.contains("Über Proxy 1 → Proxy 2: Türkiye (TR) · 3.3.3.3"))
        val same = result.copy(proxied = ProxyCheck.Seen("2.2.2.2", "Niederlande (NL)")).summary()
        assertTrue(same, same.contains("Proxy 2 wirkt nicht"))
    }

    private fun client() = OkHttpClient.Builder()
        .proxySelector(AppProxy.selector)
        .proxyAuthenticator(AppProxy.authenticator)
        .addNetworkInterceptor(AppProxy.interceptor)
        .retryOnConnectionFailure(false)
        .callTimeout(15, TimeUnit.SECONDS)
        .build()

    /** Ziel-Server: antwortet auf jede Anfrage mit [body] (Standard „stream“). */
    private class Target(private val body: ByteArray = "stream".toByteArray()) : AutoCloseable {
        private val server = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
        val port: Int get() = server.localPort
        val requests: MutableList<String> = Collections.synchronizedList(ArrayList())

        init {
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val c = runCatching { server.accept() }.getOrNull() ?: break
                    thread(isDaemon = true) {
                        c.use {
                            val head = readHead(c.getInputStream())
                            requests += head.lineSequence().first()
                            c.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray() + body)
                        }
                    }
                }
            }
        }

        override fun close() = server.close()
    }

    /**
     * Proxy zum Testen (HTTP CONNECT oder SOCKS5, auf Wunsch mit Anmeldung). Namen in [names] führen auf Ports dieses
     * Rechners; [targets] = angefragte Ziele „Name:Port“ in der Reihenfolge der Verbindungen.
     */
    private class FakeProxy(
        val type: ProxyType,
        val user: String?,
        val password: String?,
        val names: Map<String, Int>,
        val deny: Set<String> = emptySet(),
    ) : AutoCloseable {
        private val server = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
        val port: Int get() = server.localPort
        val targets: MutableList<String> = Collections.synchronizedList(ArrayList())

        init {
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val c = runCatching { server.accept() }.getOrNull() ?: break
                    thread(isDaemon = true) { runCatching { if (type == ProxyType.HTTP) http(c) else socks(c) }; }
                }
            }
        }

        private fun connect(host: String, port: Int): Socket? {
            if (host in deny) return null
            return runCatching { Socket(Proxy.NO_PROXY).apply { connect(InetSocketAddress(InetAddress.getLoopbackAddress(), names[host] ?: port), 2_000) } }.getOrNull()
        }

        private fun http(c: Socket) {
            val head = readHead(c.getInputStream())
            val lines = head.lines()
            val parts = lines.first().split(' ')
            val out = c.getOutputStream()
            if (parts.getOrNull(0) != "CONNECT") return c.close()
            val expected = user?.let { okhttp3.Credentials.basic(it, password.orEmpty()) }
            val auth = lines.firstOrNull { it.startsWith("Proxy-Authorization:", ignoreCase = true) }?.substringAfter(':')?.trim()
            if (expected != null && auth != expected) {
                out.write("HTTP/1.1 407 Proxy Authentication Required\r\nProxy-Authenticate: Basic realm=\"p\"\r\n\r\n".toByteArray())
                return c.close()
            }
            val target = parts[1]
            targets += target
            val upstream = connect(target.substringBeforeLast(':'), target.substringAfterLast(':').toInt())
            if (upstream == null) {
                out.write("HTTP/1.1 403 Forbidden\r\n\r\n".toByteArray())
                return c.close()
            }
            out.write("HTTP/1.1 200 Connection established\r\n\r\n".toByteArray())
            pipe(c, upstream)
        }

        private fun socks(c: Socket) {
            val input = DataInputStream(c.getInputStream())
            val out = c.getOutputStream()
            if (input.readUnsignedByte() != 5) return c.close()
            val methods = ByteArray(input.readUnsignedByte()).also(input::readFully).map { it.toInt() }
            if (user != null) {
                if (2 !in methods) return out.write(byteArrayOf(5, 0xFF.toByte())).also { c.close() }
                out.write(byteArrayOf(5, 2))
                input.readUnsignedByte()
                val u = String(ByteArray(input.readUnsignedByte()).also(input::readFully))
                val p = String(ByteArray(input.readUnsignedByte()).also(input::readFully))
                val ok = u == user && p == password
                out.write(byteArrayOf(1, if (ok) 0 else 1))
                if (!ok) return c.close()
            } else {
                out.write(byteArrayOf(5, 0))
            }
            input.readUnsignedByte()
            input.readUnsignedByte()
            input.readUnsignedByte()
            val host = when (input.readUnsignedByte()) {
                1 -> ByteArray(4).also(input::readFully).joinToString(".") { (it.toInt() and 0xFF).toString() }
                3 -> String(ByteArray(input.readUnsignedByte()).also(input::readFully))
                else -> return c.close()
            }
            val port = input.readUnsignedShort()
            targets += "$host:$port"
            val upstream = connect(host, port)
            if (upstream == null) {
                out.write(byteArrayOf(5, 2, 0, 1, 0, 0, 0, 0, 0, 0))
                return c.close()
            }
            out.write(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, 0, 0))
            pipe(c, upstream)
        }

        private fun pipe(a: Socket, b: Socket) {
            fun copy(from: InputStream, to: OutputStream) {
                runCatching { from.copyTo(to) }
                runCatching { a.close() }
                runCatching { b.close() }
            }
            thread(isDaemon = true) { copy(a.getInputStream(), b.getOutputStream()) }
            copy(b.getInputStream(), a.getOutputStream())
        }

        override fun close() = server.close()
    }

    companion object {
        fun readHead(input: InputStream): String {
            val bytes = java.io.ByteArrayOutputStream()
            var tail = 0
            while (true) {
                val b = input.read()
                if (b < 0) break
                bytes.write(b)
                tail = (tail shl 8) or b
                if (tail == 0x0D0A0D0A) break
            }
            return bytes.toString("ISO-8859-1")
        }
    }
}
