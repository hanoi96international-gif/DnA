package de.ayutv.player.dna.engine

import com.sun.net.httpserver.HttpServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/** HLS lesen: Ton in eigenen Listen (TS, fMP4, reines AAC), jeder Abschnitt genau einmal, Live mit nachrückender Liste. */
class HlsReaderTest {
    private val clock = SenderCheck.clock

    /**
     * Zwischen zwei Tests vergeht für [SenderCheck] eine Minute, wie auf einem langsamen Rechner: Dasselbe Bild von einem anderen Server ist trotzdem kein
     * Ersatzfilm. Was er sich gemerkt hat, bleibt deshalb absichtlich stehen.
     */
    @Before fun later() { minutes++; val add = minutes * 60_000L; SenderCheck.clock = { clock() + add } }
    @After fun clean() { SenderCheck.clock = clock }

    private companion object { var minutes = 0 }

    private fun file(path: String) = javaClass.getResourceAsStream("/dna/hls/$path")?.readBytes()

    private class Collect : DnaReader.Sink {
        val samples = CopyOnWriteArrayList<Sample>()
        @Volatile var tracks: List<Track> = emptyList()
        val finished = CountDownLatch(1)
        @Volatile var error: String? = null
        override fun alive(gen: Int) = finished.count > 0
        override fun onPrepared(durationUs: Long, seekable: Boolean, live: Boolean) = Unit
        override fun onTracks(tracks: List<Track>) { this.tracks = tracks }
        override fun onSample(sample: Sample, gen: Int) { samples += sample }
        override fun onEnded(gen: Int) = finished.countDown()
        override fun onError(message: String, fatal: Boolean) { error = message; finished.countDown() }
        override fun onInfo(text: String) = Unit
        override fun onReconnect() = Unit
        override fun awaitRoom(gen: Int, limitUs: Long) = Unit
        override val lastMediaUs: Long get() = 0
        fun of(kind: Kind) = samples.filter { it.track.codec.kind == kind }
    }

