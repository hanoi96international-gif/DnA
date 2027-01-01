package de.ayutv.desktop.player

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/** Nur solange etwas läuft, geht die App Programmen im Hintergrund vor, auch mit mehreren Bildern zugleich. */
class PrecedenceTest {
    private var own = 0

    @Before fun onlyOnWindows() {
        assumeTrue("nur Windows", DesktopEngine.isWindows)
        own = Precedence.level()!!
    }

    @After fun back() { if (own != 0) Precedence.set(own) }

    @Test
    fun onlyWhileSomethingPlays() {
        // „Niedriger als normal“ erbt sie von einer Windows-Aufgabe, und so läuft auch der Prüfrechner.
        for (start in listOf(Precedence.NORMAL, Precedence.BELOW_NORMAL)) {
            Precedence.set(start)
            Precedence.begin()
            assertEquals(Precedence.ABOVE_NORMAL, Precedence.level())
            assertTrue("Vorrang fürs Zusammensetzen der Fenster", Precedence.composer)
            Precedence.begin()
            Precedence.end()
            assertEquals(Precedence.ABOVE_NORMAL, Precedence.level())
            assertTrue(Precedence.composer)
            Precedence.end()
            assertEquals(start, Precedence.level())
            assertFalse(Precedence.composer)
        }
    }

    @Test
    fun whatTheUserChoseStays() {
        Precedence.set(Precedence.HIGH)
        Precedence.begin()
        assertEquals(Precedence.HIGH, Precedence.level())
        Precedence.end()
        assertEquals(Precedence.HIGH, Precedence.level())
        // Während etwas läuft, selbst verstellt.
        Precedence.set(Precedence.NORMAL)
        Precedence.begin()
        Precedence.set(Precedence.HIGH)
        Precedence.end()
        assertEquals(Precedence.HIGH, Precedence.level())
    }
}
