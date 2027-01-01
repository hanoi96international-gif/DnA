package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Welches Halbbild gehört zuerst gezeigt? Bis 0.80.5 galt immer das obere; Aufnahmen mit dem unteren zuerst (DV, manche SD-Sender) zitterten dann vor und
 * zurück. Die Bilder sind mit x264 und dem MPEG-2-Encoder von FFmpeg erzeugt (grau, 64×64).
 */
class FieldOrderTest {
    private fun bytes(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private val upperH264 = bytes(
            "0000000167640015ace411360220000003002000000643e285490000000168fb83cb22c0000001658882080bfff6f6aefcdc58066b64ea4326ddf5ad6c7aef5e54" +
            "c21f6d00000001419a22590afffebd5d40")
    private val lowerH264 = bytes(
            "0000000167640015ace411360220000003002000000643e285490000000168fb83cb22c00000016588822c0bfff6f6aefcdc58066b64ea4326ddf5ad6c7aef5e54" +
            "c21f6d00000001419a23790afffebd5d40")
    private val upperMpeg2 = bytes(
            "000001b304004013ffffe018000001b5148200010000000001b80008004000000100000ffff8000001b58ffff3800000000101132d29488b4a52911694a5222d29" +
            "4a444000000102132d29488b4a52911694a5222d294a444000000103132d29488b4a52911694a5222d294a444000000104132d29488b4a52911694a5222d294a44" +
            "40")
    private val lowerMpeg2 = bytes(
            "000001b304004013ffffe018000001b5148200010000000001b80008004000000100000ffff8000001b58ffff3000000000101132d29488b4a52911694a5222d29" +
            "4a444000000102132d29488b4a52911694a5222d294a444000000103132d29488b4a52911694a5222d294a444000000104132d29488b4a52911694a5222d294a44" +
            "40")

    /** Ohne die Parametersätze am Anfang, wie sie manche Sender nur ab und zu schicken. */
    private fun ByteArray.withoutSets(): ByteArray {
        val at = (0 until size - 3).first { this[it].toInt() == 0 && this[it + 1].toInt() == 0 && this[it + 2].toInt() == 1 && this[it + 3].toInt() and 0x1F == 5 }
        return copyOfRange(at, size)
    }

    @Test
    fun h264NamesTheOrder() {
        for ((data, lower) in listOf(upperH264 to false, lowerH264 to true)) {
            val config = VideoConfig.from(Codec.H264, data)!!
            assertTrue(config.interlaced)
            assertEquals(lower, H264Sps.bottomFirst(data, config.h264Info!!, null))
            assertEquals("Parametersatz vom vorigen Bild", lower, H264Sps.bottomFirst(data.withoutSets(), config.h264Info!!, config.csd1))
            assertNull("ohne Parametersatz nicht raten", H264Sps.bottomFirst(data.withoutSets(), config.h264Info!!, null))
        }
    }

    @Test
    fun mpeg2NamesTheOrder() {
        assertEquals(false, VideoConfig.mpeg2BottomFirst(upperMpeg2))
        assertEquals(true, VideoConfig.mpeg2BottomFirst(lowerMpeg2))
        // MPEG-1 kennt keine Halbbilder.
        assertNull(VideoConfig.mpeg2BottomFirst(byteArrayOf(0, 0, 1, 0, 0, 0x0F, 0xFF.toByte(), 0xF8.toByte(), 0, 0, 1, 1, 2, 3, 4)))
    }

    @Test
    fun brokenDataDoesNotCrash() {
        val info = VideoConfig.from(Codec.H264, lowerH264)!!.h264Info!!
        for (end in lowerH264.indices) runCatching { H264Sps.bottomFirst(lowerH264.copyOf(end), info, null) }.getOrThrow()
        for (end in lowerMpeg2.indices) runCatching { VideoConfig.mpeg2BottomFirst(lowerMpeg2.copyOf(end)) }.getOrThrow()
    }
}
