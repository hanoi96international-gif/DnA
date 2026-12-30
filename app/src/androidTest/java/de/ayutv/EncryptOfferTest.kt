package de.ayutv

import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.ayutv.data.db.HistoryKind
import de.ayutv.data.db.PlaylistEntity
import de.ayutv.data.db.PlaylistType
import de.ayutv.data.net.AppProxy
import de.ayutv.data.net.OnlyEncrypted
import de.ayutv.data.net.OpenStretch
import de.ayutv.data.net.ProviderTls
import de.ayutv.data.net.ProxyMode
import de.ayutv.data.net.ProxyRoute
import de.ayutv.data.net.ProxyType
import de.ayutv.data.net.SecureDns
import de.ayutv.player.PlayerActivity
import de.ayutv.player.VodRequest
import de.ayutv.player.dna.engine.DnaEngineCore
import de.ayutv.player.dna.engine.DnaEnginePlayer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * „Nur verschlüsselt: Durchgehend“, und der Anbieter kann kein HTTPS (Rückmeldung 30.12.: „Jetzt spielt er nix mehr ab“): Der Player darf nicht
 * endlos laden. Er bietet an, über das VPN zu schauen, und nach OK läuft es. Vorher geht nichts lesbar hinaus, und die beiden offenen Proxys (wie
 * im Kurzbericht: SOCKS5, dahinter HTTP) bekommen die ganze Zeit nichts zu sehen. Der Testserver selbst zählt als Heimnetz und würde nie gesperrt;
 * deshalb hat der Anbieter hier einen Namen, den nur der verschlüsselte Namensdienst des Tests kennt.
 */
