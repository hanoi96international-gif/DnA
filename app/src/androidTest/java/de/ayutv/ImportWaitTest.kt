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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Bedienen, während der TV-Guide eingelesen wird (3000 Sender, 36.000 Sendungen): Bis 0.74.7 lief das Einlesen am Stück in der
 * Datenbank. So lange blieb jede neu geöffnete Seite leer, ein Favorit wurde erst danach gespeichert (Protokoll 25.12.: über 200
 * Sekunden Warten auf einem langsamen Gerät).
 */
@RunWith(AndroidJUnit4::class)
class ImportWaitTest {
    private val app = ApplicationProvider.getApplicationContext<AyuApp>()
    private var playlist = 0L

    @Before
    fun setUp() = runBlocking {
        app.container.settings.update { it.copy(internetGuide = false, ownGuideOnly = false, countryChoiceDone = true) }
    }

    private suspend fun load(name: String, url: String, epgUrl: String) {
        playlist = app.container.playlists.add(PlaylistEntity(name = name, type = PlaylistType.M3U, url = url, epgUrl = epgUrl))
        app.container.playlists.sync(playlist)
    }

    @After
    fun tearDown() = runBlocking { if (playlist != 0L) app.container.playlists.delete(playlist) }

    @Test
    fun pagesAndFavoritesDoNotWaitForTheGuide() = runBlocking {
        val base = "http://10.0.2.2:8000"
        load("Groß", "$base/playlist_big.m3u", "$base/epg_big.xml.gz")
        val db = app.container.db
        val content = app.container.content
        val channels = content.zapList(null, false, merge = false)
        assertTrue("nur ${channels.size} Sender", channels.size >= 3000)
        val stored = db.programmes().countFor(playlist)
        assertTrue("nur $stored Sendungen", stored >= 30_000)
        val sample = channels.filterIndexed { i, _ -> i % 75 == 0 }
        val covered = content.nowPlaying(sample).size
        assertTrue("nur $covered von ${sample.size} Sendern mit Programm", covered >= sample.size * 9 / 10)

        suspend fun time(block: suspend () -> Unit) = SystemClock.elapsedRealtime().let { block(); SystemClock.elapsedRealtime() - it }
        var page = 0L
        var write = 0L
        var fewest = covered
        var rounds = 0
        val began = SystemClock.elapsedRealtime()
        val import = launch(Dispatchers.Default) { app.container.playlists.syncEpg(playlist) }
        delay(100)
        while (import.isActive) {
            page = maxOf(page, time { assertTrue(content.channelsIn(sample.first().groupTitle).first().isNotEmpty()) })
            page = maxOf(page, time { assertTrue(db.channels().inGroup(sample.first().groupTitle).isNotEmpty()) })
            page = maxOf(page, time { db.vod().categories() })
            write = maxOf(write, time {
                val favorite = content.toggleFavorite(sample.first().key)
                // Wer gleich danach liest, sieht die eigene Änderung – auch wenn die Datenbank sie wegen des Einlesens noch nicht gemeldet hat.
                assertEquals("Favorit gleich nach dem Umschalten", favorite, sample.first().key in content.favoriteKeys.first())
            })
            fewest = minOf(fewest, content.nowPlaying(sample).size)
            rounds++
            delay(50)
        }
        val took = SystemClock.elapsedRealtime() - began
        if (db.favorites().isFavorite(sample.first().key)) content.toggleFavorite(sample.first().key)
        val after = db.programmes().countFor(playlist)
        val left = db.programmes().observeCount().first()
        Log.i(
            "AyuWarten",
            "Einlesen $took ms, $rounds Runden: Seite höchstens $page ms, Favorit höchstens $write ms, Sender mit Programm mindestens " +
                "$fewest von $covered, Sendungen vorher $stored, danach $after, insgesamt $left",
        )
        val limit = maxOf(1_500L, took / 4)
        assertTrue("Neue Seite blieb $page ms leer (Einlesen: $took ms)", page < limit)
        assertTrue("Favorit wartete $write ms (Einlesen: $took ms)", write < limit)
        assertEquals("Sender ohne Programm, während der neue TV-Guide kam", covered, fewest)
        assertEquals("Sendungen doppelt oder verloren", stored, after)
        assertEquals("Übrig gebliebene Sendungen", after, left)
    }

