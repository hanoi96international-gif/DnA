package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Test

class KeyTargetTest {
    private fun pick(now: Int, vararg keys: Int) = KeyTarget.pick(keys.asSequence().map { it * 1000L }, now * 1000L, 300_000, 600_000) / 1000

    @Test
    fun theLastOneBeforeTheClock() {
        assertEquals(9_800, pick(10_000, 6_000, 8_000, 9_800, 12_000))
        assertEquals("kurz nach der Uhr", 10_200, pick(10_000, 8_000, 9_000, 10_200, 12_000))
        assertEquals("nur voraus", 14_000, pick(10_000, 14_000, 16_000))
        assertEquals(Long.MIN_VALUE, KeyTarget.pick(emptySequence(), 0, 300_000, 600_000))
    }

    @Test
    fun notOneThatIsAlreadyTooLate() {
        // Schlüsselbilder alle 2 s, das letzte 1,5 s hinter der Uhr: Sein erstes Bild löste gleich den nächsten Sprung aus.
        assertEquals(10_500, pick(10_000, 4_500, 6_500, 8_500, 10_500, 12_500))
        // Das nächste liegt weit voraus (Film, alle 10 s eines): Bis dahin stünde das Bild.
        assertEquals(8_500, pick(10_000, 8_500, 18_500))
        assertEquals("nichts dahinter", 8_500, pick(10_000, 6_500, 8_500))
    }
}
