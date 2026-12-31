package de.ayutv

import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.ayutv.data.db.PlaylistEntity
import de.ayutv.data.db.PlaylistType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/**
 * Rückmeldung vom 31.12.: „Ich kann gerade nicht mal mehr eine Playlist löschen“. Bis 0.80.5 verschwand sie erst, wenn ein laufendes Laden
 * zu Ende und jeder ihrer Einträge gelöscht war. Jetzt ist sie sofort weg, und aufgeräumt wird danach.
 */
@RunWith(AndroidJUnit4::class)
class PlaylistDeleteTest {
    private val app = ApplicationProvider.getApplicationContext<AyuApp>()
    private val playlists get() = app.container.playlists
    private val db get() = app.container.db
    private val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
    private val base = "http://127.0.0.1:${server.localPort}"

    /** „/haengt“ schickt nur den Anfang der Liste und hält die Verbindung offen, wie ein überlasteter Anbieter. */
    private fun serve() = thread(isDaemon = true) {
        while (!server.isClosed) runCatching {
            val socket = server.accept()
            thread(isDaemon = true) {
                runCatching {
                    socket.use {
                        val request = it.getInputStream().bufferedReader()
                        val asked = request.readLine().orEmpty()
                        while (!request.readLine().isNullOrEmpty()) Unit
                        val hangs = "haengt" in asked
                        val body = (1..CHANNELS).joinToString("", "#EXTM3U\n") { n -> "#EXTINF:-1 group-title=\"G ${n % 9}\",Kanal $n\n$base/$n.ts\n" }.toByteArray()
                        it.getOutputStream().run {
                            write("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            write(body, 0, if (hangs) body.size / 2 else body.size)
                            flush()
                        }
                        if (hangs) Thread.sleep(60_000)
                    }
                }
            }
        }
    }

    @Before
    fun setUp() = runBlocking {
        serve()
        app.container.settings.update { it.copy(internetGuide = false, ownGuideOnly = false, countryChoiceDone = true) }
        db.playlists().all().forEach { playlists.delete(it.id) }
    }

    @After
    fun tearDown() = runBlocking {
        db.playlists().all().forEach { playlists.delete(it.id) }
        server.close()
    }

    private suspend fun add(name: String) = playlists.add(PlaylistEntity(name = name, type = PlaylistType.M3U, url = "$base/$name.m3u", epgUrl = null))

    private suspend fun shown() = playlists.playlists.first().map { it.name }

    private suspend fun until(what: String, ms: Long, check: suspend () -> Boolean): Long {
        val began = SystemClock.elapsedRealtime()
        while (!check()) {
            assertTrue("$what nach $ms ms noch nicht", SystemClock.elapsedRealtime() - began < ms)
            delay(20)
        }
        return (SystemClock.elapsedRealtime() - began).also { Log.i("AyuLoeschen", "$what nach $it ms") }
    }

    /** Während anderes in die Datenbank schreibt, verschwindet sie trotzdem gleich – und derselbe Zugang lässt sich sofort neu eintragen. */
    @Test
    fun itIsGoneAtOnceEvenWhileTheDatabaseIsBusy() = runBlocking {
        val old = add("liste")
        playlists.sync(old)
        assertEquals(CHANNELS, db.channels().countFor(old))
        val started = CompletableDeferred<Unit>()
        val busy = launch(Dispatchers.IO) { db.runInTransaction { started.complete(Unit); Thread.sleep(BUSY) } }
        started.await()
        val deleting = launch(Dispatchers.Default) { playlists.delete(old) }
        until("Playlist weg", BUSY / 2) { shown().isEmpty() }
        assertTrue("Die Datenbank war schon wieder frei", busy.isActive)
        val again = add("liste")
        assertNotEquals("Die neue Playlist hängt an der gelöschten", old, again)
        deleting.join()
        busy.join()
        assertEquals("Reste der gelöschten Playlist", 0, db.channels().countFor(old))
        playlists.sync(again)
        assertEquals(listOf("liste"), shown())
        assertEquals(CHANNELS, db.channels().countFor(again))
    }

    /** Sie lädt gerade, der Anbieter antwortet nicht mehr: Löschen bricht das ab, und die nächste Playlist lädt trotzdem. */
    @Test
    fun deletingTheLoadingOneLetsTheOthersLoad() = runBlocking {
        val stuck = add("haengt")
        val next = add("naechste")
        val all = launch(Dispatchers.Default) { playlists.syncAll(force = true) }
        until("Laden hat begonnen", 20_000) { playlists.state.value is de.ayutv.data.repo.SyncState.Running }
        delay(1_000)
        val deleting = launch(Dispatchers.Default) { playlists.delete(stuck) }
        until("Playlist weg", 1_500) { shown() == listOf("naechste") }
        deleting.join()
        all.join()
        assertEquals("Die nächste Playlist wurde nicht geladen", CHANNELS, db.channels().countFor(next))
        assertEquals("Reste der gelöschten Playlist", 0, db.channels().countFor(stuck))
        assertFalse("Fehler gemeldet: ${playlists.state.value}", playlists.state.value is de.ayutv.data.repo.SyncState.Failed)
    }

    /** Ausschalten bricht das Laden ebenso ab. */
    @Test
    fun switchingOffStopsLoading() = runBlocking {
        val stuck = add("haengt")
        val loading = launch(Dispatchers.Default) { playlists.sync(stuck) }
        until("Laden hat begonnen", 20_000) { playlists.state.value is de.ayutv.data.repo.SyncState.Running }
        delay(1_000)
        playlists.setEnabled(stuck, false)
        until("Laden beendet", 5_000) { !loading.isActive }
        assertEquals(listOf(false), playlists.playlists.first().map { it.enabled })
    }

    /** Die App wurde beendet, bevor alles aufgeräumt war: Der nächste Abgleich holt es nach, Einträge anderer Playlists bleiben. */
    @Test
    fun leftoversOfADeletedPlaylistGoWithTheNextSync() = runBlocking {
        val kept = add("bleibt")
        val lost = add("weg")
        playlists.sync(kept)
        playlists.sync(lost)
        // So steht es in der Datenbank, wenn die App gleich nach dem ersten Schritt endet.
        db.playlists().delete(lost)
        assertEquals(CHANNELS, db.channels().countFor(lost))
        playlists.syncAll()
        assertEquals("Reste der gelöschten Playlist", 0, db.channels().countFor(lost))
        assertEquals(CHANNELS, db.channels().countFor(kept))
        assertEquals(listOf(kept), db.channels().playlistIds())
    }

    private companion object {
        const val CHANNELS = 5_000
        const val BUSY = 4_000L
    }
}
