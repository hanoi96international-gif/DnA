package de.ayutv.player.dna.engine

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * DNA Engine, Leser für AVI: echte Dateien aus ffmpeg (XviD mit B-Bildern und MP3, DivX 3 mit AC-3, H.264 mit PCM), dieselben
 * beschädigt, und selbst gebaute für das, was nur alte Programme schrieben. Geprüft: jedes Bild da, Anzeigezeiten lückenlos,
 * Ton und Bild zusammen, Spulen auch ohne Verzeichnis.
 */
class AviDemuxerTest {
    private class Film(val info: ContainerDemuxer.Info, val samples: List<Sample>) {
        val video = samples.filter { it.track.codec.kind == Kind.VIDEO }
        val audio = samples.filter { it.track.codec.kind == Kind.AUDIO }
    }

    private fun resource(name: String) = javaClass.getResourceAsStream("/dna/$name")!!.readBytes()

    private fun open(data: ByteArray) = AviDemuxer(SourceReader(ArrayByteSource(data), bufferSize = 4096))

    private fun rest(d: ContainerDemuxer): List<Sample> = ArrayList<Sample>().also { list -> while (true) list += d.read() ?: break }

    private fun read(data: ByteArray): Film = open(data).let { d -> val info = d.init(); Film(info, rest(d)) }

    private fun assertEvenTimes(video: List<Sample>, frameUs: Long) {
        val times = video.map { it.timeUs }.sorted()
        times.zipWithNext { a, b -> assertEquals("Bild nach $a", frameUs.toDouble(), (b - a).toDouble(), 2.0) }
    }

    // ------------------------------------------------------------------ echte Dateien

    @Test
    fun xvidWithBFramesAndMp3() {
        val film = read(resource("film_divx.avi"))
        assertEquals(listOf(Codec.MPEG4_VIDEO, Codec.MPEG_AUDIO), film.info.tracks.map { it.codec })
        assertEquals(96, film.info.tracks[0].width)
        assertEquals(25f, film.info.tracks[0].frameRate, 0.01f)
        assertTrue("${film.info.durationUs}", film.info.durationUs in 7_900_000..8_200_000)
        assertTrue(film.info.seekable)
        assertTrue("${film.video.size}", film.video.size in 199..201)
        assertTrue("B-Bilder kommen nach dem Bild, vor dem sie gezeigt werden", film.video.zipWithNext().any { (a, b) -> b.timeUs < a.timeUs })
        assertEvenTimes(film.video, 40_000)
        assertTrue(film.video.first().keyframe)
        film.audio.zipWithNext { a, b -> assertEquals(a.track.let { 36_000.0 }, (b.timeUs - a.timeUs).toDouble(), 40.0) }
    }

    @Test
    fun divx3WithAc3At23976() {
        val film = read(resource("film_div3.avi"))
        assertEquals(listOf(Codec.MSMPEG4V3, Codec.AC3), film.info.tracks.map { it.codec })
        assertEquals(23.976f, film.info.tracks[0].frameRate, 0.01f)
        assertEvenTimes(film.video, 41_708)
        assertEquals(film.video.size, film.video.distinctBy { it.timeUs }.size)
        film.audio.zipWithNext { a, b -> assertEquals(32_000.0, (b.timeUs - a.timeUs).toDouble(), 40.0) }
    }

    @Test
    fun h264OrderComesFromThePictureItself() {
        val film = read(resource("film_h264.avi"))
        assertEquals(listOf(Codec.H264, Codec.PCM), film.info.tracks.map { it.codec })
        assertEquals(150, film.video.size)
        assertEvenTimes(film.video, 40_000)
        assertTrue(film.video.zipWithNext().any { (a, b) -> b.timeUs < a.timeUs })
    }

    @Test
    fun seekLandsOnTheKeyframeBefore() {
        listOf("film_divx.avi", "film_div3.avi", "film_h264.avi").forEach { name ->
            val data = resource(name)
            val all = read(data)
            val d = open(data)
            d.init()
            listOf(5_300_000L, 1_000_000L, 0L, 3_999_000L).forEach { target ->
                val landed = d.seek(target)
                val key = all.video.last { it.keyframe && it.timeUs <= target }
                // Im Strom steht das Schlüsselbild bis zu zwei Plätze vor dem, an dem es gezeigt wird.
                assertTrue("$name $target: $landed statt ${key.timeUs}", landed in key.timeUs - 125_200..key.timeUs)
                var video: Sample? = null
                var audio: Sample? = null
                while (video == null || audio == null) d.read()!!.let { if (it.track.codec.kind == Kind.VIDEO) video = video ?: it else audio = audio ?: it }
                assertEquals(key.timeUs, video!!.timeUs)
                assertArrayEquals(key.data, video!!.data)
                // Derselbe Ton trägt nach dem Spulen dieselbe Zeit wie beim Durchspielen.
                val same = all.audio.first { it.data.contentEquals(audio!!.data) && kotlin.math.abs(it.timeUs - audio!!.timeUs) < 1_000_000 }
                assertEquals("$name $target", same.timeUs.toDouble(), audio!!.timeUs.toDouble(), 30_000.0)
            }
        }
    }

