package de.ayutv.data.net

import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Proxy
import java.net.ServerSocket
import java.net.URI
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class AppProxyTest {
    @After
    fun reset() {
        AppProxy.gate = null
        ProviderTls.onlyEncrypted = false
        ProviderTls.throughout = false
        AppProxy.onNewWay = {}
        AppProxy.configure(ProxyConfig(), emptySet())
    }

    private class Vpn(override var required: Boolean = true) : AppProxy.Gate {
        override fun isUp() = true
        override fun awaitUp(timeoutMs: Long) = true
        override fun covers(local: java.net.InetAddress?) = true
        override fun source(target: java.net.InetAddress) = null
        override val problem = "VPN ist aus"
    }

    /**
     * Kurzbericht 30.12.: „Nur verschlüsselt“ mit VPN, dazu SOCKS5 in Frankreich und HTTP in Österreich. Der Sender kam offen erst nach Österreich,
     * offen nach Frankreich, offen zum VPN-Server. Mit „Ruhen“ holt ihn der VPN-Server selbst – aber nur, solange ohne ihn nichts hinausgeht.
     */
    @Test
    fun openProxiesRestSoThatTheVpnEncryptsAtOnce() {
        val vpn = Vpn()
        var evicted = 0
        AppProxy.gate = vpn
        AppProxy.onNewWay = { evicted++ }
        val chain = ProxyConfig(ProxyMode.ALL, ProxyType.SOCKS5, host = "fr.example", port = 1080, route = ProxyRoute.CHAIN, second = ProxyHop(ProxyType.HTTP, "at.example", 8080), evenOpen = false)
        fun way() = AppProxy.selector.select(URI("http://anbieter.example/live/a/b/1.ts")).single().type()
        AppProxy.configure(chain, emptySet())
        assertEquals("ohne „Nur verschlüsselt“ wie bisher", Proxy.Type.SOCKS, way())
        ProviderTls.onlyEncrypted = true
        assertEquals("durch das VPN direkt zum Anbieter", Proxy.Type.DIRECT, way())
        assertEquals("alte Verbindungen gelten nicht mehr", 1, evicted)
        assertTrue(AppProxy.resting && !AppProxy.proxies("anbieter.example") && !AppProxy.hidesAddress)
        assertTrue(ProxyCheck.routeText("anbieter.example"), ProxyCheck.routeText("anbieter.example").startsWith("VPN-Server → Anbieter"))
        // Ist das VPN keine Pflicht (mehr), ginge es mit der eigenen Adresse hinaus: Dann gelten die Proxys.
        vpn.required = false
        assertEquals(Proxy.Type.SOCKS, way())
        AppProxy.gate = null
        assertEquals(Proxy.Type.SOCKS, way())
        AppProxy.gate = vpn
        vpn.required = true
        assertEquals(Proxy.Type.DIRECT, way())
        // Auf Wunsch trotzdem über die Proxys. Dann steht dabei, was offen bleibt.
        AppProxy.configure(chain.copy(evenOpen = true), emptySet())
        assertEquals(Proxy.Type.SOCKS, way())
        assertTrue(chain.openSignIn, chain.openSignIn!!.startsWith("Achtung: Proxy 1 (SOCKS5) und Proxy 2 (HTTP) bekommen "))
        // Mit „Durchgehend“ gilt auch dieser Wunsch nicht. Und gibt es kein VPN, geht lieber gar nichts hinaus.
        ProviderTls.throughout = true
        assertEquals(Proxy.Type.DIRECT, way())
        vpn.required = false
        fun target() = (AppProxy.selector.select(URI("https://anbieter.example/")).single().address() as java.net.InetSocketAddress).port
        assertEquals("ins Leere", 9, target())
        assertTrue(AppProxy.recentFailure(), "überträgt unverschlüsselt" in AppProxy.recentFailure().orEmpty())
        assertTrue(runCatching { AppProxy.reach("anbieter.example", 80, 500) { error("fragt nach dem Namen") } }.exceptionOrNull() is java.io.IOException)
        assertEquals("das Heimnetz schon", Proxy.Type.DIRECT, AppProxy.selector.select(URI("http://192.168.178.20/")).single().type())
        // Auch eine Prüfung schickt die Anmeldung nicht offen hinaus.
        val tried = kotlinx.coroutines.runBlocking { ProxyCheck.run(OkHttpClient(), chain, askDirect = false) }
        assertTrue("${tried.problem}", tried.ways.isEmpty() && "nicht geprüft" in tried.problem.orEmpty())
        assertTrue(ProviderTls.castStopped != null)
        ProviderTls.throughout = false
        assertNull(ProviderTls.castStopped)
        vpn.required = true
        // Verschlüsselte Proxys ruhen nicht, nur einer davon genügt aber nicht.
        val tls = ProxyConfig(ProxyMode.ALL, ProxyType.HTTPS, host = "fr.example", port = 443)
        AppProxy.configure(tls, emptySet())
        assertTrue(AppProxy.proxies("anbieter.example") && tls.openSignIn == null)
        AppProxy.configure(tls.copy(route = ProxyRoute.CHAIN, second = chain.second, evenOpen = false), emptySet())
        assertFalse(AppProxy.proxies("anbieter.example"))
        AppProxy.configure(ProxyConfig(), emptySet())
        assertFalse(AppProxy.resting)
    }

    /**
     * Mit 0.80.4 hatte der Nutzer mit „An“ kein Bild, mit „Aus“ schon: Seine Proxys ruhten von selbst, und sein Anbieter lehnt das VPN ab. Eingestellte
     * Proxys gelten deshalb auch mit „An“, solange er nicht selbst „Ruhen“ wählt.
     */
    @Test
    fun onlyEncryptedKeepsUsingTheProxies() {
        AppProxy.gate = Vpn()
        AppProxy.configure(ProxyConfig(ProxyMode.ALL, ProxyType.SOCKS5, host = "fr.example", port = 1080, route = ProxyRoute.CHAIN, second = ProxyHop(ProxyType.HTTP, "at.example", 8080)), emptySet())
        for (on in listOf(false, true)) {
            ProviderTls.onlyEncrypted = on
            assertFalse(AppProxy.resting)
            assertTrue("„An“: $on", AppProxy.proxies("anbieter.example") && AppProxy.hidesAddress)
            assertEquals(Proxy.Type.SOCKS, AppProxy.selector.select(URI("http://anbieter.example/live/a/b/1.ts")).single().type())
        }
    }

    @Test
    fun hostOfUrls() {
        assertEquals("example.com", AppProxy.hostOf("http://user:pw@Example.com:8080/get.php?x=1"))
        assertEquals("line.tv", AppProxy.hostOf("line.tv:80"))
        assertEquals("::1", AppProxy.hostOf("http://[::1]:8096/play"))
        assertNull(AppProxy.hostOf(""))
        assertNull(AppProxy.hostOf(null))
    }

    /** Auf der Handy-Seite eingetippt: „http://1.2.3.4“ ohne Port ergab früher den Rechner „http“. */
    @Test
    fun typedProxyAddress() {
        assertEquals("1.2.3.4" to 1080, AppProxy.hostAndPort("1.2.3.4:1080"))
        assertEquals("1.2.3.4" to 1080, AppProxy.hostAndPort(" socks5://1.2.3.4:1080/ "))
        assertEquals("proxy.example" to null, AppProxy.hostAndPort("http://proxy.example"))
        assertEquals("proxy.example" to null, AppProxy.hostAndPort("proxy.example"))
    }

    @Test
    fun homeNetworkNeverProxied() {
        listOf("192.168.1.20", "10.0.0.5", "172.20.1.1", "127.0.0.1", "localhost", "firetv.local", "nas.fritz.box", "::1", "fritz.box", "nas", "[fd00::1]", "geraet.internal")
            .forEach { assertTrue(it, AppProxy.isLocal(it)) }
        // Eine Zahl ohne Punkt ist keine Adresse im Heimnetz, sondern eine anders geschriebene im Internet.
        listOf("8.8.8.8", "172.32.0.1", "example.com", "1.2.3.4", "", "134744072", "0x08080808", "line.anbieter.box", "2001:db8::1").forEach { assertFalse(it, AppProxy.isLocal(it)) }
        AppProxy.configure(ProxyConfig(ProxyMode.ALL, host = "proxy.example", port = 8080), emptySet())
        assertFalse(AppProxy.proxies("192.168.178.30"))
        assertTrue(AppProxy.proxies("provider.example"))
        // Der Proxy selbst wird direkt angesprochen.
        assertFalse(AppProxy.proxies("proxy.example"))
    }

    /** „Alle Verbindungen“ heißt alle: auch Untertitel, Übersetzung, Bilder, TV-Guide und Updates. Ausnahme nur auf Wunsch. */
    @Test
    fun nothingBypassesTheProxyUnlessTheUserSaysSo() {
        val hosts = listOf("api.opensubtitles.com", "dl.opensubtitles.org", "api-free.deepl.com", "epgshare01.online", "image.tmdb.org", "github.com", "huggingface.co", "ipwho.is")
        val config = ProxyConfig(ProxyMode.ALL, ProxyType.SOCKS5, host = "proxy.example", port = 1080)
        AppProxy.configure(config, emptySet())
        assertTrue(AppProxy.hidesAddress)
        for (host in hosts) assertEquals(host, Proxy.Type.SOCKS, AppProxy.selector.select(java.net.URI("https://$host/")).single().type())
        AppProxy.configure(config.copy(subtitles = false), emptySet())
        for (host in hosts) assertEquals(host, "opensubtitles" !in host && "deepl" !in host, AppProxy.proxies(host))
        AppProxy.configure(config.copy(mode = ProxyMode.SELECTED), emptySet())
        assertFalse(AppProxy.hidesAddress)
    }

    @Test
    fun selectedPlaylistsOnly() {
        AppProxy.configure(ProxyConfig(ProxyMode.SELECTED, host = "proxy.example", port = 8080, playlists = setOf(1)), setOf("TR-Line.example"))
        assertTrue(AppProxy.proxies("tr-line.example"))
        assertFalse(AppProxy.proxies("other-provider.example"))
        // Unvollständig oder aus: alles direkt.
        AppProxy.configure(ProxyConfig(ProxyMode.SELECTED, host = "", port = 8080), setOf("tr-line.example"))
        assertFalse(AppProxy.proxies("tr-line.example"))
        AppProxy.configure(ProxyConfig(ProxyMode.OFF, host = "proxy.example", port = 8080), setOf("tr-line.example"))
        assertFalse(AppProxy.proxies("tr-line.example"))
    }

    @Test
    fun proxyIsTheOnlyRoute() {
        AppProxy.configure(ProxyConfig(ProxyMode.ALL, ProxyType.SOCKS5, host = "proxy.example", port = 1080), emptySet())
        val routes = AppProxy.selector.select(URI("http://provider.example/live/1.ts"))
        // Kein Proxy.NO_PROXY dahinter: Fällt der Proxy aus, geht nichts direkt raus.
        assertEquals(1, routes.size)
        assertEquals(Proxy.Type.SOCKS, routes[0].type())
        assertEquals(listOf(Proxy.NO_PROXY), AppProxy.selector.select(URI("http://192.168.1.5:8096/play")))
    }

    @Test
    fun httpProxyWithLoginAndRedirects() {
        val server = FakeProxy(user = "dna", password = "geheim")
        try {
            AppProxy.configure(
                ProxyConfig(ProxyMode.SELECTED, ProxyType.HTTP, "127.0.0.1", server.port, "dna", "geheim", setOf(1)),
                setOf("panel.example"),
            )
            val client = OkHttpClient.Builder()
                .proxySelector(AppProxy.selector)
                .proxyAuthenticator(AppProxy.authenticator)
                .addNetworkInterceptor(AppProxy.interceptor)
                .callTimeout(10, TimeUnit.SECONDS)
                .build()
            // Der Anbieter leitet auf einen Lastverteiler um: der läuft dann auch über den Proxy.
            client.newCall(Request.Builder().url("http://panel.example/live/u/p/1.ts").build()).execute().use { response ->
                assertEquals(200, response.code)
                assertEquals("stream", response.body.string())
            }
            assertTrue(AppProxy.proxies("cdn7.example"))
            assertEquals(listOf("http://panel.example/live/u/p/1.ts", "http://cdn7.example/1.ts"), server.requests)
            // Gleich mit Anmeldung: keine abgelehnte Anfrage je Video-Stück.
            assertEquals(0, server.unauthorized)
            assertNull(AppProxy.recentFailure())
        } finally {
            server.close()
        }
    }

    /** Der Proxy hat die Verbindung aufgebaut, nur der Server dahinter schweigt: Das darf nicht „Proxy nicht erreichbar“ heißen. */
    @Test
    fun silentServerBehindTheProxyIsNotBlamedOnTheProxy() {
        ServerSocket(0).use { server ->
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val s = runCatching { server.accept() }.getOrNull() ?: break
                    thread(isDaemon = true) {
                        runCatching {
                            val input = java.io.DataInputStream(s.getInputStream())
                            input.readUnsignedByte()
                            input.readFully(ByteArray(input.readUnsignedByte()))
                            s.getOutputStream().write(byteArrayOf(5, 0))
                            input.readFully(ByteArray(4))
                            input.readFully(ByteArray(input.readUnsignedByte() + 2))
                            s.getOutputStream().write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
                            Thread.sleep(3_000)
                        }
                    }
                }
            }
            AppProxy.configure(ProxyConfig(ProxyMode.ALL, ProxyType.SOCKS5, host = "127.0.0.1", port = server.localPort), emptySet())
            val http = OkHttpClient.Builder().proxySelector(AppProxy.selector).retryOnConnectionFailure(false)
                .connectTimeout(2, TimeUnit.SECONDS).readTimeout(400, TimeUnit.MILLISECONDS).build()
            val error = runCatching { http.newCall(Request.Builder().url("http://provider.example/live/1.ts").build()).execute().close() }.exceptionOrNull()
            assertTrue("$error", error is java.net.SocketTimeoutException)
            val told = AppProxy.recentFailure()
            assertFalse("$told", told.orEmpty().contains("nicht erreichbar"))
            assertTrue("$told", told == null || "provider.example" in told)
            // Beide Meldungen, die OkHttp dafür kennt (welche kommt, ist Zufall), und die eines wirklich stummen Proxys.
            fun tell(message: String): String {
                AppProxy.selector.connectFailed(java.net.URI("http://provider.example/"), java.net.InetSocketAddress("127.0.0.1", server.localPort), java.net.SocketTimeoutException(message))
                return AppProxy.recentFailure().orEmpty()
            }
            for (message in listOf("timeout", "Read timed out")) assertFalse(message, "nicht erreichbar" in tell(message))
            assertTrue("nicht erreichbar" in tell("Connect timed out"))
            // Antworten des Proxys über das Ziel: Er ist also da.
            fun answered(message: String): AppProxy.Failure {
                AppProxy.selector.connectFailed(java.net.URI("http://provider.example/"), java.net.InetSocketAddress("127.0.0.1", server.localPort), java.net.SocketException(message))
                return AppProxy.lastFailure!!
            }
            for (message in listOf("SOCKS: Connection refused", "SOCKS: TTL expired")) assertTrue(message, answered(message).let { !it.byProxy && "(Proxy 1 ist erreichbar)" in it.message })
            assertTrue(answered("SOCKS: Host unreachable").message.matches(Regex("Proxy 1 erreicht .+ nicht")))
            assertEquals("Proxy 1 lehnt die Anmeldung ab (Benutzer oder Passwort falsch)", answered("SOCKS : authentication failed").message)
        }
        // Proxy wirklich weg: das wird weiter gesagt.
        val port = ServerSocket(0).use { it.localPort }
        AppProxy.configure(ProxyConfig(ProxyMode.ALL, ProxyType.SOCKS5, host = "127.0.0.1", port = port), emptySet())
        val http = OkHttpClient.Builder().proxySelector(AppProxy.selector).connectTimeout(2, TimeUnit.SECONDS).build()
        runCatching { http.newCall(Request.Builder().url("http://provider.example/live/1.ts").build()).execute().close() }
        assertTrue("${AppProxy.recentFailure()}", AppProxy.recentFailure().orEmpty().contains("nicht erreichbar"))
    }

    @Test
    fun wrongPasswordIsReported() {
        val server = FakeProxy(user = "dna", password = "richtig")
        try {
            AppProxy.configure(ProxyConfig(ProxyMode.ALL, ProxyType.HTTP, "127.0.0.1", server.port, "dna", "falsch"), emptySet())
            val client = OkHttpClient.Builder()
                .proxySelector(AppProxy.selector)
                .proxyAuthenticator(AppProxy.authenticator)
                .addNetworkInterceptor(AppProxy.interceptor)
                .callTimeout(10, TimeUnit.SECONDS)
                .build()
            client.newCall(Request.Builder().url("http://provider.example/x").build()).execute().use { assertEquals(407, it.code) }
            assertTrue(AppProxy.recentFailure().orEmpty().contains("Anmeldung"))
        } finally {
            server.close()
        }
    }

    @Test
    fun proxyCheckParsesServices() {
        assertEquals(ProxyCheck.Seen("1.2.3.4", "Türkiye (TR)"), ProxyCheck.parse("""{"ip":"1.2.3.4","success":true,"country":"Türkiye","country_code":"TR"}"""))
        assertEquals(ProxyCheck.Seen("5.6.7.8", "ID"), ProxyCheck.parse("""{"ip":"5.6.7.8","country":"ID"}"""))
        assertNull(ProxyCheck.parse("<html>"))
    }

    /** Minimaler HTTP-Proxy: verlangt Basic-Anmeldung, leitet /live/… auf cdn7.example um. */
    private class FakeProxy(user: String, password: String) : AutoCloseable {
        private val socket = ServerSocket(0)
        private val expected = "Basic " + java.util.Base64.getEncoder().encodeToString("$user:$password".toByteArray())
        val port: Int get() = socket.localPort
        val requests: MutableList<String> = Collections.synchronizedList(ArrayList())
        @Volatile var unauthorized = 0

        init {
            thread(isDaemon = true) {
                while (!socket.isClosed) {
                    val client = runCatching { socket.accept() }.getOrNull() ?: break
                    client.use { c ->
                        val reader = c.getInputStream().bufferedReader()
                        val head = generateSequence { reader.readLine() }.takeWhile { it.isNotEmpty() }.toList()
                        val target = head.firstOrNull()?.split(' ')?.getOrNull(1).orEmpty()
                        val auth = head.firstOrNull { it.startsWith("Proxy-Authorization:", ignoreCase = true) }?.substringAfter(':')?.trim()
                        val out = c.getOutputStream()
                        val response = when {
                            auth != expected -> {
                                unauthorized++
                                "HTTP/1.1 407 Proxy Authentication Required\r\nProxy-Authenticate: Basic realm=\"p\"\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            }
                            target.contains("/live/") -> {
                                requests += target
                                "HTTP/1.1 302 Found\r\nLocation: http://cdn7.example/1.ts\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            }
                            else -> {
                                requests += target
                                "HTTP/1.1 200 OK\r\nContent-Length: 6\r\nConnection: close\r\n\r\nstream"
                            }
                        }
                        out.write(response.toByteArray())
                        out.flush()
                    }
                }
            }
        }

        override fun close() = socket.close()
    }
}
