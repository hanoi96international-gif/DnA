package de.ayutv.desktop.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** Die Stelle des Tons aus einem Ausgang, der sie nur in Schritten meldet. */
class SoundPositionTest {
    private fun stepping(us: Long, step: Long) = us / step * step

    /** Auch wenn nur alle 40 ms gefragt wird (25 Bilder je Sekunde), stimmt sie auf wenige Millisekunden; roh fehlen bis zu 22. */
    @Test
    fun coarseStepsAreSeenThrough() {
        val random = java.util.Random(1)
        for (step in listOf(1L, 5_000L, 10_000L, 22_000L)) for (every in listOf(1_000, 7_000, 40_000)) {
            val position = SoundPosition()
            var now = 1_000_000L
            var worst = 0L
            while (now < 20_000_000) {
                now += every + random.nextInt(2_000)
                val us = position.at(stepping(now - 1_000_000, step), now)
                if (now > 3_000_000) worst = maxOf(worst, abs(us - (now - 1_000_000)))
            }
            assertTrue("Schritt $step, alle $every µs: $worst µs daneben", worst < 5_000)
        }
    }

    @Test
    fun beforeTheSoundRunsItStands() {
        val position = SoundPosition()
        for (i in 0..20) assertEquals(500_000L, position.at(500_000, i * 10_000L))
        assertTrue(position.standing)
        position.at(501_000, 210_000)
        assertTrue(!position.standing)
    }

    /** Der Vorrat ist leer, der Ausgang steht: Die Uhr läuft nicht davon, und danach geht es an der richtigen Stelle weiter. */
    @Test
    fun whenTheSoundRunsDryThePositionStops() {
        val position = SoundPosition()
        var now = 0L
        repeat(200) { now += 5_000; position.at(stepping(now, 10_000), now) }
        val at = stepping(now, 10_000)
        var last = 0L
        repeat(100) { now += 5_000; last = position.at(at, now) }
        assertEquals(at, last)
        assertTrue(position.standing)
        val from = now
        repeat(20) { now += 5_000; last = position.at(stepping(at + now - from, 10_000), now) }
        assertTrue("${last - (at + now - from)}", abs(last - (at + now - from)) < 6_000)
    }
}
