package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PictureLeadTest {
    private val ms = 1_000L

    /** Er arbeitet vor: Sobald vier Bilder da sind, beginnt der Ton, und zwar ohne Stille. */
    @Test
    fun aDecoderThatWorksAheadNeedsNoSilence() {
        val lead = PictureLead(fromUs = 1_000 * ms, newestUs = 1_000 * ms, sinceMs = 0)
        assertNull(lead.runUpUs(1_020 * ms, 10))
        assertNull(lead.runUpUs(1_060 * ms, 60))
        assertEquals(0L, lead.runUpUs(1_080 * ms, 90))
    }

    /** Er steht, bis ihm die App das zweite Bild abnimmt: Warten bringt nichts, dann beginnt der Ton mit Stille. */
    @Test
    fun aDecoderThatStandsGetsTheRunUp() {
        val lead = PictureLead(fromUs = 0, newestUs = 0, sinceMs = 0)
        assertNull(lead.runUpUs(20 * ms, 40))
        assertNull(lead.runUpUs(20 * ms, 40 + PictureLead.IDLE_MS))
        assertEquals(PictureLead.RUN_UP_US, lead.runUpUs(20 * ms, 41 + PictureLead.IDLE_MS))
    }

    /** Es kommt immer wieder eins, aber viel zu langsam: nicht ewig warten, auch er bekommt den Anlauf. */
    @Test
    fun aSlowDecoderIsNotWaitedForForLong() {
        val lead = PictureLead(fromUs = 0, newestUs = 0, sinceMs = 0)
        assertNull(lead.runUpUs(20 * ms, 80))
        assertNull(lead.runUpUs(40 * ms, 160))
        assertNull(lead.runUpUs(60 * ms, 240))
        assertEquals(PictureLead.RUN_UP_US, lead.runUpUs(60 * ms, PictureLead.WAIT_MS + 1))
    }

    /** Ein Film mit 25 Bildern je Sekunde: Zwei Bilder Vorlauf genügen. */
    @Test
    fun twoPicturesOfAFilmAreEnough() {
        assertEquals(0L, PictureLead(fromUs = 0, newestUs = 80 * ms, sinceMs = 0).runUpUs(80 * ms, 0))
    }
}
