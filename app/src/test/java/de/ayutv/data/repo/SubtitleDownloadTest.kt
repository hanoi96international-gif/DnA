package de.ayutv.data.repo

import de.ayutv.data.security.readSealed
import de.ayutv.data.AppSettings
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Untertitel suchen, laden und tauschen, von Anfang bis Ende gegen ein nachgestelltes OpenSubtitles (auch mit dessen Störungen). */
class SubtitleDownloadTest {
    @get:Rule val folder = TemporaryFolder()

    private val film = "http://anbieter.example/video/1.mkv"
    private val account = AppSettings(openSubtitlesKey = "test", openSubtitlesUser = "ich", openSubtitlesPassword = "x")
    private val info = SubtitleRepository.FilmInfo(durationMs = 62 * 60_000L)

    /** Nummer der Datei → Länge in Minuten. Die Reihenfolge ist die der Beliebtheit. */
    private var files = linkedMapOf(1 to 60, 2 to 60, 3 to 60)
    private var validTokens = setOf("t1")
    private var logins = 0
    /** Antworten der ersten Anmeldungen (0 = keine Verbindung), danach klappt es. */
    private val loginAnswers = ArrayList<Int>()
    private var tooMany = false
    private val loaded = ArrayList<Pair<Int, String?>>()
    private var searches = 0

    /** Diese Dateien sind in Wirklichkeit englisch. */
    private var english = setOf<Int>()

    private fun subtitles(id: Int, minutes: Int) = (1..minutes * 6).joinToString("\n") { i ->
        val s = i * 10
        "$i\n%02d:%02d:%02d,000 --> %02d:%02d:%02d,500\nDatei $id Zeile $i${if (id in english) ", this is what you have to do and it is not that bad" else ""}\n".format(s / 3600, s / 60 % 60, s % 60, s / 3600, s / 60 % 60, s % 60)
    }

    private val server = Interceptor { chain ->
        val request = chain.request()
        val url = request.url
        fun answer(code: Int, body: String, header: Pair<String, String>? = null) = Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
            .code(code).message("x").body(body.toResponseBody("application/json".toMediaType())).apply { header?.let { header(it.first, it.second) } }.build()
        when {
            url.encodedPath.endsWith("/login") -> {
                logins++
                if (loginAnswers.isNotEmpty()) loginAnswers.removeAt(0).let { if (it == 0) throw java.io.IOException("Netz weg") else answer(it, """{"message":"nein"}""") }
                else answer(200, """{"token":"t$logins","user":{"allowed_downloads":20}}""")
            }
            url.encodedPath.endsWith("/subtitles") -> {
                searches++
                if (tooMany) answer(429, """{"message":"Too many requests"}""", "Retry-After" to "60")
                else answer(200, files.keys.withIndex().joinToString(",", """{"data":[""", "]}") { (i, id) ->
                    """{"attributes":{"language":"de","release":"Film.$id","download_count":${1000 - i},
                        "feature_details":{"title":"Film","year":2020,"feature_type":"Movie","feature_id":1},"files":[{"file_id":$id}]}}"""
                })
            }
            url.encodedPath.endsWith("/download") -> {
                val token = request.header("Authorization")?.removePrefix("Bearer ")
                val id = Regex("\\d+").find(Buffer().also { request.body!!.writeTo(it) }.readUtf8())!!.value.toInt()
                if (token != null && token !in validTokens) answer(401, """{"message":"invalid token"}""")
                else {
                    loaded += id to token
                    answer(200, """{"link":"https://dl.example/$id.srt"}""")
                }
            }
            url.host == "dl.example" -> url.pathSegments.last().removeSuffix(".srt").toInt().let { answer(200, subtitles(it, files.getValue(it))) }
            else -> answer(404, "")
        }
    }

    private fun repository() = SubtitleRepository(OkHttpClient.Builder().addInterceptor(server).build(), folder.root, loginPauseMs = 0)

    @Test
    fun takesTheNextFileWhenTheLengthDoesNotFit() = runBlocking {
        files = linkedMapOf(1 to 25, 2 to 60, 3 to 60)
        val repo = repository()
        val found = repo.find("k", film, "Film (2020)", "de", account, info)
        assertNotNull(found)
        assertTrue(found!!.file.readSealed().contains("Datei 2 Zeile 1"))
        assertEquals(listOf(1, 2), loaded.map { it.first })
        // Beim nächsten Mal aus dem Speicher, ohne Suche.
        val before = searches
        assertEquals(SubtitleRepository.Source.CACHE, repository().find("k", film, "Film (2020)", "de", account, info)!!.source)
        assertEquals(before, searches)
        // „Falsche Untertitel“: weder die falsche noch die zu kurze kommt wieder.
        repo.markWrong("k", "de")
        assertTrue(repo.find("k", film, "Film (2020)", "de", account, info)!!.file.readSealed().contains("Datei 3 Zeile 1"))
        repo.markWrong("k", "de")
        assertNull(repo.find("k", film, "Film (2020)", "de", account, info))
    }

    @Test
    fun comparesAndAdoptsAnotherFile() = runBlocking {
        files = linkedMapOf(1 to 60, 2 to 20, 3 to 60)
        val repo = repository()
        repo.find("k", film, "Film (2020)", "de", account, info)
        assertTrue(repo.hasAlternatives("k", "de"))
        // Die zu kurze wird übersprungen; jede Datei wird höchstens einmal geladen.
        val others = repo.downloadAlternatives("k", "de", account, info, 2)
        assertEquals(listOf(3L), others.map { it.fileId })
        assertEquals(listOf(1, 2, 3), loaded.map { it.first }.sorted())
        assertFalse(repo.hasAlternatives("k", "de"))
        // Solange verglichen wird, gilt nur die bisherige als geladen.
        assertEquals(setOf("de"), repo.cachedAll("k").keys)
        val adopted = repo.adoptAlternative("k", "de", others.single())
        assertTrue(adopted.readSealed().contains("Datei 3 Zeile 1"))
        assertEquals(adopted, repo.cached("k", "de"))
        assertFalse(others.single().file.exists())
        // Die ausgetauschte kommt auch bei einer neuen Suche nicht wieder.
        repo.markWrong("k", "de")
        assertNull(repo.find("k", film, "Film (2020)", "de", account, info))
    }

