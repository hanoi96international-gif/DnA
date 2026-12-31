package de.ayutv.player.dna.engine

import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.DataInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * „Manchmal können Sender nicht geöffnet werden“ (Kurzbericht 31.12., 15:55: „Proxy 1: Server … antwortet nicht“, danach lief minutenlang nichts): Der
 * Anbieter schickt zu einem Video-Server, der nicht antwortet. Echte Verbindungen über einen Proxy (SOCKS5), alle Zeiten auf ein Zehntel verkürzt.
 */
class LiveStartTest {
    @Before fun fresh() = SenderCheck.forget()
    @After fun clean() { SenderCheck.forget(); closing.forEach { runCatching { it.close() } } }

    private val closing = CopyOnWriteArrayList<AutoCloseable>()
    private val stream = javaClass.getResourceAsStream("/dna/sender_sd.ts")!!.readBytes()

    /** Ein Server; [serve] bekommt den Pfad und beantwortet die Anfrage. */
    private fun server(serve: (String, Socket) -> Unit): Int {
        val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        closing += AutoCloseable { server.close() }
        thread(isDaemon = true) {
            while (true) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                closing += AutoCloseable { socket.close() }
                thread(isDaemon = true) {
                    runCatching {
                        val line = socket.getInputStream().bufferedReader().readLine()
                        serve(line.split(' ')[1], socket)
                    }
                }
            }
        }
        return server.localPort
    }

    private fun Socket.answer(head: String) = getOutputStream().write("HTTP/1.1 $head\r\n\r\n".toByteArray())
    private fun Socket.account(busy: Boolean) {
        val body = """{"user_info":{"auth":1,"status":"Active","active_cons":"${if (busy) 1 else 0}","max_connections":"1"}}"""
        answer("200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.length}")
        getOutputStream().write(body.toByteArray())
    }
    private fun Socket.sender() { answer("200 OK\r\nContent-Type: video/mp2t"); while (true) { getOutputStream().write(stream); Thread.sleep(50) } }

    /** Wohin der Proxy eine Verbindung aufbauen sollte. */
    private val asked = CopyOnWriteArrayList<String>()

    /** Proxy (SOCKS5): kennt die Server aus [doors]; zu allen anderen Zielen kommt nie eine Antwort. */
    private fun proxied(doors: Map<String, Int>): OkHttpClient {
        val proxy = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        closing += AutoCloseable { proxy.close() }
        thread(isDaemon = true) {
            while (true) {
                val client = runCatching { proxy.accept() }.getOrNull() ?: break
                closing += AutoCloseable { client.close() }
                thread(isDaemon = true) {
                    runCatching {
                        val input = DataInputStream(client.getInputStream())
                        input.readUnsignedByte()
                        input.readFully(ByteArray(input.readUnsignedByte()))
                        client.getOutputStream().write(byteArrayOf(5, 0))
                        input.readFully(ByteArray(3))
                        val host = if (input.readUnsignedByte() == 3) String(ByteArray(input.readUnsignedByte()).also(input::readFully))
                        else ByteArray(4).also(input::readFully).joinToString(".") { (it.toInt() and 0xFF).toString() }
                        input.readUnsignedShort()
                        asked += host
                        val door = doors[host] ?: return@runCatching Thread.sleep(60_000)
                        val target = Socket("127.0.0.1", door)
                        closing += AutoCloseable { target.close() }
                        client.getOutputStream().write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
                        thread(isDaemon = true) { runCatching { input.copyTo(target.getOutputStream(), 1024) } }
                        runCatching { target.getInputStream().copyTo(client.getOutputStream(), 1024) }
                        client.close()
                    }
                }
            }
        }
        return OkHttpClient.Builder().proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", proxy.localPort))).build()
    }

    private val address = "http://anbieter.example/live/a/b/1.ts"

    private inner class Recorded(val stopped: List<String>, val trouble: LiveStart.Trouble?, val hasData: Boolean)

    private fun record(http: OkHttpClient, ms: Long): Recorded {
        val stopped = CopyOnWriteArrayList<String>()
        val dir = Files.createTempDirectory("shift").toFile()
        return LiveTimeshift(
            address, http, null, dir, capacity = 16L * 1024 * 1024, maxBackMs = 60_000, connectMs = 400, answerMs = 600, pollMs = 50,
            clock = { System.nanoTime() / 1_000_000 }, onStopped = { stopped += it },
        ).use {
            Thread.sleep(ms)
            Recorded(stopped.toList(), it.start.trouble, it.hasData)
        }.also { dir.deleteRecursively() }
    }

    /** Leitet zum nächsten Server aus [ends] weiter, wie der Lastverteiler des Anbieters. */
    private fun balancer(vararg ends: String): Int {
        val number = AtomicInteger()
        return server { _, socket ->
            socket.answer("302 Found\r\nLocation: http://${ends[minOf(number.getAndIncrement(), ends.size - 1)]}/v/1.ts\r\nContent-Length: 0")
            socket.close()
        }
    }

    /** Der Player muss davon erfahren: Nur er kann auf eine andere Fassung wechseln, und die liegt oft auf einem anderen Server. */
    @Test
    fun aSilentVideoServerIsReportedInsteadOfTriedForever() {
        val seen = record(proxied(mapOf("anbieter.example" to balancer(SILENT))), 2_500)
        assertEquals(listOf("Der Video-Server deines Anbieters antwortet nicht"), seen.stopped)
        assertEquals("$asked", 2, asked.count { it == SILENT })
        assertFalse(seen.trouble!!.way)
    }

    /** Beim nächsten Versuch schickt der Anbieter zu einem anderen Server: Der Sender läuft, bevor jemand wegschaltet, und der Player muss nichts tun. */
    @Test
    fun theNextServerOfTheProviderIsReachedQuickly() {
        val good = server { _, socket -> socket.sender() }
        val seen = record(proxied(mapOf("anbieter.example" to balancer(SILENT, "video2.example"), "video2.example" to good)), 1_500)
        assertTrue("$asked", seen.hasData)
        assertEquals(emptyList<String>(), seen.stopped)
        assertNull(seen.trouble)
    }

    /** Der Server braucht lange, bis er antwortet (er startet den Sender erst jetzt): Beim zweiten Mal bekommt er die Zeit dafür. */
    @Test
    fun aSlowServerGetsMoreTimeTheSecondTime() {
        val slow = server { _, socket -> Thread.sleep(1_100); socket.sender() }
        val seen = record(proxied(mapOf("anbieter.example" to slow)), 3_000)
        assertTrue("$asked", seen.hasData)
        assertEquals(emptyList<String>(), seen.stopped)
    }

    /** Den Sender gibt es beim Anbieter nicht (mehr), oder sein Server ist kaputt: auch das sagt die Aufzeichnung. */
    @Test
    fun errorsOfTheProviderAreReportedWithTheirNumber() {
        for ((code, text) in listOf(404 to "Dein Anbieter hat diesen Sender gerade nicht (HTTP 404)", 502 to "Der Server deines Anbieters meldet einen Fehler (HTTP 502)")) {
            val main = server { _, socket -> socket.answer("$code Nein\r\nContent-Length: 0"); socket.close() }
            assertEquals(listOf(text), record(proxied(mapOf("anbieter.example" to main)), 1_200).stopped)
        }
        val empty = server { path, socket -> if ("player_api" in path) socket.account(busy = false) else socket.answer("200 OK\r\nConnection: close"); socket.close() }
        assertEquals(listOf("Dein Anbieter beendet die Verbindung gleich wieder"), record(proxied(mapOf("anbieter.example" to empty)), 4_000).stopped)
    }

    /** Schon der Anbieter ist nicht zu erreichen (Leitung, Proxy): Eine andere Fassung nähme denselben Weg. Weiter versuchen, und sagen, woran es liegt. */
    @Test
    fun aBrokenWayIsNoFaultOfTheChannel() {
        val seen = record(proxied(emptyMap()), 5_000)
        assertEquals(emptyList<String>(), seen.stopped)
        assertTrue(seen.trouble!!.way)
        assertEquals("Dein Anbieter ist nicht erreichbar", seen.trouble.text)
        assertTrue("${asked.size} Versuche", asked.size >= 4)
    }

    /**
     * Der Zugang erlaubt eine Verbindung, und die vorige ist beim Anbieter noch offen: Er lehnt ab. Die App fragt ihn und wartet, bis er frei ist, statt
     * die Fassungen durchzugehen, die alle dieselbe Antwort bekämen.
     */
    @Test
    fun aBusyAccountIsWaitedForAndNotBlamedOnTheChannel() = busyAccount { it.answer("403 Forbidden\r\nContent-Length: 0") }

    /** Mancher Anbieter sagt nichts, sondern beendet die Verbindung gleich wieder, solange der Zugang belegt ist. */
    @Test
    fun aBusyAccountThatHangsUpIsWaitedForToo() = busyAccount { it.answer("200 OK\r\nConnection: close") }

    private fun busyAccount(refuse: (Socket) -> Unit) {
        val freeAt = System.currentTimeMillis() + 6_000
        val refused = AtomicInteger()
        val main = server { path, socket ->
            val busy = System.currentTimeMillis() < freeAt
            if ("player_api" in path) { socket.account(busy); socket.close() }
            else if (busy) { refused.incrementAndGet(); refuse(socket); socket.close() } else socket.sender()
        }
        val seen = record(proxied(mapOf("anbieter.example" to main)), 9_000)
        assertTrue("$asked", seen.hasData)
        assertEquals(emptyList<String>(), seen.stopped)
        assertTrue("$refused Ablehnungen", refused.get() <= 2)
    }

    /** Kleines Bild, Vorschau und Multiview laufen neben einem anderen Sender: Der Zugang wird nicht frei, also gleich sagen, woran es liegt. */
    @Test
    fun nextToAnotherChannelAFullAccountIsReported() {
        val main = server { path, socket -> if ("player_api" in path) socket.account(busy = true) else socket.answer("403 Forbidden\r\nContent-Length: 0"); socket.close() }
        val (errors, _, _) = read(proxied(mapOf("anbieter.example" to main)), DnaReader.Config(connectMs = 400, alone = false), 16_000)
        assertEquals(LiveStart.FULL, LiveStart.reasonOf(errors.single()))
    }

    /** Er lehnt ab, obwohl der Zugang laut Auskunft frei ist: Dann liegt es am Sender, und der Player soll einen anderen nehmen. */
    @Test
    fun aRefusedChannelWithAFreeAccountIsReported() {
        val main = server { path, socket ->
            if ("player_api" in path) socket.account(busy = false) else socket.answer("403 Forbidden\r\nContent-Length: 0")
            socket.close()
        }
        assertEquals(listOf("Dein Anbieter lehnt gerade ab (HTTP 403)"), record(proxied(mapOf("anbieter.example" to main)), 5_500).stopped)
    }

    /** Ohne Zeitversatz und unter Windows liest [DnaReader] selbst: dasselbe, sonst wartete der Player acht Versuche lang. */
    @Test
    fun theReaderItselfReportsASilentServerToo() {
        val (errors, infos, reader) = read(proxied(mapOf("anbieter.example" to balancer(SILENT))), DnaReader.Config(connectMs = 400), 5_000)
        assertEquals(listOf("Stream nicht erreichbar (Der Video-Server deines Anbieters antwortet nicht)"), errors)
        assertEquals("Der Video-Server deines Anbieters antwortet nicht", LiveStart.reasonOf(errors.single()))
        assertEquals(listOf("Verbindung unterbrochen: Der Video-Server deines Anbieters antwortet nicht – verbinde neu (1/8) …"), infos)
        assertFalse(reader.liveStart!!.trouble!!.way)
    }

    /** Liest [address], bis der Leser aufgibt (höchstens [ms]): was er dem Player als Abbruch und als Hinweis meldete. */
    private fun read(http: OkHttpClient, config: DnaReader.Config, ms: Long): Triple<List<String>, List<String>, DnaReader> {
        val errors = CopyOnWriteArrayList<String>()
        val infos = CopyOnWriteArrayList<String>()
        val reader = DnaReader(http, config, object : DnaReader.Sink {
            override fun alive(gen: Int) = errors.isEmpty()
            override fun onPrepared(durationUs: Long, seekable: Boolean, live: Boolean) = Unit
            override fun onTracks(tracks: List<Track>) = Unit
            override fun onSample(sample: Sample, gen: Int) = Unit
            override fun onEnded(gen: Int) = Unit
            override fun onError(message: String, fatal: Boolean) { if (fatal) errors += message }
            override fun onInfo(text: String) { infos += text }
            override fun onReconnect() = Unit
            override fun awaitRoom(gen: Int, limitUs: Long) = Unit
            override val lastMediaUs: Long get() = 0L
        })
        reader.open(address, null, null, live = true)
        val began = System.nanoTime()
        reader.start(1, 0, true) { _, block -> block() }
        while (errors.isEmpty() && (System.nanoTime() - began) / 1_000_000 < ms) Thread.sleep(20)
        reader.stop()
        return Triple(errors.toList(), infos.toList(), reader)
    }

    private companion object { const val SILENT = "203.0.113.9" }
}
