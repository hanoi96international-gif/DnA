package de.ayutv.player

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.text.Cue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Einblendungen aus dem Verzeichnis der Filmdatei als Taktgeber ([EmbeddedSubtitles.setIndex]). */
class EmbeddedIndexTest {
    private fun track(id: String, forced: Boolean = false, sdh: Boolean = false) = Format.Builder()
        .setId(id).setLanguage("en").setSampleMimeType(MimeTypes.APPLICATION_SUBRIP).setCodecs(MimeTypes.APPLICATION_SUBRIP)
        .setSelectionFlags(if (forced) C.SELECTION_FLAG_FORCED else 0)
        .setRoleFlags(if (sdh) C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND else 0).build()

    private fun starts(vararg ms: Long) = LongArray(ms.size) { ms[it] * 1000 }
    private fun EmbeddedSubtitles.read(format: Format, ms: Long) = add(format, ms * 1000, 1_000_000, listOf(Cue.Builder().setText("Zeile").build()))

    @Test
    fun wholeFilmIsKnownBeforeAnythingIsRead() {
        val store = EmbeddedSubtitles()
        val format = track("a")
        store.setIndex(format, starts(1_000, 5_000, 9_000), sure = true)
        assertEquals(listOf(1_000L, 5_000L, 9_000L), store.referenceStarts())
        // Nur Zeiten, noch kein Text: Für die Übersetzung gilt die Spur als nicht gelesen.
        assertFalse(store.hasEntries(format))
        // Dieselbe Einblendung, jetzt gelesen, zählt nicht doppelt; eine unbekannte kommt dazu.
        store.read(format, 5_001)
        store.read(format, 7_000)
        assertEquals(listOf(1_000L, 5_000L, 7_000L, 9_000L), store.referenceStarts())
        store.clear()
        assertTrue(store.referenceStarts().isEmpty())
    }

    @Test
    fun trackWithoutLanguageIsRecognisedByItsLines() {
        val store = EmbeddedSubtitles()
        val lines = listOf("Wo ist mein Bruder?", "Er war gestern noch hier, das weiß ich genau.", "Wir müssen los, bevor es dunkel wird.",
            "Das glaube ich dir nicht.", "Setz dich bitte und hör mir zu.")
        val unnamed = track("a").buildUpon().setLanguage(null).build()
        val named = track("b")
        lines.forEachIndexed { i, text ->
            assertEquals("nach $i Zeilen", null, store.recognizedLanguage(unnamed))
            for (format in listOf(unnamed, named)) store.add(format, (i + 1) * 4_000_000L, 1_000_000, listOf(Cue.Builder().setText(text).build()))
        }
        assertEquals("de", store.recognizedLanguage(unnamed))
        // Was die Datei nennt, gilt.
        assertEquals(null, store.recognizedLanguage(named))
        store.clear()
        assertEquals(null, store.recognizedLanguage(unnamed))
    }

    @Test
    fun guessedTimesCanBeDropped() {
        val store = EmbeddedSubtitles()
        store.setIndex(track("a"), starts(1_000, 5_000, 9_000), sure = false)
        store.read(track("a"), 2_000)
        assertEquals(4, store.referenceStarts().size)
        assertTrue(store.dropUnsureIndex())
        assertEquals(listOf(2_000L), store.referenceStarts())
        assertFalse(store.dropUnsureIndex())
        store.setIndex(track("b"), starts(1_000, 5_000, 9_000), sure = true)
        assertFalse(store.dropUnsureIndex())
        assertEquals(3, store.referenceStarts().size)
    }

    @Test
    fun picksTheFullTrack() {
        val store = EmbeddedSubtitles()
        store.setIndex(track("erzwungen", forced = true), LongArray(50) { it * 3_000_000L }, sure = true)
        store.setIndex(track("hörgeschädigt", sdh = true), LongArray(30) { it * 3_000_000L }, sure = true)
        store.setIndex(track("normal"), LongArray(20) { it * 4_000_000L }, sure = true)
        assertEquals(20, store.referenceStarts().size)
    }
}