    /**
     * Bedienen, während 40.000 Filme kommen: zuerst alle neu, dann nur ein paar Änderungen. Bis 0.74.8 stand die ganze Liste in einem
     * einzigen Schreibvorgang, auch wenn nur ein Film dazukam; so lange wartete jeder Favorit.
     */
    @Test
    fun favoritesDoNotWaitForTheFilms() = runBlocking {
        val db = app.container.db
        val content = app.container.content
        val list = File(app.filesDir, "filme.m3u")
        fun write(films: List<Pair<Int, String>>) = list.bufferedWriter().use { out ->
            out.write("#EXTM3U\n#EXTINF:-1 group-title=\"T\",Kanal Alpha\nhttp://localhost/1\n")
            for ((n, name) in films) out.write("#EXTINF:-1 tvg-logo=\"http://localhost/$n.jpg\" group-title=\"Filme ${n % 40}\",$name\nhttp://localhost/film/$n.mkv\n")
        }
        suspend fun stored() = db.vod().rowsAfter(playlist, Long.MIN_VALUE, 100_000).map { it.name }
        suspend fun time(block: suspend () -> Unit) = SystemClock.elapsedRealtime().let { block(); SystemClock.elapsedRealtime() - it }
        /** Playlist neu laden und dabei Favoriten setzen. Liefert die Dauer und die längste Wartezeit. */
        suspend fun sync(what: String): Pair<Long, Long> {
            var wait = 0L
            var rounds = 0
            val began = SystemClock.elapsedRealtime()
            val import = launch(Dispatchers.Default) { app.container.playlists.sync(playlist, withEpg = false) }
            while (import.isActive) {
                wait = maxOf(wait, time { content.toggleFavorite("test:favorit") })
                rounds++
                delay(20)
            }
            val took = SystemClock.elapsedRealtime() - began
            if (db.favorites().isFavorite("test:favorit")) content.toggleFavorite("test:favorit")
            Log.i("AyuWarten", "$what: $took ms, $rounds Runden, Favorit höchstens $wait ms")
            return took to wait
        }
        try {
            val films = List(40_000) { it to "Film $it" }
            write(films)
            playlist = app.container.playlists.add(PlaylistEntity(name = "Filme", type = PlaylistType.M3U, url = "file://${list.path}", epgUrl = null))
            val (allTook, allWait) = sync("40.000 Filme neu")
            assertEquals(films.map { it.second }, stored())
            assertTrue("Favorit wartete $allWait ms (Eintragen: $allTook ms)", allWait < maxOf(1_500L, allTook / 4))

            // Neues am Anfang, in der Mitte und am Ende, eines weg, eines umbenannt: nur das wird geschrieben, alles an seinem Platz.
            val before = db.vod().rowsAfter(playlist, Long.MIN_VALUE, 100_000).associate { it.key to it.id }
            val next = films.toMutableList()
            next.removeAt(30_000)
            next[20_000] = 20_000 to "umbenannt"
            next.add(40_001 to "neu am Ende")
            next.add(10_000, 40_002 to "neu in der Mitte")
            next.add(0, 40_003 to "neu am Anfang")
            write(next)
            val (fewTook, fewWait) = sync("Fünf Änderungen")
            assertEquals(next.map { it.second }, stored())
            assertTrue("Favorit wartete $fewWait ms (Eintragen: $fewTook ms)", fewWait < maxOf(1_500L, fewTook / 4))
            val after = db.vod().rowsAfter(playlist, Long.MIN_VALUE, 100_000)
            assertEquals("Zeilen neu geschrieben, die gleich blieben", 3, after.count { before[it.key] != it.id })
            assertEquals("Film 5", db.vod().inCategory("Filme 5").first().name)
            assertEquals("neu am Anfang", db.vod().inCategory("Filme 3").first().name)
        } finally {
            list.delete()
        }
    }

