package de.ayutv.player.dna.engine

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/**
 * DNA Engine, eigener TS-Leser: mit ffmpeg erzeugte Ströme (2 s, 25 fps) mit allen Rundfunk-Formaten. Geprüft: Spuren,
 * jedes Bild, Schlüsselbilder, lückenlose Tonzeiten, Decoder-Konfiguration – und dass kaputte Ströme nie abstürzen.
 */
class TsDemuxerTest {
    private class Result(val tracks: List<Track>, val video: List<Sample>, val audio: List<Sample>, val corrupt: Int)

    private fun read(name: String, data: ByteArray = resource(name), seed: Long = 1): Result {
        var tracks = emptyList<Track>()
        val video = ArrayList<Sample>()
        val audio = ArrayList<Sample>()
        val demuxer = TsDemuxer(object : TsDemuxer.Output {
            override fun onTracks(found: List<Track>) {
                tracks = found
            }

            override fun onSample(sample: Sample) {
                if (sample.track.codec.kind == Kind.VIDEO) video += sample else audio += sample
            }
        })
        // In unregelmäßigen Stücken füttern, wie sie aus dem Netz kommen.
        val random = Random(seed)
        var pos = 0
        while (pos < data.size) {
            val n = minOf(data.size - pos, 1 + random.nextInt(3_000))
            demuxer.feed(data, pos, n)
            pos += n
        }
        demuxer.flush()
        return Result(tracks, video, audio, demuxer.corruptPackets)
    }

    private fun resource(name: String): ByteArray = javaClass.getResourceAsStream("/dna/$name")!!.readBytes()

    private fun assertContinuous(audio: List<Sample>) {
        for (i in 1 until audio.size) {
            val format = audio[i - 1].audio!!
            val expected = format.samplesPerFrame * 1_000_000L / format.sampleRate
            val gap = audio[i].timeUs - audio[i - 1].timeUs
            assertTrue("Tonlücke $gap statt $expected µs bei Rahmen $i", kotlin.math.abs(gap - expected) <= 2_000)
        }
    }

    @Test
    fun h264WithAdtsAac() {
        val r = read("h264_aac.ts")
        assertEquals(listOf(Codec.H264, Codec.AAC_ADTS), r.tracks.map { it.codec })
        assertEquals(50, r.video.size)
        assertTrue(r.video.first().keyframe)
        assertEquals(2, r.video.count { it.keyframe })
        // AAC-LC, 48 kHz, Stereo → AudioSpecificConfig 0x11 0x90
        assertArrayEquals(byteArrayOf(0x11, 0x90.toByte()), r.audio.first().audio!!.config)
        assertEquals(48_000, r.audio.first().audio!!.sampleRate)
        assertTrue("Tonrahmen: ${r.audio.size}", r.audio.size in 90..100)
        assertContinuous(r.audio)
        // Bildzeiten steigen in Darstellungsreihenfolge nicht zwingend, liegen aber im Abstand von 40 ms beieinander.
        val span = r.video.maxOf { it.timeUs } - r.video.minOf { it.timeUs }
        assertEquals(1_960_000.0, span.toDouble(), 1_000.0)
    }

    @Test
    fun aacInLatmLikeDvb() {
        val r = read("h264_latm.ts")
        assertEquals(Codec.AAC_LATM, r.tracks[1].codec)
        val format = r.audio.first().audio!!
        assertEquals(48_000, format.sampleRate)
        assertEquals(2, format.channels)
        assertArrayEquals(byteArrayOf(0x11, 0x90.toByte()), format.config)
        assertTrue(r.audio.size in 90..100)
        assertContinuous(r.audio)
    }

    @Test
    fun hevc10BitWithAc3Surround() {
        val r = read("hevc10_ac3.ts")
        assertEquals(listOf(Codec.HEVC, Codec.AC3), r.tracks.map { it.codec })
        assertEquals(50, r.video.size)
        assertTrue(r.video.first().keyframe)
        assertEquals(6, r.audio.first().audio!!.channels)
        assertEquals(1536, r.audio.first().audio!!.samplesPerFrame)
        assertContinuous(r.audio)
    }

    @Test
    fun eac3AndMpegAudio() {
        val eac3 = read("h264_eac3.ts")
        assertEquals(Codec.EAC3, eac3.tracks[1].codec)
        assertContinuous(eac3.audio)
        val mp2 = read("h264_mp2.ts")
        assertEquals(Codec.MPEG_AUDIO, mp2.tracks[1].codec)
        assertEquals(1152, mp2.audio.first().audio!!.samplesPerFrame)
        assertContinuous(mp2.audio)
    }

