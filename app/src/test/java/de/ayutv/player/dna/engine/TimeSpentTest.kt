package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class TimeSpentTest {
    private var nowUs = 1_000_000L
    private val spent = TimeSpent { nowUs * 1_000 }

    private fun <T> call(us: Long, result: T): T = spent.on { nowUs += us; result }

    @Test
    fun everyCallCountsEvenAFailedOne() {
        assertEquals("ja", call(3_000, "ja"))
        nowUs += 50_000
        runCatching { spent.on { nowUs += 4_000; error("Decoder gestört") } }
        // Kürzer als eine Millisekunde, aber oft: Auch das summiert sich.
        repeat(10) { call(300, Unit) }
        assertEquals(10L, spent.ms)
    }

    /**
     * Gerätetest 01.01., bild3: Ein Eingang war immer gleich frei, aber jeder Aufruf an den Decoder brauchte Millisekunden, zusammen 55 ms je Paket von 21 ms.
     * Gezählt wurde nur das vergebliche Warten auf einen Eingang, also nichts, und der Ton spielte über 13 s lang mit einem Drittel der echten Zeit.
     */
    @Test
    fun aDecoderWhoseCallsAreSlowIsReplaced() {
        fun play(counted: Boolean): Long? {
            nowUs = 1_000_000
            val watch = AudioDecoderWatch()
            val before = spent.ms
            for (packet in 1..600) {
                // Einreihen, nachsehen, lesen, freigeben, noch einmal nachsehen.
                repeat(5) { call(11_000, Unit) }
                nowUs += 9_000
                val waitMs = if (counted) spent.ms - before else 0L
                if (watch.check(nowUs / 1_000, packet * 1_024L, 48_000, 1f, waitMs, 0, 0) != null) return nowUs / 1_000 - 1_000
            }
            return null
        }
        assertNull("So war es bis 0.80.5", play(counted = false))
        val after = play(counted = true)
        assertNotNull("nicht bemerkt", after)
        assertFalse("erst nach $after ms", after!! > 500)
    }
}
