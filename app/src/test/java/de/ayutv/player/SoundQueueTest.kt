package de.ayutv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.concurrent.thread

/** Reihenfolge des Tons für die Auswertung nebenbei: erst der geladene Vorrat, dann das neu Gelesene. */
class SoundQueueTest {
    private fun queue(bytes: Long = 1_000, items: Int = 100) = SoundQueue<Long>(bytes, items, { it }, { 10 })
    private fun SoundQueue<Long>.all(): List<Long> = generateSequence { take(0) }.toList()

    @Test
    fun loadedSoundComesFirstAndNothingTwice() {
        val q = queue()
        // Zwischen Einschalten und Nachholen kam schon Neues: 10 liegt auch im Vorrat, 11 nicht.
        q.offer(10)
        q.offer(11)
        q.catchUp((1L..10L).toList())
        q.offer(12)
        assertEquals((1L..12L).toList(), q.all())
    }

    @Test
    fun whenFullAWholeStretchIsLeftOut() {
        for (q in listOf(queue(items = 10), queue(bytes = 100))) {
            for (t in 1L..10L) assertTrue("$t", q.offer(t))
            assertFalse("voll", q.offer(11))
            // Ein Platz frei: noch nicht weiter, sonst fehlte jedes zweite Paket.
            repeat(4) { q.take(0) }
            assertFalse(q.offer(12))
            q.take(0)
            assertTrue("halb leer", q.offer(13))
            assertEquals(listOf(6L, 7L, 8L, 9L, 10L, 13L), q.all())
        }
    }

    @Test
    fun offeringNeverWaits() {
        val q = queue(items = 1)
        q.offer(1)
        val started = System.nanoTime()
        repeat(1_000) { q.offer(2) }
        assertTrue((System.nanoTime() - started) / 1_000_000 < 100)
    }

    @Test
    fun takingWaitsForTheNextPacket() {
        val q = queue()
        thread { Thread.sleep(50); q.offer(7) }
        assertEquals(7L, q.take(5_000))
        assertNull(q.take(1))
    }

    @Test
    fun clearedAndEmpty() {
        val q = queue(items = 2)
        q.catchUp(emptyList())
        assertNull(q.take(1))
        q.catchUp(listOf(1, 2, 3))
        assertFalse(q.offer(4))
        q.clear()
        assertEquals(0, q.size)
        assertTrue(q.offer(5))
    }
}
