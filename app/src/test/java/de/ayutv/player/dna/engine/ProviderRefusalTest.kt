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
}
