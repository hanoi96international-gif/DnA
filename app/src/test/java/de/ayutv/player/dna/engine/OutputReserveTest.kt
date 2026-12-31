package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OutputReserveTest {
    @Test
    fun startsSmallAndGrowsDeep() {
        assertEquals(12_000, OutputReserve.startFrames(48_000, 1_000))
        assertEquals(36_000, OutputReserve.deepFrames(48_000, 1_000))
        // Ein Gerät, das selbst viel verlangt, bekommt es – und wird nie kleiner als zum Start.
        assertEquals(20_000, OutputReserve.startFrames(48_000, 5_000))
        assertEquals(40_000, OutputReserve.startFrames(48_000, 10_000))
        assertEquals(40_000, OutputReserve.deepFrames(48_000, 10_000))
    }

    /** Der Schlaf darf den Vorrat nie nennenswert leeren, egal wie groß die Tonausgabe wirklich wurde und wie schnell sie spielt. */
    @Test
    fun sleepingNeverEmptiesTheOutput() {
        for (rate in listOf(8_000, 44_100, 48_000, 192_000)) for (frames in listOf(rate / 25, rate / 10, rate / 4, rate * 3 / 4, rate * 2)) for (speed in listOf(0.5f, 1f, 1.042f, 2f, 4f)) {
            val playedInSleep = OutputReserve.pauseMs(frames, rate, speed) * speed * rate / 1000
            assertTrue("$rate Hz, $frames Proben, Tempo $speed: $playedInSleep gespielt", playedInSleep <= maxOf(frames / 8.0, 5.0 * speed * rate / 1000))
        }
        assertEquals(31L, OutputReserve.pauseMs(12_000, 48_000, 1f))
        assertEquals(40L, OutputReserve.pauseMs(36_000, 48_000, 1f))
        // Unbekannt: wie bisher.
        assertEquals(5L, OutputReserve.pauseMs(0, 48_000, 1f))
        assertEquals(5L, OutputReserve.pauseMs(12_000, 0, 1f))
    }

    /** Der Nachschub setzt aus, die Tonausgabe hat noch Ton: weiterspielen, statt anzuhalten. */
    @Test
    fun holdsOnlyWhenTheOutputIsNearlyEmpty() {
        assertFalse(OutputReserve.ranDry(300, 450))
        assertFalse(OutputReserve.ranDry(650, 100))
        assertTrue(OutputReserve.ranDry(700, 50))
        // Kurze Lücke, auch bei leerer Ausgabe: noch nicht.
        assertFalse(OutputReserve.ranDry(100, 0))
        // Durchreichen (Stand unbekannt): wie bisher nach 200 ms.
        assertTrue(OutputReserve.ranDry(200, null))
        // Meldet die Tonausgabe dauerhaft, sie habe noch etwas, ist nach einer Sekunde Schluss.
        assertTrue(OutputReserve.ranDry(1_000, 700))
    }
}
