package de.ayutv

import android.os.Handler
import android.os.HandlerThread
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
import de.ayutv.player.dna.engine.DnaEnginePlayer
import de.ayutv.player.dna.engine.SenderCheck
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicReference

/**
 * Spulen, während der Bild-Thread des vorigen Stroms noch zu tun hat: Den Decoder freizugeben dauert auf dem Fire TV bis gut eine Sekunde. Der neue
 * Strom hielt den alten so lange für seinen. War sein Vorrat in dieser Zeit voll, stieß nichts mehr einen neuen an: 8 s kein Bild, beim Film nahe am
 * Ende gar keins mehr (Rundgang 01.01., dna_timeshift: „Bild-Decoder keiner“, 11 s).
 */
@RunWith(AndroidJUnit4::class)
class SeekWhileBusyTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = ApplicationProvider.getApplicationContext<AyuApp>()
    private val playlists = ArrayList<Long>()

    @Before
    fun setUp(): Unit = runBlocking {
        inst.setInTouchMode(false)
        app.container.settings.update { it.copy(internetGuide = false, ownGuideOnly = false, countryChoiceDone = true) }
        // Was ein Test davor als Ersatzfilm kennenlernte, gilt hier nicht.
        SenderCheck.forget()
        for (list in listOf("playlist", "dauer")) {
            val id = app.container.playlists.add(PlaylistEntity(name = "Spulen $list", type = PlaylistType.M3U, url = "http://10.0.2.2:8000/$list.m3u", epgUrl = null))
            playlists += id
            app.container.playlists.sync(id)
        }
    }

    @After
    fun tearDown(): Unit = runBlocking { playlists.forEach { app.container.playlists.delete(it) } }

    private fun <T> onMain(read: () -> T): T {
        val result = AtomicReference<T>()
        inst.runOnMainSync { result.set(read()) }
        return result.get()
    }

    private fun waitFor(ms: Long, done: () -> Boolean): Boolean {
        val until = SystemClock.elapsedRealtime() + ms
        while (!done()) {
            if (SystemClock.elapsedRealtime() > until) return false
            Thread.sleep(50)
        }
        return true
    }

    /** Hält alle laufenden Bild-Threads [ms] lang auf. */
    private fun busy(ms: Long) {
        val threads = Thread.getAllStackTraces().keys.filter { it.name == "dna-video" && it.isAlive }.filterIsInstance<HandlerThread>()
        assertTrue("kein Bild-Thread", threads.isNotEmpty())
        threads.forEach { thread -> thread.looper?.let { Handler(it).post { Thread.sleep(ms) } } }
    }

    /** [jump] springt, danach muss bald wieder ein Bild zu sehen sein. */
    private fun DnaEnginePlayer.check(what: String, jump: DnaEnginePlayer.() -> Unit, arrived: DnaEnginePlayer.() -> Boolean): String? {
        busy(BUSY_MS)
        val from = SystemClock.elapsedRealtime()
        onMain { jump() }
        // Gleich nach dem Sprung ist noch keins da: So zählt das letzte vor dem Sprung nicht mit.
        val fresh = waitFor(1_000) { onMain { shownMs } < 0 }
        val seen = waitFor(PICTURE_MS) { onMain { shownMs >= 0 && arrived() } }
        val took = SystemClock.elapsedRealtime() - from
        Log.i(TAG, "$what: ${if (seen) "Bild nach $took ms" else "nach $took ms kein Bild"} (${onMain { engineState() }})")
        val runs = seen && waitFor(3_000) { onMain { playbackState == Player.STATE_READY && isPlaying } }
        return if (fresh && seen && runs) null else "$what: neu=$fresh Bild=$seen läuft=$runs nach $took ms, ${onMain { engineState() }}"
    }

    private fun play(intent: android.content.Intent, block: (DnaEnginePlayer) -> List<String?>) {
        ActivityScenario.launch<PlayerActivity>(intent).use { scenario ->
            val found = AtomicReference<PlayerActivity>()
            scenario.onActivity { found.set(it) }
            fun player() = found.get().player as? DnaEnginePlayer
            assertTrue("läuft nicht an", waitFor(40_000) { onMain { player()?.let { it.isPlaying && it.renderedFrames > 0 } == true } })
            Thread.sleep(1_500)
            val bad = block(player()!!).filterNotNull()
            assertTrue(bad.joinToString("\n"), bad.isEmpty())
        }
    }

    @Test
    fun theFilmGoesOnAfterSeeking() {
        val film = runBlocking { app.container.db.vod().search("Stummfilm ohne Untertitel", 5) }.first()
        play(PlayerActivity.vodIntent(app, VodRequest(film.key, HistoryKind.VOD, film.name, film.category, null, film.url))) { player ->
            // Mitten hinein, kurz vor das Ende (der Rest ist sofort ganz geladen) und zurück.
            listOf(60_000L, 105_000L, 20_000L).map { to ->
                player.check("Film auf ${to / 1000} s", { seekTo(to) }) { shownMs in to - 200..to + 15_000 }.also { Thread.sleep(1_500) }
            }
        }
    }

    @Test
    fun theChannelGoesOnAfterRewinding() {
        // Ein Sender, der wirklich weiterläuft (dauer.ts). Bis zum 01.01. war es hd50.ts, eine Datei von 90 s. Las die Aufzeichnung sie auf einem schnellen Rechner in unter 3 s
        // aus und begann von vorn, hielt die App den Film zu Recht für einen Ersatzfilm, auch beim Sprung hier. Nach 0,7 bis 2 s Wartezeit ging es an der Aufzeichnung weiter, und
        // die hatte nur noch die letzte halbe Sekunde, ohne Schlüsselbild: erstes Bild nach über 6 s. Zweimal in der CI, am Rechner nachgestellt in drei von drei Läufen.
        val channel = runBlocking { app.container.content.zapList(null, false, merge = false) }.first { it.playlistId == playlists.last() }
        play(PlayerActivity.liveIntent(app, channel.key, null)) { player ->
            // Der Zeitpuffer liefert so schnell, wie die App liest – wie diese Datei.
            (1..2).map { n -> player.check("Sender $n", { openUrl("http://10.0.2.2:8000/hd50.ts"); playWhenReady = true }) { true }.also { Thread.sleep(1_500) } }
        }
    }

    private companion object {
        const val TAG = "AyuSpulen"
        /** So lange gibt der vorige Strom seinen Decoder noch frei. */
        const val BUSY_MS = 1_200L
        const val PICTURE_MS = 5_000L
    }
}
