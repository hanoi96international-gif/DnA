package de.ayutv

import android.view.KeyEvent
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkManager
import de.ayutv.data.Traces
import de.ayutv.data.db.HistoryEntity
import de.ayutv.data.db.HistoryKind
import de.ayutv.data.security.securePrefs
import de.ayutv.data.security.writeSealed
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/** Spuren löschen beim Schließen: Startseite-Taste, kurz weg und wieder da, und nachholen, wenn das System die App vorher beendet hat. */
class TracesTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = inst.targetContext.applicationContext as AyuApp
    private val film = "vod:spurentest"

    private fun plant() = runBlocking {
        for (name in Traces.FILES) File(app.filesDir, name).writeSealed("Spur\n")
        File(app.cacheDir, "timeshift/alt").apply { mkdirs() }.resolve("teil.ts").writeSealed("Spur")
        app.container.settings.rememberSearch("Spurentest")
        app.container.db.history().upsert(HistoryEntity(key = film, kind = HistoryKind.VOD, title = "Spurentest", subtitle = null, image = null, url = "http://sender.example/1.mp4", groupTitle = null, positionMs = 600_000, durationMs = 6_000_000, watchedAt = System.currentTimeMillis()))
    }

    private fun left(): List<String> = Traces.FILES.filter { File(app.filesDir, it).exists() } +
        File(app.cacheDir, "timeshift").listFiles().orEmpty().map { "timeshift/${it.name}" } +
        runBlocking { app.container.settings.searchHistory.first() }.map { "Suche $it" }

    private fun waitFor(seconds: Int, done: () -> Boolean): Boolean {
        val until = System.currentTimeMillis() + seconds * 1000
        while (System.currentTimeMillis() < until) if (done()) return true else Thread.sleep(100)
        return done()
    }

    private fun work() = WorkManager.getInstance(app).getWorkInfosForUniqueWork("traces").get().filter { !it.state.isFinished }

    @Before
    fun on() = runBlocking {
        app.container.settings.update { it.copy(wipeOnClose = true, fireTvHome = true, countryChoiceDone = true) }
    }

    @After
    fun tidy() = runBlocking {
        app.container.db.openHelper.writableDatabase.execSQL("DELETE FROM history WHERE `key` = ?", arrayOf<Any>(film))
        app.container.settings.clearSearchHistory()
        app.container.settings.update { it.copy(wipeOnClose = true) }
    }

    @Test
    fun closingRemovesTheTracesButKeepsContinueWatching() {
        // Beim letzten Mal geschlossen, aber beendet, bevor gelöscht war: Der nächste Start holt es nach.
        plant()
        app.securePrefs("traces").edit().putBoolean("owed", true).commit()
        ActivityScenario.launch(MainActivity::class.java).use {
            assertTrue("nicht nachgeholt: ${left()}", waitFor(20) { left().none { it.startsWith("timeshift").not() } })
            // Und es kommt nichts wieder (der Bericht über einen Absturz entsteht beim Start aus dem alten Protokoll).
            Thread.sleep(3_000)
            assertTrue("wieder da: ${left()}", left().none { it.startsWith("timeshift").not() })
            runBlocking { assertNotNull("„Weiter schauen“ ist weg", app.container.db.history().byKey(film)) }

            // Nur kurz weg: nichts löschen.
            plant()
            val before = left().size
            inst.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
            assertTrue("nichts für später eingeplant", waitFor(10) { work().isNotEmpty() })
            Thread.sleep(3_000)
            app.startActivity(app.packageManager.getLaunchIntentForPackage(app.packageName)!!.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
            assertTrue("Aufgabe bleibt stehen", waitFor(10) { work().isEmpty() })
            Thread.sleep(16_000)
            assertEquals("bei kurzer Abwesenheit gelöscht", before, left().size)

            // Startseite-Taste: Das ist auf dem Fernseher das Schließen.
            inst.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
            assertTrue("bleibt liegen: ${left()}", waitFor(60) { left().isEmpty() })
            runBlocking { assertNotNull("„Weiter schauen“ ist weg", app.container.db.history().byKey(film)) }
            assertTrue(!app.securePrefs("traces").getBoolean("owed", true))
            assertTrue("Startseite des Fire TV", !runBlocking { app.container.settings.current() }.homeRow)
        }
    }

    @Test
    fun switchedOffItKeepsEverything() {
        runBlocking { app.container.settings.update { it.copy(wipeOnClose = false) } }
        ActivityScenario.launch(MainActivity::class.java).use {
            Thread.sleep(2_000)
            plant()
            val before = left().size
            inst.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
            Thread.sleep(20_000)
            assertEquals(before, left().size)
        }
    }
}
