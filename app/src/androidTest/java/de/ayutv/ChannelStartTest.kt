package de.ayutv

import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.ayutv.data.Diagnostics
import de.ayutv.data.db.PlaylistEntity
import de.ayutv.data.db.PlaylistType
import de.ayutv.data.net.AppProxy
import de.ayutv.data.net.OnlyEncrypted
import de.ayutv.data.net.ProviderTls
import de.ayutv.data.net.ProxyMode
import de.ayutv.data.net.ProxyRoute
import de.ayutv.data.net.ProxyType
import de.ayutv.data.parse.OpenLog
import de.ayutv.data.record.Recording
import de.ayutv.data.security.SealedMedia
import de.ayutv.data.security.readSealedLines
import de.ayutv.player.PlayerActivity
import de.ayutv.player.dna.engine.DnaEngineCore
import de.ayutv.player.dna.engine.DnaEnginePlayer
import de.ayutv.player.dna.engine.SenderCheck
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.DataInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * „Manchmal können Sender nicht geöffnet werden“ (Kurzbericht 31.12. mit 0.80.5), nachgestellt wie beim Nutzer: Zeitversatz an, alles über Proxy 1 (SOCKS5).
 * Dahinter leitet der Anbieter jeden Sender an einen seiner Video-Server weiter, und einer davon antwortet nicht. Bis 0.80.5 stand im Bild
 * „Stream hängt, verbinde neu“, alle 20 s begann derselbe Sender von vorn, und im Kurzbericht stand „Player-Fehler: 0“.
 */
