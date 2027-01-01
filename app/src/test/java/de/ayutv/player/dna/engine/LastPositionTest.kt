package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Die Stelle, die der Player auf dem Hauptthread anzeigt. */
class LastPositionTest {
    private val s = 1_000_000_000L

    @Test
    fun runsOnUntilTheValueIsTooOld() {
        val p = LastPosition()
        assertNull(p.at(5 * s, 2 * s))
        p.note(1_000_000, 10 * s, running = true, speed = 1.5f)
        assertEquals(2_500_000L, p.at(11 * s, 2 * s))
        assertNull(p.at(13 * s, 2 * s))
        assertEquals(1_000_000L, p.known())
        p.clear()
        assertNull(p.known())
    }

    @Test
    fun staysWhereItWasShownWhenPaused() {
        val p = LastPosition()
        p.note(1_000_000, 10 * s, running = true, speed = 1f)
        // Bild- und Ton-Thread hatten seit 600 ms keine Zeit: Angezeigt wurde trotzdem weitergerechnet, dort bleibt es stehen.
        p.stop(10 * s + 600_000_000L, 2 * s)
        assertEquals(1_600_000L, p.at(11 * s, 2 * s))
        assertEquals(1_600_000L, p.at(60 * s, 2 * s))
        p.stop(70 * s, 2 * s)
        assertEquals(1_600_000L, p.at(80 * s, 2 * s))
        p.go(80 * s)
        assertEquals(1_600_000L, p.at(80 * s, 2 * s))
        assertEquals(2_100_000L, p.at(80 * s + s / 2, 2 * s))
    }

    /** `keys` 01.01.: Die Uhr fürs Bild ging beim Anhalten um die 250 ms zurück, die der Ton zum Wiedereinsetzen braucht, und die Anzeige sprang mit. */
    @Test
    fun theClockWaitingForTheSoundDoesNotMoveTheShownPosition() {
        val p = LastPosition()
        val ms = 1_000_000L
        p.note(6_487_000, 10 * s, running = true, speed = 1f)
        p.stop(10 * s, 2 * s)
        for (later in 0L..30L) {
            p.note(6_237_000, 10 * s + later * 100 * ms, running = false, speed = 1f)
            assertEquals(6_487_000L, p.at(10 * s + later * 100 * ms, 2 * s))
        }
        // Weiter: Die Anzeige wartet, bis die Uhr wieder dort ist, und läuft dann mit ihr.
        p.go(13 * s)
        var shown = 6_487_000L
        for (later in 0L..60L) {
            val now = 13 * s + later * 10 * ms
            val clock = 6_237_000 + later * 10_000
            p.note(clock, now, running = true, speed = 1f)
            val at = p.at(now, 2 * s)!!
            assertTrue("zurück: $at nach $shown", at >= shown)
            assertEquals(maxOf(6_487_000L, clock), at)
            shown = at
        }
    }

    /** Auch ohne neuen Wert (Bild- und Ton-Thread beschäftigt) läuft die wartende Anzeige von selbst weiter, sobald die Uhr dort ist. */
    @Test
    fun aWaitingPositionStartsByItself() {
        val p = LastPosition()
        p.note(5_000_000, 10 * s, running = true, speed = 2f)
        p.note(4_800_000, 10 * s, running = true, speed = 2f)
        assertEquals(5_000_000L, p.at(10 * s + 100_000_000L, 2 * s))
        assertEquals(5_200_000L, p.at(10 * s + 200_000_000L, 2 * s))
    }

    /** Ein Zeitsprung im Sender ist kein Warten: Die Anzeige geht mit. */
    @Test
    fun aRealJumpBackIsShownAtOnce() {
        val p = LastPosition()
        p.note(50_000_000, 10 * s, running = true, speed = 1f)
        p.note(20_000_000, 10 * s, running = true, speed = 1f)
        assertEquals(20_000_000L, p.at(10 * s, 2 * s))
    }

    /** Bis 0.75.1 vier einzelne Werte: neue Stelle, alter Zeitpunkt – der Hauptthread rechnete zu weit. */
    @Test
    fun aReaderNeverSeesHalfAnUpdate() {
        val p = LastPosition()
        val done = AtomicBoolean()
        // Jeder Wert liegt auf derselben Geraden: Weitergerechnet bis zur Sekunde 2 kommt immer dasselbe heraus.
        p.note(0, 0, running = true, speed = 1f)
        val writer = thread {
            var n = 0L
            while (!done.get()) {
                n = (n + 1_000_000) % s
                p.note(n / 1000, n, running = true, speed = 1f)
            }
        }
        try {
            repeat(2_000_000) { assertEquals(2_000_000L, p.at(2 * s)) }
        } finally {
            done.set(true)
            writer.join()
        }
    }
}
