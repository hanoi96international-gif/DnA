package de.ayutv.player.dna.engine

import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** Aufzeichnung des laufenden Senders gegen einen echten Server – alle Zeiten auf ein Zehntel verkürzt. */
class LiveTimeshiftTest {
    /** Jeder Test zeigt denselben Sender unter einer anderen Adresse. */
    @org.junit.Before fun fresh() = SenderCheck.forget()

    /** Nimmt Verbindungen an; [serve] schreibt auf die Verbindung (Nummer ab 1), danach bleibt sie offen und still. */
    private class Provider(private val serve: (Int, Socket) -> Unit) : AutoCloseable {
        val connections = CopyOnWriteArrayList<Socket>()
        private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val url get() = "http://127.0.0.1:${server.localPort}/live.ts"

        init {
            thread(isDaemon = true) {
                while (true) {
                    val socket = runCatching { server.accept() }.getOrNull() ?: break
                    connections += socket
                    val number = connections.size
                    thread(isDaemon = true) { runCatching { socket.getInputStream().read(ByteArray(8192)); serve(number, socket) } }
                }
            }
        }

        override fun close() {
            server.close()
            connections.forEach { runCatching { it.close() } }
        }
    }

    private fun Socket.answer() = getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\n\r\n".toByteArray())
    /** Ein echter Sender: Was sich nicht bewegt, hielte die Aufzeichnung für einen Ersatzfilm ([SenderCheck]). */
    private val stream = javaClass.getResourceAsStream("/dna/sender_sd.ts")!!.readBytes()
    private val at = java.util.concurrent.ConcurrentHashMap<Socket, Int>()
    private val opened = java.util.concurrent.atomic.AtomicInteger()
    private fun Socket.section(packets: Int = 200) {
        // Jede neue Verbindung steigt später ein.
        val from = at[this] ?: (opened.getAndIncrement() * 230)
        at[this] = from + packets
        val out = ByteArray(packets * 188)
        for (k in 0 until packets) System.arraycopy(stream, (from + k) % (stream.size / 188) * 188, out, k * 188, 188)
        getOutputStream().write(out)
    }

    private fun record(provider: Provider, ms: Long, reserveMs: Long): List<String> {
        val drops = CopyOnWriteArrayList<String>()
        val dir = Files.createTempDirectory("shift").toFile()
        LiveTimeshift(
            provider.url, OkHttpClient(), null, dir, capacity = 16L * 1024 * 1024, maxBackMs = 60_000,
            silence = LiveSilence(baseMs = 600, maxMs = 1_500, enoughMs = 600, pauseMs = 250, steadyMs = 1_000, slackMs = 150),
            answerMs = 600, pollMs = 50, clock = { System.nanoTime() / 1_000_000 },
        ).use { shift ->
            shift.onDrop = { drops += it }
            shift.reserveMs = { reserveMs }
            Thread.sleep(ms)
        }
        dir.deleteRecursively()
        return drops
    }

    /** Alle 10 s ein Abschnitt (hier 1 s): Die eine Verbindung bleibt bestehen. */
    @Test
    fun sectionsKeepOneConnection() {
        Provider { _, socket ->
            socket.answer()
            while (true) { socket.section(); Thread.sleep(1_000) }
        }.use { provider ->
            assertEquals(emptyList<String>(), record(provider, 4_500, reserveMs = 1_200))
            assertEquals(1, provider.connections.size)
        }
    }

    /** Nach dem Schwall kommt nichts mehr: Die Aufzeichnung verbindet neu und meldet es als Stille. */
    @Test
    fun silentConnectionIsReplaced() {
        Provider { number, socket ->
            socket.answer()
            socket.section()
            if (number == 2) while (true) { Thread.sleep(100); socket.section(20) }
        }.use { provider ->
            assertEquals(listOf("Zeitüberschreitung (keine Daten)"), record(provider, 3_000, reserveMs = 1_200))
            assertEquals(2, provider.connections.size)
        }
    }

    /** Verstummt er, bevor genug zu sehen war, um den Sender zu erkennen: ebenso. */
    @Test
    fun silenceWhileCheckingIsNoticedToo() {
        Provider { number, socket ->
            socket.answer()
            socket.section(20)
            if (number == 2) while (true) { Thread.sleep(100); socket.section(20) }
        }.use { provider ->
            assertEquals(listOf("Zeitüberschreitung (keine Daten)"), record(provider, 3_000, reserveMs = 1_200))
            assertEquals(2, provider.connections.size)
        }
    }

