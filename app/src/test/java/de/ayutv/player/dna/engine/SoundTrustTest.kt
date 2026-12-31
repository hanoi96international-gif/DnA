package de.ayutv.player.dna.engine

import de.ayutv.player.dna.engine.SoundTrust.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SoundTrustTest {
    /** Durchreichen: Was noch aussteht, ist nicht bekannt. */
    private val passthrough: (Double) -> Boolean = { AudioClockCheck.believable(it, null, 250_000) }

    /** Alle 20 ms gefragt; [sound] = gemeldete Stelle zur echten Zeit (ms). Liefert, wann (ms) was entschieden wurde. */
    private fun run(trust: SoundTrust, untilMs: Int, sound: (Long) -> Long): List<Pair<Int, Verdict>> =
        (0..untilMs step 20).map { it to trust.check(sound(it.toLong()) * 1000, it * 1000L, 1f, passthrough) }.filter { it.second != Verdict.SAME }

    @Test
    fun soundThatStoodForAMomentIsFollowedAgain() {
        val trust = SoundTrust()
        // Bei 10 s verhandelt HDMI neu: 3 s steht der Ton, dann spielt er weiter, wo er war.
        val events = run(trust, 40_000) { ms -> if (ms < 10_000) ms else maxOf(10_000, ms - 3_000) }
        assertEquals(listOf(Verdict.LOST, Verdict.BACK), events.map { it.second })
        assertTrue("$events", events[1].first <= 21_000)
        assertTrue(trust.trusted)
    }

    @Test
    fun wrongUnitsAreNeverFollowed() {
        for (factor in listOf(0.25, 0.5, 2.0, 4.0)) {
            val trust = SoundTrust()
            assertEquals("$factor", listOf(Verdict.LOST), run(trust, 60_000) { (it * factor).toLong() }.map { it.second })
            assertFalse(trust.trusted)
        }
    }

    @Test
    fun normalSoundIsAlwaysFollowed() {
        assertEquals(emptyList<Any>(), run(SoundTrust(), 60_000) { it })
    }

    @Test
    fun slowSoundIsReported() {
        val events = run(SoundTrust(), 9_000) { it * 8 / 10 }
        assertEquals(listOf(Verdict.SLOW, Verdict.SLOW), events.map { it.second })
    }

    @Test
    fun aPauseDoesNotCount() {
        val trust = SoundTrust()
        run(trust, 3_000) { it }
        trust.restart()
        assertEquals(Verdict.SAME, trust.check(3_000_000, 60_000_000, 1f, passthrough))
        assertEquals(Verdict.SAME, trust.check(7_100_000, 64_100_000, 1f, passthrough))
        assertTrue(trust.trusted)
    }

    @Test
    fun theLastGoodPlaceStaysKnown() {
        val trust = SoundTrust()
        run(trust, 13_000) { ms -> if (ms < 10_000) ms else 10_000 }
        assertFalse(trust.trusted)
        // Ohne Ton zählt die Uhr von der letzten Messung davor weiter.
        assertEquals(8_000_000L, trust.goodUs)
        assertEquals(8_000_000L, trust.goodRealUs)
    }
}
