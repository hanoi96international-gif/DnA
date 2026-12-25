package de.ayutv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.concurrent.thread

/** Reihenfolge des Tons für die Auswertung nebenbei: erst der geladene Vorrat, dann das neu Gelesene. */
class SoundQueueTest {
    private fun queue(capacity: Int = 3, catchUp: Int = 20) = SoundQueue<Long>(capacity, catchUp) { it }
    private fun SoundQueue<Long>.all(): List<Long> = generateSequence { take(1) }.toList()

    @Test
    fun loadedSoundComesFirstAndNothingTwice() {
        val q = queue()
        // Zwischen Einschalten und Nachholen kam schon Neues: 10 liegt auch im Vorrat, 11 nicht.
        q.offer(10, 1)
        q.offer(11, 1)
        q.catchUp((1L..10L).toList())
        q.offer(12, 1)
        assertEquals((1L..12L).toList(), q.all())
    }

    @Test
    fun readingIsNotHeldUpWhileCatchingUp() {
        val q = queue(capacity = 3, catchUp = 20)
        q.catchUp((1L..10L).toList())
        for (t in 11L..20L) assertTrue("$t", q.offer(t, 1))
        assertFalse("voll", q.offer(21, 1))
        // Abgearbeitet: wieder die kleine Grenze.
        repeat(19) { q.take(1) }
        assertTrue(q.offer(21, 1))
        assertTrue(q.offer(22, 1))
        assertFalse(q.offer(23, 1))
        assertEquals(listOf(20L, 21L, 22L), q.all())
    }

    @Test
    fun aFullQueueWaitsForRoom() {
        val q = queue(capacity = 1)
        q.offer(1, 1)
        val reader = thread { Thread.sleep(50); q.take(1) }
        assertTrue(q.offer(2, 5_000))
        reader.join()
        assertEquals(listOf(2L), q.all())
    }

    @Test
    fun clearedAndEmpty() {
        val q = queue()
        q.catchUp(emptyList())
        assertNull(q.take(1))
        q.catchUp(listOf(1, 2))
        q.clear()
        assertEquals(0, q.size)
        // Nach dem Leeren gilt wieder die kleine Grenze.
        for (t in 1L..3L) q.offer(t, 1)
        assertFalse(q.offer(4, 1))
    }
}
