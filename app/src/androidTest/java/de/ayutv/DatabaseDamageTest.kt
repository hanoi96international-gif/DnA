package de.ayutv

import androidx.test.platform.app.InstrumentationRegistry
import de.ayutv.data.db.AyuDatabase
import de.ayutv.data.db.ChannelEntity
import de.ayutv.data.db.CustomGroupEntity
import de.ayutv.data.db.CustomGroupItemEntity
import de.ayutv.data.db.EncryptedOpenHelperFactory
import de.ayutv.data.db.FavoriteEntity
import de.ayutv.data.db.GroupKind
import de.ayutv.data.db.HiddenGroupEntity
import de.ayutv.data.db.HistoryEntity
import de.ayutv.data.db.HistoryKind
import de.ayutv.data.db.PlaylistEntity
import de.ayutv.data.db.PlaylistType
import de.ayutv.data.db.ProgrammeEntity
import de.ayutv.data.db.SeriesEntity
import de.ayutv.data.db.VodEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile

/**
 * Beschädigte Datenbank (Stecker gezogen, Speicherfehler): Die App muss trotzdem starten, und Playlists, Favoriten, eigene Gruppen
 * und Verlauf müssen wieder da sein. Bis 0.74.6 endete jede Abfrage mit einem Fehler, bei jedem Start.
 */
class DatabaseDamageTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
    private val key = ByteArray(32) { it.toByte() }
    private fun log(text: String) = android.util.Log.i("AyuSchaden", text)

    /** Neue Datenbank mit Playlist, Favorit, Gruppe, Verlauf und vielen Sendern; geschlossen, alles in der Hauptdatei. */
    private suspend fun fill(name: String, copy: Boolean): File {
        app.deleteDatabase(name)
        val file = app.getDatabasePath(name)
        listOf(".sicher", ".unlesbar", ".beschaedigt").forEach { File(file.path + it).delete() }
        val db = AyuDatabase.build(app, key, name = name)
        db.playlists().insert(PlaylistEntity(id = 7, name = "Test", type = PlaylistType.M3U, url = "http://localhost/x", lastSync = 5, lastEpgSync = 6))
        db.favorites().add(FavoriteEntity("7:c:1", 1))
        val group = db.customGroups().insert(CustomGroupEntity(name = "Meine", position = 0))
        db.customGroups().addItem(CustomGroupItemEntity(group, "7:c:3", 0))
        db.history().upsert(HistoryEntity("7:c:2", HistoryKind.LIVE, "Sender 2", null, null, "http://localhost/2", "G", watchedAt = 9))
        db.channels().putAll(List(4_000) { ChannelEntity(key = "7:c:$it", playlistId = 7, name = "Sender $it", groupTitle = "G ${it % 40}", logo = null, url = "http://localhost/$it", epgId = null, number = it) })
        if (copy) runBlocking {
            val job = launch(Dispatchers.Default) { db.keepSafeCopy() }
            val until = System.currentTimeMillis() + 30_000
            while (!File(file.path + ".sicher").isFile && System.currentTimeMillis() < until) delay(200)
            job.cancel()
        }
        db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").use { it.moveToFirst() }
        db.close()
        return file
    }

    private fun damage(file: File, kind: String) = RandomAccessFile(file, "rw").use { f ->
        val pages = file.length() / 4096
        fun waste(from: Long, to: Long) { f.seek(from * 4096); f.write(ByteArray(((to - from) * 4096).toInt()) { 0x5A }) }
        when (kind) {
            "kopf" -> waste(0, 1)
            "mitte" -> waste(pages / 2, pages * 3 / 4)
            "abgeschnitten" -> f.setLength(file.length() / 2)
            "alles" -> waste(1, pages)
            else -> f.setLength(0)
        }
    }

    /** Wie ein Start der App: öffnen, alles lesen, schreiben. Liefert den ersten Fehler. */
    private suspend fun start(name: String): Throwable? {
        val db = AyuDatabase.build(app, key, name = name)
        return try {
            runCatching {
                db.playlists().all(); db.favorites().all(); db.customGroups().allItems()
                db.openHelper.readableDatabase.query("SELECT sum(length(name)), sum(length(url)) FROM channels").use { it.moveToFirst() }
                db.openHelper.readableDatabase.query("SELECT count(*) FROM channels WHERE groupTitle = 'G 3'").use { it.moveToFirst() }
                db.favorites().add(FavoriteEntity("7:c:9", 2))
            }.exceptionOrNull()
        } finally {
            runCatching { db.close() }
        }
    }

    private suspend fun check(kind: String, name: String) {
        val db = AyuDatabase.build(app, key, name = name)
        try {
            val playlist = db.playlists().all().single()
            assertEquals("$kind: Nummer der Playlist", 7L, playlist.id)
            assertEquals("$kind: muss neu geladen werden", 0L, playlist.lastSync)
            assertTrue("$kind: Favorit", "7:c:1" in db.favorites().all().map { it.key })
            assertEquals("$kind: eigene Gruppe", listOf("7:c:3"), db.customGroups().allItems().map { it.key })
            assertEquals("$kind: Verlauf", "Sender 2", db.history().byKey("7:c:2")?.title)
            assertEquals("$kind: Sender kommen vom Anbieter", 0, db.channels().countFor(7))
            db.channels().putAll(listOf(ChannelEntity(key = "7:c:1", playlistId = 7, name = "Neu", groupTitle = "G", logo = null, url = "http://localhost/1", epgId = null, number = 1)))
            assertEquals(1, db.channels().countFor(7))
        } finally {
            db.close()
        }
    }

    @Test
    fun damagedDatabaseComesBack() = runBlocking<Unit> {
        for (kind in listOf("kopf", "mitte", "abgeschnitten", "alles", "leer")) {
            val name = "schaden-$kind.db"
            val file = fill(name, copy = true)
            assertTrue("$kind: keine zweite Fassung", File(file.path + ".sicher").isFile)
            damage(file, kind)
            // Fällt der Schaden erst bei einer Abfrage auf, scheitert dieser eine Start; der nächste muss gehen.
            val first = start(name)
            val second = start(name)
            log("$kind: erster Start ${first ?: "ok"}, zweiter ${second ?: "ok"}; ${EncryptedOpenHelperFactory.recovered}")
            assertEquals("$kind: zweiter Start", null, second)
            check(kind, name)
            app.deleteDatabase(name)
        }
    }

    /** Erster Start nach dem Update: Noch gibt es keine zweite Fassung. Dann zählt, was sich retten lässt – und die App startet. */
    @Test
    fun withoutACopyTheAppStillStarts() = runBlocking<Unit> {
        for (kind in listOf("kopf", "mitte")) {
            val name = "schaden-ohne-$kind.db"
            val file = fill(name, copy = false)
            damage(file, kind)
            start(name)
            assertEquals("$kind: zweiter Start", null, start(name))
            val db = AyuDatabase.build(app, key, name = name)
            val left = db.playlists().all().size
            db.close()
            log("ohne zweite Fassung, $kind: Playlists $left, alte Datei aufgehoben ${File(file.path + ".unlesbar").isFile}")
            if (left == 0) assertTrue("$kind: alte Datei aufheben", File(file.path + ".unlesbar").isFile)
            app.deleteDatabase(name)
            File(file.path + ".unlesbar").delete()
        }
    }

    /** Die App endete, als die neue Datenbank gerade angelegt, aber noch nicht gefüllt war. */
    @Test
    fun interruptedRepairStartsOver() = runBlocking<Unit> {
        val name = "schaden-abbruch.db"
        val file = fill(name, copy = true)
        app.getDatabasePath(name).delete()
        val copy = File(file.path + ".sicher").readBytes()
        File(file.path + ".sicher").delete()
        AyuDatabase.build(app, key, name = name).run { playlists().all(); close() }
        File(file.path + ".sicher").writeBytes(copy)
        File(file.path + ".beschaedigt").createNewFile()
        assertEquals(null, start(name))
        check("abbruch", name)
        assertTrue("Markierung bleibt stehen", !File(file.path + ".beschaedigt").exists())
        app.deleteDatabase(name)
    }

    /**
     * Update von 0.80.5: Die Datenbank bekommt andere Indizes. Alles, was der Nutzer angelegt hat, muss danach noch da sein, und der Aufbau
     * derselbe wie bei einer neuen Installation (sonst startete die App nicht mehr). Der Rundgang prüft das Update seit der Verschlüsselung
     * nur mit leerer Datenbank: In die der Vorversion kann er von außen nichts mehr eintragen.
     */
    @Test
    fun updateFromVersion5KeepsEverything() = runBlocking<Unit> {
        val name = "umstellung.db"
        fill(name, copy = false)
        val now = System.currentTimeMillis()
        val hour = 3_600_000L
        fun layout(db: AyuDatabase) = db.openHelper.readableDatabase.query("SELECT name, sql FROM sqlite_master WHERE sql IS NOT NULL ORDER BY name").use { rows ->
            buildList { while (rows.moveToNext()) add(rows.getString(0) to rows.getString(1)) }
        }
        val fresh: List<Pair<String, String>>
        AyuDatabase.build(app, key, name = name).run {
            hiddenGroups().hide(listOf(HiddenGroupEntity(7, GroupKind.LIVE, "G 3")))
            vod().putAll(List(500) { VodEntity(key = "7:v:$it", playlistId = 7, name = "Film $it", category = "K ${it % 5}", poster = null, rating = null, url = "http://localhost/v$it", added = 1) })
            series().putAll(List(50) { SeriesEntity(key = "7:s:$it", playlistId = 7, seriesId = "$it", name = "Serie $it", category = "S", cover = null, plot = null, rating = null, added = 1) })
            // Zehn Sender mit je zehn Sendungen von je einer Stunde: fünf vorbei, fünf kommen noch.
            programmes().insertAll(List(100) { n ->
                val start = now + (n % 10 - 5) * hour
                ProgrammeEntity(playlistId = 7, channelEpgId = "kennung ${n / 10}", start = start, stop = start + hour, title = "Sendung $n", description = null, category = null)
            })
            fresh = layout(this)
            openHelper.writableDatabase.run { backToVersion5(); version = 5 }
            assertTrue("Nicht der alte Aufbau", layout(this) != fresh)
            close()
        }
        val db = AyuDatabase.build(app, key, name = name)
        try {
            assertEquals("Version", AyuDatabase.VERSION, db.openHelper.writableDatabase.version)
            assertEquals("Aufbau wie bei einer neuen Installation", fresh, layout(db))
            assertEquals(5L, db.playlists().all().single().lastSync)
            assertEquals(listOf("7:c:1"), db.favorites().all().map { it.key })
            assertEquals(listOf("7:c:3"), db.customGroups().allItems().map { it.key })
            assertEquals("Sender 2", db.history().byKey("7:c:2")?.title)
            assertEquals(listOf("G 3"), db.hiddenGroups().all().map { it.name })
            assertEquals(listOf(4_000, 500, 50, 100), listOf(db.channels().countFor(7), db.vod().countFor(7), db.series().countFor(7), db.programmes().countFor(7)))
            assertEquals("Gruppen", List(40) { 100 }, db.channels().groupSizes().map { it.count })
            // Aufräumen ohne den alten Index: genau die beendeten Sendungen, in Schritten.
            assertEquals(30, db.programmes().deleteEnded(now + hour / 2, 30))
            assertEquals(20, db.programmes().deleteEnded(now + hour / 2, 30))
            assertEquals(0, db.programmes().deleteEnded(now + hour / 2, 30))
            assertEquals(50, db.programmes().countFor(7))
            log("Umstellung von Version 5: alles da")
        } finally {
            db.close()
            app.deleteDatabase(name)
        }
    }

    /** Eine heile Datenbank bleibt, wie sie ist. */
    @Test
    fun healthyDatabaseIsLeftAlone() = runBlocking<Unit> {
        val name = "heil.db"
        fill(name, copy = true)
        assertEquals(null, start(name))
        val db = AyuDatabase.build(app, key, name = name)
        assertEquals(5L, db.playlists().all().single().lastSync)
        assertEquals(4_000, db.channels().countFor(7))
        db.close()
        app.deleteDatabase(name)
    }
}
