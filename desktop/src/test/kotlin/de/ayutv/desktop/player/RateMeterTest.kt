package de.ayutv.desktop.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RateMeterTest {
    /** Rate nach einer halben Sekunde, Zeiten wie in einer MKV auf ganze Millisekunden gerundet. */
    private fun measured(fps: Double): Double {
        val meter = RateMeter()
        var rate: Double? = null
        for (i in 0..(fps / 2).toInt()) rate = meter.add(Math.round(i * 1000 / fps) * 1000) ?: rate
        return rate!!
    }

    @Test
    fun roundedTimesStillFindTheDisplayMode() {
        val monitor = listOf(24, 50, 60)
        for ((fps, hz) in listOf(23.976 to 24, 25.0 to 50, 29.97 to 60, 50.0 to 50, 59.94 to 60)) {
            assertEquals("$fps", hz, DisplayRate.choose(measured(fps), monitor))
            assertEquals("$fps", fps, measured(fps), fps * 0.005)
        }
    }

    @Test
    fun gapsStartOver() {
        val meter = RateMeter()
        for (i in 0..20) meter.add(i * 40_000L)
        assertNull(meter.add(5_000_000))
        var rate: Double? = null
        for (i in 1..12) rate = meter.add(5_000_000 + i * 20_000L)
        assertEquals(50.0, rate!!, 0.01)
    }
}
