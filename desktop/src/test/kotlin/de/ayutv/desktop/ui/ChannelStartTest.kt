package de.ayutv.desktop.ui

import de.ayutv.data.net.AppProxy
import de.ayutv.data.net.OnlyEncrypted
import de.ayutv.data.net.ProviderTls
import de.ayutv.data.net.ProxyConfig
import de.ayutv.desktop.data.Channel
import de.ayutv.desktop.data.Network
import de.ayutv.desktop.data.ProxySettings
import de.ayutv.desktop.data.Store
import de.ayutv.desktop.data.Sync
import de.ayutv.desktop.data.withEncryption
import de.ayutv.player.dna.engine.SenderCheck
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.swing.Swing
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.DataInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.security.KeyStore
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.swing.SwingUtilities
import kotlin.concurrent.thread

/**
 * „Manchmal können Sender nicht geöffnet werden“ (Kurzbericht 31.12.) unter Windows, vom Klick auf den Sender bis zum Bild. Alles läuft über Proxy 1 (SOCKS5)
 * wie beim Nutzer. Dahinter der Anbieter, der jeden Sender an einen seiner Video-Server weiterleitet, und einer davon schweigt.
 */
class ChannelStartTest {
    private val store = Store(Files.createTempDirectory("dna-sender").toFile())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Swing)
    private lateinit var app: AppState
    private val closing = CopyOnWriteArrayList<AutoCloseable>()
    private val stream = File("../app/src/test/resources/dna/sender_sd.ts").readBytes()
    private val hd = Channel("1:c:1", 1, "Testkanal HD", "Gruppe", url = "http://anbieter.example/live/a/b/1.ts")
    private val sd = Channel("1:c:2", 1, "Testkanal SD", "Gruppe", url = "http://anbieter.example/live/a/b/2.ts")
    /** Was der Anbieter auf die Adresse eines Senders antwortet. */
    @Volatile private var provider: (String) -> String = { "404 Not Found" }
    /** Hier antwortet er über HTTPS (null = er kann es nicht). */
    @Volatile private var secureProvider: Int? = null
    /** Fragt jemand nach HTTPS, wo es keines gibt, kommt nie eine Antwort (sonst gleich eine Absage). */
    @Volatile private var silentTls = false
    /** Verbindungen, die der Proxy aufbauen sollte: „server:port“. */
    private val asked = CopyOnWriteArrayList<String>()
    private val vpn = ProviderTls.pathEncrypted
    private val carries = ProviderTls.insideVpn

    private fun <T> onUi(block: () -> T): T {
        var value: Result<T>? = null
        SwingUtilities.invokeAndWait { value = runCatching(block) }
        return value!!.getOrThrow()
    }

    private fun waitFor(ms: Long, condition: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            if (onUi(condition)) return true
            Thread.sleep(50)
        }
        return onUi(condition)
    }

    private fun listen(tls: SSLContext? = null, serve: (Socket) -> Unit): Int {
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

    /** Proxy 1. Hinter ihm der Anbieter und sein guter Video-Server; zu [SILENT] kommt nie eine Antwort. */
    private fun proxy(): Int = listen { client ->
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
        // Wie beim Nutzer: Der Anbieter selbst kann HTTPS, von seinen Video-Servern kommt dort nie eine Antwort.
        val secure = secureProvider
        if (host == SILENT || silentTls && port != 80 && !(secure != null && host == PROVIDER)) return@listen
        output.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
        if (secure != null && port == 443) Socket("127.0.0.1", secure).use { far ->
            closing += AutoCloseable { far.close() }
            thread(isDaemon = true) { runCatching { input.copyTo(far.getOutputStream()) }; runCatching { far.close() } }
            runCatching { far.getInputStream().copyTo(output) }
            return@listen client.close()
        }
        // Ein Versuch mit TLS: Beide können kein HTTPS.
        val first = input.read()
        if (first != 'G'.code) return@listen client.close()
        val path = input.bufferedReader().readLine().split(' ')[1]
        if (host.startsWith("video")) {
            output.write("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\n\r\n".toByteArray())
            while (true) { output.write(stream); Thread.sleep(50) }
        }
        output.write("HTTP/1.1 ${provider(path)}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
        client.close()
    }

    /** Der Anbieter über HTTPS: Er leitet weiter wie ohne, und auf die Frage, ob er ein Video selbst schickt, schweigt er. */
    private fun secureProvider(): Int {
        val file = File.createTempFile("tls", ".p12").also { it.delete() }
        val made = ProcessBuilder(File(System.getProperty("java.home"), "bin/keytool").path, "-genkeypair", "-alias", "a", "-keyalg", "EC", "-dname", "CN=$PROVIDER",
            "-ext", "SAN=dns:$PROVIDER", "-storetype", "PKCS12", "-keystore", file.path, "-storepass", "nurfuertests").redirectErrorStream(true).start()
        val text = made.inputStream.bufferedReader().readText()
        check(made.waitFor() == 0) { text }
        val store = KeyStore.getInstance("PKCS12").apply { file.inputStream().use { load(it, "nurfuertests".toCharArray()) } }
        file.delete()
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, "nurfuertests".toCharArray()) }
        val tls = SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, null) }
        return listen(tls) { client ->
            val lines = client.getInputStream().bufferedReader()
            val path = lines.readLine().split(' ')[1]
            while (lines.readLine().isNotEmpty()) Unit
            val answer = if (path.startsWith("/live/a/b/")) provider(path) else if (path == "/") "404 Not Found" else return@listen
            client.getOutputStream().write("HTTP/1.1 $answer\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            client.close()
        }
    }

    private fun to(host: String) = "302 Found\r\nLocation: http://$host/v.ts"

    @Before
    fun open() {
        SenderCheck.forget()
        store.setContent(1, Store.Content(listOf(hd, sd)))
        val port = proxy()
        store.updateUser { it.copy(secureDns = false, proxy = ProxySettings(mode = "ALL", type = "SOCKS5", host = "127.0.0.1", port = port)) }
        onUi {
            app = AppState(store, Sync(store), scope)
            app.applyProxy()
            // Die Leitung der App: Ein anderer Test im selben Lauf hat ihr vielleicht seine eigene gegeben, und die kennt keinen Proxy.
            ProviderTls.start(Network.http, Network.Learned(File(store.dir, "verbindungen.txt")))
            app.player.muted = true
        }
    }

    @After
    fun close() {
        onUi { app.close() }
        scope.cancel()
        ProviderTls.pathEncrypted = vpn
        ProviderTls.insideVpn = carries
        ProviderTls.onlyEncrypted = false
        ProviderTls.forget()
        AppProxy.configure(ProxyConfig(), emptySet())
        SenderCheck.forget()
        closing.forEach { runCatching { it.close() } }
        store.dir.deleteRecursively()
    }

    private fun state() = onUi { "${(app.playing as? Playback.Live)?.channel?.name}: ${app.playerStatus} / ${app.player.error}" }

    /** Bis 0.80.5 begann derselbe Sender immer wieder von vorn, und nach drei Versuchen je Fassung gab der Player auf. */
    @Test
    fun aSilentVideoServerLeadsToTheOtherVersion() {
        provider = { path -> to(if ("/1.ts" in path) SILENT else VIDEO) }
        onUi { app.play(Playback.Live(hd, listOf(hd))) }
        val began = System.currentTimeMillis()
        assertTrue("Der Grund steht nicht im Bild: ${state()}", waitFor(8_000) { "Video-Server deines Anbieters antwortet nicht" in app.playerStatus.orEmpty() })
        assertTrue("Kein Bild: ${state()}", waitFor(20_000) { app.player.hasFrame })
        assertEquals(sd, onUi { (app.playing as Playback.Live).channel })
        assertTrue("${System.currentTimeMillis() - began} ms", System.currentTimeMillis() - began < 20_000)
    }

    /** Es gibt den Sender gerade nirgends: Der Player wartet kurz und fängt von selbst wieder mit dem gewählten an. */
    @Test
    fun aChannelThatComesBackPlaysByItself() {
        onUi { app.play(Playback.Live(hd, listOf(hd))) }
        assertTrue(state(), waitFor(10_000) { app.playerStatus == "Dein Anbieter hat diesen Sender gerade nicht (HTTP 404) – neuer Versuch in 10 s (↑/↓ anderer Sender)" })
        provider = { to(VIDEO) }
        assertTrue("Kein Bild: ${state()}", waitFor(20_000) { app.player.hasFrame })
        assertEquals(hd, onUi { (app.playing as Playback.Live).channel })
        assertTrue(state(), waitFor(3_000) { app.playerStatus == null && app.player.error == null })
    }

    /** Dasselbe in Multiview: Das Feld blieb bisher einfach stehen. */
    @Test
    fun aTileOfTheMultiviewTakesTheOtherVersionToo() {
        provider = { path -> if ("/1.ts" in path) "404 Not Found" else to(VIDEO) }
        onUi { app.play(Playback.Live(sd, listOf(hd, sd))) }
        assertTrue(state(), waitFor(10_000) { app.player.hasFrame })
        onUi { app.openMultiview(); app.setTile(1, hd) }
        assertTrue("Kein Bild im zweiten Feld: ${onUi { app.multiview?.tiles?.get(1)?.player?.error }}", waitFor(15_000) { app.multiview?.tiles?.get(1)?.player?.hasFrame == true })
    }

    /**
     * „Der Fehler ist erst seit der ganzen Verschlüsselung dazugekommen“, „‚An‘ funktioniert nicht“ (31.12.): Acht Sender nacheinander, jeder auf einem
     * anderen Video-Server. Mit „An“ gehen sie genauso auf wie mit „Aus“. Bis 0.80.5 fragte die App bei jedem neuen Server erst den Anbieter, ob er das
     * Video auch selbst verschlüsselt schickt, und wartete auf die Antwort, die nie kam.
     */
    @Test
    fun onlyEncryptedOpensChannelsLikeOff() {
        secureProvider = secureProvider()
        openLikeOff()
    }

    /** Dasselbe bei einem Anbieter, der nirgends HTTPS kann. */
    @Test
    fun onlyEncryptedOpensChannelsLikeOffWithoutAnyHttps() = openLikeOff()

    private fun openLikeOff() {
        silentTls = true
        provider = { path -> to("video${path.substringAfterLast('/').substringBefore('.')}.example") }
        val channels = (1..8).map { Channel("1:c:$it", 1, "Kanal $it", "Gruppe", url = "http://$PROVIDER/live/a/b/$it.ts") }
        store.setContent(1, Store.Content(channels))
        ProviderTls.pathEncrypted = { true }
        ProviderTls.insideVpn = { true }
        fun times(mode: OnlyEncrypted): List<Long> {
            ProviderTls.forget()
            store.updateUser { it.withEncryption(mode) }
            onUi { app.applyProxy() }
            asked.clear()
            return channels.map { channel ->
                val began = System.nanoTime()
                onUi { app.play(Playback.Live(channel, channels)) }
                assertTrue("„${mode.label}“, kein Bild: ${state()}\n$asked", waitFor(20_000) { (app.playing as? Playback.Live)?.channel == channel && app.player.hasFrame })
                (System.nanoTime() - began) / 1_000_000
            }
        }
        val off = times(OnlyEncrypted.OFF)
        val on = times(OnlyEncrypted.ON)
        println("Aus: $off ms, An: $on ms")
        // Nur der allererste Video-Server darf einen Augenblick kosten: Erst dort zeigt sich, dass sie kein HTTPS können.
        assertTrue("Aus: $off ms, An: $on ms\n$asked", on.drop(1).max() < off.max() + 1_500 && on.first() < off.first() + 5_000)
    }

    private companion object {
        const val PROVIDER = "anbieter.example"
        const val SILENT = "203.0.113.9"
        const val VIDEO = "video2.example"
    }
}
