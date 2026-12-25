package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClockRunawayTest {
    /** So viele Sekunden lang prüfen; Rückgabe = nach welchen Sekunden neu angesetzt würde. */
    private fun run(seconds: Int, watch: ClockRunaway = ClockRunaway(), clockAheadUs: (Int) -> Long, running: (Int) -> Boolean = { true }) =
        (1..seconds).filter { watch.check(running(it), 60_000_000L + clockAheadUs(it), 60_000_000L, it * 1000L) }

    @Test
    fun restartsOnceTheClockIsClearlyAhead() {
        // Jede Sekunde läuft die Uhr eine Sekunde weiter davon: nach 2 s Vorsprung noch drei Prüfungen abwarten.
        assertEquals(listOf(4), run(20, clockAheadUs = { it * 1_000_000L }))
    }

    @Test
    fun normalPlaybackIsNeverTouched() {
        assertTrue(run(600, clockAheadUs = { -3_000_000L }).isEmpty())
        // Der Vorrat ist gerade leer, die Uhr aber höchstens knapp darüber hinaus.
        assertTrue(run(600, clockAheadUs = { 1_500_000L }).isEmpty())
        // Kurz zurückgefallen, dann kommen wieder Daten.
        assertTrue(run(600, clockAheadUs = { if (it % 3 == 0) -1L else 4_000_000L }).isEmpty())
        // Angehalten, am Puffern, mit Ton-Uhr oder mit Bildern im Vorrat.
        assertTrue(run(600, clockAheadUs = { 9_000_000L }, running = { false }).isEmpty())
    }

    @Test
    fun doesNotRestartForever() {
        val watch = ClockRunaway()
        val at = run(600, watch, clockAheadUs = { 9_000_000L })
        assertEquals(ClockRunaway.MAX_RESTARTS, at.size)
        assertTrue(at.zipWithNext().all { (a, b) -> (b - a) * 1000L >= ClockRunaway.PAUSE_MS })
        assertFalse(watch.check(true, 99_000_000L, 1L, 10_000_000L))
        // Nächster Sender: wieder erlaubt.
        watch.reset()
        assertEquals(1, run(10, watch, clockAheadUs = { 9_000_000L }).size)
    }
}
