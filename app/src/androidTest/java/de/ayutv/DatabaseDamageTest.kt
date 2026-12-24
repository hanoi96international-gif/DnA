package de.ayutv

import androidx.test.platform.app.InstrumentationRegistry
import de.ayutv.data.db.AyuDatabase
import de.ayutv.data.db.ChannelEntity
import de.ayutv.data.db.FavoriteEntity
import de.ayutv.data.db.PlaylistEntity
import de.ayutv.data.db.PlaylistType
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile

class DatabaseDamageTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
    private val key = ByteArray(32) { it.toByte() }

    @Test
    fun erkunden() = runBlocking {
        for (kind in listOf("kopf", "mitte", "halb", "leer", "alles")) {
            val name = "schaden-$kind.db"
            app.deleteDatabase(name)
            val file = app.getDatabasePath(name)
            AyuDatabase.build(app, key, name = name).run {
                playlists().insert(PlaylistEntity(name = "Test", type = PlaylistType.M3U, url = "http://localhost/x"))
                favorites().add(FavoriteEntity("1:c:1", 1))
                channels().insertAll(List(6_000) { ChannelEntity(key = "1:c:$it", playlistId = 1, name = "Sender $it", groupTitle = "G ${it % 40}", logo = null, url = "http://localhost/$it", epgId = null, number = it) })
                openHelper.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").use { it.moveToFirst() }
                close()
            }
            val size = file.length()
            RandomAccessFile(file, "rw").use { f ->
                fun waste(from: Long, to: Long) { f.seek(from); f.write(ByteArray((to - from).toInt()) { 0x5A }) }
                when (kind) {
                    "kopf" -> waste(0, 4096)
                    "mitte" -> waste(4096 * (size / 4096 / 3), 4096 * (size / 4096 * 2 / 3))
                    "halb" -> f.setLength(size / 2)
                    "leer" -> f.setLength(0)
                    "alles" -> waste(4096, size)
                }
            }
            val db = AyuDatabase.build(app, key, name = name)
            suspend fun attempt(what: String, block: suspend () -> Any?) {
                val r = runCatching { block() }
                android.util.Log.i("AyuSchaden", "$kind (${size / 1024} KB) $what: " + r.fold({ "ok $it" }, { e -> generateSequence(e) { it.cause }.joinToString(" <- ") { it.javaClass.name + ": " + it.message } }))
            }
            attempt("Playlists") { db.playlists().all().size }
            attempt("Favoriten") { db.favorites().all().size }
            attempt("Sender") { db.openHelper.readableDatabase.query("SELECT sum(length(name)), count(*) FROM channels").use { it.moveToFirst(); it.getInt(1) } }
            attempt("Schreiben") { db.favorites().add(FavoriteEntity("1:c:2", 2)) }
            runCatching { db.close() }
        }
    }
}
