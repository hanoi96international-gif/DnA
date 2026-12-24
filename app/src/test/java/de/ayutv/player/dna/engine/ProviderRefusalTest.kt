package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderRefusalTest {
    @Test
    fun refusalCodesFromMessages() {
        assertEquals(460, ProviderRefusal.codeOf("HTTP 460"))
        assertEquals(509, ProviderRefusal.codeOf("Verbindung unterbrochen: HTTP 509"))
        assertEquals(407, ProviderRefusal.codeOf("Received HTTP_PROXY_AUTH (407) code while not using proxy"))
        assertNull(ProviderRefusal.codeOf("HTTP 404"))
        assertNull(ProviderRefusal.codeOf("timeout"))
        assertNull(ProviderRefusal.codeOf(null))
    }

    @Test
    fun waitGrowsAndStaysBounded() {
        val waits = (1..8).map(ProviderRefusal::waitMs)
        assertEquals(listOf(1_500L, 3_000L, 5_000L, 8_000L, 10_000L, 10_000L, 10_000L, 10_000L), waits)
        assertTrue(ProviderRefusal.describe(460, 1_500L).endsWith("neuer Versuch in 1,5 s"))
        assertTrue(ProviderRefusal.describe(460, 10_000L).endsWith("neuer Versuch in 10 s"))
    }

    /** Kurzbericht 24.12.: neunmal in 20 s verbunden, jedes Mal gleich wieder beendet. */
    @Test
    fun shortConnectionsAreNotRetriedEverySecond() {
        assertEquals("einmal beendet: gleich wieder", 300L, ProviderRefusal.waitAfterShortMs(1, reserveMs = 20_000))
        assertEquals(6_000L, ProviderRefusal.waitAfterShortMs(4, reserveMs = 20_000))
        assertEquals(10_000L, ProviderRefusal.waitAfterShortMs(9, reserveMs = Long.MAX_VALUE))
        assertEquals("Vorrat knapp: nicht warten, bis das Bild steht", 2_000L, ProviderRefusal.waitAfterShortMs(9, reserveMs = 5_000))
        val tries = generateSequence(0L to 1) { (at, n) -> at + ProviderRefusal.waitAfterShortMs(n, 20_000) + 500 to n + 1 }.takeWhile { it.first < 20_000 }.count()
        assertTrue("$tries Versuche in 20 s", tries <= 6)
    }
}
