package de.ayutv.data.security

import de.ayutv.player.dna.engine.FileByteSource
import okio.Buffer
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import okio.buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import kotlin.random.Random

/** Was die App ablegt, darf ohne ihren Schlüssel niemand lesen – und mit ihm darf nichts verloren gehen. */
class SealTest {
    @get:Rule val folder = TemporaryFolder()
    private val seal = Seal(ByteArray(32) { it.toByte() })
    private val files = SealedFiles(seal)
    private val secret = "http://anbieter.example/get.php?username=ich&password=geheim"

    private fun file(name: String) = File(folder.root, name)
    private fun hex(text: String) = text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun File.contains(text: String) = String(readBytes(), Charsets.ISO_8859_1).contains(text)

    /** RFC 5869, Anhang A.1 und A.3. */
    @Test
    fun keyDerivationFollowsTheStandard() {
        assertArrayEquals(
            hex("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865"),
            Hkdf.derive(ByteArray(22) { 0x0b }, hex("f0f1f2f3f4f5f6f7f8f9"), hex("000102030405060708090a0b0c"), 42),
        )
        assertArrayEquals(
            hex("8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8"),
            Hkdf.derive(ByteArray(22) { 0x0b }, ByteArray(0), ByteArray(0), 42),
        )
    }

    @Test
    fun nothingReadableInTheFile() {
        val f = file("notiz.txt")
        files.write(f, secret)
        assertFalse(f.contains("anbieter"))
        assertFalse(f.contains("geheim"))
        assertEquals(secret, files.readText(f))
        files.append(f, "\nmehr")
        assertEquals("$secret\nmehr", files.readText(f))
        // Zweimal dasselbe gespeichert sieht jedes Mal anders aus.
        val first = f.readBytes()
        files.write(f, "$secret\nmehr")
        assertFalse(first.contentEquals(f.readBytes()))
    }

    @Test
    fun changedSwappedOrForeignFilesAreRefused() {
        val a = file("a").also { files.write(it, "eins") }
        val b = file("b").also { files.write(it, "zwei") }
        a.copyTo(b, overwrite = true)
        assertNull("vertauscht", files.read(b))
        val raw = a.readBytes()
        for (at in listOf(4, 8, 17, raw.size - 1)) {
            val bad = raw.copyOf().also { it[at] = (it[at] + 1).toByte() }
            assertNotEquals("Stelle $at", "eins", file("a").apply { writeBytes(bad) }.let { files.readText(it) })
        }
        a.writeBytes(raw)
        assertNull("anderes Gerät", SealedFiles(Seal(ByteArray(32) { 7 })).read(a))
        assertEquals("eins", files.readText(a))
    }

    /** Neuer Schlüssel, weil der alte verloren ging: Was niemand mehr lesen kann, verschwindet; alles andere bleibt. */
    @Test
    fun whatALostKeySealedDisappears() {
        val before = SealedFiles(Seal(ByteArray(32) { 7 }))
        val old = file("alt.srt").also { before.write(it, "Untertitel") }
        val own = file("neu.srt").also { files.write(it, "Untertitel") }
        val plain = file("lesbar.txt").also { it.writeText("Text") }
        val marker = file("merker").also { it.createNewFile() }
        assertTrue(files.dropIfLost(old))
        assertFalse(old.exists())
        for (f in listOf(own, plain, marker, file("fehlt"))) assertFalse(files.dropIfLost(f))
        assertEquals("Untertitel", files.readText(own))
        assertEquals("Text", plain.readText())
        assertTrue(marker.isFile)

        try {
            SealedStore.provider = { files }
            val recording = file("rec-1.ts")
            SealedMedia.writer(recording).use { it.write(ByteArray(200_000) { i -> i.toByte() }) }
            assertFalse(SealedMedia.isLost(recording))
            assertFalse(SealedMedia.isLost(plain))
            SealedStore.provider = { before }
            assertTrue(SealedMedia.isLost(recording))
        } finally {
            SealedStore.provider = null
        }
    }