    @Test
    fun brokenStreamsNeverCrashAndRecover() {
        val clean = resource("hevc10_ac3.ts")
        val random = Random(3)
        // Mitten im Strom einsteigen (Senderwechsel)
        val middle = read("x", clean.copyOfRange(clean.size / 3 + 77, clean.size))
        assertTrue(middle.video.isNotEmpty() && middle.audio.isNotEmpty())
        // Bitfehler
        val flipped = clean.copyOf().also { d -> repeat(200) { val i = random.nextInt(d.size); d[i] = (d[i].toInt() xor 0x10).toByte() } }
        assertTrue(read("x", flipped).video.size > 30)
        // Müll davor und danach
        val garbage = ByteArray(5_000) { random.nextInt(256).toByte() } + clean + ByteArray(2_000) { random.nextInt(256).toByte() }
        assertEquals(50, read("x", garbage).video.size)
    }

    // ---------------------------------------------------------------- Spurliste ändert sich mitten im Strom

    private fun crc(d: ByteArray, from: Int, to: Int): Int {
        var crc = -1
        for (i in from until to) {
            crc = crc xor ((d[i].toInt() and 0xFF) shl 24)
            repeat(8) { crc = if (crc < 0) (crc shl 1) xor 0x04C11DB7 else crc shl 1 }
        }
        return crc
    }

    /** Derselbe Strom, aber die Spur [from] heißt überall [to] – auch in der Spurliste, deren Versionsnummer gleich bleibt. */
    private fun renumbered(data: ByteArray, from: Int, to: Int, validCrc: Boolean = true): ByteArray {
        val out = data.copyOf()
        var tables = 0
        for (o in out.indices step 188) {
            val pid = ((out[o + 1].toInt() and 0x1F) shl 8) or (out[o + 2].toInt() and 0xFF)
            fun put(at: Int) {
                out[at] = ((out[at].toInt() and 0xE0) or (to shr 8)).toByte()
                out[at + 1] = to.toByte()
            }
            if (pid == from) put(o + 1)
            // PMT: Tabelle 0x02 gleich nach dem Zeiger.
            if (out[o + 1].toInt() and 0x40 == 0 || out[o + 5].toInt() != 2 || out[o + 4].toInt() != 0) continue
            val section = o + 5
            val length = ((out[section + 1].toInt() and 0x0F) shl 8) or (out[section + 2].toInt() and 0xFF)
            val end = section + 3 + length - 4
            var i = section + 12 + (((out[section + 10].toInt() and 0x0F) shl 8) or (out[section + 11].toInt() and 0xFF))
            while (i + 5 <= end) {
                if (((out[i + 1].toInt() and 0x1F) shl 8) or (out[i + 2].toInt() and 0xFF) == from) put(i + 1)
                i += 5 + (((out[i + 3].toInt() and 0x0F) shl 8) or (out[i + 4].toInt() and 0xFF))
            }
            val sum = if (validCrc) crc(out, section, end) else 0
            for (k in 0..3) out[end + k] = (sum shr (24 - 8 * k)).toByte()
            tables++
        }
        assertTrue("Spurliste gefunden", tables > 0)
        return out
    }

    /**
     * Kurzbericht 24.12. (Sky Bundesliga): Die Quelle startete beim Anbieter neu, der Ton kam danach nicht mehr an. Die neue Spurliste
     * trägt dieselbe Versionsnummer wie die alte.
     */
    @Test
    fun soundOnAnotherNumberIsFoundWithoutANewVersion() {
        val first = resource("hevc10_ac3.ts")
        val alone = read("hevc10_ac3.ts")
        val id = alone.audio.first().track.id
        for (validCrc in listOf(true, false)) {
            val both = read("hevc10_ac3.ts", first + renumbered(first, id, 0x1F0, validCrc))
            assertEquals(listOf(id, 0x1F0), both.audio.map { it.track.id }.distinct())
            assertTrue("${both.audio.size} statt ${2 * alone.audio.size}", both.audio.size >= 2 * alone.audio.size - (if (validCrc) 2 else 25))
            assertEquals(Codec.AC3, both.tracks.single { it.codec.kind == Kind.AUDIO }.codec)
        }
    }

    /** Eine einzelne kaputte Spurliste ändert nichts. */
    @Test
    fun oneBrokenTrackListIsIgnored() {
        val data = resource("h264_aac.ts")
        val alone = read("h264_aac.ts")
        val id = alone.audio.first().track.id
        val broken = renumbered(data, id, 0x1F0, validCrc = false)
        // Nur die zweite Spurliste durch die kaputte ersetzen.
        val lists = data.indices.step(188).filter { data[it + 1].toInt() and 0x40 != 0 && data[it + 5].toInt() == 2 && data[it + 4].toInt() == 0 }
        val mixed = data.copyOf()
        System.arraycopy(broken, lists[1], mixed, lists[1], 188)
        val result = read("h264_aac.ts", mixed)
        assertEquals(alone.audio.size, result.audio.size)
        assertEquals(listOf(id), result.audio.map { it.track.id }.distinct())
    }
}
