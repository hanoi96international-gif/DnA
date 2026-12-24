package de.ayutv.data.db

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SafeCopyTest {
    @get:Rule val folder = TemporaryFolder()
    private val key = ByteArray(32) { (it * 7).toByte() }

    private fun table(vararg columns: String, rows: List<List<Any?>>) = SafeCopy.Table(columns.toList(), rows)
    private fun playlists(vararg names: String) = table("id", "name", "password", "lastSync", "lastEpgSync", rows = names.mapIndexed { i, n -> listOf(i + 1L, n, null, 99L, 88L) })
    private fun favorites(vararg keys: String) = table("key", "addedAt", rows = keys.map { listOf(it, 5L) })
    private fun rows(tables: Map<String, SafeCopy.Table>?, name: String) = tables!!.getValue(name).rows

    @Test
    fun everythingComesBackAndNothingIsReadable() {
        val file = File(folder.root, "ayu.db.sicher")
        val tables = mapOf(
            "playlists" to playlists("Grüße 📺", ""),
            "history" to table("key", "ratio", "url", rows = listOf(listOf("1:c:1", 0.25, "http://localhost/geheim/" + "x".repeat(70_000)), listOf("1:c:2", null, null))),
            "favorites" to favorites(),
        )
        assertTrue(SafeCopy(file, key).save(tables))
        val back = SafeCopy(file, key).read()!!
        assertEquals(tables.mapValues { it.value.columns to it.value.rows }, back.mapValues { it.value.columns to it.value.rows })
        assertFalse(String(file.readBytes(), Charsets.ISO_8859_1).contains("geheim"))
        // Falscher Schlüssel, beschädigt, abgeschnitten, leer: nichts statt Unsinn.
        assertNull(SafeCopy(file, ByteArray(32)).read())
        val good = file.readBytes()
        for (bad in listOf(good.copyOf().also { it[good.size / 2] = (it[good.size / 2] + 1).toByte() }, good.copyOf(good.size / 2), ByteArray(0))) {
            file.writeBytes(bad)
            assertNull(SafeCopy(file, key).read())
        }
    }

    @Test
    fun writesOnlyChangesAndNeverAnEmptyDatabase() {
        val file = File(folder.root, "ayu.db.sicher")
        val copy = SafeCopy(file, key)
        assertTrue(copy.save(mapOf("playlists" to playlists("A"), "favorites" to favorites("1:c:1"))))
        assertFalse(copy.save(mapOf("playlists" to playlists("A"), "favorites" to favorites("1:c:1"))))
        assertFalse(copy.save(mapOf("playlists" to playlists(), "favorites" to favorites())))
        assertFalse(copy.save(emptyMap()))
        assertEquals(1, rows(copy.read(), "favorites").size)
        // Alle Favoriten entfernt ist Absicht.
        assertTrue(copy.save(mapOf("playlists" to playlists("A"), "favorites" to favorites())))
        assertEquals(0, rows(copy.read(), "favorites").size)
        assertEquals(listOf("ayu.db.sicher"), folder.root.list()!!.toList())
    }

    @Test
    fun readableTablesOfTheDamagedDatabaseWin() {
        val copy = mapOf("playlists" to playlists("A"), "favorites" to favorites("alt"), "history" to favorites("h"))
        val merged = SafeCopy.merge(mapOf("playlists" to playlists("A", "B"), "favorites" to favorites("neu", "neuer")), copy)
        assertEquals(listOf("neu", "neuer"), rows(merged, "favorites").map { it[0] })
        assertEquals(listOf("h"), rows(merged, "history").map { it[0] })
        // Nummern bleiben (Favoriten und Verlauf hängen daran), aber geladen ist nichts mehr.
        assertEquals(listOf(listOf(1L, "A", null, 0L, 0L), listOf(2L, "B", null, 0L, 0L)), rows(merged, "playlists"))
        assertEquals(listOf("A"), rows(SafeCopy.merge(mapOf("playlists" to playlists()), copy), "playlists").map { it[1] })
        // Neu angelegt, aber vor dem Füllen abgebrochen: alles aus der zweiten Fassung. Sonst zählt auch „leer“.
        val fresh = SafeCopy.merge(mapOf("playlists" to playlists(), "favorites" to favorites()), copy)
        assertEquals(listOf("alt"), rows(fresh, "favorites").map { it[0] })
        assertEquals(0, rows(SafeCopy.merge(mapOf("playlists" to playlists("A"), "favorites" to favorites()), copy), "favorites").size)
        assertEquals(emptyMap<String, SafeCopy.Table>(), SafeCopy.merge(emptyMap(), null))
    }
}
