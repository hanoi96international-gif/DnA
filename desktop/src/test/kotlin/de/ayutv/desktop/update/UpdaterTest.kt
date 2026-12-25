package de.ayutv.desktop.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdaterTest {
    @Test
    fun findsWindowsSetupInRelease() {
        val body = """{"tag_name":"v0.42.0","body":"Neu","assets":[
            {"name":"DnA-TV.apk","browser_download_url":"https://x/DnA-TV.apk","size":1},
            {"name":"DnA-TV-Windows-Setup.exe","browser_download_url":"https://x/setup.exe","size":160000000}]}"""
        val release = Updater.parseRelease(body)!!
        assertEquals("0.42.0", release.version)
        assertEquals("https://x/setup.exe", release.url)
        assertEquals(160000000L, release.sizeBytes)
        // Release ohne Windows-Installer (noch nicht angehängt): nichts anbieten.
        assertNull(Updater.parseRelease("""{"tag_name":"v0.42.0","assets":[{"name":"DnA-TV.apk","browser_download_url":"u"}]}"""))
    }

    /** Der Installer wird nur gestartet, wenn er die von GitHub gemeldete Prüfsumme hat. */
    @Test
    fun checksTheInstaller() {
        val sha = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad" // „abc“
        val release = Updater.parseRelease("""{"tag_name":"v0.42.0","assets":[
            {"name":"DnA-TV-Windows-Setup.exe","browser_download_url":"u","digest":"sha256:${sha.uppercase()}"}]}""")!!
        assertEquals(sha, release.sha256)
        val file = java.io.File.createTempFile("setup", ".exe")
        try {
            file.writeText("abc")
            assertTrue(Updater.intact(file, release.sha256))
            assertTrue(Updater.intact(file, null))
            file.writeText("abd")
            assertFalse(Updater.intact(file, release.sha256))
        } finally {
            file.delete()
        }
        assertNull(Updater.parseRelease("""{"tag_name":"v1","assets":[{"name":"DnA-TV-Windows-Setup.exe","browser_download_url":"u","digest":"md5:1"}]}""")!!.sha256)
    }

    /** Der Installer des letzten Updates bleibt nicht im Temp-Ordner liegen. */
    @Test
    fun removesTheLastInstaller() {
        val temp = java.nio.file.Files.createTempDirectory("dna-temp").toFile()
        val before = System.getProperty("java.io.tmpdir")
        try {
            System.setProperty("java.io.tmpdir", temp.path)
            java.io.File(Updater.folder().apply { mkdirs() }, "DnA-TV-0.1.0-Setup.exe").writeText("x")
            java.io.File(temp, "fremd.txt").writeText("bleibt")
            Updater(okhttp3.OkHttpClient(), "0.2.0").tidy()
            assertEquals(listOf("fremd.txt"), temp.list().orEmpty().toList())
        } finally {
            System.setProperty("java.io.tmpdir", before)
            temp.deleteRecursively()
        }
    }

    @Test
    fun comparesVersions() {
        assertTrue(Updater.isNewer("0.41.1", "0.41.0"))
        assertTrue(Updater.isNewer("0.42.0", "0.41.9"))
        assertFalse(Updater.isNewer("0.41.0", "0.41.0"))
        assertFalse(Updater.isNewer("0.40.9", "0.41.0"))
        assertTrue(Updater.isNewer("1.0.0", "0.99.0-beta"))
    }
}
