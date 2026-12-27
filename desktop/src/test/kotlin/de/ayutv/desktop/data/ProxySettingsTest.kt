package de.ayutv.desktop.data

import org.junit.Assert.assertEquals
import org.junit.Test

/** Durchschalten in „Netz & Daten“ wie auf dem Fire TV. */
class ProxySettingsTest {
    private val both = ProxySettings(host = "192.0.2.1", port = 1080, host2 = "198.51.100.2", port2 = 1081)

    @Test
    fun goesThroughAllChoicesAndBack() {
        val steps = generateSequence(both.copy(mode = "OFF"), ProxySettings::nextChoice).take(5).map { it.mode to it.route.takeIf { _ -> it.mode != "OFF" } }.toList()
        assertEquals(listOf("OFF" to null, "ALL" to "FIRST", "ALL" to "SECOND", "ALL" to "CHAIN", "OFF" to null), steps)
    }

    @Test
    fun remembersForWhomItWas() {
        val selected = both.copy(mode = "ALL", route = "CHAIN", playlists = setOf(3L)).nextScope()
        assertEquals("SELECTED", selected.mode)
        val off = selected.nextChoice()
        assertEquals("OFF", off.mode)
        val on = off.nextChoice()
        assertEquals("SELECTED", on.mode)
        assertEquals(setOf(3L), on.playlists)
        assertEquals("ALL", on.nextScope().mode)
    }
}