    /** Server für die Testströme; [change] darf jede Antwort ersetzen (Pfad, wievielte Anfrage danach), null = 404. */
    private fun play(path: String, startUs: Long = 0, change: (String, Int, ByteArray?) -> ByteArray? = { _, _, data -> data }): Pair<Collect, Map<String, AtomicInteger>> {
        val asked = ConcurrentHashMap<String, AtomicInteger>()
        val pool = Executors.newCachedThreadPool()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = pool
            createContext("/") { ex ->
                val name = ex.requestURI.path.removePrefix("/")
                val data = change(name, asked.getOrPut(name) { AtomicInteger() }.incrementAndGet(), file(name))
                if (data == null) ex.sendResponseHeaders(404, -1) else {
                    ex.sendResponseHeaders(200, data.size.toLong())
                    ex.responseBody.write(data)
                }
                ex.close()
            }
            start()
        }
        val sink = Collect()
        val http = OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).build()
        val reader = DnaReader(http, DnaReader.Config(audioLanguage = { "de" }), sink)
        reader.open("http://127.0.0.1:${server.address.port}/$path", null, null, live = false)
        reader.start(1, startUs, true) { _, block -> block() }
        val done = sink.finished.await(25, TimeUnit.SECONDS)
        reader.close()
        server.stop(0)
        pool.shutdownNow()
        assertTrue("wird nicht fertig", done)
        return sink to asked
    }

    /** Bild und Ton vollständig, jede Probe einmal, zusammen eingereiht und auf derselben Uhr. */
    private fun check(sink: Collect, pictures: Int = 300, soundUs: Long = 12_000_000) {
        assertNull(sink.error)
        val video = sink.of(Kind.VIDEO)
        val audio = sink.of(Kind.AUDIO)
        assertEquals("Bilder", pictures, video.size)
        assertEquals("doppelte Bilder", pictures, video.map { it.timeUs }.toSet().size)
        assertEquals("doppelter Ton", audio.size, audio.map { it.timeUs }.toSet().size)
        assertTrue("Ton rückwärts", audio.zipWithNext().all { (a, b) -> b.timeUs > a.timeUs })
        assertTrue("Ton hat Lücken", audio.zipWithNext().all { (a, b) -> b.timeUs - a.timeUs < 30_000 })
        assertTrue("nur ${audio.size} Ton-Rahmen", audio.size * 1024 * 1_000_000L / 48_000 in soundUs - 300_000..soundUs + 300_000)
        assertTrue("Ton beginnt ${audio.first().timeUs - video.first().timeUs} µs neben dem Bild", abs(audio.first().timeUs - video.first().timeUs) < 250_000)
        var newest = Long.MIN_VALUE
        for (s in sink.samples) if (s.track.codec.kind == Kind.VIDEO) newest = maxOf(newest, s.timeUs) else {
            assertTrue("Ton ${s.timeUs} weit hinter dem Bild $newest", newest - s.timeUs < 700_000)
        }
        assertEquals(listOf("deu"), sink.tracks.filter { it.codec.kind == Kind.AUDIO }.map { it.language })
        assertEquals(sink.tracks.first { it.codec.kind == Kind.AUDIO }, audio.first().track)
        assertEquals(1, sink.tracks.count { it.codec.kind == Kind.VIDEO })
    }

    @Test
    fun soundFromItsOwnList() {
        for (kind in listOf("ts", "mp4")) {
            val (sink, asked) = play("$kind/master.m3u8")
            check(sink)
            assertTrue("mehrfach geladen: $asked", asked.values.all { it.get() == 1 })
            assertTrue("falsche Sprache geladen: $asked", asked.keys.none { it.startsWith("$kind/en") })
        }
    }

    /** Ohne eigene Tonliste: Der erste Abschnitt kam bis 0.74.3 doppelt. */
    @Test
    fun everySegmentOnce() {
        val (sink, asked) = play("ts/bild.m3u8")
        assertEquals(300, sink.of(Kind.VIDEO).size)
        assertEquals(300, sink.of(Kind.VIDEO).map { it.timeUs }.toSet().size)
        assertTrue("$asked", asked.values.all { it.get() == 1 })
    }

    @Test
    fun seekingKeepsSoundAndPictureTogether() {
        for (kind in listOf("ts", "mp4")) {
            val (sink, _) = play("$kind/master.m3u8", startUs = 5_000_000)
            check(sink, pictures = 200, soundUs = 8_000_000)
            assertTrue("${sink.samples.first().timeUs}", abs(sink.samples.first().timeUs - 4_000_000) < 200_000)
        }
    }

    /** Reine AAC-Abschnitte mit der Zeit im ID3-Kopf (Apple-Aufteilung). */
    @Test
    fun plainAacWithTimeStamp() {
        val (sink, _) = play("ts/master.m3u8") { name, _, data ->
            if (name.startsWith("ts/de_") && data != null) plainAac(data) else data
        }
        check(sink)
    }

    private fun plainAac(ts: ByteArray): ByteArray {
        val frames = ArrayList<Sample>()
        TsDemuxer(object : TsDemuxer.Output {
            override fun onTracks(tracks: List<Track>) = Unit
            override fun onSample(sample: Sample) { frames += sample }
        }).run { feed(ts); flush() }
        val owner = "com.apple.streaming.transportStreamTimestamp\u0000".toByteArray(Charsets.ISO_8859_1)
        val stamp = frames.first().timeUs * 9 / 100
        val body = owner + ByteArray(8) { (stamp shr (56 - 8 * it)).toByte() }
        val frame = "PRIV".toByteArray() + byteArrayOf(0, 0, 0, body.size.toByte(), 0, 0) + body
        var out = "ID3".toByteArray() + byteArrayOf(4, 0, 0, 0, 0, 0, frame.size.toByte()) + frame
        for (f in frames) {
            val config = f.audio!!.config!!
            val profile = ((config[0].toInt() and 0xFF) shr 3) - 1
            val rate = ((config[0].toInt() and 7) shl 1) or ((config[1].toInt() and 0x80) shr 7)
            val channels = (config[1].toInt() shr 3) and 0x0F
            val size = f.data.size + 7
            out += byteArrayOf(
                0xFF.toByte(), 0xF1.toByte(), ((profile shl 6) or (rate shl 2) or (channels shr 2)).toByte(),
                (((channels and 3) shl 6) or (size shr 11)).toByte(), (size shr 3).toByte(), (((size and 7) shl 5) or 0x1F).toByte(), 0xFC.toByte(),
            ) + f.data
        }
        return out
    }

    /** Tonliste nicht erreichbar oder ein Abschnitt weg: Das Bild läuft trotzdem durch. */
    @Test
    fun missingSoundNeverStopsThePicture() {
        val (without, _) = play("ts/master.m3u8") { name, _, data -> data.takeIf { name != "ts/de.m3u8" } }
        assertNull(without.error)
        assertEquals(300, without.of(Kind.VIDEO).size)
        assertEquals(0, without.of(Kind.AUDIO).size)
        val (hole, _) = play("mp4/master.m3u8") { name, _, data -> data.takeIf { name != "mp4/de_1.m4s" } }
        assertNull(hole.error)
        assertEquals(300, hole.of(Kind.VIDEO).size)
        assertTrue(hole.of(Kind.AUDIO).last().timeUs > 11_000_000)
    }

    /** Der Server der Tonliste antwortet nie: Einmal warten, dann läuft das Bild ohne ihn weiter. */
    @Test
    fun hangingSoundServerIsLeftAlone() {
        for (name in listOf("ts/de.m3u8", "ts/de_1.ts")) {
            val started = System.nanoTime()
            val (sink, asked) = play("ts/master.m3u8") { asked, _, data -> if (asked == name) Thread.sleep(20_000); data }
            val seconds = (System.nanoTime() - started) / 1_000_000_000.0
            assertNull(sink.error)
            assertEquals(300, sink.of(Kind.VIDEO).size)
            assertEquals("$name: $asked", 1, asked[name]!!.get())
            assertTrue("$name: dauerte $seconds s", seconds < 9)
        }
    }

    /** Live: Listen rücken nach, die Tonliste einen Abschnitt später als die des Bildes. */
    @Test
    fun liveListsMoveOn() {
        fun window(text: ByteArray?, segments: Int, done: Boolean): ByteArray {
            val lines = String(text!!).lines().filterNot { it.contains("PLAYLIST-TYPE") || it.contains("ENDLIST") || it.isEmpty() }
            val at = lines.withIndex().filter { it.value.startsWith("#EXTINF") }.map { it.index }
            return (lines.take(at.getOrElse(segments) { lines.size }) + if (done) listOf("#EXT-X-ENDLIST") else emptyList()).joinToString("\n").toByteArray()
        }
        val (sink, _) = play("ts/master.m3u8") { name, n, data ->
            when (name) {
                "ts/bild.m3u8" -> window(data, segments = n + 1, done = n >= 3)
                "ts/de.m3u8" -> window(data, segments = n, done = n >= 5)
                else -> data
            }
        }
        check(sink)
    }

    /** Live fehlt ein Abschnitt beim Anbieter: mit dem nächsten weiter, statt 10 s zu warten und den Sender neu zu starten. */
    @Test
    fun missingLiveSegmentIsSkipped() {
        val list = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXTINF:4,\nbild_0.ts\n#EXTINF:4,\nweg.ts\n#EXTINF:4,\nbild_2.ts\n"
        val started = System.nanoTime()
        val (sink, asked) = play("ts/bild.m3u8") { name, n, data -> if (name != "ts/bild.m3u8") data else (if (n == 1) list else "$list#EXT-X-ENDLIST\n").toByteArray() }
        assertNull(sink.error)
        assertEquals("$asked", 200, sink.of(Kind.VIDEO).size)
        assertTrue("dauerte zu lange", System.nanoTime() - started < 5_000_000_000)
    }

    /** Der Sender startet neu und zählt seine Abschnitte wieder von vorn: weiterladen statt ewig auf die alte Nummer zu warten. */
    @Test
    fun restartedNumbering() {
        val (sink, asked) = play("ts/bild.m3u8") { name, n, data ->
            if (name != "ts/bild.m3u8") data else when (n) {
                1 -> "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:900\n#EXTINF:4,\nbild_0.ts\n"
                else -> "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:0\n#EXTINF:4,\nbild_1.ts\n#EXTINF:4,\nbild_2.ts\n#EXT-X-ENDLIST\n"
            }.toByteArray()
        }
        assertNull(sink.error)
        assertEquals("$asked", 300, sink.of(Kind.VIDEO).size)
    }

    @Test
    fun choosesTheRightSoundList() {
        fun master(vararg media: String) = HlsPlaylist.parseMaster(
            "#EXTM3U\n" + media.joinToString("\n") { "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",$it" } + "\n#EXT-X-STREAM-INF:BANDWIDTH=1,AUDIO=\"a\"\nv.m3u8\n", "http://h/m.m3u8")
        fun chosen(m: HlsPlaylist.Master, language: String?) = HlsPlaylist.audioFor(m, m.variants.single(), language)?.name
        val two = master("NAME=\"en\",LANGUAGE=\"en\",DEFAULT=YES,URI=\"en.m3u8\"", "NAME=\"hör\",LANGUAGE=\"de\",CHARACTERISTICS=\"public.accessibility.describes-video\",URI=\"h.m3u8\"",
            "NAME=\"de\",LANGUAGE=\"ger\",URI=\"de.m3u8\"")
        assertEquals("de", chosen(two, "de"))
        assertEquals("en", chosen(two, "tr"))
        assertEquals("en", chosen(two, null))
        assertNull("steckt im Bild-Strom", chosen(master("NAME=\"de\",LANGUAGE=\"de\",DEFAULT=YES"), "de"))
        val plain = HlsPlaylist.parseMaster("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nv.m3u8\n", "http://h/m.m3u8")
        assertNull(HlsPlaylist.audioFor(plain, plain.variants.single(), "de"))
        // Alles in einer Datei: vom Kopf nur den Kopf laden, nicht den ganzen Film.
        val single = HlsPlaylist.parseMedia("#EXTM3U\n#EXT-X-MAP:URI=\"f.mp4\",BYTERANGE=\"826@0\"\n#EXTINF:4,\n#EXT-X-BYTERANGE:6887@826\nf.mp4\n", "http://h/m.m3u8").segments.single()
        assertEquals(826L to 0L, single.initRange)
    }
}
