package de.ayutv.player.dna.engine

import de.ayutv.data.net.ProviderTls
import okhttp3.Dns
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** Kommt der Sender oder ein Ersatzfilm? Nachgestellt ist der Kurzbericht vom 30.12.: ein Zugang mit einer Verbindung, die noch belegt ist. */
class SenderCheckTest {
    private val black = file("ersatz_schwarz.ts")
    private val board = file("ersatz_tafel.ts")
    private val sender = file("sender_sd.ts")

    private fun file(name: String): ByteArray = javaClass.getResourceAsStream("/dna/$name")!!.readBytes()

    private val clock = SenderCheck.clock

    @Before fun fresh() = SenderCheck.forget()
    @After fun clean() { SenderCheck.forget(); SenderCheck.clock = clock }

    /** Ein Anbieter, der so zählt wie ein Xtream-Panel. Mehr als eine Verbindung: Es kommt der Ersatzfilm [film], ohne Ende und ohne Fehlermeldung. */
    private class Panel(private val sender: ByteArray, private val film: ByteArray, private val tells: Boolean = true) : AutoCloseable {
        private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        private val open = CopyOnWriteArrayList<Socket>()
        val senders = AtomicInteger()
        val films = AtomicInteger()
        /** Jemand anders belegt den Zugang. */
        @Volatile var taken = 0
        val url get() = "http://anbieter.test:${server.localPort}/live/name/geheim/1.ts"
        val list get() = url.replace(".ts", ".m3u8")

        init {
            thread(isDaemon = true) {
                while (true) {
                    val socket = runCatching { server.accept() }.getOrNull() ?: break
                    thread(isDaemon = true) { runCatching { answer(socket) }; open -= socket; runCatching { socket.close() } }
                }
            }
        }

        private fun answer(socket: Socket) {
            val line = socket.getInputStream().bufferedReader().readLine() ?: return
            val out = socket.getOutputStream()
            if ("player_api" in line) {
                val text = """{"user_info":{"auth":1,"status":"Active","active_cons":"${taken + open.size}","max_connections":"1"}}"""
                return out.write((if (tells) "HTTP/1.1 200 OK\r\nContent-Length: ${text.length}\r\nConnection: close\r\n\r\n$text" else "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n").toByteArray())
            }
            fun whole(type: String, data: ByteArray) =
                out.write("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${data.size}\r\nConnection: close\r\n\r\n".toByteArray() + data)
            if (".m3u8" in line) {
                val kind = if (taken > 0) "film" else "sender"
                val from = System.nanoTime() / 3_000_000_000
                return whole("application/vnd.apple.mpegurl", ("#EXTM3U\n#EXT-X-TARGETDURATION:3\n#EXT-X-MEDIA-SEQUENCE:$from\n" +
                    (from..from + 2).joinToString("") { "#EXTINF:3,\n/teil/$kind$it.ts\n" }).toByteArray())
            }
            if ("/teil/film" in line) { films.incrementAndGet(); return whole("video/mp2t", film) }
            if ("/teil/sender" in line) { senders.incrementAndGet(); return whole("video/mp2t", sender) }
            out.write("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\n\r\n".toByteArray())
            // Ersatzfilme zählt ein Panel nicht mit. Diese Verbindung bleibt, was sie ist, auch wenn der Zugang frei wird.
            val real = taken + open.size < 1
            if (real) { open += socket; senders.incrementAndGet() } else films.incrementAndGet()
            while (true) { out.write(if (real) sender else film); out.flush(); Thread.sleep(300) }
        }

        override fun close() { server.close(); open.forEach { runCatching { it.close() } } }
    }

    private fun client() = OkHttpClient.Builder().dns(object : Dns {
        override fun lookup(hostname: String) = listOf(InetAddress.getByName("127.0.0.1"))
    }).build()

    private fun admits(source: String, data: ByteArray): Boolean = try {
        assertArrayEquals("alles kommt weiter an", data, SenderCheck.admit(source, ByteArrayInputStream(data)).readBytes())
        true
    } catch (_: SenderCheck.Substitute) { false }