@RunWith(AndroidJUnit4::class)
class EncryptOfferTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = ApplicationProvider.getApplicationContext<AyuApp>()
    private val provider = Provider()
    private val proxies = Proxies()
    private val vpn = ProviderTls.pathEncrypted
    private val gate = AppProxy.gate
    private val resolvers = SecureDns.resolvers
    private var playlist = 0L

    @Before
    fun setUp(): Unit = runBlocking {
        inst.setInTouchMode(false)
        app.container.settings.update {
            it.copy(internetGuide = false, ownGuideOnly = false, countryChoiceDone = true, liveTimeshift = true).withEncryption(OnlyEncrypted.OFF)
        }
        SecureDns.resolvers = listOf("http://127.0.0.1:${provider.port}/dns-query")
        playlist = app.container.playlists.add(PlaylistEntity(name = "Verschlüsselt", type = PlaylistType.M3U, url = "${provider.url}/liste.m3u", epgUrl = null))
        app.container.playlists.sync(playlist)
        // Als liefe das VPN, ohne das nichts hinausgeht.
        ProviderTls.pathEncrypted = { true }
        AppProxy.gate = object : AppProxy.Gate {
            override val required = true
            override fun isUp() = true
            override fun awaitUp(timeoutMs: Long) = true
            override fun covers(local: InetAddress?) = true
            override fun source(target: InetAddress): InetAddress? = null
            override val problem = "VPN ist aus"
        }
        app.container.settings.update {
            it.copy(proxyMode = ProxyMode.ALL, proxyRoute = ProxyRoute.CHAIN, proxyType = ProxyType.SOCKS5, proxyHost = "127.0.0.1", proxyPort = proxies.port,
                proxyUser = "wer", proxyPassword = "geheim", proxy2Type = ProxyType.HTTP, proxy2Host = "127.0.0.1", proxy2Port = proxies.port)
        }
        app.container.settings.update { it.withEncryption(OnlyEncrypted.THROUGHOUT) }
        assertTrue("Einstellung kommt nicht an", waitFor(10_000) { ProviderTls.onlyEncrypted && ProviderTls.throughout && AppProxy.resting })
        provider.seen.clear()
        proxies.asked.set(0)
    }

    @After
    fun tearDown(): Unit = runBlocking {
        app.container.settings.update {
            it.copy(proxyMode = ProxyMode.OFF, proxyRoute = ProxyRoute.FIRST, proxyHost = "", proxyPort = 0, proxyUser = "", proxyPassword = "", proxy2Host = "",
                proxy2Port = 0, proxyEvenOpen = false).withEncryption(OnlyEncrypted.OFF)
        }
        ProviderTls.pathEncrypted = vpn
        AppProxy.gate = gate
        SecureDns.resolvers = resolvers
        app.container.playlists.delete(playlist)
        provider.close()
        proxies.close()
    }

    @Test
    fun aBlockedChannelPlaysAfterOk() {
        val channel = runBlocking { app.container.content.zapList(null, false, merge = false) }.first { it.name == CHANNEL }
        check(ActivityScenario.launch(PlayerActivity.liveIntent(app, channel.key, null)))
    }

    @Test
    fun aBlockedFilmPlaysAfterOk() {
        val request = VodRequest("test:vod:gesperrt", HistoryKind.VOD, "Gesperrter Film", null, null, "${provider.url}/movie/test/test/1001.mkv")
        check(ActivityScenario.launch(PlayerActivity.vodIntent(app, request)))
    }

    /**
     * Foto 30.12. mit 0.80.4: Die Proxys ruhen, und der Anbieter lässt die Adresse des VPN-Servers nicht zu (HTTP 511). Der Player sagt es, hört auf, es zu
     * versuchen, und bietet die Proxys an. Nach OK läuft es über beide.
     */
    @Test
    fun aChannelRefusedByTheProviderPlaysThroughTheProxies() {
        val channel = runBlocking { app.container.content.zapList(null, false, merge = false) }.first { it.name == CHANNEL }
        refused { ActivityScenario.launch(PlayerActivity.liveIntent(app, channel.key, null)) }
    }

    @Test
    fun aFilmRefusedByTheProviderPlaysThroughTheProxies() {
        val request = VodRequest("test:vod:abgelehnt", HistoryKind.VOD, "Abgelehnter Film", null, null, "${provider.url}/movie/test/test/1001.mkv")
        refused { ActivityScenario.launch(PlayerActivity.vodIntent(app, request)) }
    }

    /** Der Anbieter leitet weiter, und sein Videoserver lässt den VPN-Server zu: Der holt das Video selbst, die Proxys bekommen nur den Abruf. */
    @Test
    fun theVpnServerFetchesTheVideoItself() {
        provider.redirects = true
        val channel = runBlocking { app.container.content.zapList(null, false, merge = false) }.first { it.name == CHANNEL }
        refused("Abruf über Proxy 1") { ActivityScenario.launch(PlayerActivity.liveIntent(app, channel.key, null)) }
        assertTrue("Das Video kam nicht direkt: ${provider.seen.toList()}", provider.videosDirect.get() > 0)
        assertEquals("Das Video ging über die Proxys", 0, provider.videosProxied.get())
    }

    /** Der Videoserver lässt ihn auch nicht zu: Es läuft trotzdem, ohne dass der Zuschauer etwas tun muss. */
    @Test
    fun aVideoServerThatRefusesTooStillPlaysThroughTheProxies() {
        provider.redirects = true
        provider.videoRefusesDirect = true
        val channel = runBlocking { app.container.content.zapList(null, false, merge = false) }.first { it.name == CHANNEL }
        refused { ActivityScenario.launch(PlayerActivity.liveIntent(app, channel.key, null)) }
        assertTrue("Das Video kam nicht über die Proxys: ${provider.seen.toList()}", provider.videosProxied.get() > 0)
    }

    private fun refused(route: String = "über Proxy 1", launch: () -> ActivityScenario<PlayerActivity>) {
        runBlocking { app.container.settings.update { it.withEncryption(OnlyEncrypted.ON) } }
        assertTrue("Einstellung kommt nicht an", waitFor(10_000) { !ProviderTls.throughout && AppProxy.resting })
        provider.refusesDirect = true
        proxies.provider = provider
        launch().use { scenario ->
            fun <T> read(what: (PlayerActivity) -> T): T {
                var value: T? = null
                scenario.onActivity { value = what(it) }
                @Suppress("UNCHECKED_CAST")
                return value as T
            }
            fun state() = "Meldung=${read { it.message }} Angebot=${read { it.proxyOffer }} lädt=${read { it.buffering }} beim Anbieter=${provider.seen.toList()} Proxys=${proxies.asked}\n" +
                DnaEngineCore.journal().takeLast(25).joinToString("\n")
            val start = SystemClock.elapsedRealtime()
            assertTrue("Der Player sagt nicht, was los ist: ${state()}", waitFor(30_000) { read { it.proxyOffer } != null })
            Log.i(TAG, "Abgelehnt, Angebot nach ${SystemClock.elapsedRealtime() - start} ms: ${read { it.message }}")
            assertEquals(state(), 511, read { it.proxyOffer })
            // Vorher ging es im Zweisekundentakt weiter.
            val before = provider.seen.size
            Thread.sleep(6_000)
            assertEquals(state(), 511, read { it.proxyOffer })
            assertTrue("Versucht es weiter: ${state()}", provider.seen.size - before <= 1)
            assertEquals("Ohne Zustimmung über die Proxys", 0, proxies.asked.get())
            val pressed = SystemClock.elapsedRealtime()
            inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
            assertTrue("Nach OK läuft nichts: ${state()}", waitFor(45_000) { read { (it.player as? DnaEnginePlayer)?.renderedFrames ?: 0 } > 10 })
            Log.i(TAG, "Über die Proxys: Bild ${SystemClock.elapsedRealtime() - pressed} ms nach OK, ${read { it.routeText() }}")
            val now = runBlocking { app.container.settings.settings.first() }
            assertTrue(now.proxyEvenOpen && now.encryption == OnlyEncrypted.ON)
            assertEquals(state(), null, read { it.proxyOffer })
            assertTrue(read { it.routeText() }, read { it.routeText() }.startsWith(route))
            assertTrue(read { it.routeText() }, "bis zum VPN-Server verschlüsselt" in read { it.routeText() })
        }
    }

    /**
     * Das Stück, das dann noch lesbar ist, steht in den Einstellungen, mit dem Ort des Videoservers. Wechselt der Nutzer in seiner VPN-App den Standort und
     * kommt zurück, misst die Zeile von selbst neu und nennt den kürzesten.
     */
    @Test
    fun theSettingsCompareTheLocationsOfTheVpn() {
        val connect = OpenStretch.connect
        val directory = OpenStretch.directory
        var exit = "Frankfurt"
        // Die Entfernung selbst lässt sich im Emulator nicht nachstellen.
        OpenStretch.connect = { host, _, _ -> if (host != HOST) 20.0 else if (exit == "Frankfurt") 29.0 else 21.0 }
        OpenStretch.directory = listOf("http://127.0.0.1:${provider.port}/wo/")
        provider.place = { ip -> if (ip.isEmpty()) exit to (if (exit == "Frankfurt") "DE" else "NL") else "Amsterdam" to "NL" }
        // Der Messwert steht hinter der Erklärung.
        fun row() = inst.focusedText(most = 2_000)
        fun until(key: Int, wanted: String, most: Int) {
            repeat(most) {
                if (wanted in inst.focusedText()) return
                inst.sendKeyDownUpSync(key)
                Thread.sleep(400)
            }
            assertTrue("„$wanted“ nicht erreicht, gewählt ist „${inst.focusedText()}“", waitFor(5_000) { wanted in inst.focusedText() })
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                assertTrue("Seitenleiste ohne Auswahl", waitFor(60_000) { inst.focusedText() == "Start" })
                Thread.sleep(2_000)
                until(KeyEvent.KEYCODE_DPAD_DOWN, "Einstellungen", 14)
                inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
                assertTrue("OK auf Einstellungen", waitFor(20_000) { "Playlists" in inst.focusedText() })
                until(KeyEvent.KEYCODE_DPAD_DOWN, "Netz & Daten", 8)
                Thread.sleep(600)
                inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
                until(KeyEvent.KEYCODE_DPAD_DOWN, "VPN-Tunnel & Verschlüsselung", 10)
                inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
                until(KeyEvent.KEYCODE_DPAD_DOWN, "Verbindung zu Verschlüsselt", 8)
                // Die Zeile darunter erscheint, sobald feststeht, dass der Anbieter kein HTTPS kann.
                assertTrue("Zeile fehlt, gewählt ist „${inst.focusedText()}“", waitFor(60_000) {
                    "Offenes Stück" in inst.focusedText() || run { inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN); Thread.sleep(500); "Offenes Stück" in inst.focusedText() } ||
                        run { inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_UP); Thread.sleep(500); false }
                })
                assertTrue(row(), waitFor(30_000) { "9 ms · nicht weit" in row() })
                Log.i(TAG, "Zeile: ${row()}")
                assertTrue(row(), "in Amsterdam, Niederlande" in row() && "VPN-Standort in oder nahe Amsterdam" in row())
                scenario.moveToState(androidx.lifecycle.Lifecycle.State.STARTED)
                exit = "Amsterdam"
                Thread.sleep(11_000)
                scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
                assertTrue(row(), waitFor(30_000) { "1 ms · ganz nah" in row() })
                Log.i(TAG, "Nach dem Wechsel: ${row()}")
                assertTrue(row(), "Gemessen: Amsterdam 1 ms · Frankfurt am Main 9 ms." in row())
            }
            assertTrue("Lesbar gesendet: ${provider.seen}", provider.seen.isEmpty())
            assertEquals("Die offenen Proxys bekamen etwas zu sehen", 0, proxies.asked.get())
        } finally {
            OpenStretch.connect = connect
            OpenStretch.directory = directory
            OpenStretch.forget()
        }
    }

    private fun check(launched: ActivityScenario<PlayerActivity>) = launched.use { scenario ->
        fun <T> read(what: (PlayerActivity) -> T): T {
            var value: T? = null
            scenario.onActivity { value = what(it) }
            @Suppress("UNCHECKED_CAST")
            return value as T
        }
        fun state() = "Meldung=${read { it.message }} Angebot=${read { it.encryptOffer }} lädt=${read { it.buffering }} beim Anbieter=${provider.seen.toList()} Proxys=${proxies.asked}\n" +
            DnaEngineCore.journal().takeLast(25).joinToString("\n")
        val start = SystemClock.elapsedRealtime()
        assertTrue("Der Player sagt nicht, was los ist: ${state()}", waitFor(30_000) { read { it.encryptOffer } != null })
        Log.i(TAG, "Angebot nach ${SystemClock.elapsedRealtime() - start} ms: ${read { it.message }}")
        assertEquals("VPN-Server", read { it.encryptOffer })
        // Eine Weile stehen lassen: Es bleibt dabei, und nichts geht lesbar hinaus.
        Thread.sleep(6_000)
        assertEquals(state(), "VPN-Server", read { it.encryptOffer })
        assertTrue("Lesbar gesendet: ${provider.seen}", provider.seen.isEmpty())
        assertTrue("Es spielt trotz Sperre: ${state()}", read { (it.player as? DnaEnginePlayer)?.renderedFrames ?: 0 } == 0)
        val pressed = SystemClock.elapsedRealtime()
        inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
        assertTrue("Nach OK läuft nichts: ${state()}", waitFor(45_000) { read { (it.player as? DnaEnginePlayer)?.renderedFrames ?: 0 } > 10 })
        Log.i(TAG, "Bild ${SystemClock.elapsedRealtime() - pressed} ms nach OK")
        assertEquals(OnlyEncrypted.ON, runBlocking { app.container.settings.settings.first() }.encryption)
        assertEquals(state(), null, read { it.encryptOffer })
        assertTrue(read { it.routeText() }, read { it.routeText() }.startsWith("VPN-Server → Anbieter"))
        assertEquals("Die offenen Proxys bekamen etwas zu sehen", 0, proxies.asked.get())
    }

    private fun waitFor(ms: Long, check: () -> Boolean): Boolean {
        val end = SystemClock.elapsedRealtime() + ms
        while (SystemClock.elapsedRealtime() < end) {
            if (check()) return true
            Thread.sleep(100)
        }
        return false
    }

    /** Zwei Proxys, die nur offen übertragen (SOCKS5 und HTTP an derselben Adresse). Ohne [provider] legen sie gleich auf: Dann zählt nur, ob jemand kommt. */
    private class Proxies : AutoCloseable {
        private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port get() = server.localPort
        val asked = AtomicInteger()
        /** Dorthin führen sie, wohin auch immer jemand will. */
        @Volatile var provider: Provider? = null

        init {
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val client = runCatching { server.accept() }.getOrNull() ?: break
                    asked.incrementAndGet()
                    val target = provider
                    if (target == null) runCatching { client.close() } else thread(isDaemon = true) { client.use { runCatching { forward(it, target) } } }
                }
            }
        }

        private fun forward(client: Socket, target: Provider) {
            val input = java.io.DataInputStream(client.getInputStream())
            val output = client.getOutputStream()
            val first = input.readUnsignedByte()
            val far = if (first == 5) {
                val login = ByteArray(input.readUnsignedByte()).also(input::readFully).contains(2.toByte())
                output.write(byteArrayOf(5, if (login) 2 else 0))
                if (login) {
                    input.readUnsignedByte()
                    repeat(2) { input.readFully(ByteArray(input.readUnsignedByte())) }
                    output.write(byteArrayOf(1, 0))
                }
                input.readFully(ByteArray(3))
                input.readFully(ByteArray(when (input.readUnsignedByte()) { 1 -> 4; 4 -> 16; else -> input.readUnsignedByte() }))
                val port = input.readUnsignedShort()
                val next = Socket("127.0.0.1", port)
                if (port == target.port) target.throughProxies += next.localPort
                output.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
                next
            } else {
                val head = StringBuilder().append(first.toChar())
                while (!head.endsWith("\r\n\r\n")) head.append(input.readUnsignedByte().toChar())
                check(head.startsWith("CONNECT ")) { head }
                val next = Socket("127.0.0.1", target.port)
                target.throughProxies += next.localPort
                output.write("HTTP/1.1 200 OK\r\n\r\n".toByteArray())
                next
            }
            far.use {
                thread(isDaemon = true) { runCatching { input.copyTo(far.getOutputStream()) }; runCatching { far.close() } }
                far.getInputStream().copyTo(output)
            }
        }

        override fun close() = server.close()
    }

    /** Der Anbieter: kann kein HTTPS, reicht alles vom Testserver weiter und liefert seine Playlist selbst. Nebenbei der Namensdienst, der ihn kennt. */
    private class Provider : AutoCloseable {
        private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port get() = server.localPort
        val url get() = "http://$HOST:$port"
        /** Als Verzeichnis: Wo liegt diese Adresse (leer = der eigene Ausgang)? Ort und Land. */
        @Volatile var place: (String) -> Pair<String, String> = { "" to "DE" }
        /** Nur wer über die Proxys kommt, bekommt Videos. */
        @Volatile var refusesDirect = false
        val throughProxies: MutableSet<Int> = java.util.concurrent.ConcurrentHashMap.newKeySet()
        /** Schickt für Videos zu einem eigenen Videoserver weiter ([VIDEO_HOST], derselbe Rechner). Lässt der auch nur die Proxys zu? */
        @Volatile var redirects = false
        @Volatile var videoRefusesDirect = false
        val videosDirect = AtomicInteger()
        val videosProxied = AtomicInteger()
        /** Was lesbar bei ihm ankam. */
        val seen: MutableList<String> = Collections.synchronizedList(ArrayList())

        init {
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val client = runCatching { server.accept() }.getOrNull() ?: break
                    thread(isDaemon = true) { client.use { runCatching { handle(it) } } }
                }
            }
        }

        /** null: Das ist kein HTTP (ein Versuch mit TLS), oder es kam nichts. */
        private fun head(input: InputStream): String? {
            val text = StringBuilder()
            while (!text.endsWith("\r\n\r\n")) {
                val b = input.read()
                if (b < 0 || text.isEmpty() && b !in 'A'.code..'Z'.code) return null
                text.append(b.toChar())
            }
            return text.toString()
        }

        private fun answer(client: Socket, code: String, body: String = "", type: String = "text/plain") =
            client.getOutputStream().write("HTTP/1.1 $code\r\nContent-Type: $type\r\nContent-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body".toByteArray())

        private fun handle(client: Socket) {
            val head = head(client.getInputStream()) ?: return
            val (method, path) = head.lineSequence().first().split(' ')
            if (path.startsWith("/dns-query")) {
                val known = "name=$HOST&" in path || "name=$VIDEO_HOST&" in path
                return answer(client, "200 OK", if (known) """{"Status":0,"Answer":[{"type":1,"TTL":300,"data":"127.0.0.1"}]}""" else """{"Status":3}""", "application/dns-json")
            }
            if (path.startsWith("/wo/")) {
                val (city, country) = place(path.removePrefix("/wo/"))
                return answer(client, "200 OK", """{"success":true,"country_code":"$country","city":"$city","connection":{"org":"Rechenzentrum"}}""", "application/json")
            }
            seen += "$method $path"
            if (path == "/liste.m3u") return answer(client, "200 OK", "#EXTM3U\n#EXTINF:-1 group-title=\"Gesperrt\",$CHANNEL\n$url/hd50.ts\n", "audio/x-mpegurl")
            val direct = client.port !in throughProxies
            if (head.contains("\r\nHost: $VIDEO_HOST", ignoreCase = true)) {
                if (videoRefusesDirect && direct) return answer(client, "511 Network Authentication Required")
                (if (direct) videosDirect else videosProxied).incrementAndGet()
            } else {
                if (refusesDirect && direct) return answer(client, "511 Network Authentication Required")
                if (redirects) return client.getOutputStream().write(
                    "HTTP/1.1 302 Found\r\nLocation: http://$VIDEO_HOST:$port$path\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(),
                )
            }
            Socket(TEST_SERVER, 8000).use { far ->
                val rest = head.lineSequence().drop(1).filterNot { it.startsWith("Connection:", true) || it.isBlank() }
                far.getOutputStream().write(("$method $path HTTP/1.1\r\n" + rest.joinToString("") { "$it\r\n" } + "Connection: close\r\n\r\n").toByteArray())
                far.getInputStream().copyTo(client.getOutputStream())
            }
        }

        override fun close() = server.close()
    }

    private companion object {
        const val TAG = "AyuAngebot"
        const val CHANNEL = "Gesperrter Sender"
        const val HOST = "sender.example"
        const val VIDEO_HOST = "video.example"
        const val TEST_SERVER = "10.0.2.2"
    }
}
