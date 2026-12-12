package de.ayutv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameLookTest {
    private fun rgb(r: Int, g: Int, b: Int) = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    private fun flat(r: Int, g: Int, b: Int) = IntArray(32 * 18) { rgb(r, g, b) }

    @Test
    fun purpleFieldFromTheReportIsAColorFault() {
        // Schwarz in YCbCr (16/128/128) als RGB gelesen bzw. ein Decoder-Puffer mit vollen Farbebenen: lila Fläche.
        val look = FrameLook.classify(flat(128, 16, 128))
        assertEquals(FrameLook.Kind.PURPLE, look.kind)
        assertTrue(look.colorFault)
        assertEquals("einfarbig lila (Ø R 128 G 16 B 128, Streuung 0)", look.describe())
        // Leichtes Rauschen (Kompression, Skalierung) ändert daran nichts.
        val noisy = IntArray(32 * 18) { i -> if (i % 2 == 0) rgb(132, 18, 131) else rgb(124, 14, 125) }
        assertEquals(FrameLook.Kind.PURPLE, FrameLook.classify(noisy).kind)
    }

    @Test
    fun emptyYuvBufferIsGreen() {
        assertEquals(FrameLook.Kind.GREEN, FrameLook.classify(flat(0, 135, 0)).kind)
        assertTrue(FrameLook.classify(flat(0, 135, 0)).colorFault)
    }

    @Test
    fun blackAndPlainFieldsAreNoFault() {
        assertEquals(FrameLook.Kind.BLACK, FrameLook.classify(flat(0, 0, 0)).kind)
        assertEquals(FrameLook.Kind.BLACK, FrameLook.classify(flat(16, 16, 16)).kind)
        assertEquals(FrameLook.Kind.FLAT, FrameLook.classify(flat(30, 60, 160)).kind)
        assertFalse(FrameLook.classify(flat(30, 60, 160)).colorFault)
        assertFalse(FrameLook.classify(flat(0, 0, 0)).colorFault)
    }

    @Test
    fun pictureWithStructureIsContent() {
        // Rasen mit Spielern und Bande: große Streuung.
        val pitch = IntArray(32 * 18) { i ->
            when {
                i % 7 == 0 -> rgb(240, 240, 240)
                i / 32 < 3 -> rgb(40, 40, 60)
                else -> rgb(40, 120, 45)
            }
        }
        val look = FrameLook.classify(pitch)
        assertEquals(FrameLook.Kind.CONTENT, look.kind)
        assertFalse(look.colorFault)
        // Inhalt, aber im Ganzen lila (Farbumrechnung vertauscht): kein Neustart-Grund, aber im Protokoll erkennbar.
        val tinted = IntArray(32 * 18) { i -> if (i % 5 == 0) rgb(200, 90, 210) else rgb(128, 16, 128) }
        assertEquals(FrameLook.Kind.PURPLE_TINT, FrameLook.classify(tinted).kind)
        assertFalse(FrameLook.classify(tinted).colorFault)
    }
}
