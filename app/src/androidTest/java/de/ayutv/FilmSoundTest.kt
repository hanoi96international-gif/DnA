package de.ayutv

import android.os.SystemClock
import android.util.Log
import androidx.media3.common.Player
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.ayutv.data.db.HistoryKind
import de.ayutv.data.db.PlaylistEntity
import de.ayutv.data.db.PlaylistType
import de.ayutv.player.PlayerActivity
import de.ayutv.player.VodRequest
import de.ayutv.player.dna.engine.AudioStats
import de.ayutv.player.dna.engine.AudioWindow
import de.ayutv.player.dna.engine.DnaEnginePlayer
import de.ayutv.player.dna.engine.FilmPace
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicReference

/**
 * Filmton aus dem eigenen Decoder (TrueHD, DTS) auf einem Gerät im Tempo eines Fire TV Sticks: Die Tonausgabe darf nicht leer laufen, solange
 * der Film im Vorrat liegt. Am 31.12. lief sie bei TrueHD mit angepasstem Tempo 50-mal in 10 s leer, obwohl 40 s Film da waren – die Uhr
 * folgt dem Ton, der Film lief in Zeitlupe (71 %). Dazu, wo der Ton-Faden dabei stand und wer die Kerne belegte.
 */
@RunWith(AndroidJUnit4::class)
class FilmSoundTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = ApplicationProvider.getApplicationContext<AyuApp>()
    private var playlist = 0L

    @Before
    fun setUp(): Unit = runBlocking {
        inst.setInTouchMode(false)
        app.container.settings.update { it.copy(internetGuide = false, ownGuideOnly = false, countryChoiceDone = true) }
        playlist = app.container.playlists.add(PlaylistEntity(name = "Filmton", type = PlaylistType.M3U, url = "http://10.0.2.2:8000/playlist.m3u", epgUrl = null))
        app.container.playlists.sync(playlist)
    }

    @After
    fun tearDown(): Unit = runBlocking {
        FilmPace.testDisplayHz = 0f
        app.container.playlists.delete(playlist)
    }

    private fun <T> onMain(read: () -> T): T {
        val result = AtomicReference<T>()
        inst.runOnMainSync { result.set(read()) }
        return result.get()
    }

    private fun waitFor(ms: Long, done: () -> Boolean): Boolean {
        val until = SystemClock.elapsedRealtime() + ms
        while (!done()) {
            if (SystemClock.elapsedRealtime() > until) return false
            Thread.sleep(100)
        }
        return true
    }

    private class Part(val name: String, val sound: AudioWindow?)

    /** [paced]: ein Film mit 24 Bildern/s – an 50 Hz läuft er mit 25, der Ton schneller und in Stereo. */
    private fun play(title: String, paced: Boolean, round: Int): List<Part> {
        val film = runBlocking { app.container.db.vod().search(title, 5) }.first()
        FilmPace.testDisplayHz = if (paced) 50f else 0f
        ActivityScenario.launch<PlayerActivity>(PlayerActivity.vodIntent(app, VodRequest(film.key, HistoryKind.VOD, film.name, film.category, null, film.url))).use { scenario ->
            val found = AtomicReference<PlayerActivity>()
            scenario.onActivity { found.set(it) }
            fun player() = found.get().player as? DnaEnginePlayer
            val watch = SoundWatch(TAG, "Runde $round $title") { player()?.audioStats() }
            try {
                return measure(title, paced, round, ::player)
            } finally {
                watch.end()
            }
        }
    }

    private fun measure(title: String, paced: Boolean, round: Int, player: () -> DnaEnginePlayer?): List<Part> {
        assertTrue("$title läuft nicht an", waitFor(40_000) {
            onMain { player()?.let { it.isPlaying && it.playbackState == Player.STATE_READY && it.renderedFrames > 0 } == true }
        })
        if (paced) assertTrue("$title: Tempo nicht angepasst", waitFor(8_000) { onMain { player()?.displayPace ?: 0f } > 1.04f })
        Thread.sleep(2_000)
        fun window(what: String, ms: Long): Part {
            val places = ThreadPlaces { it.name == "dna-audio" }
            // Kommt der Film schnell genug herein? Im Rundgang (31.12.) war sein Vorrat fast leer, wo andere Filme 40 s hatten.
            val loading = ThreadPlaces { it.name == "dna-net" }
            val before = onMain { player()?.audioStats() }
            val loads = ThreadLoads.now()
            val from = SystemClock.elapsedRealtime()
            while (SystemClock.elapsedRealtime() - from < ms) {
                places.look()
                loading.look()
                Thread.sleep(50)
            }
            val now: AudioStats? = onMain { player()?.audioStats() }
            val took = SystemClock.elapsedRealtime() - from
            val after = ThreadLoads.now()
            val sound = before?.let { now?.since(it, took) }
            Log.i(TAG, "Runde $round $title, $what: ${sound ?: "nicht messbar"}")
            after.since(loads, took).forEach { Log.i(TAG, "  $it") }
            (places.lines(8) + loading.lines(8)).forEach { Log.i(TAG, "  $it") }
            return Part("$title $what", sound)
        }
        if (!paced) return listOf(window("Tempo 100 %", 10_000))
        val fast = window("Tempo 104 %", 10_000)
        FilmPace.testDisplayHz = 60f
        assertTrue("$title: Tempo nicht zurückgenommen", waitFor(8_000) { onMain { player()?.displayPace } == 1f })
        Thread.sleep(2_000)
        return listOf(fast, window("Tempo 100 %", 8_000))
    }

    @Test
    fun theSoundOutputNeverRunsDry() {
        val parts = ArrayList<Part>()
        for (round in 1..rounds) for ((title, paced) in listOf("Tontest TrueHD" to true, "Tontest DTS 5.1" to false)) parts += play(title, paced, round)
        Log.i(TAG, "fertig: ${parts.joinToString { "${it.name} leer ${it.sound?.underruns}× (${it.sound?.played?.let { p -> (p * 100).toInt() }} %)" }}")
        val dry = parts.filter { it.sound == null || (it.sound.underruns ?: 0) > 0 }
        assertTrue("Die Tonausgabe lief leer: " + dry.joinToString("\n") { "${it.name}: ${it.sound}" }, dry.isEmpty())
    }

    private companion object {
        const val TAG = "AyuFilmton"
        /** „-e runden 1“ aus einem frischen Prozess: ein Kaltstart. */
        val rounds = InstrumentationRegistry.getArguments().getString("runden")?.toInt() ?: 3
    }
}
