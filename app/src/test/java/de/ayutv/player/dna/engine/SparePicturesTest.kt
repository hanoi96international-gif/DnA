package de.ayutv.player.dna.engine

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SparePicturesTest {
    private fun nal(vararg head: Int) = byteArrayOf(0, 0, 1) + head.map { it.toByte() }.toByteArray() + byteArrayOf(0x55, 0x66, 0, 0, 3, 0x11)
    private fun hevc(type: Int, layer: Int = 0) = nal(type shl 1, layer + 1)

    @Test
    fun h264() {
        val s = SparePictures(Codec.H264.mime)
        assertTrue("B-Bild ohne Bezug", s.spare(nal(9, 0xF0) + nal(0x01) + nal(0x01)))
        assertFalse("Bezugsbild", s.spare(nal(0x41)))
        assertFalse("Schlüsselbild", s.spare(nal(0x67) + nal(0x65)))
        assertFalse("zweites Halbbild mit Bezug", s.spare(nal(0x01) + nal(0x21)))
        assertFalse("kein Bild", s.spare(nal(0x06)))
    }

    @Test
    fun mpeg2() {
        val s = SparePictures(Codec.MPEG2_VIDEO.mime)
        fun picture(type: Int) = nal(0x00, 0x00, type shl 3)
        assertTrue(s.spare(picture(3) + nal(0x01)))
        assertFalse(s.spare(picture(2)))
        assertFalse(s.spare(nal(0xB3) + picture(1)))
        assertFalse(s.spare(picture(3) + picture(2)))
    }

    @Test
    fun hevcNeedsToKnowTheLayersFirst() {
        val s = SparePictures(Codec.HEVC.mime)
        val b = hevc(0)
        assertFalse("noch nicht beobachtet", s.spare(b))
        repeat(60) { s.note(if (it % 2 == 0) hevc(1) else b, keyframe = false) }
        assertTrue(s.spare(b))
        assertFalse("TRAIL_R", s.spare(hevc(1)))
        assertFalse("Schlüsselbild", s.spare(hevc(19)))
        assertTrue("RASL_N", s.spare(hevc(8)))
        // Eine höhere Ebene taucht auf: Auf die untere könnte sie sich beziehen.
        s.note(hevc(0, layer = 2), keyframe = false)
        assertFalse(s.spare(b))
        assertTrue(s.spare(hevc(0, layer = 2)))
    }

    @Test
    fun otherFormatsKeepEverything() {
        assertFalse(SparePictures.knows(Codec.AV1.mime))
        assertFalse(SparePictures(Codec.AV1.mime).spare(nal(1)))
    }
}
