package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rundgang 02.12. (rot): „Uhr der DNA Engine läuft nicht (3319 ms in 5 s)“ – die Ton-Uhr lief mit ~0,66 der echten Zeit.
 * Unterschieden wird: Spielt die Tonausgabe selbst so langsam (die Uhr folgt ihr zu Recht), oder bremst die Engine?
 */
class AudioStatsTest {
    private val rate = 48_000

    private fun stats(
        written: Long = 0, stamp: Long = 0, stampNanos: Long = 1_000_000_000L, underruns: Int = 0, held: Long = 0,
        follows: Boolean = true, speed: Float = 1f, sinkFull: Long = 0,
    ) = AudioStats(rate, written, stamp, stampNanos, underruns, sinkFull, 0, held, follows, speed, 9_000)

    /** Fenster von 5 s, in dem die Tonausgabe [playedRatio] der echten Zeit spielte. */
    private fun window(
        playedRatio: Double, underruns: Int = 0, held: Long = 0, follows: Boolean = true, speed: Float = 1f,
    ): AudioWindow {
        val a0 = stats(written = 100_000, stamp = 50_000)
        val played = (playedRatio * 5 * rate).toLong()
        val a1 = stats(
            written = 100_000 + played, stamp = 50_000 + played, stampNanos = 6_000_000_000L, underruns = underruns,
            held = held, follows = follows, speed = speed, sinkFull = 4_200,
        )
        return a1.since(a0, 5_000)!!
    }

    @Test
    fun slowOutputWithACleanEngineIsFollowedCorrectly() {
        val w = window(0.66)
        assertEquals(0.66, w.played!!, 0.001)
        assertTrue(w.engineClean)
        assertEquals(0.66, w.slowOutput!!, 0.001)
        // Rundgang 02.12.: 3319 ms in 5 s bei einer Tonausgabe mit 66 % – die Uhr folgte ihr.
        assertTrue(w.clockFollowsSlowOutput(3_319, 5_000))
    }

    @Test
    fun clockThatDoesNotFollowTheOutputIsStillAnError() {
        val w = window(0.66)
        assertFalse("Uhr weit langsamer als die Tonausgabe", w.clockFollowsSlowOutput(2_500, 5_000))
        assertFalse("Uhr weit schneller als die Tonausgabe", w.clockFollowsSlowOutput(4_200, 5_000))
    }

    @Test
    fun engineThatStarvesTheOutputIsNotExcused() {
        val w = window(0.66, underruns = 12)
        assertFalse(w.engineClean)
        assertNull(w.slowOutput)
        assertFalse(w.clockFollowsSlowOutput(3_300, 5_000))
    }

    @Test
    fun engineHoldOrBufferingIsNotExcused() {
        // Halt zum Aufholen: Die Tonausgabe ist dann pausiert, ihr Tempo sinkt mit – das darf nicht als langsame
        // Tonausgabe gelten (Rundgang 22.11.: Zeitlupe durch dauernde Halte).
        val w = window(0.66, held = 1_700)
        assertFalse(w.engineClean)
        assertFalse(w.clockFollowsSlowOutput(3_300, 5_000))
    }

    @Test
    fun distrustedAudioClockOrChangedSpeedIsNotExcused() {
        assertFalse(window(0.66, follows = false).clockFollowsSlowOutput(3_300, 5_000))
        assertFalse(window(0.66, speed = 0.97f).clockFollowsSlowOutput(3_300, 5_000))
    }

    @Test
    fun nearRealTimeOrStuckOutputIsNoSlowOutput() {
        assertNull("fast Echtzeit: Uhr muss ohnehin laufen", window(0.95).slowOutput)
        assertNull("steht fast: kein Takt mehr", window(0.3).slowOutput)
    }

    @Test
    fun unknownUnderrunsOrMissingStampsCannotProveAnything() {
        val a0 = stats(written = 0, stamp = -1, underruns = -1)
        val a1 = stats(written = 158_400, stamp = -1, stampNanos = 6_000_000_000L, underruns = -1)
        val w = a1.since(a0, 5_000)!!
        assertNull(w.played)
        assertNull(w.underruns)
        assertFalse(w.engineClean)
        assertFalse(w.clockFollowsSlowOutput(3_300, 5_000))
        assertEquals(0.66, w.written, 0.001)
    }

    @Test
    fun differentOutputsAreNotCompared() {
        val a0 = AudioStats(44_100, 0, 0, 1, 0, 0, 0, 0, true, 1f, 0)
        assertNull(stats().since(a0, 5_000))
        assertNull(stats().since(stats(), 0))
    }

    /** Tonausgabe, auf [set] gestellt, die in 10 s [played] der echten Zeit spielt. */
    private fun output(set: Double, played: Double, follows: Boolean = true, setBefore: Double = set): AudioWindow {
        fun at(frames: Double, nanos: Long, speed: Double) = AudioStats(rate, frames.toLong(), frames.toLong(), nanos, 0, 0, 0, 0, follows, 1f, 9_000, speed)
        return at(played * 10 * rate, 11_000_000_000L, set).since(at(0.0, 1_000_000_000L, setBefore), 10_000)!!
    }

    /** Rundgang im Tempo eines Sticks, 31.12.: Film auf 104,2 % gestellt, die Tonausgabe des Emulators holte auf und spielte 117 %. */
    @Test
    fun anOutputThatCatchesUpIsNotTheFilmsFault() {
        val w = output(set = 1.0417, played = 1.17)
        assertEquals(1.123, w.ownRate!!, 0.001)
        assertEquals(1.033, w.paceWithoutCatchUp(1.160), 0.001)
    }

    @Test
    fun aFilmThatRunsAwayStaysAnError() {
        // Die Ausgabe ist selbst falsch gestellt.
        assertEquals(1.17, output(set = 1.17, played = 1.17).paceWithoutCatchUp(1.17), 0.001)
        // Der Film läuft schneller als sein Ton, oder die Uhr folgt dem Ton gar nicht.
        assertEquals(1.30, output(set = 1.0417, played = 1.17).paceWithoutCatchUp(1.30), 0.001)
        assertEquals(1.17, output(set = 1.0417, played = 1.17, follows = false).paceWithoutCatchUp(1.17), 0.001)
        // In der Zeit umgestellt: nicht messbar.
        assertEquals(1.17, output(set = 1.0417, played = 1.17, setBefore = 1.0).paceWithoutCatchUp(1.17), 0.001)
        // Zu langsam wird nichts entschuldigt.
        assertEquals(0.70, output(set = 1.0417, played = 0.70).paceWithoutCatchUp(0.70), 0.001)
    }

    /** Live-Vorrat im Emulator (31.12., vorrat3): In 30,2 s spielte die Tonausgabe 102 %, obwohl sie davon 2,1 s stand, also 2,7 s mehr als in Echtzeit. */
    @Test
    fun aRunningOutputThatIsTooFastIsMeasuredWithoutItsPause() {
        val from = stats(stamp = 1_000)
        val to = stats(stamp = 1_000 + 48L * 30_782, stampNanos = 1_000_000_000L + 30_179_000_000L, held = 2_101, speed = 0.97f)
        assertEquals(2_704.0, to.since(from, 30_179)!!.outputAheadMs!!.toDouble(), 2.0)
        assertEquals("genau in Echtzeit", 0.0, window(1.0).outputAheadMs!!.toDouble(), 1.0)
        assertTrue("zu langsam", window(0.66).outputAheadMs!! < -1_600)
        assertNull("ohne Zeitstempel nicht messbar", stats(stamp = -1).since(stats(stamp = -1), 5_000)!!.outputAheadMs)
    }
}