    /** Kein einziger echter Strom wird aufgehalten, auch nicht mit winzigem Bild und wenig Bewegung. */
    @Test
    fun everySenderPasses() {
        for (name in listOf("sender_sd.ts", "h264_aac.ts", "h264_dvbsub.ts", "h264_eac3.ts", "h264_latm.ts", "h264_mp2.ts", "hevc10_ac3.ts")) {
            // Diese Proben zeigen alle dasselbe Testbild.
            SenderCheck.forget()
            assertTrue(name, admits("http://a.test/live/n/p/$name", file(name)))
        }
        // Was kein MPEG-TS ist, geht hier niemanden etwas an.
        assertTrue(admits("http://a.test/1", ByteArray(200_000)))
        assertTrue(admits("http://a.test/2", "#EXTM3U\nhttp://a.test/3.ts\n".toByteArray()))
        assertTrue(admits("http://a.test/3", ByteArray(0)))
    }

    @Test
    fun blackAndBoardsAreNoSender() {
        assertFalse(admits("http://a.test/live/n/p/1.ts", black))
        assertFalse(admits("http://a.test/live/n/p/2.ts", board))
        // Und in Teilen (HLS).
        assertFalse(runCatching { SenderCheck.admit("http://a.test/live/n/p/3.m3u8", board) }.isSuccess)
        assertTrue(SenderCheck.admit("http://a.test/live/n/p/4.m3u8", sender))
    }

    /** Ein Sender, dessen Bild wirklich steht: Nach einigen Verbindungen wird er gezeigt, beim nächsten Mal schneller, und der Player erfährt davon. */
    @Test
    fun aStillSenderIsShownInTheEnd() {
        val url = "http://a.test/radio.ts"
        assertEquals(listOf(false, false, false, false, true), List(SenderCheck.ATTEMPTS) { admits(url, black) })
        assertTrue(SenderCheck.stands(url))
        assertEquals(listOf(false, true), List(2) { admits(url, black) })
        assertTrue(admits(url, sender))
        assertFalse(SenderCheck.stands(url))
    }

    /** Ein Ersatzfilm, in dem sich etwas bewegt: Mit ihm beginnt jeder Sender. Einmal erkannt, bleibt er bekannt. */
    @Test
    fun aMovingFilmIsKnownFromItsFirstPicture() {
        var now = 1_000_000L
        SenderCheck.clock = { now }
        assertTrue(admits("http://a.test/live/n/p/1.ts", sender))
        // Derselbe Sender steht oft mehrmals in der Liste: Kurz danach beginnt er dort mit demselben Bild.
        now += 5_000
        assertTrue(admits("http://a.test/live/n/p/2.ts", sender))
        assertTrue(admits("http://a.test/live/n/p/3.ts", sender))
        now += 20_000
        assertFalse(admits("http://a.test/live/n/p/4.ts", sender))
        assertFalse(admits("http://a.test/live/n/p/1.ts", sender))
        // Oder er endet gleich wieder und kommt noch einmal.
        SenderCheck.forget()
        assertTrue(admits("http://a.test/live/n/p/3.ts", sender))
        SenderCheck.ended("http://a.test/live/n/p/3.ts", lastedMs = 900)
        assertFalse(admits("http://a.test/live/n/p/3.ts", sender))
    }

    /** Mancher Anbieter startet seine Dauerschleifen mit jeder Verbindung von vorn: Sie beginnen immer gleich und sind trotzdem der Sender. */
    @Test
    fun aLoopThatAlwaysStartsTheSameIsNoFilm() {
        var now = 1_000_000L
        SenderCheck.clock = { now }
        repeat(6) {
            // Auch unter einer zweiten Adresse und als HLS.
            for (name in listOf("1.ts", "1.m3u8", "2.ts", "2.m3u8")) assertTrue("$it $name", admits("http://a.test/live/n/p/$name", sender))
            now += 10 * 60_000L
        }
    }

    /** Dasselbe Bild bei verschiedenen Anbietern: Sie übernehmen Sender voneinander. (So fiel ein Test durch, sobald der Rechner langsam war.) */
    @Test
    fun theSamePictureFromOtherProvidersIsNoFilm() {
        var now = 1_000_000L
        SenderCheck.clock = { now }
        for (host in listOf("a.test", "b.test", "c.test:8080", "d.test")) {
            assertTrue(host, admits("http://$host/live/n/p/1.ts", sender))
            now += 60_000
        }
    }