    @Test
    fun logsInAgainWhenTheTokenHasExpired() = runBlocking {
        validTokens = setOf("t2")
        val repo = repository()
        assertNotNull(repo.find("k", film, "Film (2020)", "de", account, info))
        assertEquals(listOf<Pair<Int, String?>>(1 to "t2"), loaded)
        // Das neue gilt weiter, ohne erneute Anmeldung.
        repo.downloadAlternatives("k", "de", account, info, 1)
        assertEquals(2, logins)
        assertEquals("t2", loaded.last().second)
    }

    @Test
    fun loadsWithoutTheAccountWhenEveryTokenIsRefused() = runBlocking {
        validTokens = emptySet()
        val repo = repository()
        assertNotNull(repo.find("k", film, "Film (2020)", "de", account, info))
        assertEquals(listOf<Pair<Int, String?>>(1 to null), loaded)
        // Nicht bei jeder Datei neu anmelden.
        repo.downloadAlternatives("k", "de", account, info, 1)
        assertEquals(2, logins)
        assertNull(loaded.last().second)
    }

    @Test
    fun aDisturbedLoginDoesNotLockTheAccount() = runBlocking {
        validTokens = setOf("t3")
        loginAnswers += listOf(0, 429)
        val repo = repository()
        assertNotNull(repo.find("k", film, "Film (2020)", "de", account, info))
        repo.downloadAlternatives("k", "de", account, info, 1)
        repo.markWrong("k", "de")
        assertNotNull(repo.find("k", film, "Film (2020)", "de", account, info))
        assertEquals("mit dem Konto, sobald es wieder geht", listOf(null, null, "t3"), loaded.map { it.second })
    }

    @Test
    fun wrongAccountDataAreNotTriedAgainWithEveryFile() = runBlocking {
        loginAnswers += listOf(401, 401, 401)
        val repo = repository()
        assertNotNull(repo.find("k", film, "Film (2020)", "de", account, info))
        repo.downloadAlternatives("k", "de", account, info, 2)
        assertEquals(1, logins)
        assertEquals(3, loaded.size)
    }

    @Test
    fun waitsWhenTheServiceSaysTooManyRequests() = runBlocking {
        tooMany = true
        val repo = repository()
        assertNull(repo.find("k", film, "Film (2020)", "de", account, info))
        assertEquals("OpenSubtitles-Suche: zu viele Anfragen, kurz warten", repo.lastProblem)
        val before = searches
        assertEquals(1, before)
        assertNull(repo.find("k", film, "Film (2020)", "de", account, info))
        assertEquals("fragt in der Sperrzeit weiter", before, searches)
    }

    @Test
    fun filesInAnotherLanguageAreNotTaken() = runBlocking {
        files = linkedMapOf(1 to 60, 2 to 60, 3 to 60)
        english = setOf(1, 2)
        val repo = repository()
        assertTrue(repo.find("k", film, "Film (2020)", "de", account, info)!!.file.readSealed().contains("Datei 3 Zeile 1"))
        assertEquals(listOf(1, 2, 3), loaded.map { it.first })
        assertNull(repo.mislabelledNote("k", "de"))
        // Auch die einzige oder letzte nicht: Lieber übersetzt die App die Spur des Films.
        english = setOf(1, 2, 3)
        assertNull(repo.find("k2", film, "Film (2020)", "de", account, info))
        assertTrue(repo.cachedAll("k2").isEmpty())
        assertEquals("OpenSubtitles: Die Dateien für Deutsch sind falsch eingetragen (in Wirklichkeit Englisch)", repo.mislabelledNote("k2", "de"))
        // Als Vorlage zum Übersetzen aus dem Englischen taugen sie: dort unter der richtigen Sprache.
        val template = repo.findSource("k3", film, "Film (2020)", "id", account, info)
        assertEquals("en", template!!.language)
    }

    @Test
    fun anotherLanguageIsNoAlternativeEither() = runBlocking {
        files = linkedMapOf(1 to 60, 2 to 60, 3 to 60)
        english = setOf(2)
        val repo = repository()
        repo.find("k", film, "Film (2020)", "de", account, info)
        assertEquals(listOf(3L), repo.downloadAlternatives("k", "de", account, info, 2).map { it.fileId })
    }

    @Test
    fun aStoredFileInAnotherLanguageIsReplaced() = runBlocking {
        files = linkedMapOf(1 to 60, 2 to 60)
        val repo = repository()
        repo.find("k", film, "Film (2020)", "de", account, info)
        repo.find("k2", film, "Film (2020)", "de", account, info)
        // So lag sie seit 0.74.8 auf dem Gerät: englischer Text unter „Deutsch“.
        english = setOf(1)
        repo.cached("k", "de")!!.writeText(subtitles(1, 60))
        assertTrue(repo.find("k", film, "Film (2020)", "de", account, info)!!.file.readSealed().contains("Datei 2 Zeile 1"))
        // Nach dem Update einmal alles durchsehen: Sonst böte das Menü sie weiter an.
        repo.cached("k", "de")!!.writeText(subtitles(1, 60))
        repo.purgeOtherLanguages()
        assertNull(repo.cached("k", "de"))
        assertNotNull("die richtige bleibt", repo.cached("k2", "de"))
    }
}
