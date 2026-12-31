package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Test

class RealTimePaceTest {
    private val pace = RealTimePace()

    /** Lauf 53022863432, vorrat3: Nach 19 s war 2 s mehr Ton verbraucht, als Zeit vergangen war. */
    @Test
    fun anOutputThatPlaysTooFastAddsUp() {
        for (s in 0..19) pace.note("Ton", s * 1_105_000L, 7_000_000L + s * 1_000_000L)
        assertEquals(1_995_000L, pace.aheadUs)
    }

    @Test
    fun runningInRealTimeStaysAtZero() {
        for (s in 0..60) pace.note("Uhr", 90_000_000L + s * 1_000_000L, s * 1_000_000L)
        assertEquals(0L, pace.aheadUs)
    }

    /** Eine neue Tonausgabe zählt wieder ab null: Das ist kein Sprung zurück. */
    @Test
    fun anotherSourceKeepsWhatWasMeasuredSoFar() {
        pace.note(1, 0, 0)
        pace.note(1, 5_300_000, 5_000_000)
        pace.note(2, 0, 6_000_000)
        pace.note(2, 5_000_000, 11_000_000)
        assertEquals(300_000L, pace.aheadUs)
    }

    @Test
    fun aGapInTheMeasurementIsNotCounted() {
        pace.note(1, 0, 0)
        pace.note(null, null, 1_000_000)
        pace.note(1, 9_000_000, 2_000_000)
        pace.note(1, 9_900_000, 3_000_000)
        assertEquals(-100_000L, pace.aheadUs)
        pace.reset()
        assertEquals(0L, pace.aheadUs)
    }
}
