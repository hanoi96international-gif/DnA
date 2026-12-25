package de.ayutv.desktop.data

import de.ayutv.data.security.Seal
import de.ayutv.data.security.SealedStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.GZIPOutputStream

class WindowsVaultTest {
    @After
    fun reset() {
        SealedStore.provider = null
    }

    /** Update von 0.74.9: Alles bleibt erhalten, und nichts davon ist danach noch lesbar. */
    @Test
    fun oldFilesAreTakenOverAndNothingStaysReadable() {
        val dir = Files.createTempDirectory("dna-alt").toFile()
        File(dir, "user.json").writeText("{\"favorites\":[\"1:c:7\"],\"deeplKey\":\"klartext-schluessel\"}")
        for (copy in listOf("sicher", "defekt", "tmp")) File(dir, "user.json.$copy").writeText("{\"deeplKey\":\"klartext-schluessel\"")
        File(dir, "playlists.json").writeText("[{\"id\":1,\"name\":\"A\",\"type\":\"XTREAM\",\"url\":\"http://a.example\",\"username\":\"klartext-name\",\"password\":\"klartext-wort\"}]")
        File(dir, "content-1.json.gz").outputStream().use { out -> GZIPOutputStream(out).use { it.write("{}".toByteArray()) } }
        File(dir, "subtitles").mkdirs()
        File(dir, "subtitles/klartext_film.de.srt").writeText("klartext-zeile")
        File(dir, "logs").mkdirs()
        File(dir, "logs/absturz-20261201.log").writeText("klartext-absturz")

        WindowsVault.install(dir)
        val store = Store(dir)
        assertEquals(listOf("1:c:7"), store.user.value.favorites)
        assertEquals("klartext-schluessel", store.user.value.deeplKey)
        assertEquals("klartext-wort", store.playlists.value.single().password)

        val files = dir.walk().filter { it.isFile }.toList()
        for (file in files) {
            assertFalse(file.path, "klartext" in file.name)
            assertFalse(file.path, "klartext" in file.readText(Charsets.ISO_8859_1))
            if (file.name != WindowsVault.KEY_FILE) assertTrue(file.path, Seal.isSealed(file.readBytes()))
        }
        // Nächster Start: derselbe Schlüssel, alles wieder da.
        WindowsVault.install(dir)
        assertEquals(listOf("1:c:7"), Store(dir).user.value.favorites)
        // Auf einem anderen PC (ohne den Schlüssel) ist der Ordner wertlos.
        File(dir, WindowsVault.KEY_FILE).delete()
        WindowsVault.install(dir)
        assertEquals(emptyList<String>(), Store(dir).user.value.favorites)
        assertTrue(Store(dir).playlists.value.isEmpty())
    }

    /** Dateien lassen sich nicht gegeneinander tauschen: Der Name gehört zum Siegel. */
    @Test
    fun swappedFileIsRefused() {
        val dir = Files.createTempDirectory("dna-tausch").toFile()
        WindowsVault.install(dir)
        val file = File(dir, "a.json").apply { writeBytes(SealedStore.files.seal.seal("a.json", "x".toByteArray())) }
        assertEquals(null, SealedStore.files.seal.open("b.json", file.readBytes()))
        assertEquals("user.json", WindowsVault.logicalName("user.json.sicher"))
    }
}
