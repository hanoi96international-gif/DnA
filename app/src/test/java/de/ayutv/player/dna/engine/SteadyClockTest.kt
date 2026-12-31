package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class SteadyClockTest {
    /** Ein Tonausgang, der seine Stelle nur alle 10 ms weiterzählt (Windows), alle 5 ms gefragt. */
    private fun stepping(nowUs: Long) = nowUs / 10_000 * 10_000

    @Test
    fun stepsOfTheOutputDoNotReachThePicture() {
        val clock = SteadyClock()
        var rawWorst = 0L
        var worst = 0L
        var before = clock.next(stepping(0), 0)
        var rawBefore = 0L
        for (i in 1..2_000) {
            val now = i * 5_000L
            val us = clock.next(stepping(now), now)
            if (i > 200) {
                worst = maxOf(worst, abs(us - before - 5_000))
                rawWorst = maxOf(rawWorst, abs(stepping(now) - rawBefore - 5_000))
            }
            before = us
            rawBefore = stepping(now)
        }
        assertEquals("roh: jeder Schritt 5 ms daneben", 5_000L, rawWorst)
        assertTrue("geglättet: $worst µs", worst < 700)
        assertTrue("bleibt bei der Tonausgabe: ${before - 10_000_000}", abs(before - 10_000_000L) < 10_000)
    }

    /** Kurz vor einem Bild wird im Millisekundentakt gefragt: Die Schritte dürfen dadurch nicht wieder durchkommen. */
    @Test
    fun askingOftenDoesNotBringTheStepsBack() {
        val clock = SteadyClock()
        var before = 0L
        for (i in 0..5_000) {
            val now = i * 1_000L
            val us = clock.next(stepping(now), now)
            if (i > 2_000) assertTrue("bei $i ms: ${us - before} µs in einer Millisekunde", abs(us - before - 1_000) < 60)
            before = us
        }
    }

    @Test
    fun jumpsAreTakenAtOnce() {
        val clock = SteadyClock()
        clock.next(0, 0)
        assertEquals(5_000_000L, clock.next(5_000_000, 20_000))
        assertEquals(1_000_000L, clock.next(1_000_000, 40_000))
    }

    @Test
    fun afterAResetTheNextValueCounts() {
        val clock = SteadyClock()
        clock.next(0, 0)
        clock.reset()
        assertEquals(100_000L, clock.next(100_000, 3_000_000))
    }

    @Test
    fun followsAnotherSpeed() {
        val clock = SteadyClock()
        var us = 0L
        for (i in 0..500) us = clock.next((i * 10_000 * 1.5).toLong(), i * 10_000L, 1.5f)
        assertTrue("$us", abs(us - 7_500_000) < 1_000)
    }
}