    /** Eine zerstörte Datei hält nichts auf: Sie gilt als leer und wird neu geschrieben. */
    @Test
    fun damagedListStartsAgain() {
        val f = file("liste.tsv")
        assertEquals(emptyList<String>(), f.sealedLines())
        f.writeSealed("a\nb\n")
        assertEquals(listOf("a", "b"), f.sealedLines())
        f.writeBytes(f.readBytes().also { it[it.size - 1] = (it.last() + 1).toByte() })
        assertEquals(emptyList<String>(), f.sealedLines())
        f.appendSealed("c\n")
        assertEquals(listOf("c"), f.sealedLines())
    }

    @Test
    fun filesOfOlderVersionsAreReadAndThenSealed() {
        val f = file("alt.txt").apply { writeText(secret); setLastModified(1_700_000_000_000) }
        assertEquals(secret, files.readText(f))
        assertTrue(files.protect(f))
        assertFalse(f.contains("geheim"))
        assertEquals(1_700_000_000_000, f.lastModified())
        assertEquals(secret, files.readText(f))
        assertFalse("schon erledigt", files.protect(f))
        // Leere Merker bleiben leer.
        val marker = file(".marke").apply { createNewFile() }
        assertFalse(files.protect(marker))
        assertEquals(0, marker.length())
    }

    @Test
    fun namesOfOldSubtitlesDisappear() {
        val key = "5_v_http___anbieter_example_movie_ich_geheim_77_mkv"
        file("$key.id.srt").writeText("1\n00:00:01,000 --> 00:00:02,000\nHalo\n")
        file("$key.id.src").writeText("4711")
        file("$key.ref").createNewFile()
        file(".cache_v3").createNewFile()
        files.hideNames(folder.root)
        assertTrue(folder.root.list()!!.none { "geheim" in it })
        val hidden = files.hiddenName(key)
        assertTrue(files.readText(file("$hidden.id.srt"))!!.contains("Halo"))
        assertFalse(file("$hidden.id.srt").contains("Halo"))
        assertEquals("4711", files.readText(file("$hidden.id.src")))
        assertEquals(0, file("$hidden.ref").length())
        assertTrue(file(".cache_v3").exists())
        // Noch einmal ändert nichts.
        val before = folder.root.list()!!.sorted()
        files.hideNames(folder.root)
        assertEquals(before, folder.root.list()!!.sorted())
    }

    @Test
    fun streamIsReadableFromAnyPosition() {
        val plain = Random(1).nextBytes(200_000)
        val stream = StreamSeal()
        val sealed = plain.copyOf()
        var at = 0
        for (step in listOf(1, 15, 16, 17, 4096, 65_536, plain.size)) {
            val n = minOf(step, sealed.size - at)
            stream.apply(sealed, at, n, at.toLong())
            at += n
        }
        assertFalse(sealed.contentEquals(plain))
        for (from in listOf(0, 1, 15, 16, 33, 99_999)) {
            val part = sealed.copyOfRange(from, from + 1000)
            stream.apply(part, 0, 1000, from.toLong())
            assertArrayEquals(plain.copyOfRange(from, from + 1000), part)
        }
        assertArrayEquals(plain, stream.open(sealed.inputStream()).readBytes())
    }

