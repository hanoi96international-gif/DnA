package de.ayutv.desktop.ui

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.unit.Density
import de.ayutv.desktop.Tour
import de.ayutv.desktop.data.AudioMode
import de.ayutv.desktop.data.PictureFit
import de.ayutv.desktop.data.Store
import de.ayutv.desktop.data.SubtitleSize
import de.ayutv.desktop.data.Sync
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.swing.Swing
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import java.nio.file.Files

/**
 * Die ganze Oberfläche nur mit Pfeiltasten, OK und Zurück, wie mit der Fernbedienung: Jede Taste muss dort ankommen, wo man es
 * erwartet. Gezeichnet wird ohne Fenster.
 */
@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class KeyboardTest {
    private val store = Store(Files.createTempDirectory("dna-tasten").toFile()).also(Tour::fill)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Swing)
    private val app = AppState(store, Sync(store), scope)
    private val scene = ImageComposeScene(1280, 780, Density(1f), Dispatchers.Swing) { App(app) }

    private fun frames(ms: Long) = runBlocking {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            withContext(Dispatchers.Swing) { scene.render(System.nanoTime()) }
            delay(16)
        }
    }

    private fun <T> ui(block: () -> T): T = runBlocking { withContext(Dispatchers.Swing) { block() } }

    private fun press(key: Key, then: Long = 60) {
        ui { scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown)) }
        frames(30)
        ui { scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp)) }
        frames(60 + then)
        pictures += "${pictures.size + 1}_${key.keyCode.toString(16)}" to ui { scene.render(System.nanoTime()).encodeToData(EncodedImageFormat.JPEG, 45)?.bytes }
    }

    /** Wie es nach jedem Tastendruck aussah. Schlägt ein Test fehl, liegen die Bilder beim Bericht; ohne sie ist kaum zu sagen, wo die Auswahl stand. */
    private val pictures = ArrayList<Pair<String, ByteArray?>>()

    @get:Rule
    val onFailure = object : TestWatcher() {
        override fun failed(e: Throwable, description: Description) {
            val dir = File("build/reports/tests/bilder").apply { mkdirs() }
            pictures.forEach { (step, jpeg) -> jpeg?.let { File(dir, "${description.methodName}_$step.jpg").writeBytes(it) } }
        }
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!ui(condition)) {
            assertTrue(what, System.currentTimeMillis() < end)
            frames(50)
        }
    }

    private val user get() = store.user.value

    private companion object {
        /** Der erste Aufbau dauert in einer frischen Java-Umgebung lange; bis dahin ist nichts ausgewählt. */
        const val START_MS = 2_500L
    }

    @After
    fun close() {
        ui { scene.close(); app.close(); scope.cancel() }
        store.dir.deleteRecursively()
    }

    @Test
    fun settings() {
        ui { app.screen = Screen.HOME }
        frames(START_MS)
        // Seitenleiste: ganz unten stehen die Einstellungen; OK führt gleich in sie hinein.
        press(Key.DirectionLeft, then = 400)
        repeat(9) { press(Key.DirectionDown) }
        press(Key.Enter, then = 900)
        assertEquals(Screen.SETTINGS, ui { app.screen })
        assertEquals(SettingsPage.PLAYLISTS, ui { app.settingsPage })
        // Links wählen die Pfeiltasten die Seite, rechts deren Zeilen; „Technik“ klappt auf und mit Zurück wieder zu.
        press(Key.DirectionDown, then = 400)
        assertEquals(SettingsPage.PLAYBACK, ui { app.settingsPage })
        press(Key.DirectionRight, then = 400)
        val before = user
        press(Key.Enter, then = 200)
        assertTrue("OK auf der ersten Zeile ändert nichts", user != before)
        press(Key.Escape, then = 400)
        assertEquals(Screen.SETTINGS, ui { app.screen })
        press(Key.Escape)
        press(Key.Escape, then = 700)
        assertEquals(Screen.HOME, ui { app.screen })
    }

    /** Im Player-Menü muss jede Unterseite die Auswahl bekommen, auch die zweite und dritte nacheinander. */
    @Test
    fun playerMenu() {
        val film = Playback.Vod("test:1", "Testfilm (2020)", File("../app/src/test/resources/dna/texts_ffmpeg.mkv").absolutePath)
        ui { app.player.muted = true; app.play(film) }
        waitFor("Film startet nicht: ${ui { app.player.error }}") { app.player.subtitleTracks.isNotEmpty() }
        // Der Film ist nach wenigen Millisekunden offen; bis das Bild steht und Tasten annimmt, vergeht ein Augenblick.
        frames(700)
        press(Key.Tab, then = 600)
        press(Key.Enter, then = 600)
        press(Key.DirectionDown)
        press(Key.Enter, then = 300)
        assertTrue("Untertitel-Seite nicht bedienbar", ui { app.player.subtitleTrack } >= 0)
        // Klang: die zweite Zeile ist der Nachtmodus.
        press(Key.Escape, then = 600)
        press(Key.DirectionDown)
        press(Key.DirectionDown)
        press(Key.Enter, then = 600)
        press(Key.DirectionDown)
        press(Key.Enter, then = 200)
        assertEquals(AudioMode.NIGHT, user.audioMode)
        // Bild: die zweite Zeile füllt das Bild.
        press(Key.Escape, then = 600)
        press(Key.DirectionDown)
        press(Key.Enter, then = 600)
        press(Key.DirectionDown)
        press(Key.Enter, then = 200)
        assertEquals(PictureFit.ZOOM, user.pictureFit)
        // Aussehen: die erste Zeile heißt „Klein“.
        press(Key.Escape, then = 600)
        press(Key.DirectionDown)
        press(Key.Enter, then = 600)
        press(Key.Enter, then = 200)
        assertEquals(SubtitleSize.SMALL, user.subtitleSize)
        // Zurück: Übersicht, dann Bild ohne Menü, dann die Übersicht der App.
        press(Key.Escape)
        press(Key.Escape, then = 500)
        assertTrue("Der Film läuft weiter", ui { app.playing } != null)
        press(Key.Escape)
        press(Key.Escape, then = 700)
        assertNull(ui { app.playing })
    }

    /** Ein Dialog gibt die Auswahl an den Knopf zurück, der ihn geöffnet hat. */
    @Test
    fun dialogReturnsToItsButton() {
        ui { app.settingsPage = SettingsPage.PLAYLISTS; app.screen = Screen.SETTINGS }
        frames(START_MS)
        press(Key.DirectionRight, then = 300)
        // Schalter der Playlist, ihre Knöpfe, darunter ganz links „+ Playlist hinzufügen“.
        press(Key.DirectionDown)
        press(Key.DirectionDown)
        press(Key.DirectionLeft, then = 200)
        press(Key.Enter, then = 500)
        press(Key.Escape, then = 500)
        assertEquals("Zurück schließt nur den Dialog", Screen.SETTINGS, ui { app.screen })
        // OK öffnet ihn wieder: Das zweite Zurück gilt also wieder dem Dialog, erst das dritte der Seite, das vierte den Einstellungen.
        press(Key.Enter, then = 500)
        press(Key.Escape, then = 500)
        press(Key.Escape, then = 500)
        assertEquals("Auswahl stand nicht mehr auf dem Knopf", Screen.SETTINGS, ui { app.screen })
        press(Key.Escape, then = 700)
        assertEquals(Screen.HOME, ui { app.screen })
    }

    @Test
    fun arrowsStayInTheDialog() {
        ui { app.settingsPage = SettingsPage.PLAYLISTS; app.screen = Screen.SETTINGS }
        frames(START_MS)
        press(Key.DirectionRight, then = 300)
        press(Key.DirectionDown)
        press(Key.DirectionDown)
        press(Key.DirectionLeft)
        // „Vom Fire TV übernehmen“, der letzte Knopf der Reihe.
        repeat(3) { press(Key.DirectionRight) }
        assertNull(ui { TextTarget.current })
        press(Key.Enter, then = 700)
        val first = ui { TextTarget.current }
        assertNotNull("Im Dialog war nichts ausgewählt", first)
        // Über das erste Feld hinaus und am unteren Ende: Die Auswahl darf nicht auf die Seite dahinter.
        repeat(3) { press(Key.DirectionUp) }
        repeat(2) { press(Key.DirectionLeft) }
        assertSame("Die Auswahl hat den Dialog verlassen", first, ui { TextTarget.current })
        repeat(6) { press(Key.DirectionDown) }
        repeat(4) { press(Key.DirectionUp) }
        assertSame(first, ui { TextTarget.current })
        press(Key.Escape, then = 500)
        assertEquals(Screen.SETTINGS, ui { app.screen })
    }
}
