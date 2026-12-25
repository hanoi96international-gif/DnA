package de.ayutv

import android.util.Log
import android.view.KeyEvent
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
import de.ayutv.ui.home.Idle
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Der Ruhebildschirm (große Uhr) kommt nur über die Menüs, nie hinter dem Player. Bis 0.74.8 ging er nach drei Minuten Film dort
 * unsichtbar an, und mit Zurück sah man ihn, bis die Menüs vorn waren (Meldung vom 25.12.: „kurz der Sperrbildschirm“).
 */
@RunWith(AndroidJUnit4::class)
class IdleScreenTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = ApplicationProvider.getApplicationContext<AyuApp>()
    private var playlist = 0L

    @Before
    fun setUp() = runBlocking {
        inst.setInTouchMode(false)
        PlayerActivity.handoverForTest = true
        Idle.onTouchForTest = true
        app.container.settings.update { it.copy(ambient = true, internetGuide = false, ownGuideOnly = false, countryChoiceDone = true, onlineSubtitles = false) }
        playlist = app.container.playlists.add(PlaylistEntity(name = "Klein", type = PlaylistType.M3U, url = "$BASE/playlist.m3u", epgUrl = null))
    }

    @After
    fun tearDown() = runBlocking {
        PlayerActivity.handoverForTest = false
        Idle.onTouchForTest = false
        app.container.playlists.delete(playlist)
    }

    private fun waitFor(ms: Long, check: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            if (check()) return true
            Thread.sleep(50)
        }
        return check()
    }

    private fun <T> onMain(block: () -> T): T {
        var value: Result<T>? = null
        inst.runOnMainSync { value = runCatching(block) }
        return value!!.getOrThrow()
    }

    private val front get() = app.container.foreground?.get()

    @Test
    fun comesOnlyOverTheMenus() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var menus: MainActivity
            scenario.onActivity { menus = it }
            assertTrue("Menüs kommen nicht nach vorn", waitFor(20_000) { onMain { front === menus && menus.hasWindowFocus() } })
            onMain { menus.idle.waitMs = WAIT_MS; menus.idle.touch() }
            // Zuerst: Über den Menüs kommt er, und die nächste Taste beendet ihn. Sonst bewiese der Rest nichts. Der erste Lauf der
            // Wartezeit kann noch mit der alten Dauer begonnen haben, deshalb neu anstoßen.
            onMain { menus.idle.showing = true }
            Thread.sleep(500)
            inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN)
            assertFalse("Taste beendet den Ruhebildschirm nicht", onMain { menus.idle.showing })
            val shown = waitFor(WAIT_MS * 6) { onMain { menus.idle.showing } }
            Log.i(TAG, "über den Menüs: ruhebildschirm=$shown")
            assertTrue("Ruhebildschirm kommt über den Menüs nicht", shown)
            onMain { menus.idle.touch() }
            onMain { front!!.startActivity(PlayerActivity.vodIntent(app, VodRequest("test:vod:ruhe", HistoryKind.VOD, "Testfilm (2020)", null, null, "$BASE/gesprochen_spur.mkv"))) }
            assertTrue("Film startet nicht", waitFor(60_000) { onMain { (front as? PlayerActivity)?.player?.playbackState == Player.STATE_READY } })
            val player = onMain { front as PlayerActivity }
            val behind = waitFor(WAIT_MS * 3) { onMain { menus.idle.showing } }
            Log.i(TAG, "hinter dem Player: ruhebildschirm=$behind")
            assertFalse("Ruhebildschirm geht hinter dem Player an", behind)
            onMain { player.finish() }
            var flashed = false
            val back = waitFor(20_000) { onMain { flashed = flashed || menus.idle.showing; front === menus } }
            Log.i(TAG, "zurück: menüs=$back ruhebildschirm=$flashed")
            assertTrue("Menüs kommen nach dem Film nicht wieder", back)
            assertFalse("Ruhebildschirm blitzt beim Zurückgehen auf", flashed)
            // Danach kommt er über den Menüs wieder. Von ihm aus auf die Startseite des Geräts: Beim Zurückkommen stehen gleich die Menüs da.
            val again = waitFor(WAIT_MS * 6) { onMain { menus.idle.showing } }
            Log.i(TAG, "nach dem Film über den Menüs: ruhebildschirm=$again")
            assertTrue("Ruhebildschirm kommt nach dem Film über den Menüs nicht mehr", again)
            onMain { menus.moveTaskToBack(true) }
            assertTrue("Ruhebildschirm wartet auf die Rückkehr", waitFor(10_000) { onMain { !menus.idle.showing } })
        }
    }

    private companion object {
        const val TAG = "AyuRuhe"
        const val BASE = "http://10.0.2.2:8000"
        const val WAIT_MS = 4_000L
    }
}
