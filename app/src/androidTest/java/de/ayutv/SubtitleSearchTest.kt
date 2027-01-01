package de.ayutv

import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.ayutv.data.AppSettings
import de.ayutv.data.TranslationProvider
import de.ayutv.data.db.HistoryKind
import de.ayutv.data.repo.SubtitleRepository
import de.ayutv.player.PlayerActivity
import de.ayutv.player.VodRequest
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.net.URL
import kotlin.math.abs

/**
 * Untertitel aus dem Internet, die ganze Kette mit einem nachgestellten OpenSubtitles: suchen, laden, ausrichten, falsche Dateien
 * austauschen. Einmal an den hinterlegten Untertiteln des Films (sofort), einmal nur am gesprochenen Ton. Die Filme und Dateien
 * legt ci/make-spoken.py an.
 */
@RunWith(AndroidJUnit4::class)
class SubtitleSearchTest {
    private class Line(val start: Long, val end: Long, val text: String)

    private val app = ApplicationProvider.getApplicationContext<AyuApp>()
    private val base = "http://10.0.2.2:8000"
    private val httpField = SubtitleRepository::class.java.getDeclaredField("http").apply { isAccessible = true }
    private lateinit var before: AppSettings
    private lateinit var http: OkHttpClient
    private lateinit var truth: List<Line>

    /** Diese Dateien findet die Suche, die beliebteste zuerst. */
    @Volatile private var offered = listOf<String>()
    @Volatile private var offeredLanguage = "de"
    @Volatile private var downloads = 0

    private val shop = Interceptor { chain ->
        val request = chain.request()
        val url = request.url
        fun answer(code: Int, body: String) = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("Test")
            .body(body.toResponseBody("application/json".toMediaType())).build()
        when {
            !url.host.endsWith("opensubtitles.com") -> chain.proceed(request)
            url.encodedPath.endsWith("/login") -> answer(200, """{"token":"test","user":{"allowed_downloads":1000}}""")
            url.encodedPath.endsWith("/subtitles") -> {
                val byHash = url.queryParameter("moviehash") != null && url.queryParameter("query") == null
                val wanted = url.queryParameter("languages")?.split(',')?.contains(offeredLanguage) ?: true
                val hits = if (byHash || !wanted) emptyList() else offered.mapIndexed { i, name ->
                    """{"attributes":{"language":"$offeredLanguage","release":"$name","download_count":${1000 - i},"feature_details":{"title":"Testfilm","year":2020,""" +
                        """"feature_type":"Movie","feature_id":1},"files":[{"file_id":${i + 1}}]}}"""
                }
                answer(200, hits.joinToString(",", """{"data":[""", "]}"))
            }
            url.encodedPath.endsWith("/download") -> {
                val id = Regex("\\d+").find(okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8())!!.value.toInt()
                downloads++
                answer(200, """{"link":"$base/untertitel/${offered[id - 1]}.srt"}""")
            }
            else -> answer(404, "{}")
        }
    }

    @Before
    fun setUp() {
        before = runBlocking { app.container.settings.current() }
        http = httpField.get(app.container.subtitles) as OkHttpClient
        httpField.set(app.container.subtitles, app.container.http.newBuilder().addInterceptor(shop).build())
        translate(TranslationProvider.NONE)
        fun ms(t: String) = t.trim().split(':', ',').let { it[0].toLong() * 3_600_000 + it[1].toLong() * 60_000 + it[2].toLong() * 1_000 + it[3].toLong() }
        truth = URL("$base/untertitel/genau.srt").readText().trim().split("\n\n").map { block ->
            val (_, time, text) = block.trim().split("\n", limit = 3)
            Line(ms(time.substringBefore("-->")), ms(time.substringAfter("-->")), text.trim())
        }
    }

    @After
    fun tearDown() {
        httpField.set(app.container.subtitles, http)
        runBlocking { app.container.settings.update { before } }
    }

    private fun translate(provider: TranslationProvider) = runBlocking {
        app.container.settings.update {
            it.copy(
                internetGuide = false, ownGuideOnly = false, countryChoiceDone = true, onlineSubtitles = true, openSubtitlesKey = "test",
                openSubtitlesUser = "test", openSubtitlesPassword = "test", translationProvider = provider, subtitleLanguage = "de",
            )
        }
        Unit
    }

