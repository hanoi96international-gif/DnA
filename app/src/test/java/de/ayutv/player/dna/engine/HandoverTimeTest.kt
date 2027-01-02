package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HandoverTimeTest {
    @Test
    fun theFirstPictureDoesNotCount() {
        val time = HandoverTime()
        time.add(87_000)
        assertEquals(0L, time.us)
        time.add(5_000)
        assertEquals(0L, time.us)
        time.add(6_000)
        assertEquals("Das erste legt noch Speicher an", 6_000L, time.us)
    }

    @Test
    fun onlyTwoOfSixteenTakeLonger() {
        val time = HandoverTime()
        for (ms in listOf(4, 9, 5, 6, 14, 5, 4, 7, 5, 6, 5, 10, 4, 5, 8, 6)) time.add(ms * 1_000L)
        assertEquals(9_000L, time.us)
        // Die Last ist weg: bald gilt die neue Zeit.
        repeat(15) { time.add(2_000) }
        assertEquals(2_000L, time.us)
        // Und sie kommt wieder.
        repeat(3) { time.add(12_000) }
        assertEquals(12_000L, time.us)
    }

    /** Zwei einzelne lange ändern nichts an der üblichen Zeit, drei hintereinander schon. */
    @Test
    fun theUsualTimeIgnoresHiccupsButNotAChange() {
        val time = HandoverTime()
        time.add(150_000)
        assertEquals(0L, time.usualUs)
        for (ms in listOf(30, 34, 28, 31, 33, 29, 32, 30, 35, 31)) time.add(ms * 1_000L)
        repeat(2) { time.add(125_000) }
        assertTrue("${time.usualUs}", time.usualUs in 30_000..33_000)
        time.add(90_000)
        assertEquals(90_000L, time.usualUs)
        time.add(30_000)
        assertTrue("${time.usualUs}", time.usualUs in 30_000..34_000)
    }

    /**
     * Anlauf des eigenen Decoders (Gerätetest 02.01., `bild3`, Runde 4): Für die ersten acht Bilder wird Speicher angelegt, das dauert hier bis zu 173 ms. Danach sind sie im
     * Umlauf, und es sind 6 bis 9 ms.
     */
    @Test
    fun picturesThatNeedNewMemorySayNothing() {
        val time = HandoverTime()
        for (ms in listOf(64, 89, 138, 173, 180, 60, 45, 90)) {
            time.add(ms * 1_000L, newMemory = true)
            assertEquals(0L, time.us)
        }
        for (ms in listOf(8, 7, 9, 6, 7, 8)) time.add(ms * 1_000L)
        assertTrue("${time.us}", time.us in 7_000..9_000)
        // Werden nie welche frei, ist das eben seine Zeit.
        val never = HandoverTime()
        repeat(30) { never.add(40_000, newMemory = true) }
        assertEquals(40_000L, never.us)
    }
}
