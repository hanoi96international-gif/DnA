package de.ayutv.desktop.data

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class StorageCleanerTest {
    private val dir = Files.createTempDirectory("dna-platz").toFile()
    private val now = System.currentTimeMillis()
    private val day = 24 * 3_600_000L

    @After fun close() { dir.deleteRecursively() }

    private fun file(path: String, bytes: Int, ageDays: Int): File = File(dir, path).apply {
        parentFile.mkdirs()
        writeBytes(ByteArray(bytes))
        setLastModified(now - ageDays * day)
    }

    @Test
    fun removesOnlyWhatNobodyUsed() {
        val old = file("uebersetzer/en-fr/encoder.onnx", 3_000_000, 40)
        val used = file("uebersetzer/en-de/encoder.onnx", 3_000_000, 40)
        File(dir, "uebersetzer/en-fr").setLastModified(now - 40 * day)
        StorageCleaner.touch(File(dir, "uebersetzer/en-de"))
        val oldText = file("subtitles/alt.srt", 1_000_000, 70)
        val newText = file("subtitles/neu.srt", 1_000_000, 10)
        val settings = file("user.json", 100, 400)
        assertEquals(4_000_000L, StorageCleaner.clean(dir, now))
        assertFalse(old.exists() || oldText.exists())
        assertTrue(used.exists() && newText.exists() && settings.exists())
        assertEquals(0L, StorageCleaner.clean(dir, now))
    }

    @Test
    fun namesWhatTakesSpace() {
        file("uebersetzer/en-de/encoder.onnx", 3_000_000, 0)
        file("subtitles/neu.srt", 1_000, 0)
        val recordings = File(dir, "Aufnahmen")
        file("Aufnahmen/film.ts", 2_000_000, 0)
        val lines = StorageCleaner.usage(dir, recordings).lines()
        assertTrue(lines.first(), lines.first().startsWith("Frei: "))
        assertEquals(listOf("Sprachmodelle: 3 MB", "Aufnahmen: 2 MB"), lines.drop(1))
        assertEquals("1,5 GB", StorageCleaner.format(1_500_000_000))
    }
}
