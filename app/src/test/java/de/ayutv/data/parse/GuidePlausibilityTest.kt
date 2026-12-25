package de.ayutv.data.parse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fotos vom 08.11.2026: „Sendepause“ auf einem Sportsender während eines Spiels, MotoGP auf einem anderen. */
class GuidePlausibilityTest {
    private val hour = 3_600_000L
    private fun item(title: String, fromH: Int, toH: Int, category: String? = null) =
        GuidePlausibility.Item(title, null, category, fromH * hour, toH * hour)

    @Test
    fun placeholders() {
        assertTrue(GuidePlausibility.isPlaceholder(Hid.s("FwsvSTEmdi+wbA==")))
        assertTrue(GuidePlausibility.isPlaceholder(Hid.s("FBwuSiY3ejezaDEdJA==")))
        assertTrue(GuidePlausibility.isPlaceholder(Hid.s("HhszVzE/Y3qobC0AJA0HM3k+tmcj")))
        assertTrue(GuidePlausibility.isPlaceholder(Hid.s("FwU4DQcmeCi3KQYbL0kxJXszpGhkWg=="), Hid.s("FyUYahtsNwmIUGQ9EWIGAjcYlkcAKxJhHRFWevcpcCU=")))
        assertFalse(GuidePlausibility.isPlaceholder(Hid.s("EggNDRY5dDK2ZGRDYWY1JHspsXwsCzMNBxU=")))
        assertFalse(GuidePlausibility.isPlaceholder(Hid.s("dkBhbyE4cz+wZS0JIA15dlw1rW8hHCRDLg==")))
    }

    @Test
    fun expectedSport() {
        assertEquals(SportKinds.Kind.FOOTBALL, GuidePlausibility.expectedKind(Hid.s("FyUYahtsNwmIUGQ9EWIGAjcYlkcAKxJhHRFWevUpcCU=")))
        assertEquals(SportKinds.Kind.OTHER, GuidePlausibility.expectedKind(Hid.s("FwU4DQcmeCi3KXI=")))
        assertTrue(GuidePlausibility.isSportChannel(Hid.s("FwU4DQcmeCi3KXI=")))
        assertFalse(GuidePlausibility.isSportChannel(Hid.s("ACt7DQYCW3qLTQ==")))
    }

    @Test
    fun wrongSportOnBundesligaChannel() {
        val items = listOf(item(Hid.s("CQE1QhMGLXqEeyut3kgmdkcopmA3TjdCOnZBO69sKg0oTA=="), 0, 3), item(Hid.s("CQE1QhMGNxKqbiwCKEo8ImQ="), 3, 4), item(Hid.s("FwsvSTEmdi+wbA=="), 4, 12))
        assertEquals(GuideChoice.Content.WRONG, GuidePlausibility.content(Hid.s("FyUYDQcGWAiXKQY7D2kRBVsThEhkWGFlEA=="), items, 0, 12 * hour))
    }

    @Test
    fun onlyPauses() {
        val pause = listOf(item(Hid.s("FwsvSTEmdi+wbA=="), 0, 10))
        // Nennt der Eintrag auch nur ein Spiel, wird er gepflegt: Die übrige Sendepause ist richtig.
        val oneMatch = pause + item(Hid.s("dkBhbyE4cz+wZS0JIBd0HnIzp2wqBiREOXY6eotaEg=="), 10, 12)
        assertEquals(GuideChoice.Content.EMPTY, GuidePlausibility.content(Hid.s("FyUYDQcGWAiXKQY7D2kRBVsThEhkWmFlEA=="), pause, 0, 12 * hour))
        assertEquals(GuideChoice.Content.REAL, GuidePlausibility.content(Hid.s("FyUYDQcGWAiXKQY7D2kRBVsThEhkWmFlEA=="), oneMatch, 0, 12 * hour))
        // Ganz leer zählt genauso.
        assertEquals(GuideChoice.Content.EMPTY, GuidePlausibility.content(Hid.s("FyUYDQcGWAiXKQY7D2kRBVsThEhkWmFlEA=="), emptyList(), 0, 12 * hour))
    }

    @Test
    fun matchdayIsFine() {
        val items = listOf(
            item(Hid.s("dkBhbyE4cz+wZS0JIBd0AHEW40srDSlYOXY6eohoNgIyXyE+cijjWgc="), 0, 2), item(Hid.s("BhsvSTElezOkaGRDYWU9MX82qm4sGjI="), 2, 3),
            item(Hid.s("AhuCsjY3ezb5KQYbL0kxJXszpGhkQ2FmOzhxP7FsKhQ="), 3, 6), item(Hid.s("FwU4DQcmeCi3KQoLNl4="), 6, 12),
        )
        assertEquals(GuideChoice.Content.REAL, GuidePlausibility.content(Hid.s("FyUYDQcGWAiXKQY7D2kRBVsThEhkWmFlEA=="), items, 0, 12 * hour))
        // Ein Sport-Sender ohne festgelegte Sportart darf alles zeigen.
        val mixed = listOf(item(Hid.s("CQE1QhMG"), 0, 4), item(Hid.s("EAsvQz0lLXqCXRROB0Q6N3sp"), 4, 8), item(Hid.s("AhuCsjY3ezb5KRQcJEA9M2V6j2wlCTRI"), 8, 12))
        assertEquals(GuideChoice.Content.REAL, GuidePlausibility.content(Hid.s("FwU4DQcmeCi3KXJOCWk="), mixed, 0, 12 * hour))
    }

    @Test
    fun fillersFromRealGuides() {
        val fillers = listOf(
            "Sendepause", "No Match Today", "Signing Off", "SIGN OFF", "Next Match: Riga vs. Turku on 2026-12-26", "Es folgt", "Es folgt: Live Fußball", "-",
            "*** Keine Informationen vorhanden ***", "Liga A: Momentan kein Programm", "Kanal nicht mehr verfügbar", "Zurzeit keine Session",
        )
        for (title in fillers) assertEquals(title, true, GuidePlausibility.isPlaceholder(title))
        for (title in listOf("The Next Step", "Sign Off: Der Film", "Es folgt ein Mord", "No Man's Land", "Live: Riga - Turku", "Off the Grid")) {
            assertEquals(title, false, GuidePlausibility.isPlaceholder(title))
        }
    }
}
