package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Messwerte aus dem Rundgang 03.12. (HD 1080p50 mit c2.android.aac.decoder bzw. 4K mit demselben Ton). */
class AudioDecoderWatchTest {
    private val rate = 48_000

    /** Ein Fenster von 3 s mit [pace] geliefertem Ton, [waitMs] Warten auf den Decoder, [fullMs] voller Tonausgabe. */
    private fun run(
        pace: Double, waitMs: Long, fullMs: Long, newUnderruns: Int, inputAheadMs: Long = 9_883, speed: Float = 1f,
        underrunsKnown: Boolean = true,
    ): Double? {
        val w = AudioDecoderWatch()
        val u0 = if (underrunsKnown) 5 else -1
        w.start(10_000, 1_000_000, 200, 50, u0)
        assertFalse(w.due(12_999))
        assertTrue(w.due(13_000))
        val written = 1_000_000 + (pace * speed * 3 * rate).toLong()
        val u1 = if (underrunsKnown) u0 + newUnderruns else -1
        return w.evaluate(13_000, written, rate, speed, 200 + waitMs, 50 + fullMs, u1, inputAheadMs)
    }

    @Test
    fun slowDeviceDecoderIsDetected() {
        // HD: 71 % geliefert, 54 % der Zeit auf den Decoder gewartet, nie voll, 42 Leerläufe in 5 s.
        val pace = run(pace = 0.71, waitMs = 1_620, fullMs = 0, newUnderruns = 25)
        assertNotNull(pace)
        assertEquals(0.71, pace!!, 0.01)
    }

    @Test
    fun decoderThatKeepsUpIsLeftAlone() {
        // 4K: 99 % geliefert, Tonausgabe 40 % der Zeit voll, keine Leerläufe.
        assertNull(run(pace = 0.99, waitMs = 470, fullMs = 1_200, newUnderruns = 0))
    }

    @Test
    fun fullOutputMeansTheOutputSetsThePace() {
        // Die Tonausgabe spielt selbst langsam (voll): Ein anderer Decoder hilft nicht.
        assertNull(run(pace = 0.7, waitMs = 1_500, fullMs = 1_800, newUnderruns = 3))
    }

    @Test
    fun missingInputIsNoDecoderProblem() {
        // Netz liefert zu wenig: kaum Vorrat – das Puffern ist zuständig, nicht ein anderer Decoder.
        assertNull(run(pace = 0.6, waitMs = 1_500, fullMs = 0, newUnderruns = 10, inputAheadMs = 300))
    }

    @Test
    fun decoderThatIsNotWaitedOnIsNotBlamed() {
        // Zu wenig Ton, aber der Ton-Thread wartete kaum auf den Decoder (z. B. selbst ausgebremst): kein Wechsel.
        assertNull(run(pace = 0.7, waitMs = 300, fullMs = 0, newUnderruns = 10))
    }

    @Test
    fun withoutDryRunsThereIsNoProblem() {
        assertNull(run(pace = 0.88, waitMs = 1_500, fullMs = 0, newUnderruns = 0))
    }

    @Test
    fun speedIsTakenIntoAccount() {
        // Halbes Tempo (gewählt): Die Tonausgabe braucht nur halb so viel – 100 % des Bedarfs geliefert.
        assertNull(run(pace = 1.0, waitMs = 1_500, fullMs = 0, newUnderruns = 1, speed = 0.5f))
        // Doppeltes Tempo, Decoder schafft nur 60 % des Bedarfs.
        assertNotNull(run(pace = 0.6, waitMs = 1_500, fullMs = 0, newUnderruns = 4, speed = 2f))
    }

    @Test
    fun oldDevicesWithoutUnderrunCountNeedAClearShortfall() {
        assertNotNull(run(pace = 0.7, waitMs = 1_500, fullMs = 0, newUnderruns = 0, underrunsKnown = false))
        assertNull(run(pace = 0.88, waitMs = 1_500, fullMs = 0, newUnderruns = 0, underrunsKnown = false))
    }

    @Test
    fun resetStartsAFreshWindow() {
        val w = AudioDecoderWatch()
        w.start(1_000, 0, 0, 0, 0)
        w.reset()
        assertFalse(w.measuring)
        assertFalse(w.due(10_000))
        assertNull(w.evaluate(10_000, 0, rate, 1f, 9_000, 0, 50, 9_000))
    }

    @Test
    fun evaluateBeginsTheNextWindow() {
        val w = AudioDecoderWatch()
        w.start(1_000, 0, 0, 0, 0)
        assertNull(w.evaluate(4_000, (3 * rate).toLong(), rate, 1f, 0, 0, 0, 9_000))
        assertTrue(w.measuring)
        assertFalse(w.due(6_999))
        assertTrue(w.due(7_000))
        // Zweites Fenster gemessen ab 4 s: 70 % geliefert.
        val pace = w.evaluate(7_000, (3 * rate + 0.7 * 3 * rate).toLong(), rate, 1f, 1_500, 0, 9, 9_000)
        assertEquals(0.7, pace!!, 0.01)
    }
}