    /** Der Anbieter nimmt an, antwortet aber nicht: nach 6 s (hier 0,6 s) neu, nicht erst nach der langen Geduld. */
    @Test
    fun missingAnswerIsNotWaitedFor() {
        Provider { number, socket ->
            if (number == 2) { socket.answer(); while (true) { socket.section(20); Thread.sleep(100) } }
        }.use { provider ->
            assertEquals(listOf("Zeitüberschreitung (keine Daten)"), record(provider, 1_400, reserveMs = 1_200))
            assertEquals(2, provider.connections.size)
        }
    }

    /**
     * Der Anbieter schickt winzige Stücke: Sie kommen gesammelt beim Player an, nicht jedes einzeln (jedes weckte sonst drei Fäden, siehe
     * LiveTimeshift.handle). Und ein einzelnes Stück bleibt nicht liegen, bis genug beisammen ist.
     */
    @Test
    fun tinyPiecesArriveTogetherButNeverLate() {
        val pieces = 1_000
        val lastSentAt = java.util.concurrent.atomic.AtomicLong()
        Provider { _, socket ->
            socket.tcpNoDelay = true
            socket.answer()
            // Genug, um den Sender zu erkennen, dann alle ~1 ms ein kleines Stück, nach einer Pause noch ein letztes.
            socket.section(600)
            repeat(pieces) { socket.section(4); Thread.sleep(1) }
            Thread.sleep(400)
            lastSentAt.set(System.nanoTime())
            socket.section(1)
            Thread.sleep(5_000)
        }.use { provider ->
            val dir = Files.createTempDirectory("shift").toFile()
            LiveTimeshift(provider.url, OkHttpClient(), null, dir, capacity = 16L * 1024 * 1024, maxBackMs = 60_000, clock = { System.nanoTime() / 1_000_000 }).use { shift ->
                val address = java.net.URI(shift.urlAt(0))
                Socket(InetAddress.getByName("127.0.0.1"), address.port).use { client ->
                    client.soTimeout = 3_000
                    client.getOutputStream().write("GET ${address.rawPath}?${address.rawQuery} HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray())
                    val input = client.getInputStream()
                    val buffer = ByteArray(256 * 1024)
                    var total = 0L
                    var reads = 0
                    val expected = (600 + pieces * 4) * 188L
                    while (total < expected) {
                        total += input.read(buffer)
                        reads++
                    }
                    assertTrue("$reads Häppchen für $pieces Stücke", reads < pieces / 3)
                    // Jetzt nur noch das letzte Stück.
                    val n = input.read(buffer)
                    val lateMs = (System.nanoTime() - lastSentAt.get()) / 1_000_000
                    assertTrue("$n Byte", n in 1..188 + 400)
                    assertTrue("kam erst nach $lateMs ms", lateMs in 0..300)
                }
            }
            dir.deleteRecursively()
        }
    }

    /** Liest ab [url], bis [enough] Bytes da sind oder eine halbe Sekunde nichts mehr kommt. */
    private fun read(url: String, enough: Int): ByteArray {
        val address = java.net.URI(url)
        Socket(InetAddress.getByName("127.0.0.1"), address.port).use { client ->
            client.soTimeout = 500
            client.getOutputStream().write("GET ${address.rawPath} HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray())
            val input = client.getInputStream()
            val got = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            while (got.size() < enough) {
                val n = try { input.read(buffer) } catch (e: java.net.SocketTimeoutException) { break }
                if (n < 0) break
                got.write(buffer, 0, n)
            }
            return got.toByteArray().let { all -> all.copyOfRange(String(all, Charsets.ISO_8859_1).indexOf("\r\n\r\n") + 4, all.size) }
        }
    }

    /**
     * Der Anbieter schickt zu Beginn einige Sekunden auf einmal, und das Gerät öffnet die Aufzeichnung erst danach: Der Player bekommt trotzdem
     * alles davon. Der nächste Abruf ohne Stelle („Zu Live“) beginnt wie bisher kurz vor dem Neuesten.
     */
    @Test
    fun theStartOfTheChannelIsNotThrownAway() {
        val packets = 12_000
        Provider { _, socket ->
            socket.answer()
            repeat(packets / 500) { socket.section(500) }
            Thread.sleep(20_000)
        }.use { provider ->
            val dir = Files.createTempDirectory("shift").toFile()
            LiveTimeshift(provider.url, OkHttpClient(), null, dir, capacity = 64L * 1024 * 1024, maxBackMs = 60_000, clock = { System.nanoTime() / 1_000_000 }).use { shift ->
                val end = System.nanoTime() + 5_000_000_000L
                while (shift.liveOffset() < packets * 188L - 512 * 1024 - 188 && System.nanoTime() < end) Thread.sleep(20)
                val first = read(shift.liveUrl, packets * 188)
                assertEquals(packets * 188, first.size)
                assertTrue("beginnt nicht am Anfang", first.copyOf(500 * 188).contentEquals(stream.copyOf(500 * 188)))
                val live = read(shift.liveUrl, packets * 188)
                assertTrue("Zu Live: ${live.size} Bytes", live.size in 400 * 1024..600 * 1024)
            }
            dir.deleteRecursively()
        }
    }

    /**
     * Viele Sender schicken nur alle paar Sekunden ein Schlüsselbild. Lag in der letzten Sekunde keins, wartete der Player nach „Live“ auf das nächste, und es blieb so lange
     * schwarz (gemessen 2,6 s bei einem alle 4 s). Ebenso, wenn die Engine selbst neu ansetzt.
     */
    @Test
    fun liveDoesNotWaitForTheNextKeyPicture() {
        val keyAt = 205_484 // das letzte Schlüsselbild vor einem langen Stück ohne
        val nothing = ByteArray(3_500 * 188).also { for (o in it.indices step 188) { it[o] = 0x47; it[o + 1] = 0x1F; it[o + 2] = 0xFF.toByte(); it[o + 3] = 0x10 } }
        Provider { _, socket ->
            socket.answer()
            val out = socket.getOutputStream()
            var at = keyAt + 20 * 188
            out.write(stream, 0, at)
            out.write(nothing)
            repeat(150) { out.write(stream, at, 188); at += 188; Thread.sleep(20) }
            Thread.sleep(20_000)
        }.use { provider ->
            val dir = Files.createTempDirectory("shift").toFile()
            val clock = { System.nanoTime() / 1_000_000 }
            LiveTimeshift(provider.url, OkHttpClient(), null, dir, capacity = 64L * 1024 * 1024, maxBackMs = 60_000, clock = clock).use { shift ->
                val end = clock() + 5_000
                while (shift.liveOffset() < keyAt && clock() < end) Thread.sleep(20)
                assertTrue("beginnt nicht am Anfang", read(shift.liveUrl, 1_000 * 188).copyOf(188 * 10).contentEquals(stream.copyOf(188 * 10)))
                Thread.sleep(1_500)
                val (offset, at) = shift.startAt(clock() - 1_000)
                assertTrue("vor ${clock() - at} ms empfangen", clock() - at in 1_400..3_000)
                for ((name, url) in listOf("Live" to shift.urlAt(offset), "neu angesetzt" to shift.liveUrl)) {
                    var key = false
                    TsDemuxer(object : TsDemuxer.Output {
                        override fun onTracks(tracks: List<Track>) = Unit
                        override fun onSample(sample: Sample) { key = key || sample.track.codec.kind == Kind.VIDEO && sample.keyframe }
                    }, quiet = true).run { feed(read(url, 1_000 * 188).also { assertTrue("$name: ${it.size} Bytes", it.size > 100 * 188) }, 0, 100 * 188); flush() }
                    assertTrue("$name: kein Schlüsselbild am Anfang", key)
                }
            }
            dir.deleteRecursively()
        }
    }

    /**
     * „Nur verschlüsselt“ sperrt den Sender. Bis 0.80.2 versuchte es die Aufzeichnung für immer weiter und sagte dem Player nichts davon: Dort stand
     * „lädt …“, dann „Stream hängt“, nie der Grund, und nach einem anderen Weg suchte auch niemand.
     */
    @Test
    fun aBlockedChannelIsReportedInsteadOfTriedForever() {
        val reason = "Server (IP) kann kein HTTPS, und „Nur verschlüsselt“ steht auf „Durchgehend“ (Einstellungen → Netz & Daten)"
        val tries = java.util.concurrent.atomic.AtomicInteger()
        val http = OkHttpClient.Builder().addInterceptor { tries.incrementAndGet(); throw java.io.IOException(reason) }.build()
        val dir = Files.createTempDirectory("shift").toFile()
        val stopped = CopyOnWriteArrayList<String>()
        LiveTimeshift(
            "http://anbieter.example/live/a/b/1.ts", http, null, dir, capacity = 16L * 1024 * 1024, maxBackMs = 60_000,
            pollMs = 50, clock = { System.nanoTime() / 1_000_000 }, onStopped = { stopped += it },
        ).use { Thread.sleep(700) }
        dir.deleteRecursively()
        assertEquals(reason, stopped.firstOrNull())
        assertTrue("Versuche: $tries", tries.get() == 1)
    }

    /** Kurzbericht 24.12.: Der Anbieter schickt nur einen kurzen Ersatzfilm und legt auf. Nicht alle 1–2 s wiederkommen. */
    @Test
    fun endedConnectionsAreNotRetriedEverySecond() {
        Provider { _, socket -> socket.answer(); socket.section(); socket.close() }.use { provider ->
            val drops = record(provider, 9_000, reserveMs = 20_000)
            assertTrue("zu selten gemeldet: $drops", drops.size >= 3)
            assertTrue("andere Meldung: $drops", drops.all { it == LiveTimeshift.ENDED_AT_ONCE })
            assertTrue("${provider.connections.size} Verbindungen in 9 s", provider.connections.size <= 4)
        }
    }

    /** Reicht der Vorrat nicht, zählt jede Sekunde: so schnell wie bisher neu verbinden. */
    @Test
    fun endedConnectionsAreRetriedQuicklyWithoutReserve() {
        Provider { number, socket ->
            socket.answer()
            socket.section()
            if (number < 4) socket.close() else while (true) { Thread.sleep(100); socket.section(20) }
        }.use { provider ->
            record(provider, 3_500, reserveMs = 1_000)
            assertEquals(4, provider.connections.size)
        }
    }

    /**
     * Während der Sendung wird der Speicher des Geräts knapp (Aufnahme, Download): Die Aufzeichnung wächst nicht weiter,
     * sondern überschreibt ab da ihr Ältestes. Das Bild läuft ohne Neuverbindung und in der richtigen Reihenfolge weiter.
     */
    @Test
    fun fullDeviceStopsGrowingInsteadOfFailing() {
        val packets = 90 * 1024 * 1024 / 188
        Provider { _, socket ->
            socket.answer()
            val out = socket.getOutputStream()
            val block = ByteArray(5_000 * 188)
            var number = 0
            while (number < packets) {
                val count = minOf(5_000, packets - number)
                val buffer = java.nio.ByteBuffer.wrap(block)
                for (i in 0 until count) { buffer.put(i * 188, 0x47); buffer.putInt(i * 188 + 4, number++) }
                out.write(block, 0, count * 188)
                Thread.sleep(8)
            }
            Thread.sleep(20_000)
        }.use { provider ->
            val dir = Files.createTempDirectory("shift").toFile()
            val drops = CopyOnWriteArrayList<String>()
            LiveTimeshift(
                provider.url, OkHttpClient(), null, dir, capacity = 200L * 1024 * 1024, maxBackMs = 60_000,
                clock = { System.nanoTime() / 1_000_000 }, freeBytes = { 10L * 1024 * 1024 },
            ).use { shift ->
                shift.onDrop = { drops += it }
                shift.reserveMs = { 60_000L }
                val input = java.net.URL(shift.urlAt(0)).openStream().buffered(1 shl 20)
                val packet = ByteArray(188)
                var last = -1
                while (last < packets - 1) {
                    var got = 0
                    while (got < 188) got += input.read(packet, got, 188 - got).also { check(it > 0) { "Strom zu Ende nach Paket $last" } }
                    assertEquals("kein Paketanfang nach $last", 0x47, packet[0].toInt())
                    val number = java.nio.ByteBuffer.wrap(packet).getInt(4)
                    assertTrue("$number nach $last", number > last)
                    last = number
                }
                input.close()
                val size = dir.listFiles().orEmpty().single().length()
                assertTrue("Datei ist $size Bytes groß", size in 32L * 1024 * 1024..40L * 1024 * 1024)
                assertEquals(emptyList<String>(), drops.toList())
                assertEquals(1, provider.connections.size)
            }
            dir.deleteRecursively()
        }
    }
}