    // ------------------------------------------------------------------ beschädigt

    private fun ByteArray.find(text: String, from: Int = 0): Int = (from..size - 4).first { i -> (0..3).all { this[i + it] == text[it].code.toByte() } }

    private fun ByteArray.putInt(at: Int, value: Int) = apply { ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).putInt(at, value) }

    @Test
    fun withoutIndexEverythingStillPlaysAndSeeks() {
        val whole = resource("film_divx.avi")
        val all = read(whole)
        val cut = whole.copyOf(whole.find("idx1"))
        val film = read(cut)
        assertEquals(all.video.map { it.timeUs }, film.video.map { it.timeUs })
        val d = open(cut)
        d.init()
        val landed = d.seek(5_000_000)
        assertTrue("$landed", landed in 2_000_000..5_500_000)
        val after = rest(d)
        val firstVideo = after.first { it.track.codec.kind == Kind.VIDEO }
        assertTrue(firstVideo.keyframe)
        // Bild und Ton dürfen nach dem Schätzen kaum gegeneinander verschoben sein.
        val video = all.video.first { it.data.contentEquals(firstVideo.data) }.timeUs - firstVideo.timeUs
        val firstAudio = after.first { it.track.codec.kind == Kind.AUDIO }
        val audio = all.audio.first { it.data.contentEquals(firstAudio.data) }.timeUs - firstAudio.timeUs
        assertTrue("Bild $video, Ton $audio", kotlin.math.abs(video - audio) < 120_000)
    }

    @Test
    fun recordingThatWasCutOff() {
        val whole = resource("film_divx.avi")
        val movi = whole.find("movi")
        val data = whole.copyOf(whole.size / 2).putInt(movi - 4, 0)
        val film = read(data)
        assertTrue("${film.video.size}", film.video.size in 70..130)
        assertEvenTimes(film.video, 40_000)
    }

    @Test
    fun damageInTheMiddleSkipsOnlyThatPlace() {
        val whole = resource("film_divx.avi")
        val all = read(whole)
        val data = whole.copyOf()
        val at = whole.size / 2
        java.util.Random(7).let { r -> for (i in at until at + 4_000) data[i] = r.nextInt().toByte() }
        val film = read(data)
        assertTrue("${film.video.size} von ${all.video.size}", film.video.size > all.video.size - 25)
        // Danach stimmt die Zeit wieder: das letzte Bild wie im heilen Film.
        assertEquals(all.video.maxOf { it.timeUs }, film.video.maxOf { it.timeUs })
        assertEquals(all.audio.last().timeUs.toDouble(), film.audio.last().timeUs.toDouble(), 30_000.0)
    }

    // ------------------------------------------------------------------ selbst gebaut

    private fun le16(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte())
    private fun le32(v: Int) = le16(v) + le16(v ushr 16)
    private fun chunk(id: String, data: ByteArray) = id.toByteArray(Charsets.ISO_8859_1) + le32(data.size) + data + if (data.size and 1 == 1) ByteArray(1) else ByteArray(0)
    private fun list(type: String, vararg parts: ByteArray) = chunk("LIST", parts.fold(type.toByteArray()) { a, b -> a + b })

    private fun strh(type: String, handler: String, scale: Int, rate: Int, length: Int, sampleSize: Int) =
        chunk("strh", type.toByteArray() + handler.toByteArray() + le32(0) + le16(0) + le16(0) + le32(0) + le32(scale) + le32(rate) + le32(0) + le32(length) +
            le32(0) + le32(-1) + le32(sampleSize) + ByteArray(8))

    private fun videoStream(fourCc: String, frames: Int, extra: ByteArray = ByteArray(0)) = list("strl", strh("vids", fourCc, 1, 25, frames, 0),
        chunk("strf", le32(40 + extra.size) + le32(64) + le32(48) + le16(1) + le16(24) + fourCc.toByteArray(Charsets.ISO_8859_1) + ByteArray(20) + extra))

    private fun audioStream(tag: Int, channels: Int, rate: Int, bits: Int, length: Int, scale: Int = channels * bits / 8, bytesPerSecond: Int = rate * channels * bits / 8,
                            statedRate: Int = bytesPerSecond, sampleSize: Int = channels * bits / 8, language: ByteArray = ByteArray(0)) =
        list("strl", strh("auds", "\u0000\u0000\u0000\u0000", scale, statedRate, length, sampleSize),
            chunk("strf", le16(tag) + le16(channels) + le32(rate) + le32(bytesPerSecond) + le16(channels * bits / 8) + le16(bits) + le16(0)), language)

    private fun avi(streams: List<ByteArray>, chunks: List<Pair<String, ByteArray>>, frames: Int, index: Boolean = true): ByteArray {
        val header = list("hdrl", chunk("avih", le32(40_000) + ByteArray(12) + le32(frames) + ByteArray(36)), *streams.toTypedArray())
        val movi = ByteArrayOutputStream()
        val idx = ByteArrayOutputStream()
        chunks.forEach { (id, data) ->
            idx.write(id.toByteArray() + le32(if (movi.size() == 0 || data.firstOrNull() == KEY) 0x10 else 0) + le32(4 + movi.size()) + le32(data.size))
            movi.write(chunk(id, data))
        }
        val body = "AVI ".toByteArray() + header + list("movi", movi.toByteArray()) + if (index) chunk("idx1", idx.toByteArray()) else ByteArray(0)
        return chunk("RIFF", body)
    }

    /** MPEG-4-Bild (VOP) der Art [type] (0 = Schlüsselbild, 1 = P, 2 = B) mit [number] als Inhalt. */
    private fun vop(type: Int, number: Int, bytes: Int = 40): ByteArray =
        byteArrayOf(0, 0, 1, 0xB6.toByte(), ((type shl 6) or 0x10).toByte()) + ByteArray(bytes) { (0x40 + number).toByte() }

    /** DivX „packed bitstream“: P und B in einem Block, danach ein leerer Platzhalter. */
    @Test
    fun packedBitstreamIsUnpacked() {
        val nothing = byteArrayOf(0, 0, 1, 0xB6.toByte(), 0x51, 0, 0)
        val blocks = listOf(vop(0, 0), vop(1, 2) + vop(2, 1), nothing, vop(1, 4) + vop(2, 3), nothing, vop(1, 5))
        val film = read(avi(listOf(videoStream("DX50", 6)), blocks.map { "00dc" to it }, 6))
        assertEquals(listOf(0, 2, 1, 4, 3, 5), film.video.map { it.data.last() - 0x40 })
        // Anzeigezeit = Nummer des Bildes.
        film.video.forEach { assertEquals("Bild ${it.data.last() - 0x40}", (it.data.last() - 0x40) * 40_000L, it.timeUs) }
        assertTrue(film.video.none { sample -> (0 until sample.data.size - 3).count { sample.data[it + 3] == 0xB6.toByte() && sample.data[it + 2].toInt() == 1 } > 1 })
    }

    @Test
    fun emptyBlocksCountAsPictures() {
        val film = read(avi(listOf(videoStream("XVID", 4)), listOf(vop(0, 0), ByteArray(0), ByteArray(0), vop(1, 3)).map { "00dc" to it }, 4))
        assertEquals(listOf(0L, 120_000L), film.video.map { it.timeUs })
    }

    private fun pcm(tag: Int, bits: Int, bytes: ByteArray): ShortArray {
        val film = read(avi(listOf(videoStream("MJPG", 1), audioStream(tag, 1, 8_000, bits, bytes.size * 8 / bits)), listOf("00dc" to ByteArray(20) { 1 }, "01wb" to bytes), 1))
        assertEquals(Codec.PCM, film.info.tracks[1].codec)
        return film.audio.flatMap { s -> ShortArray(s.data.size / 2).also { ByteBuffer.wrap(s.data).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(it) }.toList() }.toShortArray()
    }

    @Test
    fun pcmInEveryWidthBecomes16Bit() {
        assertArrayEquals(shortArrayOf(0, 0x7F00, -0x8000), pcm(1, 8, byteArrayOf(0x80.toByte(), 0xFF.toByte(), 0)))
        assertArrayEquals(shortArrayOf(1, -2), pcm(1, 16, byteArrayOf(1, 0, 0xFE.toByte(), 0xFF.toByte())))
        assertArrayEquals(shortArrayOf(0x1234, -0x8000), pcm(1, 24, byteArrayOf(0x56, 0x34, 0x12, 0, 0, 0x80.toByte())))
        assertArrayEquals(shortArrayOf(0x1234), pcm(1, 32, byteArrayOf(0, 0, 0x34, 0x12)))
        val floats = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putFloat(0f).putFloat(0.5f).putFloat(-3f).array()
        val out = pcm(3, 32, floats)
        assertEquals(0, out[0].toInt())
        assertEquals(16_384.0, out[1].toDouble(), 1.0)
        assertTrue(out[2] <= -32_767)
    }

    /** Zeiteinheit des Tons im Kopf falsch: Der Ton darf nicht davonlaufen. */
    @Test
    fun nonsenseAudioRateIsCorrected() {
        val second = 8_000 * 2
        val chunks = (0 until 100).flatMap { n -> listOf("00dc" to vop(if (n % 25 == 0) 0 else 1, 1), "01wb" to ByteArray(second / 25)) }
        val film = read(avi(listOf(videoStream("XVID", 100), audioStream(1, 1, 8_000, 16, 4 * second, scale = 1, statedRate = 77, sampleSize = 1)), chunks, 100))
        assertEquals(3_960_000L, film.audio.last().timeUs)
    }

    @Test
    fun namesAnUnknownPictureFormat() {
        val error = runCatching { read(avi(listOf(videoStream("IV50", 1)), listOf("00dc" to ByteArray(10)), 1)) }.exceptionOrNull()
        assertTrue("$error", error is AviDemuxer.Unsupported)
        assertEquals("AVI mit IV50-Bild", error!!.message)
    }

    @Test
    fun fourCcsOfCommonFilms() {
        assertEquals(Codec.MPEG4_VIDEO, AviFormats.video("xvid"))
        assertEquals(Codec.MSMPEG4V3, AviFormats.video("div3"))
        assertEquals(Codec.H264, AviFormats.video("avc1"))
        assertNull(AviFormats.video("RV40"))
        assertEquals(Codec.MPEG_AUDIO, AviFormats.audio(0x55, ByteArray(0)))
        assertEquals(Codec.AC3, AviFormats.audio(0x2000, ByteArray(0)))
        assertEquals(Codec.DTS, AviFormats.audio(0x2001, ByteArray(0)))
    }

    // ------------------------------------------------------------------ Einrichtung des Decoders

    @Test
    fun decoderIsSetUpFromTheFile() {
        val film = read(resource("film_divx.avi"))
        val config = VideoConfig.forTrack(film.video.first().track, film.video.first().data)
        assertNotNull(config)
        assertEquals(96, config!!.width)
        assertEquals(64, config.height)
        assertEquals(1f, config.pixelAspect, 0.001f)
        val old = read(resource("film_div3.avi"))
        assertEquals(Codec.MSMPEG4V3.mime, VideoConfig.forTrack(old.video.first().track, old.video.first().data)!!.mime)
    }

    /** Breite Bildpunkte im MPEG-4-Kopf (DVD-Film als XviD). */
    @Test
    fun pixelAspectOfMpeg4() {
        fun vol(vararg bits: Pair<Int, Int>): ByteArray {
            val s = bits.joinToString("") { (v, n) -> Integer.toBinaryString(v).padStart(n, '0') }.padEnd(96, '1')
            return byteArrayOf(0, 0, 1, 0x20) + s.chunked(8).map { it.toInt(2).toByte() }
        }
        assertEquals(1f, Mpeg4.pixelAspect(vol(0 to 1, 1 to 8, 0 to 1, 1 to 4))!!, 0.001f)
        assertEquals(16f / 11, Mpeg4.pixelAspect(vol(0 to 1, 1 to 8, 1 to 1, 1 to 7, 4 to 4))!!, 0.001f)
        assertEquals(1.5f, Mpeg4.pixelAspect(vol(0 to 1, 1 to 8, 0 to 1, 15 to 4, 3 to 8, 2 to 8))!!, 0.001f)
        assertNull(Mpeg4.pixelAspect(vop(0, 1)))
    }

    /** SD-Sender: MPEG-2 nennt das Format des Bildes; 720×576 in 16:9 ist sonst gestaucht. */
    @Test
    fun pixelAspectOfMpeg2() {
        val track = Track(1, Codec.MPEG2_VIDEO, null)
        fun head(aspect: Int) = byteArrayOf(0, 0, 1, 0xB3.toByte(), 0x2D, 0x02, 0x40, ((aspect shl 4) or 3).toByte()) + ByteArray(16)
        assertEquals(1024f / 720, VideoConfig.pixelAspect(track, head(3))!!, 0.001f)
        assertEquals(768f / 720, VideoConfig.pixelAspect(track, head(2))!!, 0.001f)
        assertEquals(1f, VideoConfig.pixelAspect(track, head(1))!!, 0.001f)
        assertEquals(1.2f, VideoConfig.pixelAspect(Track(1, Codec.MPEG2_VIDEO, null, pixelAspect = 1.2f), head(3))!!, 0.001f)
    }

    private companion object { const val KEY: Byte = 0x7F }
}
