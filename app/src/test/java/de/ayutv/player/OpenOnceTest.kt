package de.ayutv.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenOnceTest {
    private var time = 100L
    private val once = OpenOnce(holdMs = 5_000) { time }

    @Test
    fun quickSecondPressOpensNothing() {
        assertTrue(once.begin())
        time += 14
        assertFalse(once.begin())
        time += 2_000
        assertFalse("langsames Gerät: Player noch nicht da", once.begin())
    }

    @Test
    fun backInTheMenusTheNextPressCountsAtOnce() {
        assertTrue(once.begin())
        time += 300
        once.done()
        assertTrue(once.begin())
    }

    @Test
    fun aPlayerThatNeverCameDoesNotBlockForever() {
        assertTrue(once.begin())
        time += 5_000
        assertTrue(once.begin())
        // Abgewiesene Tasten verlängern die Sperre nicht.
        time += 4_000
        assertFalse(once.begin())
        time += 1_000
        assertTrue(once.begin())
    }
}
