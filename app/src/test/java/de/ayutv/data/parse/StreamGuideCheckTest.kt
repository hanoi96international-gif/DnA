package de.ayutv.data.parse

import de.ayutv.data.parse.StreamGuideCheck.Entry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Kurzbericht 12.12.2026: Sender einer Reihe (1–10, UHD) mit vertauschtem TV-Guide. */
class StreamGuideCheckTest {
    private val names = mapOf(
        "Kanal.1.de" to listOf("Fussball Kanal 1", "DE: FUSSBALL KANAL 1 HD (SAT)"),
        "Kanal.2.de" to listOf("Fussball Kanal 2"),
        "Kanal.3.de" to listOf("Fussball Kanal 3"),
        "Kanal.UHD.de" to listOf("Fussball Kanal UHD"),
        "Film.de" to listOf("Filmkanal"),
    )
    private val airing = listOf(
        Entry("Kanal.1.de", "Bundesliga: Die Konferenz", "15. Spieltag"),
        Entry("Kanal.2.de", "Bundesliga: Borussia Dortmund – RB Leipzig"),
        Entry("Kanal.3.de", "Bundesliga: SC Freiburg – VfB Stuttgart"),
        Entry("Kanal.UHD.de", "Bundesliga: SC Freiburg – VfB Stuttgart"),
        Entry("Film.de", "Borussia Dortmund – Die Doku"),
    )

    private fun check(channel: String, title: String, own: String?) =
        StreamGuideCheck.check(channel, title, airing.filter { it.storage == own }, airing, own) { names[it].orEmpty() }

    @Test
    fun guideFitsStream() {
        assertEquals(StreamGuideCheck.Fits, check("DE: FUSSBALL KANAL 2 HD (SAT)", "Bor. Dortmund - RB Leipzig", "Kanal.2.de"))
        assertEquals(StreamGuideCheck.Fits, check("DE: FUSSBALL KANAL 1 HD (SAT)", "Bundesliga - Konferenz", "Kanal.1.de"))
    }

    @Test
    fun wrongGuideMovesToTheOneShowingTheMatch() {
        // Kanal 1 (SAT) hatte das Programm von Kanal 2; im Strom läuft die Konferenz.
        assertEquals(StreamGuideCheck.Move("Kanal.1.de"), check("DE: FUSSBALL KANAL 1 HD (SAT)", "Die Konferenz", "Kanal.2.de"))
        // Ohne TV-Guide: bekommt den passenden.
        assertEquals(StreamGuideCheck.Move("Kanal.2.de"), check("DE: FUSSBALL KANAL 2 UHD", "Borussia Dortmund - RB Leipzig", null))
    }

    @Test
    fun unclearCasesChangeNothing() {
        // Zwei Treffer (Kanal 3 und UHD zeigen dasselbe Spiel).
        assertEquals(StreamGuideCheck.Unclear, check("DE: FUSSBALL KANAL 5 HD", "SC Freiburg - VfB Stuttgart", "Kanal.2.de"))
        // Treffer nur bei einem anderen Sender (andere Familie).
        assertEquals(StreamGuideCheck.Unclear, check("DE: FUSSBALL KANAL 4", "Borussia Dortmund - Die Doku", "Kanal.3.de"))
        // Allgemeiner Titel: der Sendername selbst.
        assertEquals(StreamGuideCheck.Unclear, check("DE: FUSSBALL KANAL 1 HD (SAT)", "Fussball Kanal 1", "Kanal.2.de"))
        assertEquals(StreamGuideCheck.Unclear, check("DE: FUSSBALL KANAL 1 HD (SAT)", "Live", "Kanal.2.de"))
        // Kein Treffer.
        assertEquals(StreamGuideCheck.Unclear, check("DE: FUSSBALL KANAL 1 HD (SAT)", "Handball: THW Kiel - SG Flensburg", "Kanal.2.de"))
    }

    @Test
    fun titleMatching() {
        val wanted = StreamGuideCheck.tokens("Bor. Mönchengladbach – FC Bayern München")
        assertTrue(StreamGuideCheck.fits(wanted, Entry("x", "Fußball: Borussia Mönchengladbach - FC Bayern München")))
        assertTrue(StreamGuideCheck.fits(wanted, Entry("x", "Bundesliga", "Gladbach - Bayern")))
        assertFalse(StreamGuideCheck.fits(wanted, Entry("x", "Bundesliga: SC Freiburg – VfB Stuttgart")))
        assertTrue(StreamGuideCheck.fits(StreamGuideCheck.tokens("Tagesschau"), Entry("x", "Tagesschau")))
        assertFalse(StreamGuideCheck.fits(StreamGuideCheck.tokens("Tagesschau"), Entry("x", "Tagesthemen")))
    }
}
