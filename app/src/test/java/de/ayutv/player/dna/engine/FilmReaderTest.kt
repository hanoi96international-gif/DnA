package de.ayutv.player.dna.engine

import com.sun.net.httpserver.HttpServer
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Filme über das Netz lesen (DnaReader, HttpByteSource): Verlassen beim Verbinden, Verbindung mittendrin weg, Server ohne
 * Range, eindeutige Ablehnungen, ungewöhnlich aufgebaute oder beschädigte Dateien.
 */
class FilmReaderTest {
    private fun resource(name: String) = javaClass.getResourceAsStream("/dna/$name")!!.readBytes()

    private class Collect : DnaReader.Sink {
        val samples = CopyOnWriteArrayList<Sample>()
        val finished = CountDownLatch(1)
        @Volatile var gen = 1
        @Volatile var ended = false
        @Volatile var broken: String? = null
        @Volatile var error: String? = null
        @Volatile var seekable: Boolean? = null
        override fun alive(gen: Int) = gen == this.gen
        override fun onPrepared(durationUs: Long, seekable: Boolean, live: Boolean) { this.seekable = seekable }
        override fun onTracks(tracks: List<Track>) = Unit
        override fun onSample(sample: Sample, gen: Int) { samples += sample }
        override fun onEnded() { ended = true; finished.countDown() }
        override fun onBroken(message: String) { broken = message; finished.countDown() }
        override fun onError(message: String, fatal: Boolean) { error = message; finished.countDown() }
        override fun onInfo(text: String) = Unit
        override fun onReconnect() = Unit
        override fun awaitRoom(gen: Int, limitUs: Long) = Unit
        override val lastMediaUs: Long get() = 0
        fun videos() = samples.filter { it.track.codec.kind == Kind.VIDEO }
    }

