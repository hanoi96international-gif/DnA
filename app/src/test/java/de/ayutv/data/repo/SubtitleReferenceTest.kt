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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Zeitvorlage per Datei-Hash und gespeicherte Ausrichtung, gegen ein nachgestelltes OpenSubtitles. */
class SubtitleReferenceTest {
    @get:Rule val folder = TemporaryFolder()

    private val film = "http://anbieter.example/movie/u/p/1.mkv"
    private val settings = AppSettings(openSubtitlesKey = "test", openSubtitlesUser = "ich", openSubtitlesPassword = "x")
    /** Treffer je Sprache per Datei-Hash; „*“ = Suche ohne Sprache. */
    private var hashHits = emptyList<String>()
    private var srt = subtitles(60)
    private val searches = ArrayList<String>()
    private var downloads = 0

    private fun subtitles(minutes: Int) = (1..minutes * 6).joinToString("\n") { i ->
        val s = i * 10
        "$i\n%02d:%02d:%02d,000 --> %02d:%02d:%02d,500\nZeile $i\n".format(s / 3600, s / 60 % 60, s % 60, s / 3600, s / 60 % 60, s % 60)
    }

    private fun item(id: Int, language: String, hash: Boolean) =
        """{"attributes":{"language":"$language","release":"Film.$language","moviehash_match":$hash,"download_count":10,
            "feature_details":{"title":"Film","year":2020,"feature_type":"Movie","feature_id":1},"files":[{"file_id":$id}]}}"""

    private val server = Interceptor { chain ->
        val request = chain.request()
        val url = request.url
        fun answer(code: Int, body: ByteArray, header: Pair<String, String>? = null) = Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
            .code(code).message("x").body(body.toResponseBody("application/json".toMediaType())).apply { header?.let { header(it.first, it.second) } }.build()
        when {
            url.toString() == film -> {
                val (from, to) = request.header("Range")!!.removePrefix("bytes=").split('-').map { it.toLong() }
                answer(206, ByteArray((to - from + 1).toInt()) { (it % 251).toByte() }, "Content-Range" to "bytes $from-$to/1000000")
            }
            url.encodedPath.endsWith("/subtitles") -> {
                searches += url.query.orEmpty()
                val language = url.queryParameter("languages")
                val hits = if (url.queryParameter("moviehash") != null) hashHits.filter { language == null || it == language }.mapIndexed { i, l -> item(100 + i, l, true) }
                    else if (language == "id") listOf(item(7, "id", false)) else emptyList()
                answer(200, """{"data":[${hits.joinToString(",")}]}""".toByteArray())
            }
            url.encodedPath.endsWith("/download") -> { downloads++; answer(200, """{"link":"https://dl.example/file.srt"}""".toByteArray()) }
            url.host == "dl.example" -> answer(200, srt.toByteArray())
            else -> answer(404, ByteArray(0))
        }
    }

    private fun repository() = SubtitleRepository(OkHttpClient.Builder().addInterceptor(server).build(), folder.root)
    private val info = SubtitleRepository.FilmInfo(durationMs = 62 * 60_000L)

    @Test
    fun usesExactFileOfAnotherLanguageAsTimingReference() = runBlocking {
        hashHits = listOf("en", "es")
        val repo = repository()
        repo.prepareHash(film, "test")
        val found = repo.find("k", film, "Film (2020)", "id", settings, info)
        assertEquals(SubtitleRepository.Source.TITLE, found!!.source)
        assertEquals(false, repo.timing("k", "id")!!.exact)
        val reference = repo.timingReference("k", film, "id", settings, info)
        assertNotNull(reference)
        assertEquals(srt, reference!!.readSealed())
        // Nur Taktgeber: taucht nicht als geladene Sprache auf und wird nicht zweimal geladen.
        assertEquals(setOf("id"), repo.cachedAll("k").keys)
        val before = downloads
        assertEquals(reference, repository().timingReference("k", film, "id", settings, info))
        assertEquals(before, downloads)
        // Der Ton widerspricht dem Hash: Sie kommt nicht wieder, auch nicht beim nächsten Ansehen.
        repo.rejectTimingReference("k")
        assertNull(repository().timingReference("k", film, "id", settings, info))
        assertEquals(before, downloads)
    }

    @Test
    fun spendsNoDownloadOnAReferenceWithoutAnAccount() = runBlocking {
        // Ohne Konto gibt es 5 Dateien am Tag: Die sind für die Untertitel selbst da.
        hashHits = listOf("en", "es")
        val repo = repository()
        repo.prepareHash(film, "test")
        assertNull(repo.timingReference("k", film, "id", AppSettings(openSubtitlesKey = "test"), info))
        assertEquals(0, downloads)
        assertTrue(searches.isEmpty())
    }

    @Test
    fun ignoresReferenceThatDoesNotFitTheFilm() = runBlocking {
        hashHits = listOf("en")
        srt = subtitles(20)
        val repo = repository()
        repo.prepareHash(film, "test")
        assertNull(repo.timingReference("k", film, "id", settings, info))
        // In dieser Sitzung nicht noch einmal suchen.
        val before = searches.size
        assertNull(repo.timingReference("k", film, "id", settings, info))
        assertEquals(before, searches.size)
    }

    @Test
    fun withoutHashOrHitsThereIsNoReference() = runBlocking {
        val repo = repository()
        assertNull(repo.timingReference("k", film, "id", settings, info))
        assertTrue(searches.isEmpty())
        repo.prepareHash(film, "test")
        assertNull(repo.timingReference("k", film, "id", settings, info))
        assertEquals(1, searches.size)
        assertEquals(0, downloads)
    }

    @Test
    fun remembersThatAFileFitsExactly() = runBlocking {
        hashHits = listOf("id", "en")
        val repo = repository()
        repo.prepareHash(film, "test")
        assertEquals(SubtitleRepository.Source.HASH, repo.find("k", film, "Film (2020)", "id", settings, info)!!.source)
        // Beim nächsten Ansehen kommt sie aus dem Speicher – und gilt weiter als genau passend.
        val again = repository()
        assertEquals(SubtitleRepository.Source.CACHE, again.find("k", film, "Film (2020)", "id", settings, info)!!.source)
        assertEquals(true, again.timing("k", "id")!!.exact)
        // Für eine zweite Sprache ist sie gleich die Zeitvorlage.
        val before = downloads
        assertEquals(again.cached("k", "id"), again.timingReference("k", film, "de", settings, info))
        assertEquals(before, downloads)
    }

    @Test
    fun savesLineByLineTiming() {
        val repo = repository()
        val timing = SubtitleRepository.SavedTiming(0.95904, -1_200, 250, exact = false, anchors = listOf(1_000L to 2_000L, 90_000L to 131_000L), lines = 812)
        java.io.File(folder.root, "subtitles").mkdirs()
        repo.saveTiming("k", "id", timing)
        assertEquals(timing, repo.timing("k", "id"))
        // Gespeichertes aus älteren Fassungen.
        assertEquals(SubtitleRepository.SavedTiming(1.0, 20_900, -500), SubtitleRepository.SavedTiming.decode("1.000000 20900 -500\n"))
        assertNull(SubtitleRepository.SavedTiming.decode("kaputt"))
    }
}