    /** Weiterlaufen lassen, springen und abwechselnd an zwei Stellen arbeiten: immer dasselbe Ergebnis wie einzeln eingerichtet. */
    @Test
    fun continuingGivesTheSameBytesAsStartingAnew() {
        val plain = Random(3).nextBytes(400_000)
        val stream = StreamSeal()
        fun anew(from: Int, size: Int) = plain.copyOfRange(from, from + size).also { part ->
            // Ein neuer Faden hat noch nichts, was weiterlaufen könnte.
            Thread { stream.apply(part, 0, size, from.toLong()) }.run { start(); join() }
        }
        val sizes = Random(4)
        val sealed = ByteArray(plain.size)
        var at = 0
        var back = 0
        while (at < plain.size) {
            val n = minOf(sizes.nextInt(1, 9_000), plain.size - at)
            val part = plain.copyOfRange(at, at + n)
            stream.apply(part, 0, n, at.toLong())
            assertArrayEquals("ab $at", anew(at, n), part)
            part.copyInto(sealed, at)
            at += n
            // Derselbe Faden liest zwischendurch weiter vorn.
            if (sizes.nextInt(3) == 0) {
                val m = minOf(sizes.nextInt(1, 5_000), at - back)
                val old = sealed.copyOfRange(back, back + m)
                stream.apply(old, 0, m, back.toLong())
                assertArrayEquals("zurück ab $back", plain.copyOfRange(back, back + m), old)
                back += m
            }
        }
        assertArrayEquals(plain, stream.open(sealed.inputStream()).readBytes())
    }

    @Test
    fun recordingCanBeSoughtAndContinued() {
        val plain = Random(2).nextBytes(300_000)
        val f = file("rec.ts")
        SealedMedia.writer(f).use { it.write(plain, 0, 100_001) }
        assertTrue(SealedMedia.isSealed(f))
        assertEquals(100_001, SealedMedia.length(f))
        // Wie nach einem Neustart des Dienstes: weiter an derselben Stelle.
        SealedMedia.writer(f).use {
            assertEquals(100_001, it.length)
            it.write(plain, 100_001, plain.size - 100_001)
        }
        assertEquals(plain.size.toLong(), SealedMedia.length(f))
        FileByteSource(f).use { source ->
            assertEquals(plain.size.toLong(), source.length)
            for (from in listOf(0, 65_535, 65_536, 250_000, 3)) {
                source.seek(from.toLong())
                val out = ByteArray(2_000)
                var n = 0
                while (n < out.size) n += source.read(out, n, out.size - n)
                assertArrayEquals(plain.copyOfRange(from, from + 2_000), out)
            }
            source.seek(plain.size.toLong())
            assertEquals(-1, source.read(ByteArray(10), 0, 10))
        }
        // Zurück auf einen früheren Stand (Download in Teilen).
        SealedMedia.writer(f, 70_000).use { it.write(plain, 70_000, 10) }
        assertArrayEquals(plain.copyOf(70_010), read(f))
    }

    private fun read(f: File) = SealedMedia.reader(f).use { r ->
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(10_000)
        while (true) {
            val n = r.read(out.size().toLong(), buffer, 0, buffer.size)
            if (n < 0) break
            out.write(buffer, 0, n)
        }
        out.toByteArray()
    }

    @Test
    fun recordingIsWatchableWhileItRuns() {
        val plain = Random(3).nextBytes(400_000)
        val f = file("live.ts")
        SealedMedia.writer(f).use { out ->
            out.write(plain, 0, 70_000)
            out.flush()
            SealedMedia.reader(f).use { r ->
                val buffer = ByteArray(1_000)
                assertEquals(1_000, r.read(69_000, buffer, 0, 1_000))
                assertEquals(-1, r.read(70_000, buffer, 0, 1_000))
                out.write(plain, 70_000, 200_000)
                // Dasselbe Stück ist inzwischen länger.
                assertEquals(1_000, r.read(70_000, buffer, 0, 1_000))
                assertArrayEquals(plain.copyOfRange(70_000, 71_000), buffer)
            }
        }
    }

