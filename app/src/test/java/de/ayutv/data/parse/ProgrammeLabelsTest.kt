package de.ayutv.data.parse

import de.ayutv.data.db.ProgrammeEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test

/** Texte der Senderliste: im Hintergrund vorbereitet, in der Oberfläche nur noch gelesen. */
class ProgrammeLabelsTest {
    private var asked = 0
    private var schedule: String? = "Hannover 96 – FC Schalke 04"
    private val before = ProgrammeText.scheduleHint

    @Before
    fun setUp() {
        ProgrammeLabels.clear()
        ProgrammeText.scheduleHint = { _, _, _, _, _ -> asked++; schedule }
    }

    @After
    fun tearDown() {
        ProgrammeText.scheduleHint = before
        ProgrammeLabels.clear()
    }

    private fun show(title: String, id: Long = 1, subtitle: String? = null, description: String? = null) =
        ProgrammeEntity(id = id, playlistId = 1, channelEpgId = "sport.test", start = 0, stop = 7_200_000, title = title, description = description, category = "Sport", subtitle = subtitle)

    @Test
    fun preparedTextsAreOnlyRead() = runBlocking {
        val p = show("Live: 2. Bundesliga")
        assertNull("nichts im Hauptthread berechnen", ProgrammeLabels.cached(p))
        ProgrammeLabels.prepare(listOf(p))
        val label = ProgrammeLabels.cached(p)
        assertNotNull(label)
        assertEquals(p.headlineWithBadge(), label!!.headline)
        assertEquals(listOf("Hannover 96", "FC Schalke 04"), label.teams)
        assertEquals("Hannover 96 – FC Schalke 04", label.pairing)
        // Dieselbe Sendung, neu aus der Datenbank gelesen: derselbe fertige Text.
        val times = asked
        assertSame(label, ProgrammeLabels.of(show("Live: 2. Bundesliga")))
        assertEquals(times, asked)
    }

    /** Steht die Partie schon im TV-Guide, bleiben Titel und Wappen wie bisher. */
    @Test
    fun sameTextsAsBefore() {
        for (p in listOf(
            show("Fußball: Bundesliga", subtitle = "SC Freiburg – FC Bayern München, 7. Spieltag"),
            show("Tagesschau"),
            show("Live: Bundesliga Konferenz"),
            show("Live: DFB-Pokal", description = "Hertha BSC – 1. FC Köln. Die Berliner empfangen den FC."),
        )) {
            val label = ProgrammeLabels.of(p)
            assertEquals(p.headlineWithBadge(), label.headline)
            val shown = ProgrammeText.pairing(p.headline().substringBefore(" ("), null)?.let { Teams.ofPairing(it) }?.takeIf { it.size == 2 }
            assertEquals(shown, label.teams)
        }
    }

    /** Neuer Spielplan: Die Partie wird neu bestimmt. */
    @Test
    fun newScheduleIsUsed() {
        schedule = null
        val p = show("Live: 2. Bundesliga")
        assertNull(ProgrammeLabels.of(p).pairing)
        schedule = "Karlsruher SC – FC St. Pauli"
        assertNull(ProgrammeLabels.of(p).pairing)
        ProgrammeLabels.clear()
        assertEquals("Karlsruher SC – FC St. Pauli", ProgrammeLabels.of(p).pairing)
    }

    /** Kam der neue Spielplan, während ein Text entstand: Der alte wird nicht gemerkt. */
    @Test
    fun textsFromTheOldScheduleAreNotKept() {
        val p = show("Live: 2. Bundesliga")
        ProgrammeText.scheduleHint = { _, _, _, _, _ -> ProgrammeLabels.clear(); "alt – alt" }
        ProgrammeLabels.of(p)
        assertNull(ProgrammeLabels.cached(p))
    }
}
