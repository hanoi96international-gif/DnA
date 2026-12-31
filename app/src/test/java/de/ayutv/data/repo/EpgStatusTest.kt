package de.ayutv.data.repo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/** Sender ohne Programm auf der Seite „Playlists“: Beim Nutzer sind es 17.005 (Foto vom 31.12.2026). */
class EpgStatusTest {
    private val status = PlaylistRepository.EpgStatus(
        withGuide = 826, total = 17_831, sources = emptyList(),
        missingChannels = List(17_005) { PlaylistRepository.MissingChannel(it.toLong(), "Gruppe ${it % 700}", "Sender ${it % 16_000}") },
    )

    @Test fun eachNameOnceInTheOrderOfTheList() {
        assertEquals(16_000, status.missing.size)
        assertEquals(listOf("Sender 0", "Sender 1", "Sender 2"), status.missing.take(3))
    }

    /** Die Seite fragt bei jedem Neuzeichnen dreimal, auf dem Hauptfaden: Gerechnet wird nur einmal, beim Lesen. */
    @Test fun askingAgainCostsNothing() = assertSame(status.missing, status.missing)
}