    /** Hält die App einen Sender zu Unrecht für einen Ersatzfilm, merkt sie es an seinem freien Zugang, zeigt ihn und irrt sich darin nicht noch einmal. */
    @Test
    fun aWronglySuspectedSenderIsShown() {
        var now = 1_000_000L
        SenderCheck.clock = { now }
        for (n in 1..3) { admits("http://a.test/live/n/p/$n.ts", sender); now += 30_000 }
        Panel(sender, black).use { panel ->
            // So wartet der Leser: nach jedem Ersatzfilm [SenderCheck.rejected], das den Anbieter fragt.
            var tries = 0
            while (!admits(panel.url, sender)) {
                tries++
                SenderCheck.rejected(panel.url, client(), null, pause = {})
            }
            assertEquals(2, tries)
            assertFalse("sein Bild steht nicht", SenderCheck.stands(panel.url))
            now += 10 * 60_000L
            assertTrue(admits(panel.url, sender))
            // Die anderen Sender schützt das weiter: Für sie bleibt es ein Ersatzfilm.
            assertFalse(admits("http://a.test/live/n/p/9.ts", sender))
        }
        // Der Verdacht kam von ihm allein (gleich nach dem Start getrennt): Dann ist er ganz vom Tisch.
        SenderCheck.forget()
        val alone = "http://a.test/live/n/p/5.ts"
        assertTrue(admits(alone, sender))
        SenderCheck.ended(alone, lastedMs = 900)
        assertEquals(listOf(false, false, false, false, true), List(SenderCheck.ATTEMPTS) { admits(alone, sender) })
        assertTrue(admits("http://a.test/live/n/p/6.ts", sender))
        // Verrät der Anbieter nichts, dauert es länger, aber gezeigt wird er auch.
        SenderCheck.forget()
        for (n in 1..3) { admits("http://a.test/live/n/p/$n.ts", sender); now += 30_000 }
        assertEquals(listOf(false, false, false, false, true, true), List(SenderCheck.ATTEMPTS + 1) { admits("http://a.test/live/n/p/7.ts", sender) })
    }

    private fun recorded(panel: Panel, ms: Long): ByteArray {
        val dir = Files.createTempDirectory("shift").toFile()
        val http = client()
        val seen = java.io.ByteArrayOutputStream()
        LiveTimeshift(panel.url, http, null, dir, capacity = 16L * 1024 * 1024, maxBackMs = 60_000, clock = { System.nanoTime() / 1_000_000 }).use { shift ->
            thread(isDaemon = true) {
                runCatching { java.net.URL(shift.urlAt(0)).openStream().use { input -> val b = ByteArray(65536); while (true) { val n = input.read(b); if (n < 0) break; synchronized(seen) { seen.write(b, 0, n) } } } }
            }
            Thread.sleep(ms)
        }
        dir.deleteRecursively()
        return synchronized(seen) { seen.toByteArray() }
    }

    private fun assertOnlySender(data: ByteArray) {
        assertTrue("der Sender kommt: ${data.size} Bytes", data.size >= sender.size)
        for (at in 0 until data.size step 188) if (data[at] != sender[at % sender.size] || data[at + 9] != sender[at % sender.size + 9]) throw AssertionError("fremdes Paket bei $at")
    }

    /**
     * Der Fall vom 30.12.: Die eine Verbindung ist noch belegt, der Anbieter schickt Schwarz. Zu sehen bekommt der Zuschauer davon nichts, und sobald der
     * Zugang frei ist, läuft der Sender von selbst. Solange er belegt ist, fragt die App nach, statt immer neue Verbindungen aufzumachen.
     */
    @Test
    fun theViewerGetsTheSenderAndNeverTheFilm() {
        Panel(sender, black).use { panel ->
            panel.taken = 1
            thread(isDaemon = true) { Thread.sleep(4_000); panel.taken = 0 }
            val data = recorded(panel, 7_000)
            assertOnlySender(data)
            assertEquals("eine Verbindung zum Sender", 1, panel.senders.get())
            assertTrue("${panel.films.get()} Ersatzfilme geholt", panel.films.get() <= 3)
        }
    }

    /** Auch nach dem Neustart der App ist ein Ersatzfilm bekannt. */
    @Test
    fun knownFilmsAreKept() {
        val kept = java.util.concurrent.ConcurrentHashMap<String, String>()
        val memory = object : ProviderTls.Memory {
            override fun all(): Map<String, String> = kept
            override fun put(key: String, value: String?) { if (value == null) kept.remove(key) else kept[key] = value }
        }
        ProviderTls.start(client(), memory)
        val url = "http://a.test/live/n/p/7.ts"
        assertTrue(admits(url, sender))
        SenderCheck.ended(url, lastedMs = 900)
        assertFalse(admits(url, sender))
        SenderCheck.forget()
        ProviderTls.start(client(), memory)
        assertFalse(admits("http://a.test/live/n/p/8.ts", sender))
    }

