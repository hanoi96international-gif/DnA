package de.ayutv.desktop.update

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
            .body((if (api) """{"tag_name":"v$version","assets":[{"name":"DnA-TV-Windows-Setup.exe","browser_download_url":"https://x.example/$version"}]}""" else "")
                .toResponseBody()).build()
    }.build()

    /** Wie auf dem Fire TV: Eine neuere Version wird bald angeboten, und installiert wird immer die neueste. */
    @Test
    fun theNewestReleaseIsOfferedAndInstalled() = runBlocking {
        val updater = Updater(github, "0.1.0") { clock }
        newest = "900.1"
        assertEquals("900.1", updater.check()?.version)
        newest = "900.2"
        clock += 10 * 60_000L
        updater.check()
        assertEquals("nicht dauernd fragen", 1, requested.size)
        clock += 21 * 60_000L
        val offered = updater.check()!!
        assertEquals("900.2", offered.version)
        newest = null
        clock += 60 * 60_000L
        assertEquals("ohne Antwort bleibt der Hinweis", "900.2", updater.check()?.version)
        newest = "900.3"
        clock += 5 * 60_000L
        updater.install(offered) { }
        assertEquals("https://x.example/900.3", requested.last())
        assertFalse(requested.toString(), "https://x.example/900.2" in requested)
    }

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

    /**
     * Unterschrift eines Updates, mit openssl erzeugt wie in ci/sign-update.sh (Probeschlüssel): Gültig ist sie nur für genau diese Datei, diesen Namen
     * und diese Version. Eine alte Fassung lässt sich damit auch nicht als neue ausgeben.
     */
    @Test
    fun onlyTheSignedInstallerIsAccepted() {
        val key = java.security.KeyFactory.getInstance("RSA").generatePublic(java.security.spec.X509EncodedKeySpec(java.util.Base64.getDecoder().decode(
            "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAnWB1Lmk13qW8VjvZkqCkEB6BEhdEqMOonULn9lnlsM4bteV6cBL0V8WRUw2ck6qo6F+SHgIOyosn" +
            "L9VJ3cYuEgWlCfqNXaIO3f82+xWZI02ySyv6FjG6WHCKsQvMYziFRRweA0MJKmvInrzbGzRYCUw2JaBZTF032Sv6nzOERmmUXOnt7MRRWTCHLKUBtdxY9Z54" +
            "y2ZdptmMaqaLVaVFjECx95wTCahRVdWEkm2qzaok1d5yVhgi166FhgPbIADhbP6ZfZYRty3EPJdY3fmWFuVnWr9YlV0wHBl8HJH2h2nqAhmobbD+kdDbs/Vr" +
            "daYRI7YcaT3OB1TwhdUCyunSDQIDAQAB",
        )))
        val signature =
            "igc5agFLM0bQ5SWMmyXeXp/HvbioZObx1EdSMY3F00M58eGjf9xScbzEXXaIoKL6pG+KZIWQJ3eCtDqmmzwi/pS1DyAPs2p1jjlvq2QrWeHIbo6TOQCUP/Or" +
            "WHp7/dps6EtOzq1Nb8x2yV9Wi7GWagpOouElwwEvLv/pqoVPj/+lHbgLL3rW6wcc3GED77AK3HIhly5qMcO5p9ZkqNtZ+pjlScOiCPPSStyz4HgLqRMt5HCM" +
            "3FJJQyXcFU6LriTe79Un5hIj/8tEaZrtYwpZQfCG5KnRLi+iRS3SNNVCQkbdPi7ZHkvkGFyrrXzWA3OOl4oZEq2WkfI6g2IQPfrCWA=="
        val file = java.io.File.createTempFile("setup", ".exe")
        try {
            file.writeText("Installer")
            val sha = UpdateSignature.sha256(file)
            assertTrue(UpdateSignature.valid("0.81.0", Updater.SETUP, sha, signature, key))
            assertTrue(UpdateSignature.valid("0.81.0", Updater.SETUP, sha, "$signature\n", key))
            assertFalse(UpdateSignature.valid("0.82.0", Updater.SETUP, sha, signature, key))
            assertFalse(UpdateSignature.valid("0.81.0", "anders.exe", sha, signature, key))
            file.writeText("Installer!")
            assertFalse(UpdateSignature.valid("0.81.0", Updater.SETUP, UpdateSignature.sha256(file), signature, key))
            assertFalse(UpdateSignature.valid("0.81.0", Updater.SETUP, sha, "", key))
            assertFalse(UpdateSignature.valid("0.81.0", Updater.SETUP, sha, "<html>404</html>", key))
            // Ein fremder Schlüssel zählt nicht: Die App hat ihren eigenen dabei.
            assertFalse(UpdateSignature.valid("0.81.0", Updater.SETUP, sha, signature))
        } finally {
            file.delete()
        }
    }

    /** Ohne oder mit falscher Unterschrift startet kein Installer, auch wenn die Prüfsumme von GitHub stimmt. */
    @Test
    fun anUnsignedInstallerIsNeverStarted() {
        val temp = java.nio.file.Files.createTempDirectory("dna-temp").toFile()
        val before = System.getProperty("java.io.tmpdir")
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/") { ex ->
            val body = (if (ex.requestURI.path.endsWith(".sig")) "AAAA" else "Installer").toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            System.setProperty("java.io.tmpdir", temp.path)
            val url = "http://127.0.0.1:${server.address.port}/setup.exe"
            val sha = java.security.MessageDigest.getInstance("SHA-256").digest("Installer".toByteArray()).joinToString("") { "%02x".format(it) }
            for (signature in listOf(null, "$url.sig")) {
                val updater = Updater(okhttp3.OkHttpClient(), "0.1.0")
                var started = false
                kotlinx.coroutines.runBlocking { updater.install(Updater.Release("0.2.0", url, 9, "", sha, signature)) { started = true } }
                assertFalse(started)
                val state = updater.state
                assertTrue("$state", state is Updater.State.Failed && "Unterschrift" in state.message)
                assertEquals("bleibt nicht liegen", emptyList<String>(), Updater.folder().list().orEmpty().filter { it.endsWith(".exe") })
            }
        } finally {
            System.setProperty("java.io.tmpdir", before)
            server.stop(0)
            temp.deleteRecursively()
        }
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
