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

    private open class Collect : DnaReader.Sink {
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
        override fun onEnded(gen: Int) { ended = true; finished.countDown() }
        override fun onBroken(message: String, gen: Int) { broken = message; finished.countDown() }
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

    /**
     * TS-Film auf einem Server ohne Range: Die Dauer steht nur am Ende. Früher lud die App dafür die ganze Datei, bevor das
     * erste Bild kam – ein Film mit mehreren GB fing nie an.
     */
    @Test
    fun tsFilmWithoutRangeStartsAtOnce() {
        val part = resource("h264_aac.ts")
        // 64 MB: der Anfang echt, dahinter Füllpakete (PID 0x1FFF). Ausgeliefert wird nur gezählt, was wirklich gelesen wurde.
        val total = 64L * 1024 * 1024 / 188 * 188
        val fill = ByteArray(188) { 0xFF.toByte() }.also { it[0] = 0x47; it[1] = 0x1F; it[2] = 0xFF.toByte(); it[3] = 0x10 }
        val block = ByteArray(188 * 340) { fill[it % 188] }
        val sent = java.util.concurrent.atomic.AtomicLong()
        FileServer { ex, _, _ ->
            ex.sendResponseHeaders(200, total)
            ex.responseBody.write(part)
            var left = total - part.size
            while (left > 0) {
                val n = minOf(left, block.size.toLong()).toInt()
                ex.responseBody.write(block, 0, n)
                sent.addAndGet(n.toLong())
                left -= n
            }
        }.use { server ->
            val sentAtStart = java.util.concurrent.atomic.AtomicLong(-1)
            val sink = object : Collect() {
                override fun onPrepared(durationUs: Long, seekable: Boolean, live: Boolean) {
                    super.onPrepared(durationUs, seekable, live)
                    sentAtStart.set(sent.get())
                }
            }
            play(server.url("film.ts"), sink, startUs = 600_000_000)
            assertEquals(null, sink.error)
            assertEquals(false, sink.seekable)
            assertEquals(readTs(part), sink.videos().size)
            // Der Server darf bis dahin nur den Anfang los sein (plus, was in den Puffern der Leitung steckt).
            assertTrue("erst nach ${sentAtStart.get() / 1024} KB", sentAtStart.get() in 0..24L * 1024 * 1024)
        }
    }

    private fun readTs(data: ByteArray): Int {
        var videos = 0
        TsDemuxer(object : TsDemuxer.Output {
            override fun onTracks(tracks: List<Track>) = Unit
            override fun onSample(sample: Sample) { if (sample.track.codec.kind == Kind.VIDEO) videos++ }
        }).apply { feed(data, 0, data.size); flush() }
        return videos
    }

    /** Weiterschauen bei einer Datei mit Verzeichnis vorn: Dass der Server nicht springt, zeigt erst der Sprung zur Stelle. */
    @Test
    fun resumingWithoutRangeBeginsAtTheStart() {
        val film = resource("faststart.mp4")
        val all = readAll(film)
        FileServer { ex, _, _ -> ex.whole(film) }.use { server ->
            val sink = play(server.url("film.mp4"), startUs = 1_500_000)
            assertEquals(null, sink.error)
            assertTrue(sink.ended)
            // Klein genug zum Überlesen: Es geht an der Stelle weiter.
            assertTrue(sink.videos().size < all.count { it.track.codec.kind == Kind.VIDEO })
        }
        // Weit weg (40 MB Füllung vorn in den Bilddaten): nicht bis dorthin laden, sondern vorn anfangen.
        val filler = 40 * 1024 * 1024
        val mdat = String(film, Charsets.ISO_8859_1).indexOf("mdat") - 4
        val head = film.copyOf(mdat)
        var at = String(head, Charsets.ISO_8859_1).indexOf("stco")
        while (at >= 0) {
            val table = java.nio.ByteBuffer.wrap(head)
            for (i in 0 until table.getInt(at + 8)) table.putInt(at + 12 + 4 * i, table.getInt(at + 12 + 4 * i) + filler)
            at = String(head, Charsets.ISO_8859_1).indexOf("stco", at + 4)
        }
        val size = java.nio.ByteBuffer.wrap(film).getInt(mdat)
        val far = head + u32(size + filler) + "mdat".toByteArray() + ByteArray(filler) + film.copyOfRange(mdat + 8, film.size)
        FileServer { ex, _, _ -> ex.whole(far) }.use { server ->
            val sink = play(server.url("film.mp4"), startUs = 1_500_000)
            assertEquals(null, sink.error)
            assertTrue(sink.ended)
            assertEquals(false, sink.seekable)
            assertEquals(all.count { it.track.codec.kind == Kind.VIDEO }, sink.videos().size)
        }
        FileServer { ex, _, _ ->
            ex.responseHeaders.add("Accept-Ranges", "none")
            ex.whole(film)
        }.use { server ->
            val sink = play(server.url("film.mp4"), startUs = 1_500_000)
            assertTrue(sink.ended)
            assertEquals(false, sink.seekable)
            assertEquals(all.count { it.track.codec.kind == Kind.VIDEO }, sink.videos().size)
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

    /**
     * Baut eine MKV so um, wie manche Programme sie schreiben: jeder Block in einer Blockgruppe, ob Schlüsselbild oder nicht
     * steht erst dahinter. Die Bilder werden mit Füll-Einheiten auf [frameBytes] gebracht (1080p: 25–30 KB je Bild).
     */
    private fun asBlockGroups(data: ByteArray, frameBytes: Int, videoTrack: Int): ByteArray {
        fun vint(at: Int): Pair<Long, Int> {
            val first = data[at].toInt() and 0xFF
            val length = Integer.numberOfLeadingZeros(first) - 23
            var v = (first and ((1 shl (8 - length)) - 1)).toLong()
            for (i in 1 until length) v = (v shl 8) or (data[at + i].toLong() and 0xFF)
            return v to length
        }
        fun idAt(at: Int): Pair<Int, Int> {
            val length = Integer.numberOfLeadingZeros(data[at].toInt() and 0xFF) - 23
            var v = 0
            for (i in 0 until length) v = (v shl 8) or (data[at + i].toInt() and 0xFF)
            return v to length
        }
        fun element(id: String, body: ByteArray): ByteArray {
            val head = id.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            val size = java.nio.ByteBuffer.allocate(8).putLong(body.size.toLong() or (1L shl 56)).array()
            return head + size + body
        }
        /** Elemente zwischen [from] und [to]: Kennung, Anfang samt Kopf, Anfang und Ende des Inhalts. */
        fun children(from: Int, to: Int) = buildList {
            var at = from
            while (at < to) {
                val (id, idLength) = idAt(at)
                val (size, sizeLength) = vint(at + idLength)
                val body = at + idLength + sizeLength
                val end = minOf(to.toLong(), body + size).toInt()
                add(listOf(id, at, body, end))
                at = end
            }
        }
        val out = java.io.ByteArrayOutputStream()
        val (header, segment) = children(0, data.size)
        out.write(data, header[1], header[3] - header[1])
        val body = java.io.ByteArrayOutputStream()
        for ((id, at, start, end) in children(segment[2], segment[3])) when (id) {
            // Info, Spuren: unverändert. Verzeichnisse mit Stellenangaben stimmen nicht mehr: weglassen.
            0x1549A966, 0x1654AE6B -> body.write(data, at, end - at)
            0x1F43B675 -> body.write(element("1F43B675", children(start, end).fold(ByteArray(0)) { all, (child, childAt, from, to) ->
                all + if (child != 0xA3) data.copyOfRange(childAt, to) else {
                    val block = data.copyOfRange(from, to)
                    val key = block[3].toInt() and 0x80 != 0
                    block[3] = (block[3].toInt() and 0x7F).toByte()
                    val video = vint(from).first.toInt() == videoTrack
                    val fill = if (video) frameBytes - block.size else 0
                    val filler = if (fill <= 5) ByteArray(0) else
                        java.nio.ByteBuffer.allocate(fill).putInt(fill - 4).put(12).array().also { it.fill(-1, 5) }
                    element("A0", element("A1", block + filler) + if (key || !video) ByteArray(0) else element("FB", byteArrayOf(-1)))
                }
            }))
        }
        out.write(element("18538067", body.toByteArray()))
        return out.toByteArray()
    }

    /** Bilder in Blockgruppen (Kurzbericht 23.12.: 0,3 Mbit/s, eine Anfrage je Bild): Der Film kommt mit einer Anfrage aus. */
    @Test
    fun blockGroupsAreReadInOneGo() {
        val clean = resource("h264_aac_srt.mkv")
        val track = readAll(clean).first { it.track.codec.kind == Kind.VIDEO }.track.id
        val film = asBlockGroups(clean, frameBytes = 28_000, videoTrack = track)
        assertTrue("${film.size} Bytes", film.size > 1_000_000)
        val expected = readAll(clean)
        FileServer { ex, _, at -> ex.part(film, at) }.use { server ->
            val sink = play(server.url("film.mkv"))
            assertTrue(sink.broken ?: sink.error ?: "nicht am Ende", sink.ended)
            assertEquals("Anfragen", 1, server.requests.get())
            assertEquals(expected.map { Triple(it.track.id, it.timeUs, it.keyframe) }, sink.samples.map { Triple(it.track.id, it.timeUs, it.keyframe) })
        }
    }

    private fun box(type: String, vararg parts: ByteArray): ByteArray {
        val size = 8 + parts.sumOf { it.size }
        return u32(size) + type.toByteArray(Charsets.ISO_8859_1) + parts.fold(ByteArray(0)) { a, b -> a + b }
    }

    private fun u32(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())

    /**
     * Fragmentierte MP4 mit einem Fragment je Probe (so schreiben manche Werkzeuge beim Mitschneiden): Kopf aus [head], dann
     * [frames] Bilder zu je [frameBytes], jedes zehnte ein Schlüsselbild, dazu je Bild ein Tonstück und am Ende das Verzeichnis.
     */
    private fun fragmentPerFrame(head: ByteArray, frames: Int, frameBytes: Int): ByteArray {
        val moovAt = String(head, Charsets.ISO_8859_1).indexOf("moov") - 4
        val moovEnd = moovAt + (0 until 4).fold(0) { v, i -> (v shl 8) or (head[moovAt + i].toInt() and 0xFF) }
        val tracks = Mp4Demuxer(SourceReader(ArrayByteSource(head))).init().tracks
        val video = tracks.first { it.codec.kind == Kind.VIDEO }.id
        val audio = tracks.first { it.codec.kind == Kind.AUDIO }.id
        val out = java.io.ByteArrayOutputStream()
        out.write(head, 0, moovEnd)
        val index = java.io.ByteArrayOutputStream()
        var entries = 0
        fun fragment(track: Int, time: Int, key: Boolean, data: ByteArray) {
            fun moof(dataOffset: Int) = box("moof", box("mfhd", u32(0), u32(1)), box("traf",
                box("tfhd", u32(0x020000), u32(track)), box("tfdt", u32(0), u32(time)),
                box("trun", u32(0x000701), u32(1), u32(dataOffset), u32(512), u32(data.size), u32(if (key) 0 else 0x10000))))
            if (track == video && key) { index.write(u32(time) + u32(out.size()) + byteArrayOf(1, 1, 1)); entries++ }
            out.write(moof(moof(0).size + 8))
            out.write(box("mdat", data))
        }
        for (i in 0 until frames) {
            val key = i % 10 == 0
            fragment(video, i * 512, key, u32(frameBytes - 4) + byteArrayOf(if (key) 0x65 else 0x41) + ByteArray(frameBytes - 5) { 0x5A })
            fragment(audio, i * 1024, true, ByteArray(300) { 0x21 })
        }
        val tfra = box("tfra", u32(0), u32(video), u32(0), u32(entries), index.toByteArray())
        out.write(box("mfra", tfra, box("mfro", u32(0), u32(8 + tfra.size + 16))))
        return out.toByteArray()
    }

    /**
     * Nach jedem Fragment sprang der Leser zurück zum Kopf des Datenblocks: bei einem Fragment je Bild eine Anfrage je Bild. Über
     * den Proxy kam so ein Film nie ins Laufen. Dazu fehlten ihm Länge und Spulen.
     */
    @Test
    fun fragmentsAreReadInOneGo() {
        val film = fragmentPerFrame(resource("frag.mp4"), frames = 60, frameBytes = 28_000)
        val all = readAll(film)
        assertEquals(60, all.count { it.track.codec.kind == Kind.VIDEO })
        assertEquals(60, all.count { it.track.codec.kind == Kind.AUDIO })
        FileServer { ex, _, at -> ex.part(film, at) }.use { server ->
            val sink = play(server.url("film.mp4"))
            assertTrue(sink.broken ?: sink.error ?: "nicht am Ende", sink.ended)
            // Anfang, Verzeichnis am Ende, Film.
            assertTrue("${server.requests.get()} Anfragen", server.requests.get() <= 3)
            assertEquals(120, sink.samples.size)
            assertEquals(true, sink.seekable)
        }
        val demuxer = Mp4Demuxer(SourceReader(ArrayByteSource(film)))
        assertTrue(demuxer.init().durationUs > 0)
        val videos = all.filter { it.track.codec.kind == Kind.VIDEO }
        val landed = demuxer.seek(videos[37].timeUs)
        assertEquals(videos[30].timeUs, landed)
        val first = demuxer.read()!!
        assertEquals(videos[30].timeUs, first.timeUs)
        assertTrue(first.keyframe)
    }

    /** RealMedia & Co.: sofort sagen, dass es nicht geht, statt den Film als MPEG-TS herunterzuladen. */
    @Test
    fun foreignFormatIsNamedAtOnce() {
        val film = ".RMF".toByteArray() + ByteArray(3_000_000)
        FileServer { ex, _, at -> ex.part(film, at) }.use { server ->
            val sink = play(server.url("film.rm"))
            assertEquals("Dateiformat RealMedia nicht unterstützt", sink.error)
            assertEquals(1, server.requests.get())
        }
        assertEquals("WMV", DnaReader.foreignFormat(String(byteArrayOf(0x30, 0x26, 0xB2.toByte(), 0x75, 0x8E.toByte(), 0x66, 0xCF.toByte(), 0x11), Charsets.ISO_8859_1)))
        assertNull(DnaReader.foreignFormat("G@\u0000\u0010"))
    }

    /** Nennt das Verzeichnis nur den Anfang (der Rest steckt in Fragmenten), ist dessen Dauer nicht die des Films. */
    @Test
    fun durationOfTheFirstFragmentIsNotTheFilm() {
        val data = resource("hybrid_frag.mp4")
        val lastUs = readAll(data).maxOf { it.timeUs }
        val durationUs = Mp4Demuxer(SourceReader(ArrayByteSource(data))).init().durationUs
        assertTrue("$durationUs µs, letzte Probe $lastUs µs", durationUs <= 0 || durationUs >= lastUs)
    }

    /** MKV ohne Länge und Verzeichnis (Mitschnitt): Die Länge ergibt sich aus dem letzten Cluster, Spulen landet nicht am Anfang. */
    @Test
    fun mkvWithoutDurationCanSeek() {
        val data = resource("h264_aac_srt.mkv")
        fun replace(from: ByteArray, to: ByteArray) {
            for (i in 0..data.size - from.size) if (from.indices.all { data[i + it] == from[it] }) to.copyInto(data, i)
        }
        replace(byteArrayOf(0x44, 0x89.toByte(), 0x88.toByte()), byteArrayOf(0xEC.toByte(), 0x89.toByte(), 0))
        replace(byteArrayOf(0x1C, 0x53, 0xBB.toByte(), 0x6B), byteArrayOf(0x1C, 0x53, 0xBB.toByte(), 0x6A))
        val demuxer = MkvDemuxer(SourceReader(ArrayByteSource(data)))
        val info = demuxer.init()
        assertTrue("${info.durationUs}", info.durationUs > 0)
        assertTrue(info.seekable)
        val expected = readAll(resource("h264_aac_srt.mkv"))
        val samples = generateSequence { demuxer.read() }.toList()
        assertEquals(expected.map { it.track.id to it.timeUs }, samples.map { it.track.id to it.timeUs })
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
