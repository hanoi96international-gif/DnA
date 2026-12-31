package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameGridTest {
    private val vsyncNs = 20_000_000L // 50 Hz

    /** Wie viele Bildwechsel jedes Bild steht: 25 Bilder/s an 50 Hz, die Uhr schwankt um ±3 ms, Bilder liegen fast mittig dazwischen. */
    private fun shownFor(time: (Int, Long) -> Long): Map<Long, Int> {
        val random = java.util.Random(7)
        val at = (0 until 500).map { i ->
            val ideal = 1_000_000_000L + i * 40_000_000L + vsyncNs / 2 - 800_000L
            Math.round(time(i, ideal + ((random.nextDouble() - 0.5) * 6_000_000).toLong()).toDouble() / vsyncNs)
        }
        // Die ersten Bilder, bis sich der Bezugspunkt eingependelt hat, zählen nicht.
        return at.drop(100).zipWithNext { a, b -> b - a }.groupingBy { it }.eachCount()
    }

    @Test
    fun everyPictureStaysEquallyLong() {
        val raw = shownFor { _, wanted -> wanted }
        assertTrue("direkt nach der Uhr ruckelt es: $raw", raw.filterKeys { it != 2L }.values.sum() > 50)
        val grid = FrameGrid()
        val even = shownFor { i, wanted -> grid.at(i * 40_000L, wanted, 1f) }
        assertEquals("auf dem Raster: $even", setOf(2L), even.keys)
    }

    @Test
    fun aJumpStartsANewGrid() {
        val grid = FrameGrid()
        assertEquals(1_000L, grid.at(0, 1_000, 1f))
        assertEquals("Hänger von 300 ms", 340_000_000L, grid.at(40_000, 340_000_000, 1f))
        assertEquals(380_000_000L, grid.at(80_000, 380_000_000, 1f))
    }

    @Test
    fun aSlowlyDriftingClockIsFollowed() {
        val grid = FrameGrid()
        var target = 0L
        // Die Uhr läuft 0,1 % schneller als das Display.
        for (i in 0..5_000) target = grid.at(i * 40_000L, (i * 40_000_000L * 0.999).toLong(), 1f)
        val wanted = (5_000 * 40_000_000L * 0.999).toLong()
        assertTrue("${(target - wanted) / 1000} µs", kotlin.math.abs(target - wanted) < 2_000_000)
    }

    @Test
    fun followsTheSpeed() {
        val grid = FrameGrid()
        assertEquals(0L, grid.at(0, 0, 2f))
        assertEquals(20_000_000L, grid.at(40_000, 20_000_000, 2f))
    }
}