    /** Seite gleich nach dem Drücken verlassen, während die Datenbank beschäftigt ist: Der Favorit muss trotzdem gespeichert werden. */
    @Test
    fun aFavoriteSurvivesLeavingThePage() = runBlocking {
        val db = app.container.db
        val started = CompletableDeferred<Unit>()
        val busy = launch(Dispatchers.IO) { db.runInTransaction { started.complete(Unit); Thread.sleep(1_500) } }
        started.await()
        val page = launch(Dispatchers.Default) { app.container.content.toggleFavorite("test:verlassen") }
        delay(400)
        page.cancel()
        page.join()
        busy.join()
        assertTrue("Favorit verloren", db.favorites().isFavorite("test:verlassen"))
        db.favorites().remove("test:verlassen")
    }

    /** Der Anbieter ändert seine Senderliste: Reihenfolge, Favoriten (auch bei neuer Adresse) und bisheriger Stand bei einer leeren Liste. */
    @Test
    fun theChannelListChanges() = runBlocking {
        val db = app.container.db
        val list = File(app.filesDir, "sender.m3u")
        fun write(vararg channels: Pair<String, String>) = list.writeText(
            channels.joinToString("", "#EXTM3U\n") { (name, url) -> "#EXTINF:-1 tvg-id=\"$name\" group-title=\"T\",Kanal $name\nhttp://localhost/$url\n" }
        )
        suspend fun names() = db.channels().inGroup("T").map { it.name.removePrefix("Kanal ") }
        suspend fun reload() = app.container.playlists.sync(playlist, withEpg = false, periodic = true)
        try {
            write("A" to "a", "B" to "b", "C" to "c", "D" to "d")
            playlist = app.container.playlists.add(PlaylistEntity(name = "Sender", type = PlaylistType.M3U, url = "file://${list.path}", epgUrl = null))
            reload()
            assertEquals(listOf("A", "B", "C", "D"), names())
            val old = db.channels().visibleInPlaylist(playlist)
            old.filter { it.name == "Kanal B" || it.name == "Kanal D" }.forEach { app.container.content.toggleFavorite(it.key) }

            // A weg, X neu, D nach vorn, B mit neuer Adresse (neuer Schlüssel).
            write("X" to "x", "D" to "d", "B" to "b2", "C" to "c")
            reload()
            assertEquals(listOf("X", "D", "B", "C"), names())
            assertEquals(listOf(1, 2, 3, 4), db.channels().inGroup("T").map { it.number })
            assertEquals(setOf("http://localhost/b2", "http://localhost/d"), db.channels().favorites().map { it.url }.toSet())

            for (broken in listOf("#EXTM3U\n", "<html>503</html>", "")) {
                list.writeText(broken)
                reload()
                assertEquals("nach „$broken“", listOf("X", "D", "B", "C"), names())
            }
            write("C" to "c")
            reload()
            assertEquals(listOf("C"), names())
        } finally {
            db.favorites().clear()
            list.delete()
        }
    }

