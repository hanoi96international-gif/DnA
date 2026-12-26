package de.ayutv

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.ayutv.data.db.ChannelEntity
import de.ayutv.data.db.GroupKind
import de.ayutv.data.db.PlaylistEntity
import de.ayutv.data.db.PlaylistType
import de.ayutv.data.parental.ParentalControl.LockedGroup
import de.ayutv.data.remote.DeviceSync
import de.ayutv.data.repo.SyncState
import de.ayutv.data.setup.Backup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/**
 * Die Listen der Seiten bleiben im Speicher, bis sich etwas ändert (Kept): So stehen Live TV, Filme und Startseite sofort da. Hier der
 * Beleg, dass dabei nie etwas Altes zu sehen ist: Nach jeder Änderung, die man in der App machen kann, stimmt schon die erste Abfrage, und
 * eine offene Liste bekommt den neuen Stand von selbst.
 */
@RunWith(AndroidJUnit4::class)
class FreshListsTest {
    private val container get() = ApplicationProvider.getApplicationContext<AyuApp>().container
    private val content get() = container.content
    private var playlist = 0L

    /** Was der „Anbieter“ gerade liefert: Gruppe → Einträge. */
    @Volatile private var offered = mapOf(A to listOf("Eins", "Zwei", "Drei"), B to listOf("Vier", "Fünf"), FILMS to listOf("Film"))
    private val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))

    private fun serve() = thread(isDaemon = true) {
        while (!server.isClosed) runCatching {
            server.accept().use { socket ->
                socket.soTimeout = 2_000
                val request = socket.getInputStream().bufferedReader()
                while (!request.readLine().isNullOrEmpty()) Unit
                val body = offered.entries.joinToString("\n", "#EXTM3U\n") { (group, names) ->
                    names.joinToString("\n") {
                        "#EXTINF:-1 group-title=\"$group\",$it\nhttp://127.0.0.1:${server.localPort}/$it" + if (group == FILMS) ".mkv" else ".ts"
                    }
                }.toByteArray()
                socket.getOutputStream().run {
                    write("HTTP/1.1 200 OK\r\nContent-Type: audio/x-mpegurl\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                    write(body)
                    flush()
                }
            }
        }
    }

    @Before
    fun setUp() = runBlocking {
        serve()
        container.settings.update { it.copy(internetGuide = false, countryChoiceDone = true) }
        playlist = container.playlists.add(PlaylistEntity(name = "Listentest", type = PlaylistType.M3U, url = "http://127.0.0.1:${server.localPort}/liste.m3u", epgUrl = null))
        load()
    }

    private suspend fun load() {
        container.playlists.sync(playlist, withEpg = false)
        val state = container.playlists.state.value
        assertTrue("Playlist ließ sich nicht laden: $state", state !is SyncState.Failed)
    }

    @After
    fun tearDown() = runBlocking {
        container.playlists.delete(playlist)
        content.clearHistory()
        server.close()
    }

    private suspend fun channels(group: String) = content.channelsIn(group).first()
    private suspend fun names(group: String) = channels(group).map { it.name }
    /** Andere Playlists des Geräts zählen nicht mit. */
    private suspend fun groups() = content.groups.first().filter { it.name == A || it.name == B }.associate { it.name to it.count }
    private suspend fun favorites() = content.favoriteChannels.first().filter { it.playlistId == playlist }.map { it.name }
    private suspend fun watchlist() = content.watchlistMovies.first().filter { it.playlistId == playlist }.map { it.name }

    @Test
    fun everyChangeShowsAtOnce() = runBlocking {
        assertEquals(mapOf(A to 3, B to 2), groups())
        assertEquals(listOf("Eins", "Zwei", "Drei"), names(A))
        assertEquals(listOf("Vier", "Fünf"), names(B))
        assertEquals(emptyList<String>(), favorites())
        assertEquals(emptyList<String>(), watchlist())
        val (one, two, three) = channels(A)

        content.toggleFavorite(one.key)
        assertEquals("Favorit", listOf("Eins"), favorites())
        assertTrue(one.key in content.favoriteKeys.first())
        content.toggleFavorite(one.key)
        assertEquals("kein Favorit mehr", emptyList<String>(), favorites())

        val film = content.moviesIn(FILMS).first().single()
        content.toggleFavorite(film.key)
        assertEquals("Film auf der Merkliste", listOf("Film"), watchlist())
        content.toggleFavorite(film.key)
        assertEquals("Film nicht mehr auf der Merkliste", emptyList<String>(), watchlist())

        content.saveOrder(A, favorites = false, keys = listOf(three.key, one.key, two.key))
        assertEquals("eigene Reihenfolge", listOf("Drei", "Eins", "Zwei"), names(A))
        content.saveOrder(A, favorites = false, keys = emptyList())
        assertEquals("Reihenfolge des Anbieters", listOf("Eins", "Zwei", "Drei"), names(A))

        content.setGroupsHidden(playlist, GroupKind.LIVE, listOf(B), hidden = true)
        assertEquals("Gruppe ausgeblendet", mapOf(A to 3), groups())
        assertEquals(emptyList<String>(), names(B))
        content.setGroupsHidden(playlist, GroupKind.LIVE, listOf(B), hidden = false)
        assertEquals("Gruppe wieder da", mapOf(A to 3, B to 2), groups())
        assertEquals(listOf("Vier", "Fünf"), names(B))

        val locked = LockedGroup(playlist, GroupKind.LIVE, B)
        container.parental.setPin(PIN)
        container.parental.setLocked(locked, true)
        container.parental.lock()
        assertEquals("Gruppe gesperrt", mapOf(A to 3), groups())
        assertEquals(emptyList<String>(), names(B))
        assertTrue(container.parental.unlock(PIN))
        assertEquals("entsperrt", mapOf(A to 3, B to 2), groups())
        container.parental.setLocked(locked, false)
        assertTrue(container.parental.removePin(PIN))

        container.channelNumbers.set(container.db, one.key, one.name, one.number, 777)
        assertEquals("eigene Nummer", 777, channels(A).first { it.key == one.key }.number)
        container.channelNumbers.set(container.db, one.key, one.name, one.number, null)
        assertEquals("Nummer des Anbieters", one.number, channels(A).first { it.key == one.key }.number)

        val own = content.createGroup(OWN, listOf(one.key))
        assertEquals("eigene Gruppe", listOf("Eins"), names(own))
        content.addToGroup(own, listOf(three.key))
        assertEquals("Sender dazu", listOf("Eins", "Drei"), names(own))
        assertEquals(2, content.customGroups.first().first { it.name == OWN }.count)
        content.removeFromGroup(own, listOf(one.key))
        assertEquals("Sender entfernt", listOf("Drei"), names(own))
        content.deleteGroup(own)
        assertTrue("eigene Gruppe gelöscht", content.customGroups.first().none { it.name == OWN })

        content.recordLive(two)
        assertEquals("zuletzt gesehen", two.key, content.recentLive.first().first().key)
        assertEquals("Startseite", "Zwei", container.startRows.recentChannels.first().first().name)
        content.clearHistory()
        assertEquals("Verlauf gelöscht", 0, content.recentLive.first().size)

        container.playlists.setEnabled(playlist, false)
        assertEquals("Playlist aus", emptyMap<String, Int>(), groups())
        assertEquals(emptyList<String>(), names(A))
        container.playlists.setEnabled(playlist, true)
        assertEquals("Playlist an", mapOf(A to 3, B to 2), groups())

        // Der Anbieter ändert seine Liste: gilt mit dem nächsten Abgleich.
        offered = mapOf(A to listOf("Eins", "Zwei", "Drei", "Sechs"), B to listOf("Vier"), FILMS to listOf("Film", "Film Zwei"))
        load()
        assertEquals("neue Liste", mapOf(A to 4, B to 1), groups())
        assertEquals(listOf("Eins", "Zwei", "Drei", "Sechs"), names(A))
        assertEquals(setOf("Film", "Film Zwei"), content.moviesIn(FILMS).first().mapTo(HashSet()) { it.name })
    }

    /** Profil wechseln, mit einem anderen Gerät abgleichen, eine Sicherung einspielen: Auch das gilt sofort. */
    @Test
    fun aProfileACopyAndABackupShowAtOnce() = runBlocking {
        val (one, two) = channels(A)
        val sync = DeviceSync(container)
        val backup = Backup(container)
        content.toggleFavorite(one.key)
        content.recordLive(two)
        val copy = sync.export()
        val saved = backup.create(PASSWORD)
        assertEquals(listOf("Eins"), favorites())

        val me = container.profiles.active.value
        val other = container.profiles.add("Listentest", "🐱", kids = false)
        assertTrue(container.profiles.switchTo(other))
        assertEquals("anderes Profil: Favoriten", emptyList<String>(), favorites())
        assertEquals("anderes Profil: Verlauf", emptyList<String>(), content.recentLive.first().map { it.key })
        assertTrue(container.profiles.switchTo(me))
        assertEquals("eigenes Profil: Favoriten", listOf("Eins"), favorites())
        assertEquals("eigenes Profil: Verlauf", listOf(two.key), content.recentLive.first().map { it.key })
        assertTrue(container.profiles.remove(other))

        content.toggleFavorite(one.key)
        content.clearHistory()
        assertEquals(emptyList<String>(), favorites())
        sync.import(copy)
        assertEquals("Abgleich: Favoriten", listOf("Eins"), favorites())
        assertEquals("Abgleich: Verlauf", listOf(two.key), content.recentLive.first().map { it.key })

        content.toggleFavorite(one.key)
        assertEquals(emptyList<String>(), favorites())
        backup.restore(saved, PASSWORD)
        assertEquals("Sicherung: Favoriten", listOf("Eins"), favorites())
        content.toggleFavorite(one.key)
        assertEquals(emptyList<String>(), favorites())
    }

    @Test
    fun anOpenListFollows() = runBlocking {
        val seen = Channel<List<ChannelEntity>>(Channel.CONFLATED)
        val open = launch(Dispatchers.Default) { content.channelsIn(A).collect { seen.send(it) } }
        val one = withTimeout(30_000) { seen.receive() }.first { it.name == "Eins" }
        // An der App vorbei geschrieben: Die Änderung meldet hier allein die Datenbank.
        container.db.channels().setNumber(one.key, 900)
        withTimeout(30_000) { while (seen.receive().first { it.key == one.key }.number != 900) Unit }
        open.cancel()
    }

    private companion object {
        const val A = "Listentest A"
        const val B = "Listentest B"
        const val FILMS = "Listentest Filme"
        const val OWN = "Listentest eigene"
        const val PIN = "4711"
        const val PASSWORD = "Listentest"
    }
}