    @Test
    fun powerCutLosesOnlyTheLastPiece() {
        val plain = Random(4).nextBytes(200_000)
        val f = file("strom.ts")
        SealedMedia.writer(f).use { it.write(plain, 0, plain.size) }
        RandomAccessFile(f, "rw").use { it.setLength(f.length() - 100) }
        // Das letzte Stück ist zerrissen: Bis dahin ist alles da, und es geht dort weiter.
        assertArrayEquals(plain.copyOf(3 * 65_536), read(f))
        SealedMedia.writer(f).use {
            assertEquals(3L * 65_536, it.length)
            it.write(plain, 3 * 65_536, 100)
        }
        assertArrayEquals(plain.copyOf(3 * 65_536 + 100), read(f))
        // Beschädigt mitten in der Datei: ein Aussetzer, kein Abbruch.
        RandomAccessFile(f, "rw").use { it.seek(80_000); it.write(1); it.write(2) }
        val now = read(f)
        assertEquals(3 * 65_536 + 100, now.size)
        assertArrayEquals(plain.copyOf(65_536), now.copyOf(65_536))
        assertArrayEquals(plain.copyOfRange(2 * 65_536, 3 * 65_536), now.copyOfRange(2 * 65_536, 3 * 65_536))
    }

    @Test
    fun oldRecordingIsSealedAndTheReadableOneIsGone() {
        val plain = secret.repeat(5_000).toByteArray()
        val f = file("alt.ts").apply { writeBytes(plain) }
        // Eine noch laufende geht lesbar zu Ende (sonst wäre die Datei halb und halb).
        SealedMedia.writer(f).use { it.write("ende".toByteArray()) }
        assertFalse(SealedMedia.isSealed(f))
        assertFalse("wird gerade geschaut", SealedMedia.protect(f) { false })
        assertFalse(file("alt.ts.neu").exists())
        assertTrue(SealedMedia.protect(f) { true })
        assertTrue(SealedMedia.isSealed(f))
        assertFalse(f.contains("geheim"))
        assertArrayEquals(plain + "ende".toByteArray(), read(f))
        assertEquals(listOf("alt.ts"), folder.root.list()!!.toList())
    }

    @Test
    fun picturesAreNotReadable() {
        val images = SealedImages({ ByteArray(32) { 9 } })
        val path = file("abc.1").toOkioPath()
        val plain = Random(5).nextBytes(100_000) + secret.toByteArray()
        images.sink(path, false).buffer().use { it.write(plain) }
        assertFalse(file("abc.1").contains("geheim"))
        assertArrayEquals(plain, images.source(path).buffer().use { it.readByteArray() })
        assertFalse(FileSystem.SYSTEM.source(path).buffer().use { it.readByteArray() }.contentEquals(plain))
        // Das Verzeichnis (nur Prüfsummen) bleibt, wie die Bibliothek es braucht: Sie hängt daran an.
        val journal = file("journal").toOkioPath()
        images.sink(journal, false).buffer().use { it.writeUtf8("a\n") }
        images.appendingSink(journal, false).buffer().use { it.writeUtf8("b\n") }
        assertEquals("a\nb\n", images.source(journal).buffer().use { it.readUtf8() })
        assertEquals(0, Buffer().size)
    }

    @Test
    fun valuesMoveOnceAndTheReadableOnesGo() {
        val f = file("werte")
        var forgotten = 0
        var old: Map<String, *>? = mapOf("pin" to "123456", "an" to true, "zahl" to 7, "lang" to 8L, "komma" to 1.5f, "liste" to setOf("a", "b"))
        fun open() = SecurePrefs(f, files, old = { old }, forget = { forgotten++; old = null })
        open().let { p ->
            assertEquals("123456", p.getString("pin", null))
            assertTrue(p.getBoolean("an", false))
            assertEquals(7, p.getInt("zahl", 0))
            assertEquals(8L, p.getLong("lang", 0))
            assertEquals(1.5f, p.getFloat("komma", 0f))
            assertEquals(setOf("a", "b"), p.getStringSet("liste", null))
            p.edit().putString("pin", "654321").remove("zahl").apply()
            p.flush()
        }
        assertEquals(1, forgotten)
        assertFalse(f.contains("654321"))
        open().let { p ->
            assertEquals("654321", p.getString("pin", null))
            assertFalse(p.contains("zahl"))
            assertTrue(p.edit().clear().putInt("neu", 1).commit())
        }
        assertEquals(mapOf("neu" to 1), open().all)
        assertEquals(1, forgotten)
    }
}
