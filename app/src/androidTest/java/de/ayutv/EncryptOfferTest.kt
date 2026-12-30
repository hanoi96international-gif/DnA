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
import de.ayutv.data.net.OnlyEncrypted
import de.ayutv.data.net.ProviderTls
import de.ayutv.data.net.ProxyMode
import de.ayutv.data.net.ProxyType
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
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import kotlin.concurrent.thread

/**
 * „Nur verschlüsselt: Durchgehend“, und der Anbieter kann kein HTTPS (Rückmeldung 30.12.: „Jetzt spielt er nix mehr ab“): Der Player darf nicht
 * endlos laden. Er bietet an, über das VPN zu schauen, und nach OK läuft es. Vorher geht nichts lesbar hinaus. Der Weg führt über einen Proxy,
 * denn der Testserver selbst zählt als Heimnetz und wird nie gesperrt.
 */
@RunWith(AndroidJUnit4::class)
class EncryptOfferTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = ApplicationProvider.getApplicationContext<AyuApp>()
    private val proxy = Forwarder()
    private val vpn = ProviderTls.pathEncrypted
    private var playlist = 0L

    @Before
    fun setUp(): Unit = runBlocking {
        inst.setInTouchMode(false)
        app.container.settings.update {
            it.copy(internetGuide = false, ownGuideOnly = false, countryChoiceDone = true, liveTimeshift = true, proxyMode = ProxyMode.ALL,
                proxyType = ProxyType.HTTP, proxyHost = "127.0.0.1", proxyPort = proxy.port, proxyUser = "", proxyPassword = "").withEncryption(OnlyEncrypted.OFF)
        }
        playlist = app.container.playlists.add(PlaylistEntity(name = "Verschlüsselt", type = PlaylistType.M3U, url = "$PROVIDER/liste.m3u", epgUrl = null))
        app.container.playlists.sync(playlist)
        // Als liefe das VPN.
        ProviderTls.pathEncrypted = { true }
        app.container.settings.update { it.withEncryption(OnlyEncrypted.THROUGHOUT) }
        assertTrue("Einstellung kommt nicht an", waitFor(5_000) { ProviderTls.onlyEncrypted && ProviderTls.throughout })
        proxy.seen.clear()
    }

    @After
    fun tearDown(): Unit = runBlocking {
        app.container.settings.update { it.copy(proxyMode = ProxyMode.OFF, proxyHost = "", proxyPort = 0).withEncryption(OnlyEncrypted.OFF) }
        ProviderTls.pathEncrypted = vpn
        app.container.playlists.delete(playlist)
        proxy.close()
    }

    @Test
    fun aBlockedChannelPlaysAfterOk() {
        val channel = runBlocking { app.container.content.zapList(null, false, merge = false) }.first { it.name == CHANNEL }
        check(ActivityScenario.launch(PlayerActivity.liveIntent(app, channel.key, null)))
    }

    @Test
    fun aBlockedFilmPlaysAfterOk() {
        val request = VodRequest("test:vod:gesperrt", HistoryKind.VOD, "Gesperrter Film", null, null, "$PROVIDER/movie/test/test/1001.mkv")
        check(ActivityScenario.launch(PlayerActivity.vodIntent(app, request)))
    }

    private fun check(launched: ActivityScenario<PlayerActivity>) = launched.use { scenario ->
        fun <T> read(what: (PlayerActivity) -> T): T {
            var value: T? = null
            scenario.onActivity { value = what(it) }
            @Suppress("UNCHECKED_CAST")
            return value as T
        }
        fun state() = "Meldung=${read { it.message }} Angebot=${read { it.encryptOffer }} lädt=${read { it.buffering }} am Proxy=${proxy.seen.toList()}\n" +
            DnaEngineCore.journal().takeLast(25).joinToString("\n")
        val start = SystemClock.elapsedRealtime()
        assertTrue("Der Player sagt nicht, was los ist: ${state()}", waitFor(30_000) { read { it.encryptOffer } != null })
        Log.i(TAG, "Angebot nach ${SystemClock.elapsedRealtime() - start} ms: ${read { it.message }}")
        assertEquals("VPN-Server", read { it.encryptOffer })
        // Eine Weile stehen lassen: Es bleibt dabei, und nichts geht lesbar hinaus.
        Thread.sleep(6_000)
        assertEquals(state(), "VPN-Server", read { it.encryptOffer })
        assertTrue("Lesbar gesendet: ${proxy.seen}", proxy.seen.none { it.startsWith("GET") })
        assertTrue("Es spielt trotz Sperre: ${state()}", read { (it.player as? DnaEnginePlayer)?.renderedFrames ?: 0 } == 0)
        val pressed = SystemClock.elapsedRealtime()
        inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
        assertTrue("Nach OK läuft nichts: ${state()}", waitFor(45_000) { read { (it.player as? DnaEnginePlayer)?.renderedFrames ?: 0 } > 10 })
        Log.i(TAG, "Bild ${SystemClock.elapsedRealtime() - pressed} ms nach OK")
        assertEquals(OnlyEncrypted.ON, runBlocking { app.container.settings.settings.first() }.encryption)
        assertEquals(state(), null, read { it.encryptOffer })
    }

    private fun waitFor(ms: Long, check: () -> Boolean): Boolean {
        val end = SystemClock.elapsedRealtime() + ms
        while (SystemClock.elapsedRealtime() < end) {
            if (check()) return true
            Thread.sleep(100)
        }
        return false
    }

    /** HTTP-Proxy: reicht den Anbieter an den Testserver weiter, liefert dessen Playlist selbst und erreicht sonst nichts – auch keinen HTTPS-Port. */
    private class Forwarder : AutoCloseable {
        private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port get() = server.localPort
        /** Was lesbar beim Proxy ankam („GET …“), und wohin ein Tunnel verlangt war („CONNECT …“). */
        val seen: MutableList<String> = Collections.synchronizedList(ArrayList())

        init {
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val client = runCatching { server.accept() }.getOrNull() ?: break
                    thread(isDaemon = true) { client.use { runCatching { handle(it) } } }
                }
            }
        }

        private fun head(input: InputStream): String {
            val text = StringBuilder()
            while (!text.endsWith("\r\n\r\n")) {
                val b = input.read()
                if (b < 0) break
                text.append(b.toChar())
            }
            return text.toString()
        }

        private fun answer(out: OutputStream, code: String, body: String = "") =
            out.write("HTTP/1.1 $code\r\nContent-Type: audio/x-mpegurl\r\nContent-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body".toByteArray())

        private fun handle(client: Socket) {
            val head = head(client.getInputStream())
            val (method, target) = head.lineSequence().first().split(' ')
            if (method == "CONNECT") {
                seen += "CONNECT $target"
                if (target != HOST) return answer(client.getOutputStream(), "502 Bad Gateway")
                Socket(TEST_SERVER, 8000).use { far ->
                    client.getOutputStream().write("HTTP/1.1 200 OK\r\n\r\n".toByteArray())
                    // Auch im Tunnel ist lesbar, was nicht verschlüsselt ist.
                    val first = ByteArray(2_048)
                    val n = client.getInputStream().read(first)
                    if (n <= 0) return
                    String(first, 0, n, Charsets.ISO_8859_1).lineSequence().first().takeIf { it.startsWith("GET ") || it.startsWith("HEAD ") }?.let { seen += it }
                    far.getOutputStream().write(first, 0, n)
                    val up = thread(isDaemon = true) { runCatching { client.getInputStream().copyTo(far.getOutputStream()) } }
                    runCatching { far.getInputStream().copyTo(client.getOutputStream()) }
                    client.close()
                    up.join(1_000)
                }
                return
            }
            seen += "$method $target"
            if (!target.startsWith(PROVIDER)) return answer(client.getOutputStream(), "502 Bad Gateway")
            val path = target.removePrefix(PROVIDER)
            if (path == "/liste.m3u") return answer(client.getOutputStream(), "200 OK", "#EXTM3U\n#EXTINF:-1 group-title=\"Gesperrt\",$CHANNEL\n$PROVIDER/hd50.ts\n")
            Socket(TEST_SERVER, 8000).use { far ->
                val rest = head.lineSequence().drop(1).filterNot { it.startsWith("Connection:", true) || it.startsWith("Proxy-", true) || it.isBlank() }
                far.getOutputStream().write(("$method $path HTTP/1.1\r\n" + rest.joinToString("") { "$it\r\n" } + "Connection: close\r\n\r\n").toByteArray())
                far.getInputStream().copyTo(client.getOutputStream())
            }
        }

        override fun close() = server.close()
    }

    private companion object {
        const val TAG = "AyuAngebot"
        const val CHANNEL = "Gesperrter Sender"
        const val HOST = "sender.example:8000"
        const val PROVIDER = "http://$HOST"
        const val TEST_SERVER = "10.0.2.2"
    }
}
