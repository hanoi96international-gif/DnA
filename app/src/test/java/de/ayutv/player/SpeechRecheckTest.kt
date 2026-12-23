package de.ayutv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Wie oft die Ausrichtung am Ton rechnet (Kurzbericht 05.12.: eine ganze Folge lang alle 20 s dasselbe Ergebnis). */
class SpeechRecheckTest {
    @Test
    fun beforeFirstFitEagerThenEveryTenSeconds() {
        assertEquals(0L, SpeechRecheck.gapMs(synced = false, stable = 0, playedMs = 30_000L))
        assertEquals(0L, SpeechRecheck.gapMs(synced = false, stable = 0, playedMs = 119_000L))
        assertEquals(10_000L, SpeechRecheck.gapMs(synced = false, stable = 0, playedMs = 120_000L))
        assertEquals(10_000L, SpeechRecheck.gapMs(synced = false, stable = 9, playedMs = 3_600_000L))
    }

    @Test
    fun stableTimingIsCheckedLessOften() {
        assertEquals(20_000L, SpeechRecheck.gapMs(synced = true, stable = 0, playedMs = 600_000L))
        assertEquals(20_000L, SpeechRecheck.gapMs(synced = true, stable = 2, playedMs = 600_000L))
        assertEquals(40_000L, SpeechRecheck.gapMs(synced = true, stable = 3, playedMs = 600_000L))
        assertEquals(60_000L, SpeechRecheck.gapMs(synced = true, stable = 6, playedMs = 600_000L))
        assertEquals(60_000L, SpeechRecheck.gapMs(synced = true, stable = 40, playedMs = 600_000L))
    }

    @Test
    fun episodeFromReportNeedsAThirdOfTheRounds() {
        // 51 Minuten wie Shameless S10E4: früher 153 Runden (alle 20 s), jetzt nach sechs Bestätigungen jede Minute.
        var played = 0L
        var last = Long.MIN_VALUE / 2
        var stable = 0
        var rounds = 0
        while (played < 51 * 60_000L) {
            played += SpeechRecheck.CHECK_MS
            if (played - last < SpeechRecheck.gapMs(true, stable, played)) continue
            last = played
            rounds++
            stable++
        }
        assertTrue("$rounds Runden", rounds in 50..60)
    }

    @Test
    fun signalEndsAtRequestedTime() {
        val activity = SpeechActivity()
        activity.restart(0, 8_000)
        val tone = FloatArray(8_000) { kotlin.math.sin(it * 0.3).toFloat() * 0.2f }
        repeat(20) { activity.add(tone, tone.size) }
        val signal = activity.signal(5_000, 15_000).values
        assertEquals(150, signal.size)
        assertTrue(signal.take(50).all { it.isNaN() })
        assertTrue(signal.drop(50).count { !it.isNaN() } > 90)
        // Ohne Ende: wie bisher bis zum Ende des Speichers (5 Stunden).
        assertEquals(300 * 60 * 10, activity.signal().values.size)
    }
}