@RunWith(AndroidJUnit4::class)
class ChannelStartTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = ApplicationProvider.getApplicationContext<AyuApp>()
    private val closing = CopyOnWriteArrayList<AutoCloseable>()
    private val asked: MutableList<String> = Collections.synchronizedList(ArrayList())
    /** Was der Anbieter auf die Adresse eines Senders antwortet. */
    @Volatile private var provider: (String) -> String = { "404 Not Found" }
    /** Ohne Port 80 kommt nie eine Antwort (sonst sofort eine Absage). */
    @Volatile private var silentTls = false
    private val vpn = ProviderTls.pathEncrypted
    private val gate = AppProxy.gate
    private var playlist = 0L

    @Before
    fun setUp(): Unit = runBlocking {
        inst.setInTouchMode(false)
        val port = proxy()
        app.container.settings.update {
            it.copy(internetGuide = false, ownGuideOnly = false, countryChoiceDone = true, liveTimeshift = true, proxyMode = ProxyMode.ALL, proxyRoute = ProxyRoute.FIRST,
                proxyType = ProxyType.SOCKS5, proxyHost = "127.0.0.1", proxyPort = port, proxyUser = "", proxyPassword = "", proxyEvenOpen = true).withEncryption(OnlyEncrypted.OFF)
        }
        assertTrue("Proxy kommt nicht an", waitFor(10_000) { AppProxy.proxies(PROVIDER) })
        SenderCheck.forget()
        playlist = app.container.playlists.add(PlaylistEntity(name = "Sender öffnen", type = PlaylistType.M3U, url = "http://$PROVIDER/liste.m3u", epgUrl = null))
        app.container.playlists.sync(playlist)
        File(app.filesDir, Diagnostics.OPEN_FILE).delete()
        asked.clear()
    }

    @After
    fun tearDown(): Unit = runBlocking {
        app.container.settings.update { it.copy(proxyMode = ProxyMode.OFF, proxyHost = "", proxyPort = 0, liveTimeshift = true).withEncryption(OnlyEncrypted.OFF) }
        ProviderTls.pathEncrypted = vpn
        AppProxy.gate = gate
        app.container.playlists.delete(playlist)
        closing.forEach { runCatching { it.close() } }
    }

    @Test
    fun aSilentVideoServerLeadsToTheOtherVersion() = otherVersion(timeshift = true)

    /** Ohne Zeitversatz liest die Engine selbst beim Anbieter: Dort galt dasselbe. */
    @Test
    fun withoutTimeshiftToo() = otherVersion(timeshift = false)

    private fun otherVersion(timeshift: Boolean) {
        runBlocking { app.container.settings.update { it.copy(liveTimeshift = timeshift) } }
        provider = { path -> to(if (path == "/1.ts") SILENT else VIDEO) }
        watch("Testkanal HD") { read, state, start ->
            assertTrue("Der Grund steht nicht im Bild: ${state()}", waitFor(20_000) { read { it.message }.orEmpty().contains("Video-Server deines Anbieters antwortet nicht") })
            assertTrue("Kein Bild: ${state()}", waitFor(45_000) { read { (it.player as? DnaEnginePlayer)?.renderedFrames ?: 0 } > 10 })
            Log.i(TAG, "Zeitversatz $timeshift: Bild über die andere Fassung nach ${SystemClock.elapsedRealtime() - start} ms")
            assertEquals("Testkanal SD", read { it.current?.name })
            val entry = opened()
            assertTrue("Im Kurzbericht fehlt er: $entry", entry != null && entry.opened && entry.channel == "Testkanal HD" && entry.via == "Testkanal SD")
            assertTrue("$entry", entry!!.reasons.keys.any { "antwortet nicht" in it })
        }
    }

    /**
     * „‚An‘ funktioniert nicht“ (31.12.): Die Video-Server des Anbieters können kein HTTPS, dort kommt nie eine Antwort. Mit „An“ läuft das Bild trotzdem von
     * selbst, über den Proxy im VPN, und auf jedem weiteren Video-Server ohne neue Wartezeit.
     */
    @Test
    fun onlyEncryptedOpensChannelsByItself() {
        silentTls = true
        ProviderTls.pathEncrypted = { true }
        AppProxy.gate = object : AppProxy.Gate {
            override val required = true
            override fun isUp() = true
            override fun awaitUp(timeoutMs: Long) = true
            override fun covers(local: InetAddress?) = true
            override fun source(target: InetAddress): InetAddress? = null
            override val problem = "VPN ist aus"
        }
        runBlocking { app.container.settings.update { it.withEncryption(OnlyEncrypted.ON) } }
        assertTrue("Einstellung kommt nicht an", waitFor(10_000) { ProviderTls.onlyEncrypted && !ProviderTls.throughout && !AppProxy.resting })
        provider = { path -> to("video${path.substring(1, 2)}.example") }
        val on = openings("An")
        runBlocking { app.container.settings.update { it.withEncryption(OnlyEncrypted.OFF) } }
        assertTrue("Einstellung kommt nicht an", waitFor(10_000) { !ProviderTls.onlyEncrypted })
        val off = openings("Aus")
        // Nur beim ersten Mal darf die App nachsehen, ob es dort doch HTTPS gibt.
        assertTrue("„An“ $on ms, „Aus“ $off ms", on.first() < off.max() + 4_000 && on.drop(1).max() < off.max() + 1_500)
    }

    /** Alle drei Sender nacheinander öffnen: wie lange bis zum Bild. Jeder kommt von einem anderen Video-Server. */
    private fun openings(mode: String): List<Long> = listOf("Testkanal HD", "Testkanal SD", "Einzelsender").map { name ->
        var took = 0L
        // Alle drei zeigen denselben Film des Testservers. Für die App ist das nach dem dritten ein Ersatzfilm (bei einem Anbieter zu Recht), und sie
        // verband sich mehrmals neu: „An“ brauchte so 9 s statt 2 und schien schuld zu sein.
        SenderCheck.forget()
        val before = DnaEngineCore.journal().toHashSet()
        watch(name) { read, state, start ->
            assertTrue("Mit „$mode“ kein Bild: ${state()}", waitFor(45_000) { read { (it.player as? DnaEnginePlayer)?.renderedFrames ?: 0 } > 10 })
            took = SystemClock.elapsedRealtime() - start
            Log.i(TAG, "Mit „$mode“: Bild nach $took ms")
            assertEquals(name, read { it.current?.name })
            assertEquals(null, read { it.message })
        }
        DnaEngineCore.journal().filter { it !in before }.forEach { Log.i(TAG, "  $it") }
        took
    }

    /**
     * Dasselbe bei einer Aufnahme, bei der niemand zusieht: Bis 0.80.5 fragte sie bis zum Ende der Sendung nur die eine Adresse, und die Datei blieb leer.
     * Einmal schweigt der Video-Server, einmal gibt es den Sender gerade nicht.
     */
    @Test
    fun aRecordingTakesTheOtherVersionToo() {
        val recordings = app.container.recordings
        val channel = runBlocking { app.container.content.zapList(null, false, merge = false) }.first { it.name == "Testkanal HD" }
        for ((title, answer) in listOf("Aufnahme schweigt" to to(SILENT), "Aufnahme fehlt" to "404 Not Found")) {
            provider = { path -> if (path == "/1.ts") answer else to(VIDEO) }
            fun mine() = recordings.all.value.filter { it.title == title }
            val start = System.currentTimeMillis()
            try {
                runBlocking { recordings.toggleRecording(channel.key, channel.name, title, channel.url, "Test", start, start + 600_000, null) }
                assertTrue("$title: nichts aufgenommen, ${mine()}, am Proxy=${asked.toList()}", waitFor(60_000) { mine().singleOrNull()?.let { SealedMedia.length(recordings.file(it)) > 500_000 } == true })
                Log.i(TAG, "$title: Aufnahme läuft nach ${System.currentTimeMillis() - start} ms über die andere Fassung")
                assertEquals(Recording.State.RUNNING, mine().single().state)
            } finally {
                runBlocking { mine().forEach { recordings.delete(it) } }
            }
        }
    }

    /** Den Sender gibt es gerade in keiner Fassung: Der Player sagt es und fängt von selbst wieder an, bis er kommt. */
    @Test
    fun aChannelThatComesBackPlaysByItself() {
        watch("Einzelsender") { read, state, start ->
            assertTrue("Der Grund steht nicht im Bild: ${state()}", waitFor(20_000) { read { it.message }.orEmpty().startsWith("Dein Anbieter hat diesen Sender gerade nicht (HTTP 404) – neuer Versuch in ") })
            provider = { to(VIDEO) }
            assertTrue("Kein Bild: ${state()}", waitFor(60_000) { read { (it.player as? DnaEnginePlayer)?.renderedFrames ?: 0 } > 10 })
            Log.i(TAG, "Wieder da: Bild nach ${SystemClock.elapsedRealtime() - start} ms")
            assertTrue(state(), waitFor(3_000) { read { it.message } == null })
        }
    }

    /** Wer vorher aufgibt, dessen Versuch steht mit dem Grund im Kurzbericht. */
    @Test
    fun aChannelThatNeverOpensIsInTheReport() {
        watch("Einzelsender") { read, state, _ ->
            assertTrue(state(), waitFor(20_000) { "HTTP 404" in read { it.message }.orEmpty() })
            Thread.sleep(3_000)
        }
        assertTrue("fehlt", waitFor(10_000) { opened() != null })
        val report = runBlocking { Diagnostics.build(app, app.container, short = true) }
        assertTrue(report, "Geöffnet: 0 von 1" in report && "Einzelsender" in report && "hat diesen Sender gerade nicht (HTTP 404)" in report)
    }

    private fun opened(): OpenLog.Entry? = File(app.filesDir, Diagnostics.OPEN_FILE).takeIf { it.isFile }?.let { runCatching { it.readSealedLines() }.getOrNull() }?.mapNotNull(OpenLog::decode)?.lastOrNull()

    private interface Reader { operator fun <T> invoke(what: (PlayerActivity) -> T): T }

    private fun watch(name: String, check: (Reader, () -> String, Long) -> Unit) {
        val channel = runBlocking { app.container.content.zapList(null, false, merge = false) }.first { it.name == name }
        val start = SystemClock.elapsedRealtime()
        ActivityScenario.launch<PlayerActivity>(PlayerActivity.liveIntent(app, channel.key, null)).use { scenario ->
            val read = object : Reader {
                override fun <T> invoke(what: (PlayerActivity) -> T): T {
                    var value: T? = null
                    scenario.onActivity { value = what(it) }
                    @Suppress("UNCHECKED_CAST")
                    return value as T
                }
            }
            check(read, { "Sender=${read { it.current?.name }} Meldung=${read { it.message }} am Proxy=${asked.toList()}\n" + DnaEngineCore.journal().takeLast(25).joinToString("\n") }, start)
        }
    }

    private fun waitFor(ms: Long, check: () -> Boolean): Boolean {
        val end = SystemClock.elapsedRealtime() + ms
        while (SystemClock.elapsedRealtime() < end) {
            if (check()) return true
            Thread.sleep(100)
        }
        return false
    }

    private fun to(host: String) = "302 Found\r\nLocation: http://$host/hd50.ts"

    /** Proxy 1. Hinter ihm der Anbieter und sein guter Video-Server (der Testserver); zu [SILENT] kommt nie eine Antwort. */
    private fun proxy(): Int {
        val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        closing += AutoCloseable { server.close() }
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                closing += AutoCloseable { client.close() }
                thread(isDaemon = true) { runCatching { serve(client) } }
            }
        }
        return server.localPort
    }

    private fun serve(client: Socket) {
        val input = DataInputStream(client.getInputStream())
        val output = client.getOutputStream()
        input.readUnsignedByte()
        input.readFully(ByteArray(input.readUnsignedByte()))
        output.write(byteArrayOf(5, 0))
        input.readFully(ByteArray(3))
        val host = if (input.readUnsignedByte() == 3) String(ByteArray(input.readUnsignedByte()).also(input::readFully))
        else ByteArray(4).also(input::readFully).joinToString(".") { (it.toInt() and 0xFF).toString() }
        val port = input.readUnsignedShort()
        asked += "$host:$port"
        Log.i(TAG, "  Am Proxy: $host:$port")
        if (host == SILENT || silentTls && port != 80) return
        client.use {
            // Kein HTTPS, und sonst gibt es hier niemanden.
            if (port != 80 || host != PROVIDER && !host.startsWith("video")) return output.write(byteArrayOf(5, 5, 0, 1, 0, 0, 0, 0, 0, 0))
            output.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
            if (host != PROVIDER) return Socket(TEST_SERVER, 8000).use { far ->
                thread(isDaemon = true) { runCatching { input.copyTo(far.getOutputStream()) }; runCatching { far.close() } }
                far.getInputStream().copyTo(output)
            }
            val head = StringBuilder()
            while (!head.endsWith("\r\n\r\n")) head.append(input.readUnsignedByte().toChar())
            val path = head.lineSequence().first().split(' ')[1]
            if (path == "/liste.m3u") {
                val list = "#EXTM3U\n" + listOf("Testkanal HD" to 1, "Testkanal SD" to 2, "Einzelsender" to 3)
                    .joinToString("") { (name, id) -> "#EXTINF:-1 group-title=\"Öffnen\",$name\nhttp://$PROVIDER/$id.ts\n" }
                output.write("HTTP/1.1 200 OK\r\nContent-Type: audio/x-mpegurl\r\nContent-Length: ${list.toByteArray().size}\r\nConnection: close\r\n\r\n$list".toByteArray())
            } else output.write("HTTP/1.1 ${provider(path)}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
        }
    }

    private companion object {
        const val TAG = "AyuOeffnen"
        const val PROVIDER = "sender.example"
        const val VIDEO = "video2.example"
        const val SILENT = "203.0.113.9"
        const val TEST_SERVER = "10.0.2.2"
    }
}
