package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Rundgang 03.12. (rot): Nach jedem Ton-Halt lag das Bild sofort wieder hinten – die Uhr sprang beim Weiterspielen um den
 * Nachlauf der Tonausgabe vor. Zeiten in ns (System.nanoTime), Stellen in µs.
 */
class AudioPauseTest {
    private val s = 1_000_000_000L
    private val ms = 1_000_000L

    /** Tonausgabe, die nach dem Anhalten [drainUs] weiterspielt und beim Weiterspielen sofort einsetzt. */
    private class Output(val drainUs: Long) {
        var stoppedAtUs = 0L
        var resumedNanos = 0L
        fun positionUs(nowNanos: Long) = stoppedAtUs + drainUs + (nowNanos - resumedNanos) / 1000
    }

    /** Ein Halt: anhalten bei [positionUs] (Zeit [atNanos]), [lengthNanos] später weiter, erster Zeitstempel nach 20 ms. */
    private fun hold(p: AudioPause, out: Output, positionUs: Long, atNanos: Long, lengthNanos: Long = 200 * ms): Long {
        p.pause(positionUs, atNanos)
        out.stoppedAtUs = positionUs
        val resume = atNanos + lengthNanos
        out.resumedNanos = resume
        p.resume(resume, underruns = 0)
        p.freshStamp()
        return resume
    }

    @Test
    fun firstPauseLearnsHowFarTheOutputRunsOn() {
        val p = AudioPause()
        val out = Output(drainUs = 60_000)
        // Nachlauf noch unbekannt: Die Uhr steht an der hochgerechneten Stelle beim Anhalten.
        p.pause(5_000_000, 10 * s)
        assertEquals(5_000_000L, p.pausedUs { null })
        val resume = hold(p, out, 5_000_000, 10 * s)
        // Vor der Messzeit: nichts gelernt.
        assertNull(p.settle(out.positionUs(resume + 100 * ms), resume + 100 * ms, 1f, 0))
        val now = resume + AudioPause.SETTLE_NS
        assertEquals(60_000L, p.settle(out.positionUs(now), now, 1f, 0))
        assertEquals(60_000L, p.drainUs)
        // Nur einmal je Anhalten.
        assertNull(p.settle(out.positionUs(now + s), now + s, 1f, 0))
    }

    @Test
    fun nextHoldWaitsWhereTheAudioWillContinue() {
        val p = AudioPause()
        val out = Output(drainUs = 60_000)
        val r1 = hold(p, out, 5_000_000, 10 * s)
        p.settle(out.positionUs(r1 + AudioPause.SETTLE_NS), r1 + AudioPause.SETTLE_NS, 1f, 0)
        // Zweiter Halt: Die Uhr steht dort, wo der Ton nach dem Nachlauf steht – das Bild holt bis dahin auf.
        p.pause(8_000_000, 13 * s)
        assertEquals(8_060_000L, p.pausedUs { null })
        p.resume(13 * s + 150 * ms, 0)
        // Bis zum ersten frischen Zeitstempel: ab dort fortgezählt.
        assertEquals(8_060_000L + 20_000, p.bridgeUs(13 * s + 170 * ms, 1f))
        p.freshStamp()
        assertNull(p.bridgeUs(13 * s + 180 * ms, 1f))
        out.stoppedAtUs = 8_000_000
        out.resumedNanos = 13 * s + 150 * ms
        val now = 13 * s + 150 * ms + AudioPause.SETTLE_NS
        // Kein Sprung mehr.
        assertEquals(0L, p.settle(out.positionUs(now), now, 1f, 0))
        assertEquals(60_000L, p.drainUs)
    }

    @Test
    fun outputThatStartsLateLearnsANegativeDrain() {
        val p = AudioPause()
        val out = Output(drainUs = -30_000)
        val r = hold(p, out, 2_000_000, 5 * s)
        val now = r + AudioPause.SETTLE_NS
        assertEquals(-30_000L, p.settle(out.positionUs(now), now, 1f, 0))
        p.pause(3_000_000, 7 * s)
        assertEquals(2_970_000L, p.pausedUs { null })
    }

    @Test
    fun stampsCountOnlyAfterTheResume() {
        val p = AudioPause()
        assertEquals(0L, p.stampsAfterNanos)
        p.pause(1_000_000, 2 * s)
        p.resume(3 * s, 0)
        assertEquals(3 * s, p.stampsAfterNanos)
        p.freshStamp()
        assertEquals(0L, p.stampsAfterNanos)
    }

