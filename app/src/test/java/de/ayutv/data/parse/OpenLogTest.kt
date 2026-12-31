package de.ayutv.data.parse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** „Manchmal können Sender nicht geöffnet werden“, und im Kurzbericht stand „Player-Fehler: 0“: Jetzt steht dort, welcher Sender nicht aufging und warum. */
class OpenLogTest {
    private val silent = "Der Video-Server deines Anbieters antwortet nicht"
    private val now = 1_800_000_000_000L

    private fun opening(channel: String = "Sender 1 HD") = OpenLog.Opening(channel, now, 1_000)

    @Test
    fun aChannelThatNeverOpensIsInTheReportWithItsReason() {
        val entry = opening().apply { note(silent); note(silent); noteOnce("Zugang laut Anbieter belegt"); noteOnce("Zugang laut Anbieter belegt") }
            .close(13_500, picture = false, sound = false, shown = "Sender 1 SD", route = "Proxy 1")!!
        assertEquals(OpenLog.Entry(now, "Sender 1 HD", 12_500, false, "Sender 1 SD", mapOf(silent to 2, "Zugang laut Anbieter belegt" to 1), "Proxy 1"), entry)
        val text = OpenLog.summary(listOf(entry), now)
        assertTrue(text, "Geöffnet: 0 von 1\n" in text)
        assertTrue(text, "Sender 1 HD · 12,5 s gewartet, kein Bild, zuletzt mit Sender 1 SD · $silent (2×), Zugang laut Anbieter belegt (1×) · Proxy 1" in text)
    }

    @Test
    fun openedChannelsShowHowLongTheyTook() {
        val fast = List(4) { opening().close(2_800, picture = true, sound = false, shown = "Sender 1 HD", route = "direkt")!! }
        val slow = opening("Sender 2").apply { note(silent) }.close(15_000, picture = true, sound = false, shown = "Sender 2 HD", route = "Proxy 1")!!
        val text = OpenLog.summary(fast + slow, now)
        assertTrue(text, "Geöffnet: 5 von 5, Bild nach 1,8 s (Mitte), langsamster 14,0 s (Sender 2, " in text)
        assertTrue(text, "Erst über eine andere Fassung: 1\n" in text)
        assertTrue(text, "Sender 2 · Bild nach 14,0 s über Sender 2 HD · $silent (1×) · Proxy 1" in text)
        assertFalse(text, "Nicht geöffnet" in text)
        assertEquals("Noch keinen Sender geöffnet.\n", OpenLog.summary(emptyList(), now))
    }

    /** Wer nur durchschaltet, hat keinen Fehler gesehen. */
    @Test
    fun zappingPastAChannelIsNoFailure() {
        assertNull(opening().close(3_500, picture = false, sound = false, shown = "Sender 1 HD", route = ""))
        assertTrue(opening().close(1_400, picture = true, sound = false, shown = "Sender 1 HD", route = "")!!.opened)
    }

    @Test
    fun radioCountsFromItsSoundAndABlackPictureIsNamed() {
        val radio = opening().apply { ready(3_000) }.close(600_000, picture = false, sound = true, shown = "Sender 1 HD", route = "")!!
        assertEquals(2_000L, radio.waitedMs)
        assertTrue(radio.opened)
        val black = opening().apply { ready(3_000) }.close(21_000, picture = false, sound = false, shown = "Sender 1 HD", route = "")!!
        assertFalse(black.opened)
        assertEquals(mapOf("Daten kamen, aber kein Bild" to 1), black.reasons)
    }

    @Test
    fun entriesSurviveTheFileAndOldOnesAreDropped() {
        val entry = OpenLog.Entry(now, "Sender\t1; HD", 9_000, false, "", mapOf("Fehler = 3; IO\nx" to 2), "über Proxy")
        assertEquals(entry.copy(channel = "Sender 1  HD", reasons = mapOf("Fehler   3  IO x" to 2)), OpenLog.decode(OpenLog.encode(entry)))
        assertNull(OpenLog.decode("kaputt"))
        var lines = listOf(OpenLog.encode(entry.copy(at = now - WatchLog.KEEP_MS - 1)))
        repeat(OpenLog.MAX + 3) { lines = OpenLog.append(lines, entry, now) }
        assertEquals(OpenLog.MAX, lines.size)
        assertTrue(lines.all { OpenLog.decode(it)!!.at == now })
    }

    /** Adressen haben im Bericht nichts verloren. */
    @Test
    fun addressesAreHidden() {
        val entry = opening().apply { note("Proxy 1: Server 203.0.113.9 antwortet nicht") }.close(9_000, picture = false, sound = false, shown = "", route = "")!!
        assertFalse("${entry.reasons}", "203.0.113.9" in entry.reasons.keys.single())
    }
}
