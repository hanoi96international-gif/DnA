package de.ayutv.player.dna.engine

import com.sun.net.httpserver.HttpServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

/** HLS in eine Datei: Aufnahmen und Downloads. Geprüft wird, was der eigene TS-Leser in der Datei findet. */
class HlsCopyTest {
    private fun file(path: String) = javaClass.getResourceAsStream("/dna/hls/$path")?.readBytes()

    private val pool = Executors.newCachedThreadPool()
    private val asked = java.util.concurrent.ConcurrentHashMap<String, Int>()
    /** Pfad, wievielte Anfrage danach, Inhalt aus den Testdaten → Antwort (null = 404). */
    @Volatile private var answer: (String, Int, ByteArray?) -> ByteArray? = { _, _, data -> data }
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = pool
        createContext("/") { ex ->
            val name = ex.requestURI.path.removePrefix("/")
            val data = answer(name, asked.merge(name, 1, Int::plus)!!, file(name))
            if (data == null) ex.sendResponseHeaders(404, -1) else {
                ex.sendResponseHeaders(200, data.size.toLong())
                ex.responseBody.write(data)
            }
            ex.close()
        }
        start()
    }
    private val base = "http://127.0.0.1:${server.address.port}"
    private val http = OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).build()
    private val out = ByteArrayOutputStream()

    @After
    fun close() {
        server.stop(0)
        pool.shutdownNow()
    }

    private fun copier(running: () -> Boolean = { true }) = HlsCopy(http, "test", audioLanguage = { "de" }, running = running)

    private fun HlsCopy.all(path: String) {
        try {
            open("$base/$path") { b, o, l -> out.write(b, o, l) }
            while (step()) Unit
        } finally {
            close()
        }
    }

    private class Read(val tracks: List<Track>, val samples: List<Sample>) {
        fun of(kind: Kind) = samples.filter { it.track.codec.kind == kind }
    }

    private fun read(data: ByteArray = out.toByteArray()): Read {
        assertEquals("keine ganzen Pakete", 0, data.size % 188)
        assertTrue("kein TS", data.indices.step(188).all { data[it] == 0x47.toByte() })
        var tracks = emptyList<Track>()
        val samples = ArrayList<Sample>()
        TsDemuxer(object : TsDemuxer.Output {
            override fun onTracks(tracks_: List<Track>) { tracks = tracks_ }
            override fun onSample(sample: Sample) { samples += sample }
        }).run { feed(data, 0, data.size); flush() }
        return Read(tracks, samples)
    }

    private fun check(pictures: Int, sound: Boolean = true) {
        val r = read()
        val video = r.of(Kind.VIDEO)
        assertEquals("Bilder", pictures, video.size)
        assertEquals("doppelte Bilder", pictures, video.map { it.timeUs }.toSet().size)
        assertTrue("kein Schlüsselbild am Anfang", video.first().keyframe)
        val audio = r.of(Kind.AUDIO)
        if (!sound) return assertEquals(0, audio.size)
        assertEquals("doppelter Ton", audio.size, audio.map { it.timeUs }.toSet().size)
        assertTrue("Ton hat Lücken", audio.zipWithNext().all { (a, b) -> b.timeUs - a.timeUs in 1..30_000 })
        assertTrue("nur ${audio.size} Ton-Rahmen", abs(audio.size * 1024 * 1_000_000L / 48_000 - pictures * 40_000L) < 300_000)
        assertTrue("Ton neben dem Bild", abs(audio.first().timeUs - video.first().timeUs) < 250_000)
        assertEquals(listOf("deu"), r.tracks.filter { it.codec.kind == Kind.AUDIO }.map { it.language })
    }

    /** Ton in eigenen Teilen (öffentliche Sender): Die Windows-Aufnahme war bis 0.74.6 stumm. */
    @Test
    fun soundFromItsOwnListIsInTheFile() {
        for (kind in listOf("ts", "mp4")) {
            out.reset()
            val copy = copier()
            copy.all("$kind/master.m3u8")
            assertTrue(copy.finished)
            assertEquals(1f, copy.progress, 0.01f)
            check(pictures = 300)
        }
    }

    /** Bild und Ton bleiben Bit für Bit, wie sie kamen. */
    @Test
    fun nothingIsChanged() {
        copier().all("mp4/master.m3u8")
        val copied = read()
        val original = ArrayList<Sample>()
        for (n in 0..2) {
            val d = Mp4Demuxer(SourceReader(ArrayByteSource(file("mp4/init_0.mp4")!! + file("mp4/bild_$n.m4s")!!)))
            d.init()
            while (true) original += d.read() ?: break
        }
        val video = copied.of(Kind.VIDEO)
        for ((a, b) in original.zip(video)) {
            // Davor stehen der Trenner und bei Schlüsselbildern die Kopfdaten.
            assertArrayEquals(a.data, b.data.copyOfRange(b.data.size - a.data.size, b.data.size))
            assertEquals(a.keyframe, b.keyframe)
            assertEquals(a.timeUs - original.first().timeUs, b.timeUs - video.first().timeUs, 20)
        }
    }

    private fun assertEquals(a: Long, b: Long, within: Long) = assertTrue("$a statt $b", abs(a - b) <= within)

    /** Fertiges TS geht unverändert durch. */
    @Test
    fun plainSegmentsAreCopied() {
        copier().all("ts/bild.m3u8")
        assertArrayEquals(file("ts/bild_0.ts")!! + file("ts/bild_1.ts")!! + file("ts/bild_2.ts")!!, out.toByteArray())
    }

    @Test
    fun encryptedSegments() {
        val key = ByteArray(16) { (it * 7).toByte() }
        fun iv(n: Int) = ByteArray(16).also { it[15] = n.toByte() }
        answer = { name, _, data ->
            when {
                name == "ts/schluessel" -> key
                name.endsWith("bild.m3u8") -> String(data!!).replace("#EXTINF:4.000000,\nbild_0", "#EXT-X-KEY:METHOD=AES-128,URI=\"schluessel\"\n#EXTINF:4.000000,\nbild_0").toByteArray()
                name.endsWith(".ts") -> Cipher.getInstance("AES/CBC/PKCS5Padding").run {
                    init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv(name.substringAfter('_')[0] - '0')))
                    doFinal(data!!)
                }
                else -> data
            }
        }
        copier().all("ts/bild.m3u8")
        assertArrayEquals(file("ts/bild_0.ts")!! + file("ts/bild_1.ts")!! + file("ts/bild_2.ts")!!, out.toByteArray())
    }

    /** Störung mitten im Film: Neu geöffnet geht es beim nächsten Teil weiter, nichts fehlt, nichts ist doppelt. */
    @Test
    fun continuesAfterAnInterruption() {
        for (path in listOf("ts/bild.m3u8", "ts/master.m3u8", "mp4/master.m3u8")) {
            out.reset()
            asked.clear()
            var broken = true
            answer = { name, _, data -> data.takeUnless { broken && name.contains("bild_1") } }
            val copy = copier()
            assertTrue(runCatching { copy.all(path) }.exceptionOrNull() is IOException)
            assertEquals(0L, copy.position)
            broken = false
            copy.all(path)
            assertTrue(copy.finished)
            runCatching { check(pictures = 300, sound = path != "ts/bild.m3u8") }.onFailure { throw AssertionError("$path: ${it.message}", it) }
        }
    }

    /** Download nach einem Neustart der App: [HlsCopy.position] genügt. */
    @Test
    fun continuesWhereAnEarlierRunStopped() {
        val copy = copier()
        copy.position = 0
        copy.all("ts/bild.m3u8")
        assertArrayEquals(file("ts/bild_1.ts")!! + file("ts/bild_2.ts")!!, out.toByteArray())
        assertFalse(asked.containsKey("ts/bild_0.ts"))
    }

    /** Live rückt die Liste nach; ein Teil, der beim Anbieter fehlt, wird ausgelassen. */
    @Test
    fun liveListMovesOn() {
        fun list(from: Int, names: List<String>, end: Boolean = false) =
            ("#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:$from\n" + names.joinToString("") { "#EXTINF:4,\n$it\n" } + if (end) "#EXT-X-ENDLIST\n" else "").toByteArray()
        answer = { name, n, data ->
            if (name != "ts/bild.m3u8") data else when (n) {
                1 -> list(7, listOf("bild_0.ts"))
                2 -> list(7, listOf("bild_0.ts", "weg.ts"))
                else -> list(8, listOf("weg.ts", "bild_2.ts"), end = true)
            }
        }
        copier().all("ts/bild.m3u8")
        assertArrayEquals(file("ts/bild_0.ts")!! + file("ts/bild_2.ts")!!, out.toByteArray())
    }

    /** Die Uhr des Senders beginnt neu: In der Datei läuft sie weiter. */
    @Test
    fun clockKeepsRunning() {
        answer = { name, _, data ->
            if (name != "ts/bild.m3u8") data
            else "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXTINF:4,\nbild_1.ts\n#EXT-X-DISCONTINUITY\n#EXTINF:4,\nbild_0.ts\n#EXTINF:4,\nbild_1.ts\n#EXT-X-ENDLIST\n".toByteArray()
        }
        copier().all("ts/bild.m3u8")
        val times = read().of(Kind.VIDEO).map { it.timeUs }.sorted()
        // Das letzte Bild vor dem Neubeginn: Ob es vollständig ist, kann der Leser dort nicht wissen.
        assertEquals(299, times.size)
        assertEquals(299, times.toSet().size)
        assertTrue(times.zipWithNext().all { (a, b) -> b - a < 100_000 })
    }

    /** Beendet: hört auf, auch wenn der Sender nichts mehr schickt. */
    @Test
    fun stopsWhenAsked() {
        answer = { name, _, data -> if (name == "ts/bild.m3u8") "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXTINF:4,\nbild_0.ts\n".toByteArray() else data }
        val until = System.nanoTime() + 1_500_000_000
        val copy = copier { System.nanoTime() < until }
        copy.all("ts/bild.m3u8")
        assertFalse(copy.finished)
        assertTrue(System.nanoTime() - until < 2_000_000_000)
        assertArrayEquals(file("ts/bild_0.ts"), out.toByteArray())
    }

    /** Zugang abgelaufen: Die Liste antwortet nicht mehr. Das muss auffallen, sonst liefe die Aufnahme ohne Inhalt weiter. */
    @Test
    fun expiredListIsAnError() {
        answer = { name, n, data -> if (name != "ts/bild.m3u8") data else if (n == 1) "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXTINF:4,\nbild_0.ts\n".toByteArray() else null }
        val e = runCatching { copier().all("ts/bild.m3u8") }.exceptionOrNull()
        assertTrue("$e", e is IOException)
    }

    @Test
    fun recognizesAList() {
        assertTrue(HlsCopy.isList("#EXTM3U\n".toByteArray(), 8))
        assertTrue(HlsCopy.isList("\uFEFF#EXTM3U".toByteArray(), 10))
        assertFalse(HlsCopy.isList(ByteArray(188) { 0x47 }, 188))
        assertFalse(HlsCopy.isList("#EXT".toByteArray(), 4))
    }

    @Test
    fun aacHead() {
        // AAC-LC, 48 kHz, Stereo; Rahmen mit 100 Byte.
        assertArrayEquals(byteArrayOf(-1, 0xF1.toByte(), 0x4C, 0x80.toByte(), 13, 0x7F, 0xFC.toByte()), TsWriter.adtsHead(byteArrayOf(0x11, 0x90.toByte()), 100))
        // HE-AAC mit 24 kHz im Kern: Der Kopf nennt den Kern (AAC-LC, 24 kHz).
        val he = TsWriter.adtsHead(byteArrayOf(0x2B, 0x11, 0x88.toByte(), 0), 100)
        assertEquals(1, (he[2].toInt() and 0xC0) shr 6)
        assertEquals(6, (he[2].toInt() and 0x3C) shr 2)
    }
}
