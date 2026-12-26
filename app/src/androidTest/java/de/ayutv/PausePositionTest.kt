package de.ayutv

import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import androidx.media3.common.Player
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.ayutv.data.db.PlaylistEntity
import de.ayutv.data.db.PlaylistType
import de.ayutv.player.PlayerActivity
import de.ayutv.player.dna.engine.DnaEnginePlayer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Live anhalten: Die Stelle bleibt die ganze Pause lang stehen, und weiter geht es genau dort. Auf dem gebremsten Gerät lag sie nach vier
 * Sekunden Pause nur 1,9 s hinter Live statt gut acht, nach dem Weiterspielen bei Live (Rundgang 26.12., dna_timeshift).
 * Aufgezeichnet wird, was der Hauptthread anzeigt – ein Sprung ist ein Sprung in der Zeitleiste.
 */
@RunWith(AndroidJUnit4::class)
class PausePositionTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = ApplicationProvider.getApplicationContext<AyuApp>()
    private var playlist = 0L

    @Before
    fun setUp(): Unit = runBlocking {
        inst.setInTouchMode(false)
        app.container.settings.update {
            it.copy(internetGuide = false, ownGuideOnly = false, countryChoiceDone = true, liveTimeshift = true, timeshiftOnPause = false)
        }
        playlist = app.container.playlists.add(PlaylistEntity(name = "Pause", type = PlaylistType.M3U, url = "http://10.0.2.2:8000/playlist.m3u", epgUrl = null))
        app.container.playlists.sync(playlist)
    }

    @After
    fun tearDown(): Unit = runBlocking { app.container.playlists.delete(playlist) }

    private class Sample(val atMs: Long, val positionMs: Long)

    /** [ms] lang alle 100 ms die angezeigte Stelle. */
    private fun ActivityScenario<PlayerActivity>.watch(ms: Long): List<Sample> {
        val list = ArrayList<Sample>()
        val end = SystemClock.elapsedRealtime() + ms
        while (SystemClock.elapsedRealtime() < end) {
            onActivity { a -> a.player?.let { list += Sample(SystemClock.elapsedRealtime(), it.currentPosition) } }
            Thread.sleep(100)
        }
        return list
    }

    private fun waitFor(ms: Long, check: () -> Boolean): Boolean {
        val end = SystemClock.elapsedRealtime() + ms
        while (SystemClock.elapsedRealtime() < end) {
            if (check()) return true
            Thread.sleep(100)
        }
        return false
    }

    @Test
    fun theLivePictureStaysWhereItWasPaused() {
        val channel = runBlocking { app.container.content.zapList(null, false, merge = false) }.first { it.name == "HD Test 50fps" }
        ActivityScenario.launch<PlayerActivity>(PlayerActivity.liveIntent(app, channel.key, null)).use { scenario ->
            fun position(): Long {
                var ms = 0L
                scenario.onActivity { ms = it.player?.currentPosition ?: 0L }
                return ms
            }
            assertTrue("Sender läuft nicht", waitFor(40_000) { position() > 1_500 })
            val problems = ArrayList<String>()
            // Mehrere Pausen, jede zu einem anderen Zeitpunkt im Takt der Engine: Der Wettlauf traf nicht jede.
            for (round in 1..ROUNDS) {
                val running = scenario.watch(1_500L + round * 170L)
                inst.sendKeyDownUpSync(KeyEvent.KEYCODE_MEDIA_PAUSE)
                val pausedIn = waitFor(5_000) {
                    var paused = false
                    scenario.onActivity { paused = it.player?.playWhenReady == false }
                    paused
                }
                val held = scenario.watch(3_000)
                inst.sendKeyDownUpSync(KeyEvent.KEYCODE_MEDIA_PLAY)
                val resumed = waitFor(10_000) {
                    var plays = false
                    scenario.onActivity { plays = it.player?.isPlaying == true }
                    plays
                }
                val after = scenario.watch(1_500)
                if (!pausedIn || !resumed || held.size < 5 || after.size < 3) {
                    problems += "Runde $round: angehalten=$pausedIn weiter=$resumed Werte=${held.size}/${after.size}"
                    continue
                }
                val drift = held.maxOf { it.positionMs } - held.minOf { it.positionMs }
                // Weiterspielen: nie weiter als die Zeit, die seit dem letzten Wert der Pause vergangen ist.
                val skipped = after.maxOf { (it.positionMs - held.last().positionMs) - (it.atMs - held.last().atMs) }
                val back = held.last().positionMs - after.minOf { it.positionMs }
                // Im Lauf: ein Schritt vor, der länger ist als die Zeit dazwischen.
                val jump = running.zipWithNext { a, b -> (b.positionMs - a.positionMs) - (b.atMs - a.atMs) }.maxOrNull() ?: 0L
                var info = ""
                scenario.onActivity { info = "hinter Live ${it.behindLiveMs}, verworfen ${(it.player as? DnaEnginePlayer)?.droppedFrames}, Zustand ${it.player?.playbackState}" }
                Log.i(TAG, "Runde $round: in der Pause gewandert=$drift ms, beim Weiter vor=$skipped ms zurück=$back ms, größter Sprung im Lauf=$jump ms ($info)")
                Log.i(TAG, "Runde $round Pause: ${held.joinToString(" ") { "${it.atMs - held.first().atMs}:${it.positionMs}" }}")
                if (drift > STILL_MS) problems += "Runde $round: In der Pause wanderte die Stelle um $drift ms"
                if (skipped > SKIP_MS) problems += "Runde $round: Beim Weiterspielen $skipped ms übersprungen"
                if (back > SKIP_MS) problems += "Runde $round: Beim Weiterspielen $back ms zurück"
            }
            var state = 0
            scenario.onActivity { state = it.player?.playbackState ?: 0 }
            Log.i(TAG, "fertig: ${problems.size} Auffälligkeiten, Zustand $state")
            assertTrue("Player nicht bereit ($state)", state == Player.STATE_READY || state == Player.STATE_BUFFERING)
            assertTrue(problems.joinToString("; "), problems.isEmpty())
        }
    }

    private companion object {
        const val TAG = "AyuPause"
        const val ROUNDS = 8
        /** So viel darf die Anzeige in der Pause noch nachrücken. */
        const val STILL_MS = 150L
        const val SKIP_MS = 700L
    }
}
