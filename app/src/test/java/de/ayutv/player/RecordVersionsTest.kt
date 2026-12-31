package de.ayutv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Wann eine Aufnahme eine andere Fassung des Senders nimmt. */
class RecordVersionsTest {
    private fun version(name: String) = RecordVersions.Version(name, "http://a.example/$name.ts", "test")
    private val hd = version("HD")
    private val sd = version("SD")
    private val uhd = version("UHD")
    private var asked = 0
    private fun versions(vararg others: RecordVersions.Version) = RecordVersions(hd) { asked++; others.toList() }

    @Test
    fun aSilentServerIsAskedOnlyOnce() {
        val it = versions(sd, uhd)
        assertTrue(it.next(1, tookMs = 10_000, empty = true))
        assertEquals(sd, it.current)
        assertTrue(it.next(2, tookMs = 10_000, empty = true))
        assertEquals(uhd, it.current)
        // Alle waren dran: Pause, dann wieder die gewählte.
        assertFalse(it.next(3, tookMs = 10_000, empty = true))
        assertEquals(hd, it.current)
        assertTrue(it.next(4, tookMs = 10_000, empty = true))
        assertEquals(sd, it.current)
    }

    @Test
    fun aShortFailureIsTriedAgainFirst() {
        val it = versions(sd)
        assertFalse(it.next(1, tookMs = 80, empty = true))
        assertEquals(0, asked)
        assertTrue(it.next(2, tookMs = 80, empty = true))
        assertEquals(sd, it.current)
    }

    /** Läuft die Aufnahme schon, bleibt sie bei kurzen Aussetzern beim Sender. */
    @Test
    fun aRunningRecordingChangesLater() {
        val it = versions(sd)
        for (n in 1..3) assertFalse(it.next(n, tookMs = 10_000, empty = false))
        assertTrue(it.next(4, tookMs = 10_000, empty = false))
        assertEquals(sd, it.current)
        it.works()
        // Danach fällt auch die andere aus: zurück zur gewählten, die inzwischen vielleicht wieder geht.
        assertFalse(it.next(4, tookMs = 80, empty = false))
        assertEquals(hd, it.current)
    }

    @Test
    fun withoutOthersNothingChanges() {
        val it = versions()
        for (n in 1..9) assertFalse(it.next(n, tookMs = 10_000, empty = true))
        assertEquals(hd, it.current)
        val broken = RecordVersions(hd) { error("Datenbank zu") }
        assertFalse(broken.next(1, tookMs = 10_000, empty = true))
        assertEquals(hd, broken.current)
    }
}
