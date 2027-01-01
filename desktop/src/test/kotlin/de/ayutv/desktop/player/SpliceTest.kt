package de.ayutv.desktop.player

import de.ayutv.player.dna.engine.Codec
import de.ayutv.player.dna.engine.Splice
import org.bytedeco.ffmpeg.avcodec.AVCodecContext
import org.bytedeco.ffmpeg.avcodec.AVPacket
import org.bytedeco.ffmpeg.avformat.AVFormatContext
import org.bytedeco.ffmpeg.avutil.AVDictionary
import org.bytedeco.ffmpeg.global.avcodec.*
import org.bytedeco.ffmpeg.global.avformat.*
import org.bytedeco.ffmpeg.global.avutil.*
import org.bytedeco.javacpp.Pointer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.CRC32

/** Nach einem Sprung nimmt der Decoder das Schlüsselbild an, ohne vorher leerzulaufen: Kein Bild fehlt, keins ist beschädigt. Mit dem echten Decoder geprüft. */
class SpliceTest {
    private class Coded(val timeUs: Long, val key: Boolean, val data: ByteArray)
    private class Film(val codec: Int, val mime: String, val samples: List<Coded>)

    private fun film(name: String): Film {
        val file = File(javaClass.getResource("/selftest/$name")!!.toURI())
        val format = AVFormatContext(null)
        check(avformat_open_input(format, file.path, null, null as AVDictionary?) >= 0)
        check(avformat_find_stream_info(format, null as AVDictionary?) >= 0)
        val stream = format.streams(0)
        val packet = av_packet_alloc()
        val samples = ArrayList<Coded>()
        while (av_read_frame(format, packet) >= 0) {
            val data = ByteArray(packet.size()).also { packet.data().get(it) }
            samples += Coded(packet.pts() * 1_000_000 / 90_000, packet.flags() and AV_PKT_FLAG_KEY != 0, data)
            av_packet_unref(packet)
        }
        val codec = stream.codecpar().codec_id()
        av_packet_free(packet)
        avformat_close_input(format)
        return Film(codec, if (codec == AV_CODEC_ID_HEVC) Codec.HEVC.mime else Codec.H264.mime, samples)
    }

    /** Zeit und Prüfsumme jedes Bildes, in der Reihenfolge des Decoders. */
    private fun decode(film: Film, samples: List<Coded>, threads: Int): List<Pair<Long, Long>> {
        val codec = avcodec_find_decoder(film.codec)
        val ctx: AVCodecContext = avcodec_alloc_context3(codec)
        ctx.thread_count(threads)
        ctx.thread_type(AVCodecContext.FF_THREAD_FRAME)
        check(avcodec_open2(ctx, codec, null as AVDictionary?) >= 0)
        val packet: AVPacket = av_packet_alloc()
        val frame = av_frame_alloc()
        val out = ArrayList<Pair<Long, Long>>()
        fun receive() {
            while (avcodec_receive_frame(ctx, frame) == 0) {
                val sum = CRC32()
                for (plane in 0..2) for (y in 0 until if (plane == 0) frame.height() else frame.height() / 2) {
                    val line = ByteArray(if (plane == 0) frame.width() else frame.width() / 2)
                    org.bytedeco.javacpp.BytePointer(frame.data(plane) as Pointer).position(y.toLong() * frame.linesize(plane)).get(line)
                    sum.update(line)
                }
                out += frame.pts() to sum.value
                av_frame_unref(frame)
            }
        }
        for (sample in samples) {
            av_new_packet(packet, sample.data.size)
            packet.data().put(*sample.data)
            packet.pts(sample.timeUs)
            packet.dts(AV_NOPTS_VALUE)
            avcodec_send_packet(ctx, packet)
            av_packet_unref(packet)
            receive()
        }
        avcodec_send_packet(ctx, null)
        receive()
        av_frame_free(frame)
        av_packet_free(packet)
        avcodec_free_context(ctx)
        return out
    }

    @Test
    fun theDecoderGoesOnAtTheKeyframe() {
        for (name in listOf("splice_cra.ts", "splice_idr.ts")) {
            val film = film(name)
            val whole = decode(film, film.samples, 1).toMap()
            assertEquals(name, film.samples.size, whole.size)
            val keys = film.samples.indices.filter { film.samples[it].key }
            for (threads in listOf(1, 4, 16)) for (leaveAt in listOf(3, 17, 31, 46)) for (jump in 1..3) {
                val from = keys[1] + leaveAt
                val key = keys[1 + jump]
                val keyUs = film.samples[key].timeUs
                // Was vor dem Schlüsselbild zu sehen wäre, bezieht sich auf Ausgelassenes ([LateSkip]).
                val rest = film.samples.drop(key + 1).filter { it.timeUs > keyUs }
                fun spliced(start: ByteArray) = film.samples.take(from) + Coded(keyUs, true, start) + rest
                val what = "$name, $threads Threads, $leaveAt Bilder nach dem Schlüsselbild $jump weiter"
                val fed = spliced(Splice.start(film.mime, film.samples[key].data)!!)
                val seen = decode(film, fed, threads)
                assertEquals("$what: fehlende Bilder", fed.map { it.timeUs }.sorted() - seen.map { it.first }.toSet(), emptyList<Long>())
                assertEquals("$what: Reihenfolge", seen.map { it.first }.sorted(), seen.map { it.first })
                assertTrue("$what: beschädigt ${seen.filter { whole[it.first] != it.second }.map { it.first / 1000 }}", seen.all { whole[it.first] == it.second })
                if (threads == 4 && jump == 3) {
                    val raw = decode(film, spliced(film.samples[key].data), threads)
                    println("$what, ohne Schnitt: ${fed.size - raw.size} fehlen, ${raw.count { whole[it.first] != it.second }} beschädigt, " +
                        "${raw.zipWithNext().count { (a, b) -> b.first < a.first }} in falscher Reihenfolge")
                }
            }
        }
    }

    /** H.264 ohne IDR-Bilder (Sender): Der Decoder zählte über die Lücke hinweg, und bis zu 13 Bilder fehlten. Er muss vorher leer werden. */
    @Test
    fun aKeyframeWithoutIdrIsNoStart() {
        val film = film("splice_open.ts")
        val keys = film.samples.filter { it.key }.drop(1)
        assertTrue("${keys.size}", keys.size >= 4)
        for (key in keys) assertEquals(null, Splice.start(film.mime, key.data))
        // Und was kein Schlüsselbild ist, erst recht nicht.
        for (name in listOf("splice_cra.ts", "splice_idr.ts")) film(name).let { other ->
            assertTrue(name, other.samples.filter { !it.key }.all { Splice.start(other.mime, it.data) == null })
        }
    }
}