    @Test
    fun longPausesUnderrunsAndUnknownPositionsTeachNothing() {
        // Lange angehalten: Die Tonausgabe kann ruhen, ihr Einsetzen sagt nichts über einen kurzen Halt.
        val long = AudioPause()
        long.pause(1_000_000, 2 * s)
        long.resume(40 * s, 0)
        long.freshStamp()
        assertNull(long.settle(1_500_000, 40 * s + AudioPause.SETTLE_NS, 1f, 0))
        assertEquals(0L, long.drainUs)
        // Leergelaufen nach dem Weiterspielen.
        val dry = AudioPause()
        dry.pause(1_000_000, 2 * s)
        dry.resume(2 * s + 100 * ms, 3)
        dry.freshStamp()
        assertNull(dry.settle(1_300_000, 2 * s + 100 * ms + AudioPause.SETTLE_NS, 1f, 5))
        assertEquals(0L, dry.drainUs)
        // Stelle beim Anhalten unbekannt (Tonausgabe lief noch nie): nicht fortzählen, nichts lernen.
        val unknown = AudioPause()
        unknown.pause(null, 2 * s)
        assertNull(unknown.pausedUs { null })
        unknown.resume(3 * s, 0)
        assertNull(unknown.bridgeUs(3 * s + 10 * ms, 1f))
        unknown.freshStamp()
        assertNull(unknown.settle(500_000, 3 * s + AudioPause.SETTLE_NS, 1f, 0))
    }

    @Test
    fun positionUnknownAtPauseIsTakenLater() {
        val p = AudioPause()
        p.preset(listOf(40_000L))
        p.pause(null, 2 * s)
        assertEquals(1_040_000L, p.pausedUs { 1_000_000 })
        assertEquals(1_040_000L, p.pausedUs { null })
    }

    @Test
    fun implausibleJumpsAreCapped() {
        val p = AudioPause()
        val r = hold(p, Output(0), 1_000_000, 2 * s)
        p.settle(1_000_000 + 2_000_000 + 400_000, r + AudioPause.SETTLE_NS, 1f, 0)
        assertEquals(AudioPause.MAX_DRAIN_US, p.drainUs)
        p.preset(listOf(-900_000L))
        assertEquals(-AudioPause.MAX_DRAIN_US, p.drainUs)
    }

    @Test
    fun pausingAgainBeforeAFreshStampKeepsTheBridgedPosition() {
        // So hält AudioClock an: gerade weiter und noch ohne frischen Zeitstempel – der fortgezählte Wert gilt, nicht der
        // alte Zeitstempel über die ganze vorige Pause hochgerechnet.
        val p = AudioPause()
        p.preset(listOf(50_000L))
        p.pause(1_000_000, 2 * s)
        p.resume(2 * s + 300 * ms, 0)
        val now = 2 * s + 310 * ms
        val bridged = p.bridgeUs(now, 1f)
        assertEquals(1_060_000L, bridged)
        p.pause(bridged, now)
        // Der Nachlauf kommt beim zweiten Anhalten wieder dazu.
        assertEquals(1_110_000L, p.pausedUs { null })
        assertEquals(false, p.settleDue(now + s))
    }

    @Test
    fun aSingleOutlierDoesNotMoveTheDrain() {
        // Rundgang 03.12. (0.61.49): Messungen 38, −148 (Ausreißer), dann wieder ~38 ms.
        val p = AudioPause()
        fun measure(drainUs: Long, at: Long) {
            val out = Output(drainUs)
            val r = hold(p, out, 1_000_000, at)
            val now = r + AudioPause.SETTLE_NS
            p.settle(out.positionUs(now), now, 1f, 0)
        }
        measure(38_000, 10 * s)
        assertEquals(38_000L, p.drainUs)
        measure(-148_000, 20 * s)
        assertEquals("bei zweien die kleinere", 38_000L, p.drainUs)
        measure(40_000, 30 * s)
        assertEquals("Median der letzten drei", 38_000L, p.drainUs)
        assertEquals(listOf(38_000L, -148_000L, 40_000L), p.samples)
        // Weitergegeben an die nächste Tonausgabe derselben Art.
        val next = AudioPause()
        next.preset(p.samples)
        assertEquals(38_000L, next.drainUs)
    }