    /** Mit DeepL (nachgestellt) als Übersetzer. */
    private fun withDeepL(block: (FakeDeepL) -> Unit) {
        val server = FakeDeepL()
        de.ayutv.data.repo.Translators.deeplBase = server.url
        translate(TranslationProvider.DEEPL)
        runBlocking { app.container.settings.update { it.copy(deeplKey = "test:fx") } }
        try {
            block(server)
        } finally {
            de.ayutv.data.repo.Translators.deeplBase = null
            server.close()
        }
    }

    private fun <T> ActivityScenario<PlayerActivity>.read(block: (PlayerActivity) -> T): T {
        var value: Result<T>? = null
        onActivity { value = Result.success(block(it)) }
        return value!!.getOrThrow()
    }

    private fun waitFor(ms: Long, check: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            if (check()) return true
            Thread.sleep(100)
        }
        return check()
    }

    /**
     * Film [video] starten, deutsche Untertitel holen ([files] stehen zur Wahl) und warten, bis sie ausgerichtet sind (höchstens
     * [limitMs]). Danach muss im Bild stehen, was gerade gesprochen wird. Rückgabe: Dauer ab dem Drücken bis zum Ausrichten.
     */
    private fun play(name: String, video: String, files: List<String>, limitMs: Long, check: (ActivityScenario<PlayerActivity>) -> Unit = {}): Long {
        offered = files
        downloads = 0
        val request = VodRequest("test:vod:$name", HistoryKind.VOD, "Testfilm (2020)", null, null, "$base/$video")
        ActivityScenario.launch<PlayerActivity>(PlayerActivity.vodIntent(app, request)).use { scenario ->
            assertTrue("$name: Film startet nicht", waitFor(40_000) { scenario.read { it.player?.playbackState } == Player.STATE_READY })
            val started = System.currentTimeMillis()
            scenario.onActivity { it.loadSubtitles("de") }
            // Richtig heißt: Die Zeile, die jetzt gesprochen wird, stünde auch da.
            fun wrongBy(): Long? = scenario.read { player ->
                val at = player.player?.currentPosition ?: 0L
                val line = truth.minBy { abs(it.start - at) }
                player.shownAt(line.text)?.let { abs(it - line.start) }
            }
            val aligned = waitFor(limitMs) { scenario.read { it.subtitleAutoSynced && it.externalLanguage == "de" } && (wrongBy() ?: Long.MAX_VALUE) < 600 }
            val ms = System.currentTimeMillis() - started
            Log.i(
                TAG,
                "$name: ausgerichtet=$aligned nach $ms ms, Film bei ${scenario.read { it.player?.currentPosition }} ms, daneben ${wrongBy()} ms, " +
                    "${scenario.read { it.alignedLines }} Zeilen zugeordnet, passt ${scenario.read { it.matchPercent }} %, geladen $downloads, " +
                    "Verlauf ${scenario.read { it.statusHistory.toList() }.takeLast(6)}",
            )
            if (!aligned) de.ayutv.data.repo.SubtitleJournal.excerpt(60, 20).forEach { Log.i(TAG, "$name Protokoll: $it") }
            assertTrue("$name: Untertitel nach ${ms / 1000} s nicht richtig ausgerichtet", aligned)
            check(scenario)
            // Und wirklich zu sehen: mitten in gesprochenen Zeilen nachsehen.
            var right = 0
            var seen = 0
            val end = System.currentTimeMillis() + 25_000
            while (System.currentTimeMillis() < end) {
                val (at, cue) = scenario.read { (it.player?.currentPosition ?: 0L) to it.translatedCue }
                truth.firstOrNull { at in it.start + 700..it.end - 500 }?.let {
                    seen++
                    if (cue?.replace('\n', ' ') == it.text) right++
                }
                Thread.sleep(200)
            }
            Log.i(TAG, "$name: im Bild richtig $right von $seen")
            assertTrue("$name: falsche Zeilen im Bild ($right von $seen richtig)", seen >= 5 && right * 10 >= seen * 9)
            return ms
        }
    }

    @Test
    fun ownSubtitlesOfTheFilmAlignAtOnce() {
        // Der Film hat eine eigene englische Spur. Schon vor der ersten gesprochenen Zeile (20 s) muss die Lage für den ganzen Film stehen.
        for (file in listOf("versatz", "schnitt")) {
            val ms = play("spur-$file", "gesprochen_spur.mkv", listOf(file), 60_000) { scenario ->
                // Der Gesamtversatz steht zuerst, der Abgleich Zeile für Zeile einen Augenblick später (zusammen vor der ersten Zeile).
                assertTrue("Nicht der ganze Film ausgerichtet", waitFor(5_000) { scenario.read { it.alignedLines } >= truth.size * 8 / 10 })
                Log.i(TAG, "spur-$file: ${scenario.read { it.alignedLines }} Zeilen zugeordnet, Film bei ${scenario.read { it.player?.currentPosition }} ms")
                assertTrue("Ausgerichtet erst nach der ersten Zeile", scenario.read { it.player?.currentPosition ?: 0L } < 20_000)
            }
            assertTrue("$file: erst nach $ms ms", ms < 15_000)
        }
    }

    @Test
    fun ownTrackWithoutALanguageIsRecognised() {
        // Der Film bringt deutsche Untertitel mit, nennt aber keine Sprache: diese zeigen, sobald die ersten Zeilen gelesen sind (die erste
        // steht erst bei 20 s). Bis dahin darf eine Datei aus dem Internet einspringen.
        offered = listOf("versatz")
        downloads = 0
        val request = VodRequest("test:vod:ohne-angabe", HistoryKind.VOD, "Testfilm (2020)", null, null, "$base/gesprochen_ohne_angabe.mkv")
        ActivityScenario.launch<PlayerActivity>(PlayerActivity.vodIntent(app, request)).use { scenario ->
            assertTrue("Film startet nicht", waitFor(40_000) { scenario.read { it.player?.playbackState } == Player.STATE_READY })
            val started = System.currentTimeMillis()
            scenario.onActivity { it.loadSubtitles("de") }
            fun shown() = scenario.read { player -> player.player?.currentTracks?.groups.orEmpty().any { it.type == C.TRACK_TYPE_TEXT && it.isSelected } }
            val found = waitFor(30_000) { shown() && scenario.read { it.subtitleStatus } == "Untertitel: Deutsch" }
            Log.i(TAG, "ohne-angabe: erkannt=$found nach ${System.currentTimeMillis() - started} ms, geladen $downloads, Verlauf ${scenario.read { it.statusHistory.toList() }.takeLast(6)}")
            assertTrue("Spur nicht erkannt", found)
            var right = 0
            var seen = 0
            val end = System.currentTimeMillis() + 40_000
            while (System.currentTimeMillis() < end) {
                val (at, cue) = scenario.read { player -> player.player.let { (it?.currentPosition ?: 0L) to it?.currentCues?.cues?.joinToString(" ") { cue -> cue.text ?: "" } } }
                truth.firstOrNull { at in it.start + 700..it.end - 500 }?.let {
                    seen++
                    if (cue?.replace('\n', ' ') == it.text) right++
                }
                Thread.sleep(200)
            }
            Log.i(TAG, "ohne-angabe: im Bild richtig $right von $seen")
            assertTrue("Falsche Zeilen im Bild ($right von $seen richtig)", seen >= 5 && right * 10 >= seen * 9)
            assertTrue("$downloads Dateien geladen", downloads <= 1)
        }
    }

    @Test
    fun fittingFileIsUsedInsteadOfATranslation() {
        // Mit Übersetzer: OpenSubtitles kommt zuerst. Die gefundene Datei passt nachweislich, also gleich sie zeigen.
        translate(TranslationProvider.ON_DEVICE)
        val ms = play("spur-statt-uebersetzung", "gesprochen_spur.mkv", listOf("versatz"), 60_000) { scenario ->
            assertEquals(null, scenario.read { it.liveTranslateTarget })
            assertTrue("Erst übersetzt", scenario.read { it.statusHistory.toList() }.none { "bersetze" in it && "übersetzte" !in it })
        }
        assertTrue("Erst nach $ms ms", ms < 15_000)
    }

    @Test
    fun wrongFileIsReplacedAtOnce() {
        val ms = play("spur-falsche-datei", "gesprochen_spur.mkv", listOf("falsch", "versatz"), 90_000)
        assertTrue("Erst nach $ms ms", ms < 30_000)
        assertTrue("$downloads Dateien geladen", downloads in 2..3)
    }

    @Test
    fun anotherHitComesBeforeATranslation() {
        // Mit DeepL, und der beliebteste Treffer gehört zu einem anderen Film: Die anderen Treffer werden an der Spur gemessen, und der
        // passende wird gezeigt. DeepL wird dafür nicht gebraucht (OpenSubtitles immer zuerst).
        withDeepL { server ->
            val ms = play("spur-zweiter-treffer", "gesprochen_spur.mkv", listOf("falsch", "versatz"), 60_000) { scenario ->
                assertEquals(null, scenario.read { it.liveTranslateTarget })
                assertTrue("Erst übersetzt", scenario.read { it.statusHistory.toList() }.none { it.startsWith("Übersetze") })
            }
            assertTrue("Erst nach $ms ms", ms < 20_000)
            assertEquals("Dateien geladen", 2, downloads)
            assertEquals("Anfragen an DeepL", 0, server.requests)
        }
    }

    @Test
    fun translationOnlyWhenNoFileFits() {
        // Mit DeepL, und kein Treffer gehört zu diesem Film: Dann übersetzt DeepL die Spur, statt falsche Zeilen stehen zu lassen.
        withDeepL { server ->
            offered = listOf("falsch")
            downloads = 0
            val request = VodRequest("test:vod:spur-kein-treffer", HistoryKind.VOD, "Testfilm (2020)", null, null, "$base/gesprochen_spur.mkv")
            ActivityScenario.launch<PlayerActivity>(PlayerActivity.vodIntent(app, request)).use { scenario ->
                assertTrue("Film startet nicht", waitFor(40_000) { scenario.read { it.player?.playbackState } == Player.STATE_READY })
                val started = System.currentTimeMillis()
                scenario.onActivity { it.loadSubtitles("de") }
                val switched = waitFor(40_000) { scenario.read { it.liveTranslateTarget == "de" && it.externalLanguage == null } }
                Log.i(TAG, "spur-kein-treffer: Übersetzung=$switched nach ${System.currentTimeMillis() - started} ms, geladen $downloads, Verlauf ${scenario.read { it.statusHistory.toList() }.takeLast(6)}")
                if (!switched) de.ayutv.data.repo.SubtitleJournal.excerpt(60, 20).forEach { Log.i(TAG, "spur-kein-treffer Protokoll: $it") }
                assertTrue("Falsche Datei bleibt stehen", switched)
                assertTrue("OpenSubtitles nicht gefragt", downloads >= 1)
                assertTrue("DeepL nicht gefragt", waitFor(20_000) { server.requests > 0 })
            }
        }
    }

    @Test
    fun fileInAnotherLanguageIsTranslated() {
        // Der Film hat keine eigene Spur, und auf Deutsch gibt es nichts: Die englische Datei wird geholt und mit DeepL (nachgestellt) übersetzt.
        withDeepL { server ->
            offered = listOf("spur")
            offeredLanguage = "en"
            val request = VodRequest("test:vod:nur-englisch", HistoryKind.VOD, "Testfilm (2020)", null, null, "$base/gesprochen.mkv")
            ActivityScenario.launch<PlayerActivity>(PlayerActivity.vodIntent(app, request)).use { scenario ->
                assertTrue("Film startet nicht", waitFor(40_000) { scenario.read { it.player?.playbackState } == Player.STATE_READY })
                scenario.onActivity { it.loadSubtitles("de") }
                var right = 0
                var seen = 0
                val end = System.currentTimeMillis() + 60_000
                while (System.currentTimeMillis() < end) {
                    val (at, cue) = scenario.read { (it.player?.currentPosition ?: 0L) to it.translatedCue }
                    val now = truth.indexOfFirst { at in it.start + 700..it.end - 500 }
                    if (now >= 0) {
                        seen++
                        if (cue?.replace('\n', ' ') == "TR:Line ${now + 1}: where is my brother?") right++
                        else Log.i(TAG, "nur-englisch: bei $at ms „$cue“ statt Zeile ${now + 1}")
                    }
                    Thread.sleep(200)
                }
                Log.i(TAG, "nur-englisch: im Bild richtig $right von $seen, ${server.requests} Anfragen, Verlauf ${scenario.read { it.statusHistory.toList() }.takeLast(6)}")
                assertTrue("Falsche Zeilen im Bild ($right von $seen richtig)", seen >= 5 && right * 10 >= seen * 9)
            }
        }
    }

    @Test
    fun mislabelledFileIsNotShown() {
        // Meldung vom 25.12.: Indonesisch gewählt, zu sehen war Englisch – die Dateien waren bei OpenSubtitles falsch eingetragen. Der Film
        // hat eine englische Spur: Die wird übersetzt, die falsche Datei nie gezeigt.
        withDeepL { server ->
            offered = listOf("spur", "spur")
            offeredLanguage = "id"
            downloads = 0
            val request = VodRequest("test:vod:falsch-eingetragen", HistoryKind.VOD, "Testfilm (2020)", null, null, "$base/gesprochen_spur.mkv")
            ActivityScenario.launch<PlayerActivity>(PlayerActivity.vodIntent(app, request)).use { scenario ->
                assertTrue("Film startet nicht", waitFor(40_000) { scenario.read { it.player?.playbackState } == Player.STATE_READY })
                scenario.onActivity { it.loadSubtitles("id") }
                var right = 0
                var seen = 0
                var english = 0
                val end = System.currentTimeMillis() + 60_000
                while (System.currentTimeMillis() < end) {
                    val (at, cue) = scenario.read { (it.player?.currentPosition ?: 0L) to it.translatedCue }
                    if (cue?.startsWith("Line") == true) english++
                    val now = truth.indexOfFirst { at in it.start + 700..it.end - 500 }
                    if (now >= 0) {
                        seen++
                        if (cue?.replace('\n', ' ') == "TR:Line ${now + 1}: where is my brother?") right++
                        else Log.i(TAG, "falsch-eingetragen: bei $at ms „$cue“ statt Zeile ${now + 1}")
                    }
                    Thread.sleep(200)
                }
                Log.i(TAG, "falsch-eingetragen: im Bild richtig $right von $seen, englisch $english, geladen $downloads, ${server.requests} Anfragen, " +
                    "Verlauf ${scenario.read { it.statusHistory.toList() }.takeLast(6)}")
                de.ayutv.data.repo.SubtitleJournal.excerpt(20, 10).forEach { Log.i(TAG, "falsch-eingetragen Protokoll: $it") }
                assertEquals("Englische Zeilen im Bild", 0, english)
                assertTrue("Falsche Zeilen im Bild ($right von $seen richtig)", seen >= 5 && right * 10 >= seen * 9)
                assertTrue("OpenSubtitles nicht gefragt", downloads >= 1)
            }
        }
    }

    @Test
    fun withoutOwnSubtitlesTheVoiceDecides() {
        val ms = play("ton-versatz", "gesprochen.mkv", listOf("versatz"), 150_000)
        // Der Ton der nächsten Minuten liegt nach wenigen Sekunden im Speicher. Länger dauert es nur, wenn die Auswertung hinterherhinkt.
        assertTrue("Erst nach $ms ms", ms < 25_000)
    }

    @Test
    fun foreignPartsOfTheFilmAreEnough() {
        // Der Film hat nur eine Spur für fremdsprachige Stellen, die erste nach drei Minuten: Die sechs Zeilen legen den Versatz fest, bevor
        // die erste gesprochen wird (20 s) – ohne auf den Ton zu warten.
        val ms = play("fremd-versatz", "gesprochen_fremd.mkv", listOf("versatz"), 60_000) { scenario ->
            assertTrue("Ausgerichtet erst nach der ersten Zeile", scenario.read { it.player?.currentPosition ?: 0L } < 20_000)
            assertTrue("Nicht an den Einblendungen ausgerichtet", de.ayutv.data.repo.SubtitleJournal.excerpt(40, 20).any { "An den wenigen Einblendungen" in it })
        }
        assertTrue("Erst nach $ms ms", ms < 15_000)
    }

    @Test
    fun foreignPartsDoNotMisleadAWrongFile() {
        val ms = play("fremd-falsche-datei", "gesprochen_fremd.mkv", listOf("falsch", "versatz"), 300_000)
        assertTrue("Erst nach $ms ms", ms < 30_000)
    }

    @Test
    fun wrongFileIsRecognisedByTheVoice() {
        val ms = play("ton-falsche-datei", "gesprochen.mkv", listOf("falsch", "versatz"), 300_000)
        assertTrue("Erst nach $ms ms", ms < 30_000)
    }

    /**
     * Die Datei eines anderen Films passt am Ton gerade noch. Gerätetest 31.12.: Mit Güte 5,0 galt sie als ausgerichtet, und die richtige Datei, die
     * auch zur Wahl stand, wurde den ganzen Film lang nicht mehr verglichen.
     */
    @Test
    fun aNarrowMatchDoesNotKeepTheWrongFile() {
        val ms = play("ton-knappe-datei", "gesprochen.mkv", listOf("knapp", "versatz"), 300_000)
        assertTrue("Erst nach $ms ms", ms < 30_000)
    }

    private companion object {
        const val TAG = "AyuUntertitel"
    }
}
