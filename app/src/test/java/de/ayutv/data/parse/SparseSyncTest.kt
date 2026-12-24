package de.ayutv.data.parse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SparseSyncTest {
    @Test
    fun sameListAndCompleteDatabaseIsUnchanged() {
        val stored = SparseSync.stored("abc", 1693)
        assertTrue(SparseSync.unchanged(stored, "abc", 1693))
        // Andere Liste, fehlende Einträge (Datenbank geleert) oder noch nie eingetragen: neu eintragen.
        assertFalse(SparseSync.unchanged(stored, "abd", 1693))
        assertFalse(SparseSync.unchanged(stored, "abc", 0))
        assertFalse(SparseSync.unchanged(null, "abc", 1693))
    }

    @Test
    fun guideIsSkippedOnlyWithSameInputsWithinADay() {
        val at = 1_000_000L
        assertTrue(SparseSync.guideUnchanged("x", "$at", "x", at + 8 * 3_600_000L))
        assertFalse(SparseSync.guideUnchanged("x", "$at", "y", at + 1))
        assertFalse(SparseSync.guideUnchanged("x", "$at", null, at + 1))
        assertFalse(SparseSync.guideUnchanged("x", "$at", "x", at + SparseSync.GUIDE_SKIP_MAX_MS))
        // Uhr zurückgestellt: lieber neu einlesen.
        assertFalse(SparseSync.guideUnchanged("x", "$at", "x", at - 1))
        assertFalse(SparseSync.guideUnchanged("x", null, "x", at))
    }

    @Test
    fun pauseEndsAfterAWeekOrWithOtherChannels() {
        val names = SparseSync.namesKey(listOf("DE| SPORT" to "Kanal 1", "DE| FILME" to "Kanal 2"))
        val entry = SparseSync.pause(0L, names)
        assertTrue(SparseSync.paused(entry, names, 1L))
        assertFalse(SparseSync.paused(entry, names, SparseSync.PAUSE_MS))
        val more = SparseSync.namesKey(listOf("DE| SPORT" to "Kanal 1", "DE| FILME" to "Kanal 2", "DE| NEU" to "Kanal 3"))
        assertFalse(SparseSync.paused(entry, more, 1L))
        assertFalse(SparseSync.paused(null, names, 1L))
        assertFalse(SparseSync.paused("kaputt", names, 1L))
    }

    @Test
    fun namesKeyIgnoresOrder() {
        val a = SparseSync.namesKey(listOf("G" to "A", "G" to "B"))
        val b = SparseSync.namesKey(listOf("G" to "B", "G" to "A"))
        assertEquals(a, b)
        assertNotEquals(a, SparseSync.namesKey(listOf("G" to "A", "H" to "B")))
    }

    @Test
    fun fileDigestCountsExtra() {
        val file = File.createTempFile("sparse", ".json").apply { writeText("[1,2,3]"); deleteOnExit() }
        val plain = SparseSync.digest(file)
        assertEquals(plain, SparseSync.digest(file))
        assertNotEquals(plain, SparseSync.digest(file, "Gruppen"))
        file.writeText("[1,2,4]")
        assertNotEquals(plain, SparseSync.digest(file))
    }

    @Test
    fun memoryRoundTrip() {
        val file = File.createTempFile("sparse", ".txt").apply { delete(); deleteOnExit() }
        val memory = SparseSync.Memory(file)
        assertNull(memory["live"])
        memory["live"] = SparseSync.stored("abc", 12)
        memory["pause:http://a/b.xml.gz"] = SparseSync.pause(5L, "n")
        memory["weg"] = "x"
        memory["weg"] = null
        memory.save()
        val again = SparseSync.Memory(file)
        assertEquals("abc\t12", again["live"])
        assertEquals(listOf("pause:http://a/b.xml.gz"), again.keys("pause:"))
        assertNull(again["weg"])
    }

    @Test
    fun emptyAnswerNeverReplacesAFullList() {
        // Gültige Antworten ohne einen einzigen Eintrag: „nicht angemeldet“ (Xtream) und eine Wartungsseite statt der M3U.
        var live = 0
        XtreamParsing.liveStreams("""{"user_info":{"auth":0}}""".byteInputStream()) { live++ }
        var entries = 0
        M3uParser.parse("<html><body>Wartung</body></html>".reader().buffered()) { entries++ }
        assertEquals(0, live + entries)
        assertTrue(runCatching { SparseSync.requireNotLost(live, 1200, "Sender") }.exceptionOrNull() is SparseSync.LostAll)
        // Erster Abgleich oder weniger Sender als vorher: ganz normal.
        SparseSync.requireNotLost(0, 0, "Sender")
        SparseSync.requireNotLost(3, 1200, "Sender")
    }

    @Test
    fun aClockThatWasAheadDoesNotStopUpdates() {
        val hour = 3_600_000L
        val now = 1_000 * 24 * hour
        assertTrue(SparseSync.due(0L, 12 * hour, now))
        assertTrue(SparseSync.due(now - 13 * hour, 12 * hour, now))
        assertFalse(SparseSync.due(now - 11 * hour, 12 * hour, now))
        // Uhr minimal zurückgestellt (Zeitabgleich): kein Grund, alles neu zu laden. Wochen voraus: doch.
        assertFalse(SparseSync.due(now + hour, 12 * hour, now))
        assertTrue(SparseSync.due(now + 30 * 24 * hour, 12 * hour, now))
    }
}
