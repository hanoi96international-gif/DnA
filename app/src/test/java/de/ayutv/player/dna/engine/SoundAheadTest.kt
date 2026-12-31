package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Was der Vorrat über die Zeit eines Ton-Blocks verrät. */
class SoundAheadTest {
    private val dur = 21_333L

    private fun ahead(times: List<Long>, taken: Int, dur: Long = this.dur) = SoundAhead().apply {
        times.take(taken).forEach { take(it, dur) }
        for (t in times.drop(taken)) if (!coming(t, dur)) break
    }

    private fun steady(n: Int, from: Long = 0) = (0 until n).map { from + it * dur }

    @Test
    fun aSteadyStreamSaysNothing() {
        val a = ahead(steady(30), taken = 5)
        assertTrue(a.look(3 * dur))
        assertEquals(0L, a.offsetUs)
        assertEquals(0L, a.noiseUs)
    }

    @Test
    fun behindAHoleEverythingLiesWhereThisBlockLies() {
        val a = ahead(steady(10) + steady(20, from = 10 * dur + 90_000), taken = 12)
        assertTrue(a.look(10 * dur + 90_000))
        assertEquals("seine Zeit stimmt", 0L, a.offsetUs)
    }

    @Test
    fun aSingleWrongTimeIsCorrected() {
        val a = ahead(steady(30).toMutableList().also { it[4] += 40_000 }, taken = 6)
        assertTrue(a.look(4 * dur + 40_000))
        assertEquals(-40_000L, a.offsetUs)
    }

    /** Kurz nach der ersten Lücke kommt die nächste: Zuerst wird nur die erste gefüllt. */
    @Test
    fun theNextHoleDoesNotCountYet() {
        val a = ahead(steady(4) + steady(4, from = 4 * dur + 21_333) + steady(20, from = 8 * dur + 64_000), taken = 6)
        assertTrue(a.look(4 * dur + 21_333))
        assertEquals(0L, a.offsetUs)
    }

    @Test
    fun withoutEnoughSupplyItSaysSo() {
        assertFalse(ahead(steady(5), taken = 3).look(2 * dur))
        assertFalse("nichts bekannt", SoundAhead().look(0))
        assertFalse("anderes Stück", ahead(steady(30), taken = 5).look(9_000_000))
        assertFalse("winzige Pakete (TrueHD)", ahead((0 until 60).map { it * 833L }, taken = 5, dur = 833).look(4 * 833L))
    }

    /** Die angegebene Länge stimmt nicht (halbe Abtastrate gemeldet): Dann darf nicht jedes Paket wie eine Lücke aussehen. */
    @Test
    fun wrongLengthsAreNoticed() {
        assertFalse(ahead((0 until 30).map { it * 42_666L }, taken = 5).look(4 * 42_666L))
        assertFalse("Länge unbekannt", ahead(steady(30), taken = 5, dur = 0).look(4 * dur))
    }

    /** Nach dem Neuverbinden kommt ein Stück noch einmal: Es zählt, was hinter der Wiederholung liegt. */
    @Test
    fun repeatedTimesBelongToTheNewestPacket() {
        val a = ahead(steady(20) + steady(30, from = 15 * dur), taken = 22)
        assertTrue(a.look(15 * dur))
        assertEquals(0L, a.offsetUs)
    }
}
