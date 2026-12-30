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

    /** Einstellungen aus 0.80.4, in denen niemand etwas dazu gewählt hat: Die Proxys gelten auch mit „Nur verschlüsselt“. Eine eigene Wahl bleibt. */
    @Test
    fun theProxiesRestOnlyIfTheUserWantsIt() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; encodeDefaults = false }
        assertEquals(true, json.decodeFromString(ProxySettings.serializer(), """{"mode":"ALL","host":"192.0.2.1","port":1080}""").evenOpen)
        val rests = json.encodeToString(ProxySettings.serializer(), both.copy(evenOpen = false))
        assertEquals(false, json.decodeFromString(ProxySettings.serializer(), rests).evenOpen)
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
