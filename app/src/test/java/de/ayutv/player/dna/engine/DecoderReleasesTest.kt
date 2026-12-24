package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.concurrent.thread

class DecoderReleasesTest {
    @Test
    fun hangingReleaseIsRecognized() {
        // Kurzbericht 23.12.: Film um 23:16:14 verlassen, der Sender um 23:16:43 fand den Decoder noch in der Freigabe.
        var now = 1_000L
        val releases = DecoderReleases { now }
        assertFalse(releases.hung)
        val film = releases.begin()
        now += 1_500
        assertFalse(releases.hung)
        now += 28_000
        assertTrue(releases.hung)
        assertEquals(29_500L, releases.oldestMs())
        // Auf einen hängenden wartet niemand mehr (früher bei jedem Sender 1,5 s umsonst).
        val start = System.nanoTime()
        releases.await(5_000)
        assertTrue((System.nanoTime() - start) / 1_000_000 < 1_000)
        // Kommt er doch noch zurück, ist alles wieder normal.
        releases.done(film)
        assertFalse(releases.hung)
        assertEquals(0L, releases.oldestMs())
        assertEquals(0L, releases.await(5_000))
    }

    @Test
    fun laterReleaseDoesNotHideTheHangingOne() {
        var now = 0L
        val releases = DecoderReleases { now }
        releases.begin()
        now += 5_000
        val second = releases.begin()
        releases.done(second)
        releases.done(second)
        assertTrue(releases.hung)
    }

    /** Anlegen darf länger dauern als freigeben (4K unter Last), aber nicht ewig. */
    @Test
    fun startingHasItsOwnLimit() {
        var now = 0L
        val releases = DecoderReleases { now }
        releases.begin(DecoderReleases.START_HUNG_MS)
        now += DecoderReleases.HUNG_MS + 1_000
        assertFalse(releases.hung)
        now = DecoderReleases.START_HUNG_MS
        assertTrue(releases.hung)
    }

    @Test
    fun failedStepIsOver() {
        val releases = DecoderReleases()
        assertTrue(runCatching { releases.track { error("Decoder kaputt") } }.isFailure)
        assertEquals(0L, releases.oldestMs())
        assertFalse(releases.hung)
    }

    @Test
    fun waitsForANormalRelease() {
        val releases = DecoderReleases()
        val ticket = releases.begin()
        thread { Thread.sleep(150); releases.done(ticket) }
        val waited = releases.await(3_000)
        assertTrue("gewartet $waited ms", waited in 50..2_500)
        assertEquals(0L, releases.oldestMs())
    }

    @Test
    fun waitingHasALimit() {
        val releases = DecoderReleases()
        releases.begin()
        val waited = releases.await(200)
        assertTrue("gewartet $waited ms", waited in 190..2_000)
        assertFalse(releases.hung)
    }
}
