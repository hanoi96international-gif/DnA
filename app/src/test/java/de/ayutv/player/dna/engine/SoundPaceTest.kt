package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.floor

/** Rückmeldung 30.12. („die Synchronität zwischen Bild und Ton geht zwischendurch verloren“): „Ton an Bildwechsel“ stieg immer weiter. */
class SoundPaceTest {
    private val period = 0.02 // 50 Hz

    private class Run(val pace: SoundPace, val rates: List<Double>, val phase: Double, val soundAheadMs: Double, val ignoredAtS: Int?)

    /**
     * [seconds] Sekunden mit 25 Bildern/s. [follows]: Läuft die Uhr mit, wenn der Ton schneller spielt? [clockOff]: um so viel geht die
     * Uhr von sich aus schneller als die echte Zeit; [displayOff]: so viel schneller wechselt das Display seine Bilder.
     */
    private fun run(seconds: Int, follows: Boolean, start: Double, clockOff: Double = 0.0, displayOff: Double = 0.0, fps: Int = 25, jitterMs: Double = 0.5): Run {
        val pace = SoundPace()
        val random = java.util.Random(7)
        var aheadS = -start * period // Uhr voraus = Bild früher
        var soundS = 0.0
        val rates = ArrayList<Double>()
        var ignoredAt: Int? = null
        var phase = start
        for (i in 0 until seconds * fps) {
            val step = 1.0 / fps
            aheadS += (clockOff + if (follows) pace.rate else 0.0) * step
            soundS += pace.rate * step
            val t = i * step
            // Das Bild wird fällig, wenn die Uhr seine Zeit erreicht; verglichen mit den Bildwechseln.
            val shown = t - aheadS + random.nextGaussian() * jitterMs / 1000
            val x = shown * (1 + displayOff) / period
            phase = x - floor(x + 0.5)
            pace.frame(phase, ((t - shown) * 1e6).toLong() + 5_000_000_000L)
            pace.next((t * 1000).toLong() + 40, period)?.let {
                if (pace.ignored && ignoredAt == null) ignoredAt = i / fps
                pace.applied(it)
            }
            if (i % fps == 0) rates += pace.rate
        }
        return Run(pace, rates, phase, soundS * 1000, ignoredAt)
    }

    /** Genau der Fall aus dem Bericht: Die Bilder liegen 0,15 Bildwechsel daneben, und nichts, was der Regler tut, ändert daran etwas. */
    @Test
    fun theSoundDoesNotRunAwayWhenTheClockIgnoresIt() {
        val r = run(600, follows = false, start = 0.152)
        assertTrue("nicht bemerkt", r.pace.ignored)
        assertTrue("erst nach ${r.ignoredAtS} s bemerkt", r.ignoredAtS!! <= 30)
        assertEquals("Ton läuft weiter falsch", 0.0, r.pace.rate, 0.0)
        assertTrue("Ton ist dem Bild ${r.soundAheadMs} ms davongelaufen", abs(r.soundAheadMs) < 20)
    }

    @Test
    fun aWeakClockErrorDoesNotHideIt() {
        for (off in listOf(-0.00005, 0.00005)) for (start in listOf(-0.4, -0.1, 0.05, 0.3)) {
            val r = run(600, follows = false, start = start, clockOff = off)
            assertTrue("Start $start, Uhr $off: Ton ${r.soundAheadMs} ms voraus, bemerkt: ${r.ignoredAtS}", abs(r.soundAheadMs) < 40)
        }
    }

    /** Wo die Uhr mitläuft, bleibt alles wie bisher: Die Bilder rücken in die Mitte, der Regler kommt zur Ruhe. */
    @Test
    fun aWorkingOutputSettlesInTheMiddle() {
        for (clockOff in listOf(0.0, 0.0002, -0.0002)) for (displayOff in listOf(0.0, 0.0004, -0.0004)) for (start in listOf(-0.3, 0.15, 0.45)) {
            val r = run(900, follows = true, start = start, clockOff = clockOff, displayOff = displayOff)
            val name = "Start $start, Uhr $clockOff, Display $displayOff"
            assertFalse("$name: fälschlich abgeschaltet nach ${r.ignoredAtS} s", r.pace.ignored)
            assertTrue("$name: Lage ${r.phase}", abs(r.phase) < 0.12)
            assertEquals(name, displayOff - clockOff, r.rates.last(), 0.0001)
            assertTrue("$name: nie zur Ruhe", r.rates.takeLast(120).let { it.max() - it.min() } < 0.0002)
        }
    }

    /** 30 Bilder/s auf 50 Hz: Die Bilder liegen überall zwischen den Bildwechseln – es gibt nichts anzugleichen. */
    @Test
    fun picturesThatDoNotFitTheDisplayAreLeftAlone() {
        val r = run(120, follows = true, start = 0.1, fps = 30)
        assertTrue("${r.rates.max()}", r.rates.all { it == 0.0 })
    }

    @Test
    fun aJumpingClockIsNotMistakenForAnIgnoredTempo() {
        val pace = SoundPace()
        var aheadUs = 0.0
        for (i in 0 until 25 * 300) {
            aheadUs += pace.rate * 40_000
            // Alle 9 s springt die Uhr 30 ms zurück (Leerlauf), dazwischen läuft sie mit.
            if (i % 225 == 224) aheadUs -= 30_000
            pace.frame(0.2, aheadUs.toLong())
            pace.next(i * 40L, period)?.let(pace::applied)
        }
        assertFalse(pace.ignored)
    }
}
