package de.ayutv.player

import de.ayutv.player.PictureFault.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PictureFaultTest {
    private fun flat(r: Int, g: Int, b: Int) = FrameLook.classify(IntArray(32 * 18) { (0xFF shl 24) or (r shl 16) or (g shl 8) or b })
    private val green = flat(0, 135, 0)
    private val purple = flat(128, 16, 128)
    private val picture = FrameLook.classify(IntArray(32 * 18) { i -> if (i % 3 == 0) 0xFFF0F0F0.toInt() else 0xFF283C28.toInt() })

    @Test
    fun emptyBuffersAreReplacedWithinSeconds() {
        // Wie im Kurzbericht 23.12. 23:16:48: grün, der Decoder zeigt 25 Bilder/s.
        val fault = PictureFault()
        assertEquals(Step.NONE, fault.onLook(green, 0, 39))
        assertTrue(fault.suspicious)
        assertEquals(Step.RESTART, fault.onLook(green, 1_000, 64))
        assertEquals(25, fault.delivered)
        // Auch der frische liefert nur Leeres: selbst dekodieren, danach Ruhe.
        assertEquals(Step.NONE, fault.onLook(green, 2_000, 70))
        assertEquals(Step.SOFTWARE, fault.onLook(green, 3_000, 95))
        assertFalse(fault.suspicious)
        for (s in 4..30) assertEquals(Step.NONE, fault.onLook(green, s * 1_000L, 95 + s * 25))
    }

    @Test
    fun pictureEndsTheSuspicion() {
        val fault = PictureFault()
        fault.onLook(green, 0, 10)
        assertEquals(Step.NONE, fault.onLook(picture, 1_000, 35))
        assertFalse(fault.suspicious)
        assertEquals(Step.NONE, fault.onLook(green, 2_000, 60))
    }

    @Test
    fun standingDecoderIsNotReplacedHere() {
        // Kein neues Bild: Das fängt der Watchdog („Bild hängt“).
        val fault = PictureFault()
        for (s in 0..20) assertEquals(Step.NONE, fault.onLook(green, s * 1_000L, 40))
    }

    @Test
    fun coloredFieldKeepsTheLongDeadlineAndOneAttempt() {
        val fault = PictureFault()
        for (s in 0..8) assertEquals(Step.NONE, fault.onLook(purple, s * 1_000L, s * 25))
        assertEquals(Step.RESTART, fault.onLook(purple, 9_000, 225))
        for (s in 10..60) assertEquals(Step.NONE, fault.onLook(purple, s * 1_000L, s * 25))
    }

    @Test
    fun onlyExactlyEmptyBuffersCountAsEmpty() {
        assertTrue(green.empty)
        assertTrue(flat(0, 77, 0).empty)
        // Grüne Fläche aus dem Programm (Testbild, Greenscreen): keine leeren Puffer.
        assertFalse(flat(0, 177, 64).empty)
        assertFalse(flat(16, 180, 16).empty)
        assertFalse(purple.empty)
        assertFalse(picture.empty)
    }
}
