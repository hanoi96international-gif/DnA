package de.ayutv.desktop.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** TV-Guide mit dem Sender abgleichen und von Hand zuordnen (unter Windows liegt der TV-Guide nach Sendern). */
class StreamGuideTest {
    private val hour = 3_600_000L
    private val now = System.currentTimeMillis()

    private fun channel(id: Int, name: String) = Channel("1:c:$id", 1, name, "Sport", url = "http://192.0.2.1/$id.ts", number = id)
    private fun day(vararg titles: String) = titles.mapIndexed { i, t -> Programme(now - hour / 2 + i * hour, now + hour / 2 + i * hour, t) }

    private val one = channel(1, "DE: FUSSBALL KANAL 1 HD")
    private val oneUhd = channel(2, "DE: FUSSBALL KANAL 1 UHD")
    private val two = channel(3, "DE: FUSSBALL KANAL 2 HD")
    private val three = channel(4, "DE: FUSSBALL KANAL 3 HD")
    private val threeUhd = channel(5, "DE: FUSSBALL KANAL 3 UHD")
    private val film = channel(6, "Filmkanal")

    private val conference = day("Bundesliga: Die Konferenz", "Alle Tore der Konferenz")
    private val dortmund = day("Bundesliga: Borussia Dortmund – RB Leipzig", "Interviews")
    private val freiburg = day("Bundesliga: SC Freiburg – VfB Stuttgart", "Analyse")

    /** Kanal 1 (beide Fassungen) hat das Programm von Kanal 3, Kanal 3 das von Kanal 1. */
    private val swapped = mapOf(
        one.key to freiburg, oneUhd.key to freiburg, two.key to dortmund, three.key to conference, threeUhd.key to conference,
        film.key to day("Der lange Weg", "Nachtzug"),
    )

    private fun store(dir: File = Files.createTempDirectory("dna-guide").toFile()) = Store(dir).apply {
        savePlaylist(Playlist(1, "Beispiel", PlaylistType.XTREAM, "http://192.0.2.1"))
        setContent(1, Store.Content(listOf(one, oneUhd, two, three, threeUhd, film)))
        setGuide(swapped)
    }

    private fun Store.running(c: Channel) = programmes(c).first { it.start <= now && it.stop > now }.title

    @Test
    fun wrongGuideMovesForAllVersionsOfTheChannel() {
        val s = store()
        val outcome = s.checkGuide(one, "Die Konferenz", now - hour / 2, now)
        assertEquals("TV-Guide angepasst", outcome.note)
        assertEquals("Bundesliga: Die Konferenz", s.running(one))
        assertEquals("Bundesliga: Die Konferenz", s.running(oneUhd))
        // Vertauscht: Auch Kanal 3 bekommt danach das richtige, obwohl Kanal 1 seines schon abgegeben hat.
        s.checkGuide(three, "SC Freiburg - VfB Stuttgart", 0, now)
        assertEquals("Bundesliga: SC Freiburg – VfB Stuttgart", s.running(three))
        assertEquals("Bundesliga: Die Konferenz", s.running(one))
        assertEquals("Der lange Weg", s.running(film))
        assertEquals("TV-Guide passt", s.checkGuide(one, "Die Konferenz", now - hour / 2, now).note)
    }

    @Test
    fun onlyConfirmedMovesSurviveTheNextGuide() {
        val dir = Files.createTempDirectory("dna-guide").toFile()
        val s = store(dir)
        s.checkGuide(one, "Die Konferenz", 0, now)
        // Eine einzige Sendung genügt nicht für das nächste Laden.
        s.setGuide(swapped)
        assertEquals("Bundesliga: SC Freiburg – VfB Stuttgart", s.running(one))
        s.setGuide(swapped + (three.key to day("Alle Tore der Konferenz")) + (threeUhd.key to day("Alle Tore der Konferenz")))
        s.checkGuide(one, "Alle Tore der Konferenz", 0, now)
        s.setGuide(swapped)
        assertEquals("Bundesliga: Die Konferenz", s.running(one))
        assertEquals("Bundesliga: Die Konferenz", Store(dir).running(one))
        // Der Anbieter hat es berichtigt: Das eigene Programm passt wieder, das Gelernte fällt weg.
        val corrected = mapOf(one.key to conference, oneUhd.key to conference, two.key to dortmund, three.key to freiburg, threeUhd.key to freiburg)
        s.setGuide(corrected)
        assertEquals("Bundesliga: SC Freiburg – VfB Stuttgart", s.running(one))
        s.checkGuide(one, "Die Konferenz", 0, now)
        assertEquals("Bundesliga: Die Konferenz", s.running(one))
        s.setGuide(corrected)
        assertEquals("Bundesliga: Die Konferenz", s.running(one))
        assertEquals(corrected, s.guide.value)
    }

    @Test
    fun fittingOrUnclearChangesNothing() {
        val s = store()
        assertEquals("TV-Guide passt", s.checkGuide(two, "Bor. Dortmund - RB Leipzig", 0, now).note)
        assertEquals("TV-Guide: „Der lange Weg“", s.checkGuide(film, "Die Konferenz", 0, now).note)
        assertTrue(s.user.value.guideLearned.isEmpty())
        assertEquals(swapped, s.guide.value)
    }

    @Test
    fun choiceByHandStaysAndCanBeTakenBack() {
        val dir = Files.createTempDirectory("dna-guide").toFile()
        val s = store(dir)
        s.setEpgShift(1)
        s.setGuideSource(one.key, two.key)
        assertEquals(s.programmes(two), s.programmes(one))
        // Gilt für alle Fassungen des Senders.
        assertEquals(s.programmes(two), s.programmes(oneUhd))
        assertEquals(hour, s.programmes(one).first().start - dortmund.first().start)
        s.setEpgShift(0)
        // Der Abgleich mit dem Sender ändert daran nichts, sagt es aber.
        val outcome = s.checkGuide(one, "Die Konferenz", 0, now)
        assertTrue(outcome.note, outcome.note.startsWith("TV-Guide von Hand zugeordnet, laut Sender wäre es „DE: FUSSBALL KANAL 3"))
        assertEquals(dortmund, s.programmes(one))
        s.setGuide(swapped)
        assertEquals(dortmund, Store(dir).programmes(one))
        // Der gewählte Sender hat kein Programm mehr: das eigene.
        s.setGuide(swapped - two.key)
        assertEquals(freiburg, s.programmes(one))
        s.setGuide(swapped)
        s.setGuideSource(one.key, null)
        assertEquals(freiburg, s.programmes(one))
        assertTrue(s.user.value.guideChoices.isEmpty())
    }

    /** Verschobener TV-Guide: verglichen wird mit dem, was die Oberfläche gerade zeigt. */
    @Test
    fun comparesWithTheShiftedGuide() {
        val s = store()
        s.setEpgShift(1)
        s.setGuide(swapped.mapValues { (_, list) -> list.map { it.copy(start = it.start - hour, stop = it.stop - hour) } })
        assertEquals("TV-Guide passt", s.checkGuide(two, "Borussia Dortmund - RB Leipzig", now - hour / 2, now).note)
        assertEquals("TV-Guide angepasst", s.checkGuide(one, "Die Konferenz", now - hour / 2, now).note)
        assertEquals("Bundesliga: Die Konferenz", s.running(one))
    }
}