    /** Dasselbe, wenn der Anbieter über den Zugang nichts verrät. */
    @Test
    fun itAlsoWorksWithoutHisAnswer() {
        Panel(sender, board, tells = false).use { panel ->
            panel.taken = 1
            thread(isDaemon = true) { Thread.sleep(1_500); panel.taken = 0 }
            assertOnlySender(recorded(panel, 5_500))
        }
    }

    /** Ohne Zeitversatz, in der Vorschau und auf Windows liest [DnaReader] selbst beim Anbieter. */
    @Test
    fun theReaderItselfWaitsForTheSender() = reads { it.url }

    @Test
    fun theReaderWaitsWithListsToo() = reads { it.list }

    private fun reads(address: (Panel) -> String) {
        Panel(sender, black).use { panel ->
            panel.taken = 1
            thread(isDaemon = true) { Thread.sleep(2_500); panel.taken = 0 }
            val sizes = CopyOnWriteArrayList<Int>()
            val errors = CopyOnWriteArrayList<String>()
            val reader = DnaReader(client(), DnaReader.Config(), object : DnaReader.Sink {
                override fun alive(gen: Int) = true
                override fun onPrepared(durationUs: Long, seekable: Boolean, live: Boolean) = Unit
                override fun onTracks(tracks: List<Track>) = Unit
                override fun onSample(sample: Sample, gen: Int) { if (sample.track.codec.kind == Kind.VIDEO && sample.keyframe) sizes += sample.data.size }
                override fun onEnded(gen: Int) = Unit
                override fun onError(message: String, fatal: Boolean) { errors += message }
                override fun onInfo(text: String) { errors += text }
                override fun onReconnect() = Unit
                override fun awaitRoom(gen: Int, limitUs: Long) = Unit
                override val lastMediaUs = 0L
            })
            reader.open(address(panel), null, null, live = true)
            reader.start(1, 0, first = true) { _, run -> run() }
            val until = System.nanoTime() + 6_000_000_000
            while (sizes.isEmpty() && System.nanoTime() < until) Thread.sleep(50)
            assertFalse("wartet noch", SenderCheck.waiting(address(panel)))
            reader.close()
            assertTrue("kein Bild vom Sender", sizes.isNotEmpty())
            assertTrue("Bild aus dem Ersatzfilm: $sizes", sizes.all { it > 10_000 })
            assertEquals("eine Störung ist das nicht", emptyList<String>(), errors.toList())
        }
    }

    /** Bilder in [data], nach Größe: Der Sender hat große Schlüsselbilder, die Ersatzfilme kleine. */
    private fun keyframes(data: ByteArray): List<Int> {
        val sizes = ArrayList<Int>()
        TsDemuxer(object : TsDemuxer.Output {
            override fun onTracks(tracks: List<Track>) = Unit
            override fun onSample(sample: Sample) { if (sample.track.codec.kind == Kind.VIDEO && sample.keyframe) sizes += sample.data.size }
        }).run { feed(data, 0, data.size); flush() }
        return sizes
    }

    /** Holt [url] wie ein Fernseher, höchstens [ms] lang oder bis [enough] Bytes da sind. */
    private fun fetched(url: String, ms: Long, enough: Int): ByteArray {
        val seen = java.io.ByteArrayOutputStream()
        val until = System.nanoTime() + ms * 1_000_000
        val http = OkHttpClient.Builder().readTimeout(ms, java.util.concurrent.TimeUnit.MILLISECONDS).build()
        runCatching {
            http.newCall(okhttp3.Request.Builder().url(url).build()).execute().use { response ->
                val b = ByteArray(65536)
                val input = response.body.byteStream()
                while (System.nanoTime() < until && seen.size() < enough) { val n = input.read(b); if (n < 0) break; seen.write(b, 0, n) }
            }
        }
        return seen.toByteArray()
    }

