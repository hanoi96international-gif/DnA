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
    fun routeChoosesProxies() {
        val p2 = ProxyHop(ProxyType.SOCKS5, " p2.example ", 1080, "u", "geheim")
        val first = ProxyConfig(ProxyMode.ALL, ProxyType.HTTP, "p1.example", 8080)
        assertTrue(first.active)
        assertFalse(first.chained)
        assertEquals(listOf("Proxy 1"), first.names)
        assertEquals("p1.example", first.single?.host)

        // Nur Proxy 2, aber Proxy 2 fehlt: nicht in Betrieb (alles direkt), mit Grund.
        val onlySecond = first.copy(route = ProxyRoute.SECOND)
        assertFalse(onlySecond.active)
        assertEquals("Proxy 2: Adresse und Port fehlen", onlySecond.missing)
        val second = onlySecond.copy(second = p2)
        assertTrue(second.active)
        assertFalse(second.chained)
        assertEquals("Proxy 2", second.label)
        assertEquals(listOf("p2.example"), second.hops.map { it.host })
        assertEquals(InetSocketAddress.createUnresolved("p2.example", 1080), second.toProxy().address())
        assertEquals(Proxy.Type.SOCKS, second.toProxy().type())

        // Beide: Kette, Proxy 1 zuerst.
        val chainMissing = first.copy(route = ProxyRoute.CHAIN)
        assertFalse(chainMissing.active)
        assertEquals("Proxy 2: Adresse und Port fehlen", chainMissing.missing)
        val both = chainMissing.copy(second = p2)
        assertTrue(both.chained)
        assertNull(both.single)
        assertNull(both.missing)
        assertEquals(listOf("p1.example", "p2.example"), both.hops.map { it.host })
        assertEquals("Proxy 1 → Proxy 2", both.label)
        assertEquals("Proxy 1 und Proxy 2: Adresse und Port fehlen", ProxyConfig(ProxyMode.ALL, route = ProxyRoute.CHAIN).missing)
        // Proxy aus: nicht in Betrieb, aber vollständig (testbar).
        assertFalse(both.copy(mode = ProxyMode.OFF).chained)
        assertTrue(both.copy(mode = ProxyMode.OFF).complete)
        // Kein Passwort in Texten.
        assertFalse(both.hops.toString().contains("geheim"))
    }

    @Test
    fun checkPlanNeverShowsProxy2TheOwnIp() {
        val p2 = ProxyHop(ProxyType.SOCKS5, "p2.example", 1080)
        val base = ProxyConfig(ProxyMode.ALL, ProxyType.HTTP, "p1.example", 8080, second = p2)
        assertEquals(listOf("Proxy 1"), ProxyCheck.plan(base).map { it.first })
        assertEquals(listOf("Proxy 2"), ProxyCheck.plan(base.copy(route = ProxyRoute.SECOND)).map { it.first })
        val chain = ProxyCheck.plan(base.copy(route = ProxyRoute.CHAIN))
        // Kette: Proxy 1 allein, dann beide – Proxy 2 allein nie (er sähe sonst die eigene IP).
        assertEquals(listOf("Proxy 1", "Proxy 1 → Proxy 2"), chain.map { it.first })
        assertEquals(listOf(listOf("p1.example"), listOf("p1.example", "p2.example")), chain.map { way -> way.second.map { it.host } })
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
                route = ProxyRoute.CHAIN, second = ProxyHop(ProxyType.HTTP, "203.0.113.7", 8080, "u2", "pw2"),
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

        // Unter Windows zeigt die eigene Adresse, ob eine Verbindung durch das VPN geht. Hinter dem Eingang zählt die nach draußen.
        val own = java.util.Collections.synchronizedList(ArrayList<java.net.InetAddress?>())
        val client = client().newBuilder().addNetworkInterceptor { chain -> own += AppProxy.ownAddress(chain.connection()!!.socket()); chain.proceed(chain.request()) }.build()
        repeat(2) {
            client.newCall(Request.Builder().url("http://provider.example/live/u/p/1.ts").build()).execute().use { response ->
                assertEquals(200, response.code)
                assertEquals("stream", response.body.string())
            }
        }
        assertEquals(List(2) { "127.0.0.1" }, own.map { it?.hostAddress })
        // Ein anderes Programm auf diesem Gerät: Wohin es von dort geht, weiß die App nicht.
        java.net.Socket("127.0.0.1", target.port).use { assertNull(AppProxy.ownAddress(it)) }
        assertTrue(p1.targets.all { it == "203.0.113.7:8080" })
        assertTrue(p2.targets.all { it == "provider.example:80" })
        assertEquals(2, target.requests.size)
        assertNull(AppProxy.recentFailure())
        // Stream-Info: beide Proxys der Reihe nach (noch ohne Prüfung: nur die Art).
        assertNotNull(AppProxy.chainTunnels())
        assertEquals("über Proxy 1 (SOCKS5) → Proxy 2 (HTTP) → Anbieter", ProxyCheck.routeText("provider.example"))
        assertEquals("direkt", ProxyCheck.routeText("192.168.1.5"))
    }

    @Test
    fun onlySecondProxyCarriesTraffic() {
        val target = Target().closeLater()
        val p2 = FakeProxy(ProxyType.SOCKS5, "u2", "pw2", mapOf("provider.example" to target.port)).closeLater()
        val unused = ServerSocket(0).let { s -> s.localPort.also { s.close() } }
        AppProxy.configure(
            ProxyConfig(
                ProxyMode.ALL, ProxyType.HTTP, "127.0.0.1", unused, "u1", "pw1",
                route = ProxyRoute.SECOND, second = ProxyHop(ProxyType.SOCKS5, "127.0.0.1", p2.port, "u2", "pw2"),
            ),
            emptySet(),
        )
        // Direkt zu Proxy 2 (kein Eingang einer Kette, Proxy 1 bleibt außen vor).
        val routes = AppProxy.selector.select(URI("http://provider.example/live/1.ts"))
        assertEquals(listOf(Proxy.Type.SOCKS), routes.map { it.type() })
        assertEquals(p2.port, (routes[0].address() as InetSocketAddress).port)
        assertNull(AppProxy.chainTunnels())
        client().newCall(Request.Builder().url("http://provider.example/live/1.ts").build()).execute().use { response ->
            assertEquals("stream", response.body.string())
        }
        assertEquals(listOf("provider.example:80"), p2.targets)
        assertEquals("über Proxy 2 (SOCKS5) → Anbieter", ProxyCheck.routeText("provider.example"))
        // Eingeschaltet, aber Proxy 2 fehlt: direkt, mit Grund.
        AppProxy.configure(ProxyConfig(ProxyMode.ALL, ProxyType.HTTP, "127.0.0.1", unused, route = ProxyRoute.CHAIN), emptySet())
        assertEquals("direkt (Proxy 2: Adresse und Port fehlen)", ProxyCheck.routeText("provider.example"))
    }

    @Test
    fun testClientUsesTypedLoginAndNamesTheProxy() {
        // Proxy-Test und Speedtest mit noch nicht gespeicherten Angaben: Die SOCKS-Anmeldung kommt aus den Feldern, und die
        // Meldung nennt den Proxy so, wie er in den Einstellungen heißt („nur Proxy 2“ → Proxy 2).
        val target = Target().closeLater()
        val p2 = FakeProxy(ProxyType.SOCKS5, "u2", "richtig", mapOf("provider.example" to target.port)).closeLater()
        val draft = ProxyConfig(route = ProxyRoute.SECOND, second = ProxyHop(ProxyType.SOCKS5, "127.0.0.1", p2.port, "u2", "falsch"))
        val failed = ProxyCheck.withProxiedClient(OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS), draft) { client, why ->
            runCatching { client.newCall(Request.Builder().url("http://provider.example/").build()).execute().close() }.exceptionOrNull()?.let(why)
        }
        assertEquals("Proxy 2 lehnt die Anmeldung ab (Benutzer oder Passwort falsch)", failed)
        val ok = draft.copy(second = draft.second.copy(password = "richtig"))
        val body = ProxyCheck.withProxiedClient(OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS), ok) { client, _ ->
            client.newCall(Request.Builder().url("http://provider.example/").build()).execute().use { it.body.string() }
        }
        assertEquals("stream", body)
    }

    @Test
    fun largeStreamArrivesIntact() {
        // Wie ein Videostream: mehrere MB am Stück durch beide Proxys, Byte für Byte gleich.
        val size = 6 * 1024 * 1024
        val target = Target(body = ByteArray(size) { (it * 31 + it / 4096).toByte() }).closeLater()
        val p2 = FakeProxy(ProxyType.SOCKS5, null, null, mapOf("provider.example" to target.port)).closeLater()
        val p1 = FakeProxy(ProxyType.HTTP, null, null, mapOf("proxy2.example" to p2.port)).closeLater()
        AppProxy.configure(
            ProxyConfig(ProxyMode.ALL, ProxyType.HTTP, "127.0.0.1", p1.port, route = ProxyRoute.CHAIN, second = ProxyHop(ProxyType.SOCKS5, "proxy2.example", 1080)),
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
            ProxyConfig(ProxyMode.ALL, ProxyType.HTTP, "127.0.0.1", p1.port, route = ProxyRoute.CHAIN, second = ProxyHop(ProxyType.SOCKS5, "proxy2.example", 1080, "u2", "falsch")),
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
        assertTrue(denied.message!!, denied.message!!.contains("lässt keinen Tunnel zu provider.example zu"))
        // HTTP-Proxy als SOCKS5 eingetragen: Er wartet stumm auf eine Zeile.
        val wrong = runCatching {
            ProxyChain.open(listOf(ProxyHop(ProxyType.SOCKS5, "127.0.0.1", p2.port)), "provider.example", 80, handshakeTimeoutMs = 1_000)
        }.exceptionOrNull()
        assertEquals("Proxy 1 antwortet nicht wie ein SOCKS5-Proxy (Art prüfen)", wrong?.message)
        // SOCKS5-Proxy als HTTP eingetragen: Er trennt sofort.
        val wrongHttp = runCatching { ProxyChain.open(listOf(ProxyHop(ProxyType.HTTP, "127.0.0.1", p1.port)), "provider.example", 80) }.exceptionOrNull()
        assertTrue(wrongHttp?.message.orEmpty(), wrongHttp?.message.orEmpty().contains("Art HTTP richtig?"))
    }

    /** Der Server hinter der Kette lehnt ab: Im Player hieß es „Proxy 2 …“, und der Nutzer suchte den Fehler bei den Proxys. */
    @Test
    fun aRefusingServerIsNotBlamedOnTheProxies() {
        val p2 = FakeProxy(ProxyType.SOCKS5, null, null, emptyMap(), deny = setOf("provider.example"), refusal = 5).closeLater()
        val p1 = FakeProxy(ProxyType.HTTP, null, null, mapOf("proxy2.example" to p2.port)).closeLater()
        val second = ProxyHop(ProxyType.SOCKS5, "proxy2.example", 1080)
        val refused = runCatching { ProxyChain.open(listOf(ProxyHop(ProxyType.HTTP, "127.0.0.1", p1.port), second), "provider.example", 80) }.exceptionOrNull() as ProxyChain.ChainException
        assertTrue(refused.message!!, refused.beyond && refused.byTarget)
        AppProxy.configure(ProxyConfig(ProxyMode.ALL, ProxyType.HTTP, "127.0.0.1", p1.port, route = ProxyRoute.CHAIN, second = second), emptySet())
        fun call() = runCatching { client().newCall(Request.Builder().url("https://provider.example/").build()).execute().close() }
        // Nur ein Versuch, ob es dort HTTPS gibt: gar keine Meldung.
        AppProxy.trying("provider.example", 443) { trial ->
            assertTrue(call().isFailure)
            assertFalse("Der Weg bis zum Server ging", trial.wayBroken)
        }
        assertNull(AppProxy.lastFailure?.message)
        assertTrue(call().isFailure)
        assertNull("Der Player nennt den Proxy nicht", AppProxy.recentFailure())
        assertTrue(AppProxy.lastFailure!!.message, AppProxy.lastFailure!!.message.endsWith("lehnt die Verbindung ab"))
        // Erreicht Proxy 1 den zweiten nicht, liegt es an den Proxys, und der Versuch sagt nichts über den Server.
        p2.close()
        AppProxy.trying("provider.example", 443) { trial ->
            assertTrue(call().isFailure)
            assertTrue("Der Weg war gestört", trial.wayBroken)
        }
        assertTrue(call().isFailure)
        assertNotNull(AppProxy.recentFailure())
    }

    /** Das VPN ist weg: Der Eingang sagt richtig ab, statt nur aufzulegen. Den Grund hat schon die Sperre genannt, nicht „Proxy nicht erreichbar“. */
    @Test
    fun relayAnswersWhenTheVpnIsGone() {
        val blamed = Collections.synchronizedList(ArrayList<String>())
        val relay = ProxyChain.Relay({ listOf(ProxyHop(ProxyType.SOCKS5, "203.0.113.5", 1080)) }, { target, e -> blamed += "$target ${e.message}" }).closeLater()
        AppProxy.gate = object : AppProxy.Gate {
            override val required = true
            override val problem = "Kein VPN"
            override fun isUp() = false
            override fun awaitUp(timeoutMs: Long) = false
            override fun covers(local: InetAddress?) = false
            override fun source(target: InetAddress): InetAddress? = null
        }
        try {
            val error = runCatching { Socket(relay.proxy).use { it.connect(InetSocketAddress.createUnresolved("provider.example", 80), 5_000) } }.exceptionOrNull()
            assertEquals("SOCKS: Host unreachable", error?.message)
            assertEquals("Kein VPN", AppProxy.lastFailure?.message)
            assertTrue("$blamed", blamed.isEmpty())
        } finally {
            AppProxy.gate = null
        }
    }

    /** Das VPN fällt genau zwischen Verbinden und Durchreichen aus: Der Notschalter hat schon getrennt. Bis 0.75.1 beendete das die App. */
    @Test
    fun connectionsCutBeforeTheFirstByteOnlyEndThemselves() {
        val died = Collections.synchronizedList(ArrayList<Throwable>())
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> died += e }
        try {
            ServerSocket(0, 16, InetAddress.getLoopbackAddress()).use { server ->
                fun pair() = Socket(Proxy.NO_PROXY).apply { connect(server.localSocketAddress, 2_000) } to server.accept()
                for (cut in listOf("Anbieter", "App", "beide")) {
                    val (app, client) = pair()
                    val (upstream, provider) = pair()
                    if (cut != "App") upstream.close()
                    if (cut != "Anbieter") client.close()
                    ProxyChain.pipe(client, upstream)
                    // Keine Seite bleibt halb offen: Die App erfährt das Ende, der Anbieter auch.
                    for (end in listOf(app, provider)) {
                        end.soTimeout = 3_000
                        assertEquals("$cut getrennt", -1, runCatching { end.getInputStream().read() }.getOrElse { if (it is java.net.SocketTimeoutException) throw it else -1 })
                        end.close()
                    }
                }
            }
            assertTrue("$died", died.isEmpty())
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(before)
        }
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
        val config = ProxyConfig(
            ProxyMode.ALL, ProxyType.HTTP, "p1.example", 8080, route = ProxyRoute.CHAIN,
            second = ProxyHop(ProxyType.SOCKS5, "p2.example", 1080, "u2", "pw2"),
        )
        val (first, both) = ProxyCheck.plan(config)
        val result = ProxyCheck.Result(
            direct = ProxyCheck.Seen("1.1.1.1", "Deutschland (DE)"),
            ways = listOf(
                ProxyCheck.Way(first.first, ProxyCheck.key(first.second), 1, ProxyCheck.Seen("2.2.2.2", "Niederlande (NL)"), null),
                ProxyCheck.Way(both.first, ProxyCheck.key(both.second), 2, ProxyCheck.Seen("3.3.3.3", "Türkiye (TR)"), null),
            ),
        )
        val text = result.summary()
        assertTrue(text, text.contains("Direkt: Deutschland (DE) · 1.1.1.1"))
        assertTrue(text, text.contains("Über Proxy 1: Niederlande (NL) · 2.2.2.2"))
        assertTrue(text, text.contains("Über Proxy 1 → Proxy 2: Türkiye (TR) · 3.3.3.3"))
        assertTrue(text, text.contains("Der Anbieter sieht nur die IP von Proxy 2"))
        assertEquals(ProxyCheck.Seen("3.3.3.3", "Türkiye (TR)"), result.proxied)
        // Stream-Info: jedes Glied mit seinem Ausgang.
        assertEquals(
            "Proxy 1 (HTTP · Niederlande (NL)) → Proxy 2 (SOCKS5 · Türkiye (TR))",
            ProxyCheck.path(config, result),
        )
        assertNotNull(ProxyCheck.checkedAt(config, result))
        // Anderer Benutzer bei Proxy 2 (oft ein anderes Land): alte Prüfung passt nicht mehr.
        val changed = config.copy(second = config.second.copy(user = "u2-country-us"))
        assertEquals("Proxy 1 (HTTP · Niederlande (NL)) → Proxy 2 (SOCKS5)", ProxyCheck.path(changed, result))
        assertNull(ProxyCheck.checkedAt(changed, result))

        val same = result.copy(ways = listOf(result.ways[0], result.ways[1].copy(seen = ProxyCheck.Seen("2.2.2.2", "Niederlande (NL)")))).summary()
        assertTrue(same, same.contains("Proxy 2 wirkt nicht"))
        val leak = result.copy(ways = listOf(result.ways[0].copy(seen = ProxyCheck.Seen("1.1.1.1", "Deutschland (DE)")))).summary()
        assertTrue(leak, leak.contains("gleiche IP wie direkt – der Proxy wirkt nicht"))
        val missing = ProxyCheck.Result(null, emptyList(), "Proxy 2: Adresse und Port fehlen").summary()
        assertEquals("Direkt: nicht ermittelt\nProxy 2: Adresse und Port fehlen", missing)
        val hidden = result.copy(direct = null, directHidden = true).summary()
        assertTrue(hidden, hidden.startsWith("Direkt: nicht gefragt (alles läuft über den Proxy)\nÜber Proxy 1:"))
    }

    @Test
    fun speedTestNamesTheSlowLink() {
        fun route(label: String, hops: Int, ping: Long, low: Int) =
            ProxySpeedTest.Route(label, hops, ping, 3, SpeedStats.Download(low + 5_000, low, 10_000_000, 8.0), null)
        val chain = ProxySpeedTest.Result(
            0,
            listOf(route("Direkt", 0, 15, 90_000), route("Proxy 1", 1, 40, 60_000), route("Proxy 1 → Proxy 2", 2, 130, 9_000)),
        )
        val text = chain.summary()
        assertTrue(text, text.startsWith("Direkt: Ping 15 ms (±3)"))
        assertTrue(text, text.contains("\nProxy 1: Ping 40 ms"))
        assertTrue(text, text.contains("\nProxy 1 → Proxy 2: Ping 130 ms"))
        assertTrue(text, text.contains("Über Proxy 1 → Proxy 2 Full HD knapp"))
        assertTrue(text, text.contains("Proxy 2 (oder die Strecke dorthin) bremst"))
        assertTrue(text, text.contains("Proxy 2 kostet etwa 90 ms Ping"))
        assertTrue(chain.report(), chain.report().contains("direkt Ping 15 ms") && chain.report().contains("über Proxy 1 → Proxy 2 Ping 130 ms"))
        // Proxy 1 schon langsam, Proxy 2 kaum langsamer: Proxy 1 bremst.
        val first = ProxySpeedTest.Result(
            0,
            listOf(route("Direkt", 0, 15, 90_000), route("Proxy 1", 1, 40, 20_000), route("Proxy 1 → Proxy 2", 2, 60, 18_000)),
        ).summary()
        assertTrue(first, first.contains("die Kette bremst") && first.contains("Schon Proxy 1 bremst"))
        // Nur Proxy 2, Proxy 2 nicht erreichbar.
        val down = ProxySpeedTest.Result(0, listOf(route("Direkt", 0, 15, 90_000), ProxySpeedTest.Route("Proxy 2", 1, null, null, null, "Proxy 2 nicht erreichbar"))).summary()
        assertTrue(down, down.endsWith("Proxy 2: Fehler (Proxy 2 nicht erreichbar)"))
    }

    /** Der Weg zum Proxy ist verschlüsselt: Auf der Leitung stehen weder Anmeldung noch Ziel noch Inhalt. */
    @Test
    fun httpsProxyHidesLoginAndTarget() {
        val store = ProviderTlsTest.certificate("localhost")
        trust(store)
        val target = Target().closeLater()
        val proxy = FakeProxy(ProxyType.HTTPS, "anna", "geheim", mapOf("provider.example" to target.port), tls = ProviderTlsTest.serving(store)).closeLater()
        val line = Tap(proxy.port).closeLater()
        AppProxy.configure(ProxyConfig(ProxyMode.ALL, ProxyType.HTTPS, "localhost", line.port, "anna", "geheim"), emptySet())
        client().newCall(Request.Builder().url("http://provider.example/live/u/p/1.ts").build()).execute().use { assertEquals("stream", it.body.string()) }
        assertEquals(listOf("provider.example:80"), proxy.targets)
        val seen = line.text()
        assertTrue("nichts mitgelesen", seen.length > 300)
        for (secret in listOf("provider.example", "geheim", "CONNECT", "stream", okhttp3.Credentials.basic("anna", "geheim").removePrefix("Basic "))) {
            assertFalse("„$secret“ ist auf der Leitung lesbar", secret in seen)
        }
        assertNull(AppProxy.recentFailure())
    }

    /**
     * Mit der Proxy-Art „HTTPS“ hieß es „der Anbieter kann kein HTTPS“, obwohl nur der Proxy nichts durchließ (Fotos vom 26.12.). Jede Art, auf die
     * ein Proxy nicht passen kann: Dem Anbieter wird nur zugeschrieben, was an ihm liegt.
     */
    @Test
    fun aProxyThatDoesNotFitIsNotBlamedOnTheProvider() {
        val store = ProviderTlsTest.certificate("localhost")
        trust(store)
        fun raw(tls: javax.net.ssl.SSLContext?, answer: (Socket) -> Unit): Int {
            val server = tls?.serverSocketFactory?.createServerSocket(0, 16, InetAddress.getLoopbackAddress()) ?: ServerSocket(0, 16, InetAddress.getLoopbackAddress())
            closing += server
            thread(isDaemon = true) { while (!server.isClosed) { val c = runCatching { server.accept() }.getOrNull() ?: break; thread(isDaemon = true) { runCatching { answer(c) } } } }
            return server.localPort
        }
        // Der Anbieter: ein gewöhnlicher Webserver, der auf jedem Port nur HTTP spricht.
        val names = mapOf("provider.example" to raw(null) {
            if (it.getInputStream().read() >= 0) it.getOutputStream().write("HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n".toByteArray())
            it.close()
        })
        fun https(user: String = "anna", password: String = "geheim", deny: Set<String> = emptySet()) =
            FakeProxy(ProxyType.HTTPS, user, password, names, deny, tls = ProviderTlsTest.serving(store)).closeLater().port
        class Case(val name: String, val port: Int, val state: ProviderTls.State, val detail: String)
        val nothing = ProviderTls.State.UNREACHABLE
        val cases = listOf(
            Case("SOCKS5-Proxy, trennt", FakeProxy(ProxyType.SOCKS5, "anna", "geheim", names).closeLater().port, nothing, "Proxy 1"),
            Case("spricht kein TLS, schweigt", raw(null) { Thread.sleep(20_000) }, nothing, "antwortet nicht auf HTTPS"),
            Case("HTTP-Proxy ohne TLS", raw(null) { it.getOutputStream().write("HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n".toByteArray()); it.close() }, nothing, "keine gesicherte Verbindung"),
            Case("falsche Anmeldung", https(password = "anders"), nothing, "Anmeldung"),
            Case("sperrt den Anbieter ganz", https(deny = setOf("provider.example")), nothing, "lässt keinen Tunnel"),
            Case("sagt Ja und trennt", raw(ProviderTlsTest.serving(store)) { readHead(it.getInputStream()); it.getOutputStream().write("HTTP/1.1 200 OK\r\n\r\n".toByteArray()); it.close() }, nothing, "trennt jede Verbindung"),
            Case("sperrt nur die HTTPS-Ports", https(deny = setOf("provider.example:443", "provider.example:8443")), ProviderTls.State.BLOCKED, "Proxy"),
            // Hier liegt es wirklich am Anbieter: Er ist da, auf den üblichen Ports spricht er nur kein TLS.
            Case("lässt alles durch", https(), ProviderTls.State.PLAIN, "spricht kein HTTPS"),
        )
        try {
            // Nebeneinander geht nicht: Es gibt nur einen Proxy.
            for (case in cases) {
                AppProxy.configure(ProxyConfig(ProxyMode.ALL, ProxyType.HTTPS, "localhost", case.port, "anna", "geheim"), emptySet())
                learning()
                val status = ProviderTls.recheck("http://provider.example:8080/get.php")
                assertEquals("${case.name}: $status", case.state, status.state)
                assertTrue("${case.name}: $status", case.detail in status.detail)
                assertFalse("Server im Klartext: $status", "provider.example" in status.toString())
                // Der Versuch ist keine Störung, die im Player oder im Bericht stehen dürfte.
                assertNull("${case.name}: ${AppProxy.lastFailure?.message}", AppProxy.lastFailure)
            }
            // Zurück auf einen Proxy, der passt: Vom vorigen Nein bleibt nichts.
            val blocked = https(deny = setOf("provider.example:443", "provider.example:8443"))
            AppProxy.configure(ProxyConfig(ProxyMode.ALL, ProxyType.HTTPS, "localhost", blocked, "anna", "geheim"), emptySet())
            val memory = learning()
            ProviderTls.learn("http://provider.example:8080/get.php")
            assertEquals(ProviderTls.State.BLOCKED, ProviderTls.state("http://provider.example:8080/get.php"))
            val before = HashMap(memory)
            val fits = FakeProxy(ProxyType.SOCKS5, "anna", "geheim", names).closeLater()
            val next = ProxyConfig(ProxyMode.ALL, ProxyType.SOCKS5, "localhost", fits.port, "anna", "geheim")
            AppProxy.configure(next, emptySet())
            assertEquals(ProviderTls.State.UNKNOWN, ProviderTls.state("http://provider.example:8080/get.php"))
            assertFalse("$memory", memory.values.any { it.startsWith("nein") })
            // Auch wenn die App dazwischen beendet war: Das Gemerkte gehört zum alten Proxy.
            ProviderTls.forget()
            memory.clear()
            memory.putAll(before)
            learning(memory)
            assertEquals(ProviderTls.State.UNKNOWN, ProviderTls.state("http://provider.example:8080/get.php"))
        } finally {
            ProviderTls.forget()
        }
    }

    /** Falsche Art eingestellt: „Proxy testen“ sagt gleich, welche der Proxy auf diesem Port versteht. Das Passwort sieht er dabei nicht. */
    @Test
    fun theCheckNamesTheTypeThatFits() {
        val store = ProviderTlsTest.certificate("localhost")
        trust(store)
        val proxies = listOf(
            FakeProxy(ProxyType.SOCKS5, "anna", "geheim", emptyMap()),
            FakeProxy(ProxyType.HTTP, "anna", "geheim", emptyMap()),
            FakeProxy(ProxyType.HTTPS, "anna", "geheim", emptyMap(), tls = ProviderTlsTest.serving(store)),
        ).map { it.closeLater() }
        AppProxy.configure(ProxyConfig(), emptySet())
        for (proxy in proxies) {
            val hop = ProxyHop(ProxyType.HTTP, "localhost", proxy.port, "anna", "geheim", "Proxy 1")
            assertEquals(listOf(proxy.type), ProxyChain.kinds(listOf(hop), 1_000))
            // Auch als zweites Glied einer Kette: Gefragt wird durch den ersten.
            val first = FakeProxy(ProxyType.SOCKS5, null, null, emptyMap()).closeLater()
            assertEquals(listOf(proxy.type), ProxyChain.kinds(listOf(ProxyHop(ProxyType.SOCKS5, "localhost", first.port), hop), 1_000))
        }
        val wrong = ProxyConfig(ProxyMode.ALL, ProxyType.HTTP, "localhost", proxies[0].port, "anna", "geheim")
        val result = kotlinx.coroutines.runBlocking { ProxyCheck.run(client(), wrong, askDirect = false) }
        assertTrue("${result.error}", result.error!!.endsWith("Auf diesem Port versteht er SOCKS5: Stelle die Art darauf um"))
    }

    /** „Proxy testen“ sucht, ob ein offener Proxy auch HTTPS kann. Seine Anmeldung bekommt nur, wer sich als er ausweist. */
    @Test
    fun theCheckFindsTheEncryptedDoorOfAProxy() {
        val store = ProviderTlsTest.certificate("localhost")
        trust(store)
        val site = Target().closeLater()
        val names = mapOf("ziel.example" to site.port)
        val open = FakeProxy(ProxyType.HTTP, "anna", "geheim", names).closeLater()
        val secure = FakeProxy(ProxyType.HTTPS, "anna", "geheim", names, tls = ProviderTlsTest.serving(store)).closeLater()
        val strict = FakeProxy(ProxyType.HTTPS, "bert", "anders", names, tls = ProviderTlsTest.serving(store)).closeLater()
        val stranger = FakeProxy(ProxyType.HTTPS, "anna", "geheim", names, tls = ProviderTlsTest.selfSigned("localhost")).closeLater()
        val first = FakeProxy(ProxyType.SOCKS5, null, null, emptyMap()).closeLater()
        val before = ProxyChain.securePorts
        AppProxy.configure(ProxyConfig(), emptySet())
        fun door(vararg ports: Int, port: Int = open.port): ProxyChain.Door {
            ProxyChain.securePorts = ports.toList()
            val hop = ProxyHop(ProxyType.HTTP, "localhost", port, "anna", "geheim", "Proxy 2")
            return ProxyChain.secureDoor(listOf(ProxyHop(ProxyType.SOCKS5, "localhost", first.port, name = "Proxy 1"), hop), "ziel.example", 1_500)
        }
        try {
            assertEquals(ProxyChain.Door("Proxy 2", "Proxy 2 kann auch HTTPS (Port ${secure.port})", secure.port), door(stranger.port, strict.port, secure.port))
            assertEquals(secure.port, door(port = secure.port).port)
            assertEquals("Proxy 2 spricht auf Port ${strict.port} HTTPS, nimmt dort aber deine Anmeldung nicht an", door(stranger.port, strict.port).also { assertNull(it.port) }.text)
            door(stranger.port).let { assertTrue(it.text, it.port == null && "sein Zertifikat gilt nicht für „localhost“" in it.text) }
            assertEquals("Ein Fremder bekommt nichts", emptyList<String>(), stranger.targets)
            val closed = java.net.ServerSocket(0).use { it.localPort }
            assertEquals("Proxy 2 bietet kein HTTPS an (gesucht auf Port ${open.port}, $closed)", door(closed).text)
            assertEquals("Ohne HTTPS nie eine Anmeldung oder ein Ziel", emptyList<String>(), open.targets)
        } finally {
            ProxyChain.securePorts = before
        }
        val result = ProxyCheck.Result(null, listOf(ProxyCheck.Way("Proxy 1", "x", 1, ProxyCheck.Seen("2.2.2.2", "Frankreich (FR)"), null)), secure = listOf(ProxyChain.Door("Proxy 1", "Proxy 1 bietet kein HTTPS an"), ProxyChain.Door("Proxy 2", "Proxy 2 kann auch HTTPS (Port 443)", 443)))
        assertTrue(result.summary(), result.summary().endsWith("\nProxy 1 bietet kein HTTPS an\nProxy 2 kann auch HTTPS (Port 443)"))
        assertTrue(result.canSecure && result.securePort(1) == null && result.securePort(2) == 443)
    }

    /** Wie beim Start der App, mit einem Gedächtnis, das man ansehen kann. */
    private fun learning(memory: MutableMap<String, String> = java.util.concurrent.ConcurrentHashMap()): MutableMap<String, String> {
        ProviderTls.start(with(ProviderTls) { client().newBuilder().withProviderTls().build() }, object : ProviderTls.Memory {
            override fun all() = HashMap(memory)
            override fun put(key: String, value: String?) { if (value == null) memory.remove(key) else memory[key] = value }
        })
        return memory
    }

    /**
     * „Nur verschlüsselt“ mit einem Proxy der Art „HTTPS“: Der schützt nur, was wirklich über ihn läuft. Gehen die Videos am Proxy vorbei, darf
     * davon nichts lesbar hinaus – bis 0.75.0 galt der ganze Weg als verschlüsselt.
     */
    @Test
    fun onlyWhatRunsThroughTheEncryptedProxyCountsAsEncrypted() {
        val store = ProviderTlsTest.certificate("localhost")
        trust(store)
        val site = Target().closeLater()
        val proxy = FakeProxy(ProxyType.HTTPS, null, null, mapOf("provider.example" to site.port), tls = ProviderTlsTest.serving(store)).closeLater()
        val config = ProxyConfig(ProxyMode.ALL, ProxyType.HTTPS, "localhost", proxy.port)
        val local = object : okhttp3.Dns { override fun lookup(hostname: String) = listOf(InetAddress.getByAddress(hostname, byteArrayOf(127, 0, 0, 1))) }
        fun video(url: String, direct: Boolean) = runCatching {
            with(ProviderTls) { client().newBuilder().dns(local).withProviderTls().build() }.let { if (direct) it.newBuilder().proxy(Proxy.NO_PROXY).build() else it }
                .newCall(Request.Builder().url(url).build()).execute().use { it.body.string() }
        }
        try {
            ProviderTls.onlyEncrypted = true
            AppProxy.configure(config, emptySet())
            assertEquals("stream", video("http://provider.example/live/a/b/1.ts", direct = false).getOrThrow())
            // Die Videos laufen direkt: weder nach der Einstellung noch, wenn die Einstellung nichts davon weiß.
            for (streams in listOf(false, true)) {
                AppProxy.configure(config.copy(streams = streams), emptySet())
                val error = video("http://provider.example:${site.port}/live/a/b/1.ts", direct = true).exceptionOrNull()
                assertTrue("$error", "Nur verschlüsselt" in error?.message.orEmpty())
            }
            assertEquals("lesbar gesendet", 1, site.requests.size)
        } finally {
            ProviderTls.onlyEncrypted = false
            ProviderTls.forget()
        }
    }

    /** Beantwortet jede Anfrage mit [answer] (erste Zeile der Anfrage → ganze Antwort). */
    private class Answers(private val answer: (String) -> String) : AutoCloseable {
        private val server = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
        val port: Int get() = server.localPort
        val requests: MutableList<String> = Collections.synchronizedList(ArrayList())

        init {
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val c = runCatching { server.accept() }.getOrNull() ?: break
                    // Bleibt offen: Eine zweite Anfrage darf nicht über die alte Verbindung am neuen Weg vorbei.
                    thread(isDaemon = true) {
                        runCatching {
                            val input = java.io.PushbackInputStream(c.getInputStream())
                            val start = input.read()
                            // HTTPS kann er nicht: auflegen. Kommt gar nichts, sah die App nur nach, ob sie ihn erreicht.
                            if (start < 0 || start == 0x16) return@runCatching c.close()
                            input.unread(start)
                            while (true) {
                                val head = readHead(input).ifEmpty { break }
                                requests += head.lineSequence().first()
                                c.getOutputStream().write(answer(head.lineSequence().first()).toByteArray())
                            }
                        }
                    }
                }
            }
        }

        override fun close() = server.close()
    }

    private fun answer(status: String, body: String = "", vararg headers: String) =
        "HTTP/1.1 $status\r\nContent-Type: video/mp2t\r\nContent-Length: ${body.length}\r\n" + headers.joinToString("") { "$it\r\n" } + "\r\n" + body

    /**
     * Fotos 30.12.: Der Anbieter lässt den VPN-Server beim Abruf nicht zu, die Proxys schon, und die übertragen offen. Der Abruf geht über sie, das
     * Video holt der VPN-Server selbst und verschlüsselt es sofort. Lässt ihn auch der Videoserver nicht zu, geht es wie vorher über die Proxys.
     */
    @Test
    fun theVpnServerFetchesTheVideoItself() {
        var direct = answer("200 OK", "direkt")
        var proxied = answer("200 OK", "proxy")
        val fromVpn = Answers { direct }.closeLater()
        val fromProxy = Answers { proxied }.closeLater()
        var video = "video.example"
        var turns = false
        val main = Answers {
            if (turns) video = if (video == "video.example") "video2.example" else "video.example"
            answer("302 Found", "", "Location: http://$video:${fromVpn.port}/live/token/${it.substringAfterLast("/b/").substringBefore(' ')}")
        }.closeLater()
        val names = mapOf("anbieter.example" to main.port, "video.example" to fromProxy.port, "video2.example" to fromProxy.port, "video3.example" to fromProxy.port)
        val p2 = FakeProxy(ProxyType.HTTP, null, null, names).closeLater()
        val p1 = FakeProxy(ProxyType.SOCKS5, null, null, mapOf("proxy2.example" to p2.port)).closeLater()
        val config = ProxyConfig(ProxyMode.ALL, ProxyType.SOCKS5, "127.0.0.1", p1.port, route = ProxyRoute.CHAIN,
            second = ProxyHop(ProxyType.HTTP, "proxy2.example", 8080), evenOpen = true)
        val here = object : okhttp3.Dns { override fun lookup(hostname: String) = listOf(InetAddress.getByAddress(hostname, byteArrayOf(127, 0, 0, 1))) }
        val http = with(ProviderTls) { client().newBuilder().dns(here).withProviderTls().build() }
        val evicted = AppProxy.onNewWay
        val reach = BesideWay.reach
        fun url(number: Int) = "http://anbieter.example/live/a/b/$number.ts"
        fun get(number: Int) = http.newCall(Request.Builder().url(url(number)).build()).execute().use { it.code to it.body.string() }
        fun fresh(next: ProxyConfig = config) {
            AppProxy.configure(ProxyConfig(), emptySet())
            AppProxy.configure(next, emptySet())
            http.connectionPool.evictAll()
            fromVpn.requests.clear()
            fromProxy.requests.clear()
            p2.targets.clear()
        }
        try {
            AppProxy.onNewWay = { http.connectionPool.evictAll() }
            BesideWay.reach = { _, _ -> true }
            AppProxy.gate = object : AppProxy.Gate {
                override val required = true
                override fun isUp() = true
                override fun awaitUp(timeoutMs: Long) = true
                override fun covers(local: InetAddress?) = true
                override fun source(target: InetAddress): InetAddress? = null
                override val problem = "VPN ist aus"
            }
            ProviderTls.pathEncrypted = { true }
            ProviderTls.onlyEncrypted = true

            fresh()
            assertEquals(200 to "direkt", get(1))
            assertTrue("Der Abruf geht über die Proxys: ${p2.targets}", "anbieter.example:80" in p2.targets)
            // Nicht die Ziele zählen: Die Suche nach HTTPS verbindet sich nebenbei auch über die Proxys mit dem Videoserver, sendet aber nichts Lesbares.
            assertEquals("Vom Video bekommen die Proxys nichts zu sehen", emptyList<String>(), fromProxy.requests)
            assertEquals(listOf("GET /live/token/1.ts HTTP/1.1"), fromVpn.requests)
            assertEquals("bis zum VPN-Server verschlüsselt", ProviderTls.arrival(url(1)))
            assertEquals("Abruf über Proxy 1 (SOCKS5) → Proxy 2 (HTTP), Video: VPN-Server → Anbieter", ProxyCheck.routeText("anbieter.example", url(1)))

            // Der Videoserver lässt den VPN-Server auch nicht zu: dieselbe Anfrage gleich über die Proxys, und beim nächsten Mal sofort.
            fresh()
            direct = answer("511 Network Authentication Required")
            assertEquals(200 to "proxy", get(2))
            assertEquals(200 to "proxy", get(3))
            assertEquals("nur einmal versucht", 1, fromVpn.requests.size)
            assertEquals("über Proxy 1 (SOCKS5) → Proxy 2 (HTTP) → Anbieter", ProxyCheck.routeText("anbieter.example", url(3)))
            // Noch einer, der ablehnt: Dann machen es wohl alle so.
            video = "video2.example"
            assertEquals(200 to "proxy", get(4))
            video = "video3.example"
            assertEquals(200 to "proxy", get(5))
            assertEquals(2, fromVpn.requests.size)
            video = "video.example"

            // Zwei Videoserver, beide gingen bis eben. Jetzt lehnen beide ab, und der Anbieter verteilt jede Anfrage auf den anderen: Es läuft trotzdem.
            fresh()
            direct = answer("200 OK", "direkt")
            assertEquals(200 to "direkt", get(11))
            video = "video2.example"
            assertEquals(200 to "direkt", get(12))
            direct = answer("511 Network Authentication Required")
            turns = true
            assertEquals(200 to "proxy", get(13))
            turns = false
            video = "video.example"

            // Den Sender gibt es gerade nicht: Das liegt nicht am VPN-Server, der nächste kommt wieder von ihm.
            fresh()
            direct = answer("404 Not Found")
            proxied = answer("404 Not Found")
            assertEquals(404, get(6).first)
            direct = answer("200 OK", "direkt")
            proxied = answer("200 OK", "proxy")
            assertEquals(200 to "direkt", get(7))

            // Nur ein kurzer Ersatzfilm: Der Player meldet es, danach geht es über die Proxys.
            ProviderTls.endedAtOnce(url(7))
            assertEquals(200 to "proxy", get(8))

            // Der VPN-Server kommt dort gar nicht an: nicht erst lange warten.
            fresh()
            BesideWay.reach = { _, _ -> false }
            assertEquals(200 to "proxy", get(9))
            assertEquals(emptyList<String>(), fromVpn.requests)
            BesideWay.reach = { _, _ -> true }

            // Ohne „Nur verschlüsselt“ bleibt alles auf den Proxys, und mit einem letzten Proxy der Art „HTTPS“ verschlüsselt der selbst.
            fresh()
            ProviderTls.onlyEncrypted = false
            assertEquals(200 to "proxy", get(10))
            ProviderTls.onlyEncrypted = true
            fresh(config.copy(second = config.second.copy(type = ProxyType.HTTPS)))
            assertFalse(BesideWay.possible)
        } finally {
            AppProxy.gate = null
            AppProxy.onNewWay = evicted
            BesideWay.reach = reach
            ProviderTls.pathEncrypted = { false }
            ProviderTls.onlyEncrypted = false
            ProviderTls.forget()
        }
    }

    /** Wer sich nur als der Proxy ausgibt (anderer Name oder fremdes Zertifikat), bekommt die Anmeldung nicht zu sehen. */
    @Test
    fun httpsProxyNeedsItsOwnCertificate() {
        val other = ProviderTlsTest.certificate("anderer.example")
        trust(other)
        val wrongName = FakeProxy(ProxyType.HTTPS, null, null, emptyMap(), tls = ProviderTlsTest.serving(other)).closeLater()
        val stranger = FakeProxy(ProxyType.HTTPS, null, null, emptyMap(), tls = ProviderTlsTest.selfSigned("localhost")).closeLater()
        for (proxy in listOf(wrongName, stranger)) {
            val error = runCatching { ProxyChain.open(listOf(ProxyHop(ProxyType.HTTPS, "localhost", proxy.port, "anna", "geheim")), "provider.example", 80).close() }.exceptionOrNull()
            assertTrue("$error", error is ProxyChain.ChainException && "Proxy 1: keine gesicherte Verbindung" in error.message.orEmpty())
            assertEquals(emptyList<String>(), proxy.targets)
        }
        // Ein Proxy ohne HTTPS: klare Meldung, kein Rückfall auf unverschlüsselt. Es ist auch keine „Kette“.
        val plain = FakeProxy(ProxyType.HTTP, null, null, emptyMap()).closeLater()
        AppProxy.configure(ProxyConfig(ProxyMode.ALL, ProxyType.HTTPS, "localhost", plain.port, "anna", "geheim"), emptySet())
        assertTrue(runCatching { client().newCall(Request.Builder().url("http://provider.example/1.ts").build()).execute().close() }.isFailure)
        assertEquals(emptyList<String>(), plain.targets)
        val message = AppProxy.recentFailure().orEmpty()
        assertTrue(message, message.startsWith("Proxy 1") && "Kette" !in message)
    }

    private fun trust(store: java.security.KeyStore) {
        val before = ProxyChain.tlsFactory
        val managers = javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }.trustManagers
        ProxyChain.tlsFactory = javax.net.ssl.SSLContext.getInstance("TLS").apply { init(null, managers, null) }.socketFactory
        closing += AutoCloseable { ProxyChain.tlsFactory = before }
    }

    /** Lauscht auf der Leitung und reicht alles an [to] weiter. */
    private class Tap(private val to: Int) : AutoCloseable {
        private val server = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
        val port: Int get() = server.localPort
        private val bytes = java.io.ByteArrayOutputStream()

        fun text() = synchronized(bytes) { bytes.toString("ISO-8859-1") }

        init {
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val a = runCatching { server.accept() }.getOrNull() ?: break
                    val b = Socket(Proxy.NO_PROXY).apply { connect(InetSocketAddress(InetAddress.getLoopbackAddress(), to), 2_000) }
                    fun copy(from: InputStream, out: OutputStream) = thread(isDaemon = true) {
                        val buffer = ByteArray(8192)
                        runCatching {
                            while (true) {
                                val n = from.read(buffer)
                                if (n < 0) break
                                synchronized(bytes) { bytes.write(buffer, 0, n) }
                                out.write(buffer, 0, n)
                            }
                        }
                        runCatching { a.close() }
                        runCatching { b.close() }
                    }
                    copy(a.getInputStream(), b.getOutputStream())
                    copy(b.getInputStream(), a.getOutputStream())
                }
            }
        }

        override fun close() = server.close()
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
                            val input = java.io.PushbackInputStream(c.getInputStream())
                            val start = input.read()
                            // HTTPS (die App fragt im Hintergrund danach) kann er nicht: auflegen.
                            if (start < 0 || start == 0x16) return@use
                            input.unread(start)
                            val head = readHead(input)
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
        /** Gesperrte Ziele: „Name“ oder „Name:Port“. */
        val deny: Set<String> = emptySet(),
        tls: javax.net.ssl.SSLContext? = null,
        /** Absage bei SOCKS5: 2 = gesperrt, 5 = der Server lehnt ab. */
        val refusal: Int = 2,
    ) : AutoCloseable {
        private val server = tls?.serverSocketFactory?.createServerSocket(0, 16, InetAddress.getLoopbackAddress()) ?: ServerSocket(0, 16, InetAddress.getLoopbackAddress())
        val port: Int get() = server.localPort
        val targets: MutableList<String> = Collections.synchronizedList(ArrayList())

        init {
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val c = runCatching { server.accept() }.getOrNull() ?: break
                    thread(isDaemon = true) { runCatching { if (type == ProxyType.SOCKS5) socks(c) else http(c) }; }
                }
            }
        }

        private fun connect(host: String, port: Int): Socket? {
            if (host in deny || "$host:$port" in deny) return null
            return runCatching { Socket(Proxy.NO_PROXY).apply { connect(InetSocketAddress(InetAddress.getLoopbackAddress(), names[host] ?: port), 2_000) } }.getOrNull()
        }

        private fun http(c: Socket) {
            val head = readHead(c.getInputStream())
            val lines = head.lines()
            val parts = lines.first().split(' ')
            val out = c.getOutputStream()
            if (parts.getOrNull(0) != "CONNECT") {
                out.write("HTTP/1.1 405 Method Not Allowed\r\nConnection: close\r\n\r\n".toByteArray())
                return c.close()
            }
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
                out.write(byteArrayOf(5, refusal.toByte(), 0, 1, 0, 0, 0, 0, 0, 0))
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
