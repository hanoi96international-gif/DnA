package de.ayutv.player.dna.engine

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DolbyVisionTest {
    /** Bits schreiben wie im RPU-Kopf (u(n), ue). */
    private class BitWriter {
        private val bits = ArrayList<Int>()
        fun u(n: Int, v: Int) = apply { for (i in n - 1 downTo 0) bits += (v shr i) and 1 }
        fun ue(v: Int) = apply {
            val x = v + 1
            val len = 32 - Integer.numberOfLeadingZeros(x)
            u(len - 1, 0)
            u(len, x)
        }
        fun bytes(): ByteArray {
            while (bits.size % 8 != 0) bits += 0
            return ByteArray(bits.size / 8) { i -> (0 until 8).fold(0) { acc, b -> (acc shl 1) or bits[i * 8 + b] }.toByte() }
        }
    }

    /** RPU-NAL (Typ 62) mit Kopf; Emulationsschutz wie im Strom. */
    private fun rpu(profile: Int, fullRange: Boolean, vdrBitDepthMinus8: Int = 4, elSpatial: Boolean = false, disableResidual: Boolean = true): ByteArray {
        val payload = BitWriter()
            .u(8, 0x19) // Präfix
            .u(6, 2) // rpu_type
            .u(11, 18) // rpu_format
            .u(4, profile).u(4, 0) // vdr_rpu_profile, level
            .u(1, 1) // vdr_seq_info_present
            .u(1, 0) // chroma_resampling_explicit_filter
            .u(2, 0).ue(23) // coefficient_data_type 0, log2_denom
            .u(2, 1) // vdr_rpu_normalized_idc
            .u(1, if (fullRange) 1 else 0)
            .ue(2).ue(2).ue(vdrBitDepthMinus8)
            .u(1, 0).u(3, 0)
            .u(1, if (elSpatial) 1 else 0).u(1, if (disableResidual) 1 else 0)
            .u(16, 0xABCD) // Rest des RPU
            .bytes()
        val out = java.io.ByteArrayOutputStream()
        out.write(0x7C)
        out.write(0x01)
        var zeros = 0
        for (b in payload) {
            val v = b.toInt() and 0xFF
            if (zeros >= 2 && v <= 3) {
                out.write(3)
                zeros = 0
            }
            out.write(v)
            zeros = if (v == 0) zeros + 1 else 0
        }
        return out.toByteArray()
    }

    private val start = byteArrayOf(0, 0, 0, 1)
    private val slice = byteArrayOf(0x02, 0x01, 0x11, 0x22, 0x33) // TRAIL_R
    private val el = byteArrayOf(0x7E, 0x01, 0x44, 0x55) // Typ 63

    private fun frame(vararg nals: ByteArray) = nals.fold(ByteArray(0)) { acc, nal -> acc + start + nal }

    @Test
    fun profileFiveIsFullRangeWithoutBaseLayer() {
        assertEquals(5, DolbyVision.profileOf(frame(slice, rpu(profile = 0, fullRange = true, vdrBitDepthMinus8 = 4))))
        assertTrue(DolbyVision.needsDvDecoder(5))
    }

    @Test
    fun profileEightAndSevenAreRecognised() {
        assertEquals(8, DolbyVision.profileOf(frame(slice, rpu(profile = 0, fullRange = false))))
        assertEquals(8, DolbyVision.profileOf(frame(slice, rpu(profile = 1, fullRange = false))))
        assertEquals(7, DolbyVision.profileOf(frame(slice, rpu(profile = 1, fullRange = false, elSpatial = true, disableResidual = false))))
        assertFalse(DolbyVision.needsDvDecoder(8))
        assertFalse(DolbyVision.needsDvDecoder(7))
    }

    @Test
    fun plainHevcHasNoProfile() {
        assertNull(DolbyVision.profileOf(frame(slice)))
        assertFalse(DolbyVision.hasDvNals(frame(slice)))
    }

    @Test
    fun stripRemovesRpuAndEnhancementLayerOnly() {
        val withDv = frame(slice, rpu(profile = 0, fullRange = true), el)
        assertTrue(DolbyVision.hasDvNals(withDv))
        assertArrayEquals(frame(slice), DolbyVision.strip(withDv))
        val plain = frame(slice)
        assertTrue(DolbyVision.strip(plain) === plain)
    }

    @Test
    fun codecProfilesMatchMediaCodec() {
        assertEquals(0x20, DolbyVision.codecProfile(5))
        assertEquals(0x100, DolbyVision.codecProfile(8))
        assertEquals(0, DolbyVision.codecProfile(0))
    }
}