    @Test
    fun speedIsTakenIntoAccount() {
        val p = AudioPause()
        p.pause(1_000_000, 2 * s)
        p.resume(3 * s, 0)
        // Halbes Tempo: In 100 ms Wandzeit läuft die Uhr 50 ms weiter.
        assertEquals(1_050_000L, p.bridgeUs(3 * s + 100 * ms, 0.5f))
    }

    /** Uhr wie in der Engine: [plays] = die Tonausgabe spielt, sie steht bei [startUs] + vergangene Zeit. */
    private class Asked(val p: AudioPause, val startUs: Long) {
        fun at(nowNanos: Long, plays: Boolean): Long? {
            fun position(nanos: Long) = startUs + nanos / 1000
            if (!p.follow(plays, nowNanos, 1f, { 0 }, ::position)) return p.pausedUs { null }
            return p.bridgeUs(nowNanos, 1f) ?: position(nowNanos)
        }
    }

    /** Gebremster Rundgang 26.12.: Die Uhr wurde erst 700 ms nach dem Anhalten gefragt und stand dann 700 ms zu weit. */
    @Test
    fun theClockStopsWhenPausedNotWhenAsked() {
        val clock = Asked(AudioPause(), startUs = 0)
        assertEquals(10_000_000L, clock.at(10 * s, plays = true))
        clock.p.hold(10 * s + 100 * ms)
        assertEquals(10_100_000L, clock.at(10 * s + 800 * ms, plays = false))
        assertEquals(10_100_000L, clock.at(14 * s, plays = false))
        // Weiter: ab genau dort.
        clock.p.release(15 * s)
        assertEquals(10_100_000L, clock.at(15 * s, plays = false))
        assertEquals(10_100_000L, clock.at(15 * s + 5 * ms, plays = true))
        assertEquals(10_120_000L, clock.at(15 * s + 25 * ms, plays = true))
    }

    /** Ebenfalls am 26.12.: Die Tonausgabe lief in der Pause weiter, und mit ihr die Stelle – die ganze Pause lang. */
    @Test
    fun anOutputThatPlaysOnDoesNotMoveThePausedClock() {
        val clock = Asked(AudioPause(), startUs = 0)
        clock.at(10 * s, plays = true)
        clock.p.hold(10 * s)
        for (later in 1L..40L) assertEquals(10_000_000L, clock.at(10 * s + later * 100 * ms, plays = true))
    }

    /** Ein ganzer Halt zwischen zwei Abfragen: Die Uhr überspringt ihn nicht, sie zählt ab der alten Stelle weiter. */
    @Test
    fun aPauseNobodyAskedAboutStillCounts() {
        val clock = Asked(AudioPause(), startUs = 0)
        clock.at(10 * s, plays = true)
        clock.p.hold(10 * s + 50 * ms)
        clock.p.release(12 * s)
        assertEquals(10_080_000L, clock.at(12 * s + 30 * ms, plays = true))
        assertEquals(12 * s, clock.p.stampsAfterNanos)
    }

    /** Hält etwas anderes die Tonausgabe an (System, andere App), steht die Uhr wie bisher ab der Abfrage. */
    @Test
    fun anOutputStoppedFromOutsideStopsTheClock() {
        val clock = Asked(AudioPause(), startUs = 0)
        assertEquals(10_000_000L, clock.at(10 * s, plays = false))
        assertEquals(10_000_000L, clock.at(11 * s, plays = false))
        assertEquals(10_000_000L, clock.at(12 * s, plays = true))
    }

    /** Zweimal „anhalten“ (Pause, dann leerer Vorrat) bleibt ein Halt ab dem ersten Mal. */
    @Test
    fun aSecondReasonToWaitDoesNotMoveTheHold() {
        val clock = Asked(AudioPause(), startUs = 0)
        clock.at(10 * s, plays = true)
        clock.p.hold(10 * s)
        clock.p.hold(11 * s)
        assertEquals(10_000_000L, clock.at(11 * s, plays = false))
        clock.p.release(12 * s)
        clock.p.release(13 * s)
        clock.p.hold(14 * s)
        assertEquals(10_000_000L, clock.at(14 * s + 100 * ms, plays = false))
    }
}
