package de.ayutv

import android.util.Log
import android.view.KeyEvent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.ayutv.data.db.HistoryEntity
import de.ayutv.data.db.HistoryKind
import de.ayutv.data.db.PlaylistEntity
import de.ayutv.data.db.PlaylistType
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Startseite mit der Fernbedienung: ▶ und OK auf „Start“ führen zum großen Vorschlag. Bis 0.75.0 landete beides auf dem Profil-Knopf
 * ganz rechts, weil der in derselben Höhe liegt, und OK öffnete dann die Profile statt des Films.
 */
@RunWith(AndroidJUnit4::class)
class StartPageTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = inst.targetContext.applicationContext as AyuApp
    private val container get() = app.container
    private var playlist = 0L

    @Before
    fun setUp() = runBlocking {
        inst.setInTouchMode(false)
        CrashReport.takePending(app)
        container.settings.update { it.copy(internetGuide = false, countryChoiceDone = true) }
        // Ohne Playlist käme statt der Startseite die Einrichtung; ohne angefangenen Film gäbe es keinen Vorschlag.
        playlist = container.playlists.add(PlaylistEntity(name = "Klein", type = PlaylistType.M3U, url = "http://203.0.113.50/liste.m3u", epgUrl = null))
        container.db.history().upsert(
            HistoryEntity(FILM, HistoryKind.VOD, "Testfilm", null, null, "http://203.0.113.50/film.mkv", null, 600_000, 6_000_000, 1, System.currentTimeMillis()),
        )
    }

    @After
    fun tearDown() = runBlocking {
        container.db.history().clear()
        container.playlists.delete(playlist)
    }

    private fun press(key: Int, expected: String, what: String) {
        inst.sendKeyDownUpSync(key)
        val until = System.currentTimeMillis() + 15_000
        var seen = inst.focusedText()
        while (expected !in seen && System.currentTimeMillis() < until) { Thread.sleep(200); seen = inst.focusedText() }
        Log.i(TAG, "$what: $seen")
        assertTrue("$what landet auf „$seen“", expected in seen)
    }

    @Test
    fun startLeadsToTheSuggestion() {
        ActivityScenario.launch(MainActivity::class.java).use {
            val until = System.currentTimeMillis() + 60_000
            // Bis der Vorschlag da ist und die Leiste den Fokus hat.
            while (inst.focusedText() != "Start" && System.currentTimeMillis() < until) Thread.sleep(300)
            Thread.sleep(3_000)
            press(KeyEvent.KEYCODE_DPAD_RIGHT, "Testfilm", "▶ auf Start")
            press(KeyEvent.KEYCODE_DPAD_UP, "Ich", "▲ vom Vorschlag")
            press(KeyEvent.KEYCODE_DPAD_DOWN, "Testfilm", "▼ vom Profil")
            press(KeyEvent.KEYCODE_DPAD_LEFT, "Start", "◀ vom Vorschlag")
            press(KeyEvent.KEYCODE_DPAD_CENTER, "Testfilm", "OK auf Start")
        }
    }

    private companion object {
        const val TAG = "AyuStart"
        const val FILM = "test:vod:start"
    }
}