    /** Auch der Fernseher bekommt nur den Sender, als Strom wie als Liste, und der LG über die eigene Liste der App. */
    @Test
    fun theTvNeverGetsTheFilm() {
        for ((name, hls, lg) in listOf(Triple("Strom", false, false), Triple("Liste", true, false), Triple("LG Strom", false, true), Triple("LG Liste", true, true))) {
            SenderCheck.forget()
            Panel(sender, black).use { panel ->
                panel.taken = 1
                thread(isDaemon = true) { Thread.sleep(1_500); panel.taken = 0 }
                de.ayutv.data.net.DlnaRelay(
                    client(), if (hls) panel.list else panel.url, null, live = true, InetAddress.getLoopbackAddress(), hlsToTv = lg && hls, liveTsWindow = lg && !hls,
                ).use { relay ->
                    val data = if (!lg) fetched(relay.url, 9_000, 200_000) else {
                        relay.prepareWindow()
                        val until = System.nanoTime() + 9_000_000_000
                        while (!relay.windowReady && System.nanoTime() < until) Thread.sleep(50)
                        val list = String(fetched(relay.url.substringBeforeLast('/') + "/live.m3u8", 3_000, 100_000))
                        list.lines().filter { it.startsWith("http") }.fold(ByteArray(0)) { all, part -> all + fetched(part, 3_000, 10_000_000) }
                    }
                    val keys = keyframes(data)
                    assertTrue("$name: kein Bild vom Sender, ${data.size} Bytes, ${panel.films.get()} Ersatzfilme", keys.isNotEmpty())
                    assertTrue("$name: Bild aus dem Ersatzfilm $keys", keys.all { it > 10_000 })
                    assertTrue("$name: der Ersatzfilm kam gar nicht", panel.films.get() > 0)
                }
            }
        }
    }

    /** Der Sender-Check misst nie den Ersatzfilm: Sonst galt ein Sender als „1080p, läuft“, der gerade nur Schwarz schickte. */
    @Test
    fun theChannelCheckJudgesNoFilm() {
        Panel(sender, black).use { panel ->
            panel.taken = 1
            assertEquals(-1, DnaProbe.videoHeight(client(), panel.url, null) { false })
            panel.taken = 0
            assertEquals(576, DnaProbe.videoHeight(client(), panel.url, null) { false })
        }
    }

    /** Was die App nebenbei holt, gibt die Verbindung her, bevor die Anfrage des Zuschauers hinausgeht. Er bekommt gleich beim ersten Mal den Sender. */
    @Test
    fun whatRunsAsideMakesRoomForTheViewer() {
        Panel(sender, black).use { panel ->
            val http = client().newBuilder().addInterceptor(ProviderTls).build()
            val aside = ProviderTls.aside(http)
            fun open(client: OkHttpClient) = client.newCall(okhttp3.Request.Builder().url(panel.url).build()).execute()
            val preview = open(aside)
            preview.body.source().readByteArray(1_000)
            assertEquals(1, panel.senders.get())
            val watched = open(http)
            assertNull("die Vorschau ist getrennt", runCatching { while (true) preview.body.source().readByteArray(64 * 1024) }.getOrNull())
            // Das Trennen kommt beim Anbieter einen Augenblick später an.
            val first = runCatching { SenderCheck.admit(panel.url, watched.body.byteStream()) }
            watched.close()
            if (first.isFailure) { Thread.sleep(700); open(http).use { SenderCheck.admit(panel.url, it.body.byteStream()) } }
            assertEquals("die Vorschau kommt nicht gleich wieder", IOException::class.java, runCatching { open(aside) }.exceptionOrNull()?.javaClass)
            // Nächste Folge: Der alte Player schließt erst, wenn der neue schon offen ist. Die Verbindung gehört dem neuen.
            ProviderTls.viewerCame("alt")
            ProviderTls.viewerCame("neu")
            ProviderTls.viewerLeft("alt")
            assertEquals(IOException::class.java, runCatching { open(aside) }.exceptionOrNull()?.javaClass)
            // Zurück in der Liste läuft sie sofort wieder.
            ProviderTls.viewerLeft("neu")
            open(aside).close()
        }
    }

    @Test
    fun theAccountIsFoundInTheAddress() {
        assertEquals("http://a.test:8080/player_api.php?username=n&password=p", SenderCheck.account("http://a.test:8080/live/n/p/12.ts").toString())
        assertEquals("https://a.test/player_api.php?username=n&password=p", SenderCheck.account("https://a.test/n/p/12").toString())
        assertNull(SenderCheck.account("http://a.test/hls/sender/index.m3u8"))
        assertNull(SenderCheck.account("http://a.test/stream.ts"))
    }
}