    /** HTTP-Server mit einer Datei; [answer] entscheidet je Anfrage (Nummer ab 1, Startstelle, -1 = ohne Range). */
    private class FileServer(private val answer: (com.sun.net.httpserver.HttpExchange, Int, Long) -> Unit) : AutoCloseable {
        val requests = AtomicInteger()
        private val pool = Executors.newCachedThreadPool()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = pool
            createContext("/") { ex ->
                val at = ex.requestHeaders.getFirst("Range")?.substringAfter("bytes=")?.substringBefore('-')?.toLongOrNull() ?: -1
                runCatching { answer(ex, requests.incrementAndGet(), at) }
                ex.close()
            }
            start()
        }
        fun url(name: String) = "http://127.0.0.1:${server.address.port}/$name"
        override fun close() {
            server.stop(0)
            pool.shutdownNow()
        }
    }

    private fun com.sun.net.httpserver.HttpExchange.whole(data: ByteArray) {
        sendResponseHeaders(200, data.size.toLong())
        responseBody.write(data)
    }

    private fun com.sun.net.httpserver.HttpExchange.part(data: ByteArray, at: Long) {
        if (at < 0) return whole(data)
        if (at >= data.size) return sendResponseHeaders(416, -1)
        responseHeaders.add("Content-Range", "bytes $at-${data.size - 1}/${data.size}")
        sendResponseHeaders(206, data.size - at)
        responseBody.write(data, at.toInt(), data.size - at.toInt())
    }

    private fun play(url: String, sink: Collect = Collect(), startUs: Long = 0): Collect {
        val reader = DnaReader(OkHttpClient(), DnaReader.Config(), sink)
        reader.open(url, null, null, live = false)
        reader.start(1, startUs, true) { _, block -> block() }
        assertTrue("wird nicht fertig", sink.finished.await(20, TimeUnit.SECONDS))
        reader.close()
        return sink
    }

    /** Film verlassen, während der Server noch nicht geantwortet hat: Der Hauptthread darf nicht darauf warten. */
    @Test
    fun leavingWhileConnectingNeverBlocks() {
        val data = resource("faststart.mp4")
        ServerSocket(0, 5, java.net.InetAddress.getByName("127.0.0.1")).use { silent ->
            val accepted = CountDownLatch(1)
            val held = CopyOnWriteArrayList<java.net.Socket>()
            Thread { runCatching { while (true) { held += silent.accept(); accepted.countDown() } } }.apply { isDaemon = true; start() }
            FileServer { ex, _, at -> ex.part(data, at) }.use { server ->
                val sink = Collect()
                val reader = DnaReader(OkHttpClient(), DnaReader.Config(), sink)
                for (name in listOf("film.mp4", "film.m3u8", "film.ts")) {
                    reader.open("http://127.0.0.1:${silent.localPort}/$name", null, null, live = false)
                    reader.start(sink.gen, 0, true) { _, block -> block() }
                    assertTrue(accepted.await(5, TimeUnit.SECONDS))
                    Thread.sleep(150)
                    val before = System.nanoTime()
                    sink.gen++
                    reader.stop()
                    reader.close()
                    val ms = (System.nanoTime() - before) / 1_000_000
                    assertTrue("$name: Verlassen dauerte $ms ms", ms < 500)
                }
                // Der nächste Film läuft sofort und vollständig, ohne Reste des vorigen.
                reader.open(server.url("film.mp4"), null, null, live = false)
                reader.start(sink.gen, 0, true) { _, block -> block() }
                assertTrue(sink.finished.await(10, TimeUnit.SECONDS))
                assertTrue(sink.ended)
                assertNull(sink.error)
                assertEquals(50, sink.videos().size)
                reader.close()
            }
            held.forEach { it.close() }
        }
    }

    /** Mitten im Film ist die Datei endgültig weg: Das ist kein Filmende (sonst begänne die nächste Folge). */
    @Test
    fun lostConnectionIsNotTheEnd() {
        val data = resource("faststart.mp4")
        FileServer { ex, n, at ->
            if (n == 1) {
                ex.sendResponseHeaders(200, data.size.toLong())
                ex.responseBody.write(data, 0, data.size / 2)
                ex.responseBody.flush()
            } else if (at >= data.size / 4) ex.sendResponseHeaders(404, -1) else ex.part(data, at)
        }.use { server ->
            val sink = play(server.url("film.mp4"))
            assertFalse("als Ende gemeldet", sink.ended)
            assertTrue("${sink.broken}", sink.broken.orEmpty().contains("404"))
            assertTrue(sink.videos().isNotEmpty())
        }
    }

    /** 404/416 werden nicht wiederholt (sonst über 20 s Warten), am Dateiende wird gar nicht erst gefragt. */
    @Test
    fun finalAnswersAreNotRetried() {
        val data = resource("faststart.mp4")
        FileServer { ex, _, at -> if (at == 1000L) ex.sendResponseHeaders(416, -1) else ex.part(data, at) }.use { server ->
            val source = HttpByteSource(OkHttpClient(), server.url("film.mp4"), null)
            source.connect()
            source.seek(data.size.toLong())
            assertEquals(-1, source.read(ByteArray(10), 0, 10))
            source.abort()
            source.seek(1000)
            val before = server.requests.get()
            try {
                source.read(ByteArray(10), 0, 10)
                fail("kein Fehler")
            } catch (e: HttpByteSource.FinalHttpException) {
                assertEquals(416, e.code)
            }
            assertEquals(1, server.requests.get() - before)
            source.close()
        }
    }

    /** Server ohne Range: Der Film läuft von vorn, Spulen ist aus; ein weiter Sprung wird abgelehnt statt alles zu laden. */
    @Test
    fun serverWithoutRange() {
        // Verzeichnis (moov) am Ende, davor 2 MB Füllung (free): So weit wird nicht einfach überlesen, sondern gesprungen.
        val film = resource("h264_aac_tx3g.mp4")
        val moov = String(film, Charsets.ISO_8859_1).lastIndexOf("moov") - 4
        val filler = 2 * 1024 * 1024
        val data = film.copyOf(moov) + java.nio.ByteBuffer.allocate(filler).putInt(filler).put("free".toByteArray()).array() +
            film.copyOfRange(moov, film.size)
        FileServer { ex, _, _ -> ex.whole(data) }.use { server ->
            val sink = play(server.url("film.mp4"), startUs = 1_500_000)
            assertTrue(sink.ended)
            assertEquals(false, sink.seekable)
            assertEquals(50, sink.videos().size)
            val source = HttpByteSource(OkHttpClient(), server.url("film.mkv"), null)
            source.connect()
            source.skipLimit = 1000
            source.abort()
            source.seek(20_000)
            try {
                source.read(ByteArray(10), 0, 10)
                fail("kein Fehler")
            } catch (_: HttpByteSource.NoRangeException) {
            }
            source.close()
        }
    }

    private fun readAll(data: ByteArray): List<Sample> {
        val reader = SourceReader(ArrayByteSource(data), bufferSize = 4096)
        val demuxer = if (MkvDemuxer.sniff(data.copyOf(16))) MkvDemuxer(reader) else Mp4Demuxer(reader)
        demuxer.init()
        val out = ArrayList<Sample>()
        while (true) out += demuxer.read() ?: break
        return out
    }

    /** Erst aller Ton, dann das ganze Bild in der Datei: Gelesen werden trotzdem beide etwa gleich weit. */
    @Test
    fun badlyInterleavedMp4KeepsAudioAndVideoTogether() {
        val samples = readAll(resource("audio_first.mp4"))
        assertEquals(200, samples.count { it.track.codec.kind == Kind.VIDEO })
        assertEquals(314, samples.count { it.track.codec.kind == Kind.AUDIO })
        var video = 0L
        var audio = 0L
        var switches = 0
        samples.zipWithNext().forEach { (a, b) -> if (a.track !== b.track) switches++ }
        for (s in samples) {
            if (s.track.codec.kind == Kind.VIDEO) video = maxOf(video, s.timeUs) else audio = maxOf(audio, s.timeUs)
            assertTrue("Bild $video, Ton $audio", kotlin.math.abs(video - audio) < 13_000_000)
        }
        assertTrue("zu viele Sprünge: $switches", switches in 1..12)
    }

    /** Zählt, wie oft an eine andere Stelle gesprungen wird (jeder Sprung kann eine neue Anfrage beim Anbieter sein). */
    private class JumpCounter(data: ByteArray) : ByteSource {
        private val inner = ArrayByteSource(data)
        var jumps = 0
        override val length get() = inner.length
        override val position get() = inner.position
        override fun read(buffer: ByteArray, offset: Int, len: Int) = inner.read(buffer, offset, len)
        override fun seek(position: Long) {
            if (position != inner.position) jumps++
            inner.seek(position)
        }
        override fun close() = inner.close()
    }

    /**
     * Ton in der Datei durchweg 12 s hinter dem Bild (Kurzbericht 23.12.: Film mit 0,4 Mbit/s, nie im Vorrat): Früher war fast
     * jedes Tonstück ein eigener Sprung über die Bilddaten. Passt der Versatz in den Vorrat, wird der Reihe nach gelesen.
     */
    @Test
    fun soundFarBehindIsReadInOneGo() {
        fun read(reachBytes: Long, reachUs: Long): Pair<Int, List<Sample>> {
            val source = JumpCounter(resource("sound_behind.mp4"))
            val demuxer = Mp4Demuxer(SourceReader(source, bufferSize = 1024), reachBytes, reachUs)
            demuxer.init()
            val before = source.jumps
            return generateSequence { demuxer.read() }.toList().let { source.jumps - before to it }
        }
        val (jumps, samples) = read(1L shl 20, 30_000_000)
        val (jumpsBefore, same) = read(0, 0)
        assertTrue("Sprünge: $jumps", jumps <= 1)
        assertTrue("Sprünge ohne Reichweite: $jumpsBefore", jumpsBefore >= 20)
        assertEquals(300, samples.count { it.track.codec.kind == Kind.VIDEO })
        assertEquals(same.size, samples.size)
        // Zu weit auseinander für den Vorrat (Zeit oder Bytes): wie bisher holt die späte Spur auf.
        assertEquals(jumpsBefore, read(1L shl 20, 5_000_000).first)
        assertEquals(jumpsBefore, read(2_000, 30_000_000).first)
    }

    /** Das Verzeichnis wird am Stück geladen: am Dateiende kostet es einen Sprung hin, am Anfang keinen. */
    @Test
    fun directoryIsReadInOneGo() {
        fun jumps(name: String): Int {
            val source = JumpCounter(resource(name))
            val info = Mp4Demuxer(SourceReader(source, bufferSize = 256)).init()
            assertTrue(info.tracks.isNotEmpty())
            return source.jumps
        }
        assertEquals(0, jumps("faststart.mp4"))
        assertEquals(1, jumps("h264_aac_tx3g.mp4"))
    }

    /** Mitten im Verzeichnis abgeschnitten: kein Absturz, sondern eine klare Meldung oder die Spuren, die noch ganz da sind. */
    @Test
    fun cutOffDirectoryIsHandled() {
        val data = resource("faststart.mp4")
        for (size in listOf(200, 1_000, 2_500)) {
            try {
                Mp4Demuxer(SourceReader(ArrayByteSource(data.copyOf(size)))).init()
            } catch (e: java.io.IOException) {
                // erwartet
            }
        }
    }

    /** Versetzter Ton (leerer Abschnitt in der Edit-List): beginnt 1,5 s nach dem Bild. */
    @Test
    fun emptyEditDelaysTheTrack() {
        val samples = readAll(resource("late_audio.mp4"))
        val audio = samples.filter { it.track.codec.kind == Kind.AUDIO }.minOf { it.timeUs }
        val video = samples.filter { it.track.codec.kind == Kind.VIDEO }.minOf { it.timeUs }
        assertTrue("Ton ab $audio", audio in 1_350_000..1_600_000)
        assertTrue("Bild ab $video", video in 0..100_000)
    }

    /** Anfang im Inhaltsverzeichnis, Rest in Fragmenten: kein Bild fehlt, Reihenfolge stimmt. */
    @Test
    fun hybridFragmentedMp4IsComplete() {
        val samples = readAll(resource("hybrid_frag.mp4"))
        val video = samples.filter { it.track.codec.kind == Kind.VIDEO }
        assertEquals(50, video.size)
        assertEquals(50, video.map { it.timeUs }.toSet().size)
        assertTrue(video.first().keyframe)
        assertEquals(88, samples.count { it.track.codec.kind == Kind.AUDIO })
    }

    /** Beschädigte Stelle in einer MKV: Der Rest des Films läuft weiter. */
    @Test
    fun damagedMkvContinuesAtNextCluster() {
        val clean = resource("h264_aac_srt.mkv")
        val whole = readAll(clean).filter { it.track.codec.kind == Kind.VIDEO }
        val damaged = clean.copyOf()
        // Lücke aus Nullen, wie sie abgebrochene Übertragungen hinterlassen – mitten im ersten Cluster.
        for (i in 15_000 until 20_000) damaged[i] = 0
        val video = readAll(damaged).filter { it.track.codec.kind == Kind.VIDEO }
        assertEquals("letztes Bild fehlt", whole.last().timeUs, video.last().timeUs)
        assertTrue("${video.size} von ${whole.size}", video.size >= whole.size / 2)
    }

    /** H.264 mit 10 Bit wird erkannt (das kann kaum ein Decoder im Gerät). */
    @Test
    fun h264HighTenIsRecognised() {
        val first = readAll(resource("h264_10bit.mkv")).first()
        val config = VideoConfig.forTrack(first.track, first.data)!!
        assertEquals(10, config.bitDepth)
        assertTrue(config.h264HighProfile)
        val normal = readAll(resource("h264_aac_srt.mkv")).first { it.track.codec.kind == Kind.VIDEO }
        assertFalse(VideoConfig.forTrack(normal.track, normal.data)!!.h264HighProfile)
    }

    /** Eine leere oder zu kurze Spur gilt als „fast nichts“, auch nach dem Spulen. */
    @Test
    fun starvedTrackKeepsReading() {
        assertTrue(trackStarved(null, 0))
        assertTrue(trackStarved(61_000_000, 60_000_000))
        assertFalse(trackStarved(65_000_000, 60_000_000))
    }
}