    /** Ein neuer TV-Guide ersetzt den alten vollständig; ein leerer oder unlesbarer lässt ihn, wie er ist. */
    @Test
    fun theNewGuideReplacesTheOldOne() = runBlocking {
        val db = app.container.db
        val list = File(app.filesDir, "test.m3u")
        val guide = File(app.filesDir, "test.xml")
        list.writeText(
            "#EXTM3U\n#EXTINF:-1 tvg-id=\"eins\" group-title=\"T\",Kanal Alpha\nhttp://localhost/1\n" +
                "#EXTINF:-1 tvg-id=\"zwei\" group-title=\"T\",Kanal Beta\nhttp://localhost/2\n#EXTINF:-1 group-title=\"T\",Kanal Gamma\nhttp://localhost/3\n"
        )
        val format = SimpleDateFormat("yyyyMMddHHmmss Z", Locale.ROOT)
        fun write(title: String, vararg ids: String) = guide.writeText(buildString {
            append("<?xml version=\"1.0\" encoding=\"UTF-8\"?><tv>")
            val names = mapOf("eins" to "Kanal Alpha", "zwei" to "Kanal Beta", "drei" to "Kanal Gamma")
            for (id in ids) append("<channel id=\"$id\"><display-name>${names[id]}</display-name><icon src=\"http://localhost/$id.png\"/></channel>")
            for (id in ids) repeat(5) { i ->
                val start = System.currentTimeMillis() + (i - 1) * 3_600_000L
                append("<programme start=\"${format.format(Date(start))}\" stop=\"${format.format(Date(start + 3_600_000L))}\" channel=\"$id\"><title>$title $id $i</title></programme>")
            }
            append("</tv>")
        })
        suspend fun titles() = db.programmes().inRange(listOf("eins", "zwei", "drei"), 0, Long.MAX_VALUE).map { it.title }.sorted()
        fun expected(title: String, vararg ids: String) = ids.flatMap { id -> List(5) { "$title $id $it" } }.sorted()
        try {
            write("Alt", "eins", "zwei", "drei")
            load("Klein", "file://${list.path}", "file://${guide.path}")
            assertEquals(expected("Alt", "eins", "zwei", "drei"), titles())
            // Ohne Kennung vom Anbieter: über den Namen zugeordnet, Logo aus dem TV-Guide.
            val third = db.channels().visibleInPlaylist(playlist).first { it.name == "Kanal Gamma" }
            assertEquals("drei", third.epgId)
            assertEquals("http://localhost/drei.png", third.logo)

            // Ein Sender kommt dazu: Bis 0.74.8 trug der Abgleich dann alle neu ein, und „Kanal Gamma“ stand ohne Programm da, bis
            // der TV-Guide wieder gelesen war.
            list.appendText("#EXTINF:-1 group-title=\"T\",Kanal Delta\nhttp://localhost/4\n")
            app.container.playlists.sync(playlist, withEpg = false, periodic = true)
            val reloaded = db.channels().visibleInPlaylist(playlist)
            assertEquals(4, reloaded.size)
            val again = reloaded.first { it.name == "Kanal Gamma" }
            assertEquals("ohne Not neu eingetragen", third.id, again.id)
            assertEquals("drei", again.epgId)
            assertEquals("http://localhost/drei.png", again.logo)
            assertEquals(null, reloaded.first { it.name == "Kanal Delta" }.epgId)
            // Von Hand neu geladen: ganz von vorn.
            app.container.playlists.sync(playlist, withEpg = false)
            assertEquals(null, db.channels().visibleInPlaylist(playlist).first { it.name == "Kanal Gamma" }.epgId)
            app.container.playlists.syncEpg(playlist)
            assertEquals("drei", db.channels().visibleInPlaylist(playlist).first { it.name == "Kanal Gamma" }.epgId)

            // „zwei“ fehlt im neuen TV-Guide: Sein altes Programm darf nicht stehen bleiben.
            write("Neu", "eins", "drei")
            app.container.playlists.syncEpg(playlist)
            assertEquals(expected("Neu", "eins", "drei"), titles())

            for (broken in listOf("<?xml version=\"1.0\"?><tv></tv>", "<html>503</html>", "")) {
                guide.writeText(broken)
                app.container.playlists.syncEpg(playlist)
                assertEquals("nach „$broken“", expected("Neu", "eins", "drei"), titles())
            }
            assertEquals("Übrig gebliebene Sendungen", 10, db.programmes().observeCount().first())
        } finally {
            list.delete()
            guide.delete()
        }
    }
}
