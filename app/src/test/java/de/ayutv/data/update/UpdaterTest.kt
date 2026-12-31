package de.ayutv.data.update

import kotlinx.coroutines.runBlocking
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdaterTest {
    private val requested = java.util.concurrent.CopyOnWriteArrayList<String>()
    /** Was GitHub gerade als neuestes Release meldet; null = keine Verbindung. */
    @Volatile private var newest: String? = null
    private var clock = 1_000_000_000L

    private val github = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
        val url = chain.request().url.toString()
        requested += url
        val version = newest ?: throw java.io.IOException("kein Netz")
        val api = "api.github.com" in url
        okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1).code(if (api) 200 else 404).message("")
            .body((if (api) """{"tag_name":"v$version","assets":[{"name":"DnA-TV.apk","browser_download_url":"https://x.example/$version"}]}""" else "")
                .toResponseBody()).build()
    }.build()

    private val updater = Updater(object : android.content.ContextWrapper(null) {
        override fun getCacheDir() = java.nio.file.Files.createTempDirectory("dna-update").toFile().apply { deleteOnExit() }
    }, github) { clock }

    private fun offered() = (updater.state.value as? Updater.State.Available)?.release?.version

    /** Stick 03.12.: 0.61.49 angeboten, als 0.61.51 schon zwei Stunden draußen war. */
    @Test
    fun aNewerReleaseIsOfferedSoon() = runBlocking {
        newest = "900.1"
        assertEquals("900.1", updater.check()?.version)
        newest = "900.2"
        clock += 10 * 60_000L
        updater.check()
        assertEquals("nicht dauernd fragen", 1, requested.size)
        clock += 21 * 60_000L
        assertEquals("900.2", updater.check()?.version)
        assertEquals("900.2", offered())
    }

    @Test
    fun theNewestReleaseIsInstalledNotTheOneOffered() = runBlocking {
        newest = "900.1"
        val offered = updater.check()!!
        newest = "900.2"
        clock += 5 * 60_000L
        updater.downloadAndInstall(offered) { }
        assertEquals("https://x.example/900.2", requested.last())
        assertFalse(requested.toString(), "https://x.example/900.1" in requested)
    }

    /** Ohne Antwort von GitHub bleibt der Hinweis stehen, und installiert wird die angebotene. */
    @Test
    fun withoutAnAnswerTheOfferStays() = runBlocking {
        newest = "900.1"
        val offered = updater.check()!!
        newest = null
        clock += 60 * 60_000L
        updater.check()
        assertEquals("900.1", offered())
        assertEquals("angebotene", "900.1", Updater.newest(offered, null).version)
        assertEquals("nichts Älteres", "900.1", Updater.newest(offered, offered.copy(version = "900.0")).version)
    }

    @Test
    fun versions() {
        assertTrue(Updater.isNewer("0.26.1", "0.26.0"))
        assertTrue(Updater.isNewer("0.27.0", "0.26.9"))
        assertTrue(Updater.isNewer("1.0", "0.99.9"))
        assertFalse(Updater.isNewer("0.26.0", "0.26.0"))
        assertFalse(Updater.isNewer("0.25.0", "0.26.0"))
        assertFalse(Updater.isNewer("0.26.0-beta", "0.26.0"))
    }

    /** Der frühere Schlüssel liegt offen im Quelltext: Nach dem Schlüsselwechsel zählt nur noch der neue. */
    @Test
    fun onlyTheCurrentKeyMayUpdate() {
        assertTrue(Updater.follows(theirs = listOf("alt", "neu"), ours = listOf("alt", "neu")))
        assertTrue("Schlüsselwechsel", Updater.follows(theirs = listOf("alt", "neu"), ours = listOf("alt")))
        assertFalse("mit dem alten Schlüssel gefälscht", Updater.follows(theirs = listOf("alt"), ours = listOf("alt", "neu")))
        assertFalse(Updater.follows(theirs = listOf("alt", "fremd"), ours = listOf("alt", "neu")))
        assertFalse(Updater.follows(theirs = listOf("fremd"), ours = listOf("alt")))
    }

    @Test
    fun releaseFromGitHub() {
        val body = """{"tag_name":"v0.27.0","body":"Neu: …","assets":[
            {"name":"DnA-TV-debug.apk","size":41000000,"browser_download_url":"https://x/debug.apk"},
            {"name":"DnA-TV.apk","size":25674652,"browser_download_url":"https://x/DnA-TV.apk"}]}"""
        val release = Updater.parseRelease(body)!!
        assertEquals("0.27.0", release.version)
        assertEquals("https://x/DnA-TV.apk", release.apkUrl)
        assertEquals(25674652L, release.sizeBytes)
        assertNull(Updater.parseRelease("""{"tag_name":"v1","assets":[]}"""))
    }

    @Test
    fun phoneApkIsSeparate() {
        val body = """{"tag_name":"v0.35.0","assets":[
            {"name":"DnA-TV.apk","size":1,"browser_download_url":"https://x/DnA-TV.apk"},
            {"name":"DnA-TV-Handy.apk","size":2,"browser_download_url":"https://x/DnA-TV-Handy.apk"}]}"""
        assertEquals("https://x/DnA-TV-Handy.apk", Updater.parseRelease(body, Updater.PHONE_APK)!!.apkUrl)
        assertEquals("https://x/DnA-TV.apk", Updater.parseRelease(body)!!.apkUrl)
    }

    @Test
    fun checksumFromGitHub() {
        val hex = "773bb13f5c4d69e1d27a5a3e8e7f47089d1b8932c43a235a7588629a15616770"
        val body = """{"tag_name":"v0.61.16","assets":[
            {"name":"DnA-TV.apk","size":1,"browser_download_url":"https://x/DnA-TV.apk","digest":"sha256:$hex"}]}"""
        assertEquals(hex, Updater.parseRelease(body)!!.sha256)
        // Ohne oder mit unbekannter Prüfsumme: keine (Android prüft die Signatur beim Installieren trotzdem).
        assertNull(Updater.parseRelease(body.replace("sha256:$hex", "md5:abc"))!!.sha256)
        assertNull(Updater.parseRelease(body.replace(",\"digest\":\"sha256:$hex\"", ""))!!.sha256)
    }
}
