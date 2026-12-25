package de.ayutv.desktop.data

import de.ayutv.data.security.Seal
import de.ayutv.data.security.SealedStore
import de.ayutv.data.security.writeSealed
import de.ayutv.desktop.Log
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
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
            if (!file.name.startsWith(WindowsVault.KEY_FILE)) assertTrue(file.path, Seal.isSealed(file.readBytes()))
        }
        // Nächster Start: derselbe Schlüssel, alles wieder da.
        WindowsVault.install(dir)
        assertEquals(listOf("1:c:7"), Store(dir).user.value.favorites)
        // Auf einem anderen PC (ohne den Schlüssel) ist der Ordner wertlos.
        File(dir, WindowsVault.KEY_FILE).delete()
        File(dir, WindowsVault.KEY_COPY).delete()
        WindowsVault.install(dir)
        assertEquals(emptyList<String>(), Store(dir).user.value.favorites)
        assertTrue(Store(dir).playlists.value.isEmpty())
    }

    /** Ein Windows-Konto, das nur seine eigenen Schlüssel öffnet; [failures]-mal antwortet es erst einmal gar nicht. */
    private class Account(val name: String, var failures: Int = 0) : WindowsVault.Protection {
        override fun protect(key: ByteArray): ByteArray { answer(); return name.toByteArray() + key }

        override fun unprotect(data: ByteArray): ByteArray {
            answer()
            check(String(data.copyOf(name.length)) == name) { "anderes Konto" }
            return data.copyOfRange(name.length, data.size)
        }

        private fun answer() { if (failures-- > 0) throw UnsatisfiedLinkError("Windows antwortet nicht") }
    }

    private fun content(dir: File) = dir.walk().filter { it.isFile }.associate { it.path to it.readBytes().toList() }

    /** Antwortet Windows beim Start kurz nicht, bleiben Playlists und Einstellungen da; antwortet es gar nicht, wird nichts angefasst. */
    @Test
    fun outageOfWindowsLosesNothing() {
        val dir = Files.createTempDirectory("dna-aussetzer").toFile()
        val anna = Account("anna")
        WindowsVault.install(dir, anna, 0)
        Store(dir).updateUser { it.copy(deeplKey = "k1") }
        val before = content(dir)

        anna.failures = 3
        WindowsVault.install(dir, anna, 0)
        assertEquals("k1", Store(dir).user.value.deeplKey)

        val atRest = content(dir)
        anna.failures = Int.MAX_VALUE
        assertThrows(WindowsVault.Unavailable::class.java) { WindowsVault.install(dir, anna, 0) }
        assertEquals(atRest, content(dir))
        anna.failures = 0
        WindowsVault.install(dir, anna, 0)
        assertEquals("k1", Store(dir).user.value.deeplKey)
        assertEquals(before[File(dir, WindowsVault.KEY_FILE).path], content(dir)[File(dir, WindowsVault.KEY_FILE).path])
    }

    /** Eine beschädigte Schlüsseldatei: Es gilt die zweite Fassung, und die erste wird daraus wiederhergestellt (und umgekehrt). */
    @Test
    fun damagedKeyFileIsRestoredFromTheCopy() {
        val dir = Files.createTempDirectory("dna-kopie").toFile()
        val anna = Account("anna")
        WindowsVault.install(dir, anna, 0)
        Store(dir).updateUser { it.copy(deeplKey = "k1") }
        val key = File(dir, WindowsVault.KEY_FILE).readBytes()
        for (name in listOf(WindowsVault.KEY_FILE, WindowsVault.KEY_COPY)) {
            File(dir, name).writeBytes(ByteArray(0))
            WindowsVault.install(dir, anna, 0)
            assertEquals("k1", Store(dir).user.value.deeplKey)
            assertTrue(File(dir, name).readBytes().contentEquals(key))
        }
    }

    /** Der Ordner eines anderen Kontos: Es geht leer los, und unlesbare Untertitel und Protokolle bleiben nicht liegen. */
    @Test
    fun foreignKeyStartsEmptyWithoutLeftovers() {
        val dir = Files.createTempDirectory("dna-fremd").toFile()
        WindowsVault.install(dir, Account("anna"), 0)
        Store(dir).updateUser { it.copy(deeplKey = "k1") }
        File(dir, "subtitles").mkdirs()
        File(dir, "subtitles/x_1.de.srt").writeSealed("alt")
        Log.init(dir)
        Log.warn("alte Zeile")

        val bert = Account("bert")
        WindowsVault.install(dir, bert, 0)
        assertEquals("", Store(dir).user.value.deeplKey)
        assertEquals(emptyList<String>(), File(dir, "subtitles").list().orEmpty().toList())
        File(dir, "logs/dna-tv.log").appendText("noch lesbar aus einer früheren Version\n")
        Log.init(dir)
        Log.warn("neue Zeile")
        val log = Log.text()
        assertFalse(log, "alte Zeile" in log)
        assertTrue(log, "neue Zeile" in log && "noch lesbar" in log)
        assertEquals("Reste des verlorenen Schlüssels", emptyList<String>(), log.lines().filter { it.length > 40 && ' ' !in it })
        // Beim nächsten Start gilt der neue.
        Store(dir).updateUser { it.copy(deeplKey = "k2") }
        WindowsVault.install(dir, bert, 0)
        assertEquals("k2", Store(dir).user.value.deeplKey)
        Log.wipe()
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
