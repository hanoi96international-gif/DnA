package de.ayutv.desktop.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

/** Rückmeldung vom 31.12.: M3U mit 17.831 Sendern, Gruppen und Länder „nicht ausführbar“, Löschen ging nicht. Hier dieselbe Größe unter Windows. */
class BigListTest {
    private val lands = listOf("DE", "AT", "CH", "UK", "US", "FR", "IT", "ES", "PL", "TR", "RU", "NL", "BE", "PT", "RO", "GR")

    private fun big(): Store {
        val s = Store(Files.createTempDirectory("dna-gross").toFile())
        s.savePlaylist(Playlist(1, "Große Liste", PlaylistType.M3U, "http://a.example/liste.m3u"))
        s.savePlaylist(Playlist(2, "Andere Liste", PlaylistType.M3U, "http://b.example/liste.m3u"))
        val channels = List(17_831) { i ->
            Channel("1:c:$i", 1, "${lands[i / 30 % lands.size]}: SENDER ${i / 3} ${listOf("HD", "FHD", "4K")[i % 3]}", "${lands[i / 30 % lands.size]}| GRUPPE ${i / 30}", url = "http://a.example/$i.ts", number = i)
        }
        val movies = List(60_000) { i -> Movie("1:m:$i", 1, "Film $i", "${lands[i / 200 % lands.size]}| FILME ${i / 200}", url = "http://a.example/$i.mkv") }
        s.setContent(1, Store.Content(channels, movies))
        return s
    }

    /**
     * Der beste von drei Versuchen: Der erste misst vor allem, wie Java warmläuft. Gemessen am 31.12.: 0 bis 40 ms. Die Grenze liegt weit
     * darüber, damit ein voller Rechner den Test nicht umwirft, und weit unter dem, was beim Klicken stört.
     */
    private fun quick(what: String, block: () -> Unit) {
        val times = List(3) { val t = System.nanoTime(); block(); (System.nanoTime() - t) / 1_000_000 }
        println("$what: $times ms")
        assertTrue("$what dauert zu lange: $times ms", times.min() < 500)
    }

    @Test
    fun groupsAndCountriesAnswerAtOnce() {
        val s = big()
        assertEquals(GroupKind.LIVE, s.firstKindOf(1))
        val group = s.groupsOf(1, GroupKind.LIVE).first().first
        quick("Gruppen der Sender") { s.groupsOf(1, GroupKind.LIVE) }
        quick("Gruppen der Filme") { s.groupsOf(1, GroupKind.MOVIES) }
        quick("Gruppe ausblenden") { s.setGroupsHidden(1, GroupKind.LIVE, listOf(group), hide = true) }
        assertTrue(s.groupsOf(1, GroupKind.LIVE).first { it.first == group }.third)
        quick("Länder zählen") { s.countries() }
        quick("Nur DE/AT/CH") { s.keepCountries(setOf("DE", "AT", "CH")) }
        assertEquals(setOf("DE", "AT", "CH"), s.countries().filter { it.visible }.map { it.code }.toSet())
        quick("Gruppe wieder zeigen") { s.setGroupsHidden(1, GroupKind.LIVE, listOf(group), hide = false) }
        s.keepCountries(lands.toSet())
        quick("Gruppen unter Live TV") { s.liveGroups() }
        quick("Alle Sender") { s.allVisible() }
        quick("Filme") { s.movies() }
    }

    @Test
    fun aPlaylistIsGoneAtOnce() {
        val s = big()
        val began = System.nanoTime()
        s.deletePlaylist(1)
        val took = (System.nanoTime() - began) / 1_000_000
        println("Löschen: $took ms")
        assertTrue("Löschen dauert zu lange: $took ms", took < 500)
        assertEquals(listOf(2L), s.playlists.value.map { it.id })
        assertTrue(s.channels().isEmpty())
        assertTrue(s.allMovies().isEmpty())
    }
}
