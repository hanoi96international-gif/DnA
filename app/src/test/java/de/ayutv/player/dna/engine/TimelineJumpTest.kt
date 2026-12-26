package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TimelineJumpTest {
    private val s = 1_000_000L

    /** Bilder [pts] (Sekunden) gegen eine Uhr, die um [clock] verschoben ist; Rückgabe: bei welchen ein Sprung gemeldet wird. */
    private fun jumps(vararg frames: Triple<Double, Double, Double>, sound: Boolean = true): List<Double> {
        val jump = TimelineJump()
        return frames.filter { (pts, clock, newest) -> jump.check((pts * s).toLong(), ((pts - clock) * s).toLong(), (newest * s).toLong(), sound) }.map { it.first }
    }

    @Test
    fun aSlowDecoderIsNoJump() {
        // Rundgang 26.12.: Das Bild fällt immer weiter zurück, empfangen ist der Strom weit über die Uhr hinaus.
        assertTrue(jumps(Triple(1.0, 2.0, 11.0), Triple(1.5, 4.4, 14.0), Triple(1.6, 4.7, 14.5), Triple(2.0, 9.0, 20.0)).isEmpty())
        // Nach dem Sprung zum Schlüsselbild landet es weiter vorn und ist immer noch zu spät.
        assertTrue(jumps(Triple(1.0, 4.5, 12.0), Triple(4.5, 8.0, 12.0)).isEmpty())
        // Schon das allererste Bild kommt zu spät.
        assertFalse(TimelineJump().check(0, -4 * s, 10 * s, true))
        // Der Vorrat reicht gerade nicht mehr bis zur Uhr: trotzdem kein Sprung.
        assertTrue(jumps(Triple(1.0, 1.0, 3.0), Triple(1.1, 4.5, 3.0)).isEmpty())
    }

    @Test
    fun theSenderJumps() {
        // Vorwärts und rückwärts, neu verbunden: Das neue Bild liegt weit neben der Uhr.
        assertEquals(listOf(500.0), jumps(Triple(10.0, 10.0, 12.0), Triple(500.0, 10.1, 501.0)))
        assertEquals(listOf(0.0), jumps(Triple(100.0, 100.0, 101.0), Triple(0.0, 100.1, 1.0)))
        // Zurück um weniger als der Vorrat: Die Bildzeiten laufen rückwärts.
        assertEquals(listOf(96.0), jumps(Triple(100.0, 100.0, 101.0), Triple(96.0, 100.1, 98.0)))
        // Danach läuft die Uhr ab diesem Bild, kein weiterer Sprung.
        assertEquals(listOf(96.0), jumps(Triple(100.0, 100.0, 101.0), Triple(96.0, 100.1, 98.0), Triple(96.02, 95.87, 98.0)))
    }

    @Test
    fun nothingReceivedNearTheClockIsAJump() {
        // Der Ton ist schon in der neuen Zeit, vom Bild ist dort noch nichts angekommen: wie bisher neu ab dem Bild.
        assertEquals(listOf(10.0), jumps(Triple(10.0, 60.0, 12.0)))
        assertTrue(TimelineJump().check(0, -4 * s, Long.MIN_VALUE, true))
    }

    @Test
    fun aClockWithoutSoundMayGoBack() {
        // Sender ohne Ton nach einem Aussetzer im Netz: Was ankommt, liegt hinter der Uhr. Mit Ton wäre das kein Sprung.
        assertEquals(listOf(1.1), jumps(Triple(1.0, 1.0, 3.0), Triple(1.1, 4.5, 3.0), sound = false))
        // Reicht der Vorrat über die Uhr hinaus, ist auch ohne Ton nur der Decoder langsam.
        assertTrue(jumps(Triple(1.0, 1.0, 3.0), Triple(1.1, 4.5, 9.0), sound = false).isEmpty())
    }

    @Test
    fun askingAgainForTheSamePictureChangesNothing() {
        val jump = TimelineJump()
        repeat(5) { assertFalse(jump.check(10 * s, 200_000L, 12 * s, true)) }
        // Kleine Unordnung (B-Bilder) ist kein Rückwärtslaufen.
        assertFalse(jump.check(10 * s - 80_000, -3_500_000L, 20 * s, true))
    }

    @Test
    fun closeToTheClockIsNeverAJump() {
        assertTrue(jumps(Triple(10.0, 7.1, 12.0), Triple(10.1, 13.0, 9.0), Triple(5.0, 7.9, 5.0)).isEmpty())
    }
}
