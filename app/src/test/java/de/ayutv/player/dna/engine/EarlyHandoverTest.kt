package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    /**
     * Vier Plätze, der Decoder braucht 50 ms je Bild, und das Schlüsselbild hat noch eine halbe Sekunde: Von den zehn Bildern, die bis dahin fertig werden, kommen
     * drei auf die Bildfläche, gleichmäßig verteilt. Die übrigen gehen weg, sonst stünde er.
     */
    @Test
    fun theFewPlacesAreSpreadOut() {
        // Erst muss feststehen, dass wirklich nicht mehr Platz ist.
        for (i in 0 until 4) { handover.out(i * 50_000L, 50_000); handover.given(600_000L + i * 20_000, i * 50_000L) }
        assertEquals(false, handover.sure)
        handover.out(610_000, 50_000)
        assertEquals(true, handover.sure)
        handover.given(690_000, 610_000)

        handover.given(1_500_000, 1_000_000)
        val shown = (1..10).filter { n ->
            val now = 1_000_000L + n * 50_000
            handover.out(now, 50_000)
            (!handover.passes(now, 1_500_000 + n * 30_000 - now, 50_000, 80_000)).also { if (it) handover.given(1_500_000L + n * 30_000, now) }
        }
        assertEquals(listOf(3, 6, 9), shown)
        // Was bald dran ist, geht immer auf den Schirm.
        assertEquals(false, handover.passes(1_500_000, 70_000, 50_000, 80_000))
    }

    /** Solange nicht feststeht, wie viele hineinpassen, fällt nichts weg. Und passen doch mehr hinein, gilt das. */
    @Test
    fun nothingGoesWhileThereMayBeRoom() {
        for (i in 0 until 3) handover.given(600_000L + i * 20_000, i * 50_000L)
        assertEquals(false, handover.passes(150_000, 500_000, 50_000, 80_000))
        handover.given(660_000, 150_000)
        // Ein fünftes kam heraus, obwohl alle vier belegt sind.
        handover.out(200_000, 50_000)
        assertEquals(5, handover.most)
        assertEquals(false, handover.sure)
        // War nur kurz alles voll, sagt das auch nichts.
        handover.given(680_000, 560_000)
        handover.out(610_000, 50_000)
        assertEquals(false, handover.sure)
    }

    /** Vier Plätze sind belegt ab [now], sie werden um [first] und dann alle 20 ms frei. */
    private fun fill(now: Long, first: Long, places: Int = 4) {
        for (i in 0 until places) handover.given((first + i * 20) * 1000, now * 1000)
    }

    /**
     * Das Testgerät gibt einen Platz 25 bis 30 ms frei, bevor das Bild zu sehen ist. Kam dann gleich das nächste heraus, galten vier Plätze als fünf, und danach sah die
     * Fläche nie wieder voll aus (Gerätetest 01.01.).
     */
    @Test
    fun aPlaceFreedEarlyIsNotAFifth() {
        for (early in listOf(0L, 15L, 25L, 30L)) {
            fill(now = 150, first = 600)
            handover.out((600 - early) * 1000, 50_000)
            assertEquals("$early ms früher", 4, handover.most)
            assertEquals("$early ms früher", true, handover.sure)
            handover.given(100_000)
        }
    }

    /** Fasst sie doch weniger als gedacht, gilt das genauso: Lange kam keins, und dann eins, sobald ein Platz frei wurde. */
    @Test
    fun theScreenMayAlsoTakeFewer() {
        for ((i, places) in listOf(4, 3, 2).withIndex()) {
            fill(now = i * 1000L, first = i * 1000L + 500, places)
            handover.out((i * 1000L + 502) * 1000, 50_000)
            assertEquals(places, handover.most)
            assertEquals(true, handover.sure)
        }
        // Ein einziges wartendes sagt nichts: Da hatte der Decoder wohl einfach nichts fertig.
        fill(now = 3_000, first = 3_500, places = 1)
        handover.out(3_502_000, 50_000)
        assertEquals(2, handover.most)
    }

    /** Ohne Platz macht mancher das nächste Bild noch fertig. Dann steht er später, und für dieselbe Zeit muss eins weniger weg. */
    @Test
    fun whoWorksOnNeedsFewerGaps() {
        fun gone(outAt: Long): Int {
            val handover = EarlyHandover()
            for (i in 0 until 4) handover.given(600_000L + i * 20_000, 100_000)
            handover.out(outAt * 1000, 50_000)
            assertEquals(true, handover.sure)
            handover.given(1_500_000, 1_000_000)
            return (1..8).count { n ->
                val now = 1_000_000L + n * 50_000
                handover.passes(now, 1_500_000 + n * 30_000 - now, 50_000, 80_000).also { if (!it) handover.given(1_500_000L + n * 30_000, now) }
            }
        }
        // Kam es gleich mit dem freien Platz, war es schon fertig. Kam es 50 ms später, fing er da erst an.
        val waited = gone(outAt = 620)
        val workedOn = gone(outAt = 572)
        assertEquals(listOf(6, 5), listOf(waited, workedOn))
    }

    /** Vom Sender davor bekannt: Es gilt vom ersten Bild an. Stimmt es nicht mehr, zeigt es sich in beide Richtungen wie sonst auch. */
    @Test
    fun whatIsKnownCountsFromTheStart() {
        fun known() = EarlyHandover(EarlyHandover.Places(4, worksOn = false))
        assertEquals(EarlyHandover.Places(4, worksOn = false), known().places)
        assertNull(EarlyHandover().places)
        // Er liegt weit voraus: Das zweite fällt weg, damit er nicht gleich wieder steht.
        fun passes(handover: EarlyHandover): Boolean {
            handover.given(900_000, 0)
            return handover.passes(50_000, 870_000, 50_000, 80_000)
        }
        assertEquals(true, passes(known()))
        assertEquals(false, passes(EarlyHandover()))
        // Vier warten schon, und es kommt noch eins: Es passen mehr hinein.
        known().run {
            for (i in 0 until 4) given(600_000L + i * 20_000, 0)
            out(100_000, 50_000)
            assertEquals(5, most)
            assertNull(places)
        }
        // Drei warten, und lange kommt keins: Es sind nur drei.
        known().run {
            for (i in 0 until 3) given(600_000L + i * 20_000, 0)
            out(630_000, 50_000)
            assertEquals(EarlyHandover.Places(3, worksOn = false), places)
        }
    }

    /** So lange dauert es noch, bis ein Platz frei wird. */
    @Test
    fun theNextPlaceIsKnown() {
        assertEquals(0L, handover.nextInUs(0))
        fill(now = 0, first = 300)
        assertEquals(300_000L, handover.nextInUs(0))
        assertEquals(15_000L, handover.nextInUs(305_000))
        assertEquals(0L, handover.nextInUs(400_000))
    }

    /** Stellt der Ton die Uhr zurück, liegen alte Zeiten hinter den neuen: Sie halten nichts mehr auf. */
    @Test
    fun aClockSetBackForgetsTheOldTimes() {
        for (i in 0 until 4) give(0, 400L + i * 20)
        handover.given(100_000)
        assertEquals(1, handover.waiting(0))
    }
}
