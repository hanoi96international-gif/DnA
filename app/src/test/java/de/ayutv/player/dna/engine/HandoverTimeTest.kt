package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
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
}
