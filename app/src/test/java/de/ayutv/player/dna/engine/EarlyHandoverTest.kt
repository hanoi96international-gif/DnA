package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Test

/** Wann ein fertiges Bild auf die Bildfläche darf ([EarlyHandover]). Zeiten in ms, umgerechnet beim Aufruf. */
class EarlyHandoverTest {
    private val handover = EarlyHandover()
    private fun hold(now: Long, early: Long, before: Int = 0) = handover.holdUs(now * 1000, early * 1000, before, 80_000) / 1000

    /** Gibt das Bild, das um [shown] zu sehen ist, sofort weiter. */
    private fun give(now: Long, shown: Long) {
        assertEquals("Bild für $shown um $now", 0L, hold(now, shown - now))
        handover.given(shown * 1000)
    }

    /** Das Schlüsselbild nach einem Sprung ist oft 800 ms zu früh fertig: eine halbe Sekunde vorher darf es weg, die nächsten gleich mit. */
    @Test
    fun theKeyframeAfterAJumpDoesNotWait() {
        assertEquals(300L, hold(now = 0, early = 800))
        give(300, 800)
        give(340, 840)
        assertEquals(40L, hold(now = 340, early = 540))
    }

    /** Was bald dran ist, geht immer weiter, auch wenn schon viele warten. */
    @Test
    fun whatIsDueSoonAlwaysGoes() {
        for (i in 0 until 4) give(0, 50L + i * 5)
        assertEquals(0L, hold(now = 0, early = 75))
    }

    /** Liegen dort schon so viele, wie erlaubt sind, wartet das nächste, bis eins davon zu sehen ist – und das übernächste, bis es zwei sind. */
    @Test
    fun onlyAFewWaitOnTheScreen() {
        for (i in 0 until 4) give(0, 200L + i * 20)
        assertEquals(200L, hold(now = 0, early = 300))
        assertEquals(220L, hold(now = 0, early = 320, before = 1))
        assertEquals(0L, hold(now = 200, early = 100))
        assertEquals(4, handover.most)
    }

    /** Kommt ein Bild heraus, obwohl schon alle Plätze belegt sind, fasst die Bildfläche mehr. Nur dann, und höchstens acht. */
    @Test
    fun theScreenShowsHowManyItTakes() {
        handover.out(0)
        assertEquals(4, handover.most)
        for (i in 0 until 12) {
            if (hold(0, 200L + i * 20) == 0L) handover.given((200L + i * 20) * 1000)
            handover.out(0)
        }
        assertEquals(8, handover.most)
        assertEquals(8, handover.waiting(0))
    }

    /** Stellt der Ton die Uhr zurück, liegen alte Zeiten hinter den neuen: Sie halten nichts mehr auf. */
    @Test
    fun aClockSetBackForgetsTheOldTimes() {
        for (i in 0 until 4) give(0, 400L + i * 20)
        handover.given(100_000)
        assertEquals(1, handover.waiting(0))
    }
}
