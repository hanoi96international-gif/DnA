package de.ayutv.data.parse

import de.ayutv.data.parse.GuideChoice.Candidate
import de.ayutv.data.parse.GuideChoice.Content
import de.ayutv.data.parse.GuideChoice.Grade
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Rückmeldung vom 25.12.2026: In der Winterpause stimmt der TV-Guide der nummerierten Fußball-Sender nicht mehr. */
class GuideChoiceTest {
    private val hour = 3_600_000L
    private fun item(title: String, fromH: Int, toH: Int) = GuidePlausibility.Item(title, null, null, fromH * hour, toH * hour)
    private fun grade(name: String, vararg items: GuidePlausibility.Item, fits: Boolean = true, home: Boolean = true) =
        GuideChoice.grade(name, fits, home, items.toList(), 0)

    private val pause = grade("DE: FUSSBALL KANAL 3 HD", item("Sendepause", 0, 72))
    private val football = grade("DE: FUSSBALL KANAL 3 HD", item("Sendepause", 0, 40), item("Bundesliga: Dortmund - Leipzig", 40, 42))
    private val motor = grade("DE: FUSSBALL KANAL 3 HD", item("MotoGP: Großer Preis von Valencia", 0, 3), item("Sendepause", 3, 72))

    @Test
    fun aPauseBetweenMatchdaysIsNoMistake() {
        // Heute und morgen Sendepause, übermorgen ein Spiel: Der Eintrag wird gepflegt, keine andere Quelle darf ihn ersetzen.
        assertEquals(Content.REAL, football.content)
        assertTrue(football.settled)
        assertFalse(GuideChoice.better(football, football))
        // Kindersender: nachts „Sendepause“ ist richtig.
        assertTrue(grade("DE: KINDERKANAL", item("Sendepause", 0, 72)).settled)
    }

    @Test
    fun onlySomethingBetterReplacesAPause() {
        assertEquals(Content.EMPTY, pause.content)
        assertFalse("Pause gegen Pause", GuideChoice.better(pause, pause))
        assertFalse("anderes Land", GuideChoice.better(football.copy(home = false), pause))
        assertFalse("andere Sportart", GuideChoice.better(motor, pause))
        assertTrue("echte Spiele aus demselben Land", GuideChoice.better(football, pause))
    }

    @Test
    fun wrongSportIsReplacedByFootballOnly() {
        assertEquals(Content.WRONG, motor.content)
        assertTrue(GuideChoice.better(football, motor))
        assertFalse(GuideChoice.better(pause, motor))
        assertFalse(GuideChoice.better(motor, motor))
    }

    @Test
    fun ownCountryBeatsForeign() {
        val foreign = football.copy(home = false)
        assertFalse(foreign.settled)
        assertTrue(GuideChoice.better(football, foreign))
        assertFalse("nicht mit leerem Programm", GuideChoice.better(pause, foreign))
        assertFalse(GuideChoice.better(foreign, football))
    }

    @Test
    fun programmeOfAnotherChannelGoesFirst() {
        val other = football.copy(fits = false)
        assertTrue(GuideChoice.better(pause, other))
        assertTrue(GuideChoice.better(football.copy(home = false), other))
        assertFalse(GuideChoice.better(other, pause))
    }

    @Test
    fun allVersionsTakeTheBestSourceNotTheFullestOne() {
        // Erste Quelle: heute Sendepause (richtig). Eine Fassung hing an einem fremden, vollen Programm.
        assertEquals("de", GuideChoice.lead(listOf(Candidate("at", Grade(true, false, Content.REAL), 5, 24), Candidate("de", null, 0, 0))))
        assertEquals("de", GuideChoice.lead(listOf(Candidate("spät", null, 3, 24), Candidate("de", null, 0, 1))))
        assertEquals("voll", GuideChoice.lead(listOf(Candidate("dünn", null, 1, 2), Candidate("voll", null, 1, 20))))
        assertEquals("spiele", GuideChoice.lead(listOf(Candidate("pause", pause, 0, 0), Candidate("spiele", null, 2, 3))))
        assertEquals(null, GuideChoice.lead(emptyList()))
    }
}
