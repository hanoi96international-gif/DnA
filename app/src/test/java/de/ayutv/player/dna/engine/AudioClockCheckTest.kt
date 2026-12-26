package de.ayutv.player.dna.engine

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioClockCheckTest {
    private val buffer = 250_000L

    @Test
    fun normalSpeedAndShortDropoutsAreFine() {
        for (ratio in listOf(0.6, 0.84, 1.0, 1.04, 1.6)) assertTrue("$ratio", AudioClockCheck.believable(ratio, null, buffer))
    }

    @Test
    fun anOutputThatRunsDryReallyIsThatSlow() {
        // Rundgang 26.12.: 0,59 und 0,42 – die Ausgabe war immer wieder leer, es stand also höchstens ein Puffer aus.
        assertTrue(AudioClockCheck.believable(0.59, 0, buffer))
        assertTrue(AudioClockCheck.believable(0.42, 240_000, buffer))
        // Die gemeldete Stelle liegt um die Laufzeit bis zum Lautsprecher zurück.
        assertTrue(AudioClockCheck.believable(0.42, 600_000, buffer))
    }

    @Test
    fun wrongUnitsAreNotBelieved() {
        // Halbe Einheit: In 4 s blieben 2 s scheinbar ungespielt, mehr als in die Ausgabe passt.
        assertFalse(AudioClockCheck.believable(0.5, 2_000_000, buffer))
        // Weiter gespielt, als geschrieben wurde.
        assertFalse(AudioClockCheck.believable(0.5, -900_000, buffer))
        // Doppelt so schnell; beim Durchreichen ist das Geschriebene nicht bekannt.
        assertFalse(AudioClockCheck.believable(2.0, 0, buffer))
        assertFalse(AudioClockCheck.believable(0.5, null, buffer))
    }

    @Test
    fun aStandingOutputDoesNotHoldThePicture() {
        assertFalse(AudioClockCheck.believable(0.0, 200_000, buffer))
        assertFalse(AudioClockCheck.believable(-1.0, 0, buffer))
    }
}
