package de.ayutv.desktop.player

import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Nur solange etwas läuft, geht die App Programmen im Hintergrund vor, auch mit mehreren Bildern zugleich. */
class PrecedenceTest {
    @Test
    fun onlyWhileSomethingPlays() {
        assumeTrue("nur Windows", Precedence.level() == Precedence.NORMAL)
        Precedence.begin()
        assertEquals(Precedence.ABOVE_NORMAL, Precedence.level())
        Precedence.begin()
        Precedence.end()
        assertEquals(Precedence.ABOVE_NORMAL, Precedence.level())
        Precedence.end()
        assertEquals(Precedence.NORMAL, Precedence.level())
    }
}
