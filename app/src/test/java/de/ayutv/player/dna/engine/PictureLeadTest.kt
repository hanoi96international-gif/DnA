package de.ayutv.player.dna.engine

import de.ayutv.player.dna.engine.PictureLead.Start
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PictureLeadTest {
    private val ms = 1_000L
    /** Vom Sender kam schon viel mehr, als der Decoder fertig hat. */
    private val plenty = 9_000 * ms

    /** Er arbeitet vor: Sobald vier Bilder da sind, beginnt der Ton, und zwar ohne Stille. */
    @Test
    fun aDecoderThatWorksAheadNeedsNoSilence() {
        val lead = PictureLead(fromUs = 1_000 * ms, sinceMs = 0)
        assertEquals(Start.WAIT, lead.start(1_020 * ms, 10, 10, plenty))
        assertEquals(Start.WAIT, lead.start(1_060 * ms, 60, 70, plenty))
        assertEquals(Start.SOUND, lead.start(1_080 * ms, 90, 90, plenty))
    }

    /** Er steht, bis ihm die App das zweite Bild abnimmt: Warten bringt nichts, dann beginnt der Ton mit Stille. */
    @Test
    fun aDecoderThatStandsGetsSilence() {
        val lead = PictureLead(fromUs = 0, sinceMs = 0)
        assertEquals(Start.WAIT, lead.start(20 * ms, 40, 40 + PictureLead.IDLE_MS, plenty))
        assertEquals(Start.SILENCE, lead.start(20 * ms, 40, 41 + PictureLead.IDLE_MS, plenty))
    }

    /** Es kommt immer wieder eins, aber viel zu langsam: nicht ewig warten, auch er bekommt den Anlauf. */
    @Test
    fun aSlowDecoderIsNotWaitedForForLong() {
        val lead = PictureLead(fromUs = 0, sinceMs = 0)
        for (n in 1L..3L) assertEquals(Start.WAIT, lead.start(n * 20 * ms, n * 80, n * 80, plenty))
        assertEquals(Start.SILENCE, lead.start(60 * ms, 240, PictureLead.WAIT_MS + 1, plenty))
    }

    /** Der Ton-Decoder ging erst auf, als das Bild längst stand: Dann wird nicht noch einmal gewartet. */
    @Test
    fun theTimeItTookToOpenTheSoundCounts() {
        assertEquals(Start.SILENCE, PictureLead(fromUs = 0, sinceMs = 100).start(20 * ms, 130, 600, plenty))
        assertEquals(Start.SOUND, PictureLead(fromUs = 0, sinceMs = 100).start(80 * ms, 130, 600, plenty))
    }

    /** Ein Film mit 25 Bildern je Sekunde: Zwei Bilder Vorlauf genügen. */
    @Test
    fun twoPicturesOfAFilmAreEnough() {
        assertEquals(Start.SOUND, PictureLead(fromUs = 0, sinceMs = 0).start(80 * ms, 0, 0, plenty))
    }

    /** Die Stille dauert, bis er vorausliegt: vorher wird nachgelegt, bevor sie ausgeht, danach kommt der Ton. */
    @Test
    fun theSilenceLastsUntilTheDecoderLeads() {
        val lead = PictureLead(fromUs = 0, sinceMs = 0)
        assertEquals(0L, lead.moreUs(20 * ms, leftUs = 150 * ms, silentUs = 150 * ms, plenty))
        var silent = 150 * ms
        var now = 0L
        // Bild2, Runde 1: Die ersten drei Bilder nach dem Loslassen dauerten 130, 136 und 20 ms.
        fun newest() = if (now >= 286 * ms) 80 * ms else if (now >= 266 * ms) 60 * ms else if (now >= 130 * ms) 40 * ms else 20 * ms
        while (true) {
            val more = lead.moreUs(newest(), silent - now, silent, plenty) ?: break
            silent += more
            assertEquals("Nie geht sie aus", true, silent - now >= 95 * ms)
            now += 5 * ms
        }
        assertEquals("Der Ton beginnt, sobald er vorausliegt", 290 * ms, now)
        assertEquals("und die Stille davor reicht genau bis dahin", true, silent in 385 * ms..410 * ms)
    }

    /** Radio mit einem Standbild je Sekunde: Das nächste ist noch nicht einmal gesendet, darauf wartet der Ton nicht. */
    @Test
    fun nobodyWaitsForPicturesThatAreNotThereYet() {
        val lead = PictureLead(fromUs = 500 * ms, sinceMs = 0)
        assertEquals(Start.SOUND, lead.start(500 * ms, 0, 0, receivedUs = 500 * ms))
        assertNull(lead.moreUs(500 * ms, leftUs = 50 * ms, silentUs = 150 * ms, receivedUs = 500 * ms))
        // Zwei sind da, 40 ms auseinander: auf das zweite.
        assertEquals(Start.WAIT, lead.start(500 * ms, 0, 0, receivedUs = 540 * ms))
        assertEquals(Start.SOUND, lead.start(540 * ms, 0, 0, receivedUs = 540 * ms))
    }

    /** Ein Decoder, der stehen bleibt, hält den Ton nicht auf. */
    @Test
    fun theSilenceEnds() {
        assertNull(PictureLead(fromUs = 0, sinceMs = 0).moreUs(20 * ms, leftUs = 50 * ms, silentUs = PictureLead.MOST_US, plenty))
    }
}
