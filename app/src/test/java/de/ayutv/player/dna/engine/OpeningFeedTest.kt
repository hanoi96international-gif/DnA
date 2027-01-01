package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpeningFeedTest {
    /** Alles hineingeben, was er jetzt bekommt. Ergibt, wie viele es waren. */
    private fun OpeningFeed.fill(from: Int, nowMs: Long, most: Int = 20): Int {
        var n = 0
        while (n < most && !enough(nowMs)) queued(from + n++, nowMs)
        return n
    }

    /** Fünf liegen vor ihm, und für jedes gelesene bekommt er das nächste. Sind drei Bilder heraus, ist sein Tempo zu sehen und die Grenze vorbei. */
    @Test
    fun aDecoderGetsFiveAndThenOneForEachItRead() {
        val feed = OpeningFeed()
        assertEquals(5, feed.fill(0, 0))
        feed.returned(0, 40)
        assertEquals(1, feed.fill(5, 40))
        feed.out(60)
        feed.out(90)
        assertTrue(feed.enough(91))
        feed.out(110)
        assertEquals(20, feed.fill(6, 110))
        assertNull(feed.learned)
    }

    /** 720p: Der Decoder des Geräts gibt erst nach zehn Bildern eins heraus. Er liest sie aber gleich, und die Grenze hält ihn keinen Augenblick auf. */
    @Test
    fun aDeepDecoderIsNotHeldUp() {
        val feed = OpeningFeed()
        var fed = feed.fill(0, 0)
        for (n in 0 until 10) {
            val now = (n + 1) * 6L
            feed.returned(n, now)
            fed += feed.fill(fed, now)
            assertEquals("Nach ${n + 1} gelesenen liegen immer fünf vor ihm", 5, fed - n - 1)
        }
        assertNull(feed.learned)
    }

    /** Gibt einer nichts zurück, bevor er genug hat, bekommt er mehr. Beim nächsten Öffnen gleich. */
    @Test
    fun aDecoderThatHoardsGetsMore() {
        val feed = OpeningFeed()
        assertEquals(5, feed.fill(0, 0))
        assertTrue(feed.enough(OpeningFeed.PATIENCE_MS))
        assertEquals(1, feed.fill(5, OpeningFeed.PATIENCE_MS + 1))
        assertEquals(1, feed.fill(6, 2 * OpeningFeed.PATIENCE_MS + 2))
        feed.out(2 * OpeningFeed.PATIENCE_MS + 10)
        assertEquals(7, feed.learned)
        assertEquals(7, OpeningFeed(feed.learned).fill(0, 0))
    }

    /** Halbbilder einzeln: Zwei Eingaben sind ein Bild. */
    @Test
    fun fieldsCountHalf() = assertEquals(10, OpeningFeed(parts = 2).fill(0, 0))

    /** Nach dem Leeren gelten andere Nummern, und er ist in Gang. */
    @Test
    fun onceEmptiedItIsOver() {
        val feed = OpeningFeed()
        feed.fill(0, 0)
        feed.emptied()
        assertFalse(feed.enough(1))
        assertEquals(20, feed.fill(0, 1))
    }
}
