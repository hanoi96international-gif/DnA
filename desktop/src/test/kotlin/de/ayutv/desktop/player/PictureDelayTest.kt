package de.ayutv.desktop.player

import org.junit.Assert.assertEquals
import org.junit.Test

class PictureDelayTest {
    private val delay = PictureDelay()
    private var now = 0L

    private fun picture(ms: Int, again: Boolean = false) {
        val picture = Any()
        delay.handed(picture, now)
        delay.drawn(picture, now + ms * 1_000_000L)
        if (again) delay.drawn(picture, now + 500 * 1_000_000L)
        now += 20_000_000
    }

    /** Zeichnen plus ein Bildwechsel des Bildschirms; vorher gibt es nichts auszugleichen. */
    @Test
    fun drawingAndOneRefreshOfTheScreen() {
        delay.rate = 50
        repeat(4) { picture(6) }
        assertEquals(0, delay.us)
        picture(6)
        assertEquals(26_000, delay.us)
        delay.rate = 100
        assertEquals(16_000, delay.us)
        // Rate unbekannt: 60 Hz.
        delay.rate = 0
        assertEquals(22_666, delay.us)
    }

    /** Einzelne Hänger der Oberfläche und Zeichnen ohne neues Bild (Maus bewegt) verschieben nichts, eine langsamere Oberfläche schon. */
    @Test
    fun onlyWhatLastsCounts() {
        delay.rate = 50
        repeat(20) { picture(if (it % 5 == 3) 90 else 6, again = true) }
        assertEquals(26_000, delay.us)
        repeat(25) { picture(15) }
        assertEquals(35_000, delay.us)
        repeat(25) { picture(400) }
        assertEquals(60_000, delay.us)
    }

    /** Ein Bild, das inzwischen ersetzt ist, zählt nicht. */
    @Test
    fun replacedPictureDoesNotCount() {
        repeat(10) {
            val old = Any()
            delay.handed(old, now)
            delay.handed(Any(), now + 1)
            delay.drawn(old, now + 5_000_000)
        }
        assertEquals(0, delay.us)
    }
}
