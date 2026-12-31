package de.ayutv

import android.os.Handler
import android.os.Looper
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Live anhalten: Die Stelle bleibt die ganze Pause lang stehen, und weiter geht es genau dort. Auf dem gebremsten Gerät lag sie nach vier
 * Sekunden Pause nur 1,9 s hinter Live statt gut acht, nach dem Weiterspielen bei Live (Rundgang 26.12., dna_timeshift).
 * Aufgezeichnet wird, was der Hauptthread anzeigt – ein Sprung ist ein Sprung in der Zeitleiste.
 *
 * Gelesen wird direkt im Hauptthread. ActivityScenario.onActivity wartet vorher, bis er gar nichts mehr zu tun hat: Am 31.12. kamen so nach dem
 * Weiterspielen in 1,5 s nur zwei Werte an, und ob die App hing oder nur zeichnete, war nicht zu sehen. [MainProbe] hält beides auseinander.
 *
 * Der Sender läuft weiter wie ein echter (dauer.ts). Bis zum 31.12. war es eine Datei von 90 s, die immer wieder von vorn kam: In Runde 24 war sie
 * zu Ende, der Player übersprang die Wiederholung, wie er soll, und der Test hielt den Neustart danach für einen Sprung um 89 s zurück.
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
        playlist = app.container.playlists.add(PlaylistEntity(name = "Pause", type = PlaylistType.M3U, url = "http://10.0.2.2:8000/dauer.m3u", epgUrl = null))
        app.container.playlists.sync(playlist)
    }

    @After
    fun tearDown(): Unit = runBlocking { app.container.playlists.delete(playlist) }

    private class Sample(val atMs: Long, val positionMs: Long)

    private fun <T> onMain(read: () -> T): T {
        val result = AtomicReference<T>()
        inst.runOnMainSync { result.set(read()) }
        return result.get()
    }

    /** [ms] lang alle 100 ms die angezeigte Stelle. */
    private fun PlayerActivity.watch(ms: Long): List<Sample> {
        val list = ArrayList<Sample>()
        val end = SystemClock.elapsedRealtime() + ms
        while (SystemClock.elapsedRealtime() < end) {
            onMain { player?.let { list += Sample(SystemClock.elapsedRealtime(), it.currentPosition) } }
            Thread.sleep(100)
        }
        return list
    }

    /** Wie lange ließ der Hauptthread auf sich warten (und womit war er beschäftigt), und wie lange dauerte es, bis er ganz ruhig war? */
    private inner class MainProbe : AutoCloseable {
        @Volatile private var open = true
        @Volatile private var answerMs = 0L
        @Volatile private var idleMs = 0L
        @Volatile private var busyWith = ""

        private val answers = thread(name = "main-probe") {
            val handler = Handler(Looper.getMainLooper())
            while (open) {
                val asked = SystemClock.elapsedRealtime()
                val answered = CountDownLatch(1)
                handler.post { answered.countDown() }
                val places = HashMap<String, Int>()
                while (!answered.await(if (places.isEmpty()) 200L else 50L, TimeUnit.MILLISECONDS)) {
                    val stack = Looper.getMainLooper().thread.stackTrace.take(14).joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
                    places[stack] = (places[stack] ?: 0) + 1
                }
                val ms = SystemClock.elapsedRealtime() - asked
                if (ms > answerMs) {
                    answerMs = ms
                    busyWith = places.maxByOrNull { it.value }?.key.orEmpty()
                }
                Thread.sleep(50)
            }
        }
        private val idle = thread(name = "idle-probe") {
            while (open) {
                val asked = SystemClock.elapsedRealtime()
                inst.waitForIdleSync()
                idleMs = maxOf(idleMs, SystemClock.elapsedRealtime() - asked)
                Thread.sleep(50)
            }
        }

        /** Seit dem letzten Mal. */
        fun take(): String = "Hauptthread antwortete nach höchstens $answerMs ms, war nach höchstens $idleMs ms ganz ruhig" +
            (if (answerMs >= BUSY_MS) " – beschäftigt mit $busyWith" else "").also { answerMs = 0; idleMs = 0; busyWith = "" }

        override fun close() {
            open = false
            answers.join(5_000)
            idle.join(5_000)
        }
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
        val channel = runBlocking { app.container.content.zapList(null, false, merge = false) }.first { it.playlistId == playlist }
        ActivityScenario.launch<PlayerActivity>(PlayerActivity.liveIntent(app, channel.key, null)).use { scenario ->
            val found = AtomicReference<PlayerActivity>()
            scenario.onActivity { found.set(it) }
            val activity = found.get()
            assertTrue("Sender läuft nicht", waitFor(40_000) { onMain { activity.player?.currentPosition ?: 0L } > 1_500 })
            val rounds = InstrumentationRegistry.getArguments().getString("runden")?.toIntOrNull() ?: ROUNDS
            val probe = MainProbe()
            val problems = ArrayList<String>()
            // Mehrere Pausen, jede zu einem anderen Zeitpunkt im Takt der Engine: Der Wettlauf traf nicht jede.
            for (round in 1..rounds) {
                val running = activity.watch(1_500L + (round - 1) % ROUNDS * 170L + 170L)
                inst.sendKeyDownUpSync(KeyEvent.KEYCODE_MEDIA_PAUSE)
                val pausedIn = waitFor(5_000) { onMain { activity.player?.playWhenReady == false } }
                val held = activity.watch(3_000)
                val beforeResume = probe.take()
                inst.sendKeyDownUpSync(KeyEvent.KEYCODE_MEDIA_PLAY)
                val resumed = waitFor(10_000) { onMain { activity.player?.isPlaying == true } }
                val after = activity.watch(1_500)
                val afterResume = probe.take()
                Log.i(TAG, "Runde $round: Werte=${held.size}/${after.size}. Bis zum Weiterspielen: $beforeResume. Danach: $afterResume")
                if (!pausedIn || !resumed || held.size < 5 || after.size < 3) {
                    problems += "Runde $round: angehalten=$pausedIn weiter=$resumed Werte=${held.size}/${after.size} (danach: $afterResume)"
                    continue
                }
                val drift = held.maxOf { it.positionMs } - held.minOf { it.positionMs }
                // Weiterspielen: nie weiter als die Zeit, die seit dem letzten Wert der Pause vergangen ist.
                val skipped = after.maxOf { (it.positionMs - held.last().positionMs) - (it.atMs - held.last().atMs) }
                val back = held.last().positionMs - after.minOf { it.positionMs }
                // Im Lauf: ein Schritt vor, der länger ist als die Zeit dazwischen.
                val jump = running.zipWithNext { a, b -> (b.positionMs - a.positionMs) - (b.atMs - a.atMs) }.maxOrNull() ?: 0L
                val info = onMain { "hinter Live ${activity.behindLiveMs}, verworfen ${(activity.player as? DnaEnginePlayer)?.droppedFrames}, Zustand ${activity.player?.playbackState}" }
                Log.i(TAG, "Runde $round: in der Pause gewandert=$drift ms, beim Weiter vor=$skipped ms zurück=$back ms, größter Sprung im Lauf=$jump ms ($info)")
                Log.i(TAG, "Runde $round Pause: ${held.joinToString(" ") { "${it.atMs - held.first().atMs}:${it.positionMs}" }}")
                if (drift > STILL_MS) problems += "Runde $round: In der Pause wanderte die Stelle um $drift ms"
                if (skipped > SKIP_MS) problems += "Runde $round: Beim Weiterspielen $skipped ms übersprungen"
                if (back > SKIP_MS) problems += "Runde $round: Beim Weiterspielen $back ms zurück"
            }
            probe.close()
            val state = onMain { activity.player?.playbackState ?: 0 }
            Log.i(TAG, "fertig: ${problems.size} Auffälligkeiten, Zustand $state. ${de.ayutv.ui.UiPerformance.summary()}")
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
        /** Ab hier steht im Protokoll, womit der Hauptthread beschäftigt war. */
        const val BUSY_MS = 400L
    }
}
