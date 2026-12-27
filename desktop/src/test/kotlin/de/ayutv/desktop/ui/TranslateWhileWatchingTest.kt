package de.ayutv.desktop.ui

import de.ayutv.data.translate.DeepLTranslator
import de.ayutv.data.translate.DeepLUsage
import de.ayutv.desktop.data.Store
import de.ayutv.desktop.data.Sync
import de.ayutv.desktop.translate.FakeDeepL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.swing.Swing
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import javax.swing.SwingUtilities

/** Ein Film mit englischer Untertitelspur, geschaut mit der Wunschsprache Französisch: vom Menü bis ins Bild. */
class TranslateWhileWatchingTest {
    private val deepl = FakeDeepL()
    private val store = Store(Files.createTempDirectory("dna-uebersetzen").toFile())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Swing)
    private lateinit var app: AppState
    private val film = Playback.Vod("test:1", "Testfilm (2020)", File("../app/src/test/resources/dna/texts_ffmpeg.mkv").absolutePath)

    private fun <T> onUi(block: () -> T): T {
        var value: Result<T>? = null
        SwingUtilities.invokeAndWait { value = runCatching(block) }
        return value!!.getOrThrow()
    }

    private fun waitFor(ms: Long, condition: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            if (onUi(condition)) return true
            Thread.sleep(20)
        }
        return onUi(condition)
    }

    @Before
    fun open() {
        DeepLUsage.reset()
        DeepLTranslator.resetForTests()
        store.updateUser { it.copy(deeplKey = "schluessel:fx") }
        onUi {
            app = AppState(store, Sync(store), scope)
            app.deeplBase = deepl.url
            app.player.muted = true
            app.play(film)
        }
        assertTrue("Film startet nicht: ${onUi { app.player.error }}", waitFor(20_000) { app.player.playing && app.player.subtitleTracks.isNotEmpty() })
        // Die erste Zeile steht bei 45 s.
        onUi { app.player.seekTo(44_000) }
    }

    @After
    fun close() {
        onUi { app.close() }
        scope.cancel()
        deepl.close()
        store.dir.deleteRecursively()
    }

    @Test
    fun showsTheTranslationAndGoesBackToTheOriginal() {
        onUi { app.chooseLanguage(film, "fr") }
        assertTrue("übersetzt nicht", waitFor(10_000) { app.translating == "fr" })
        assertEquals("DeepL", onUi { app.translationVia })
        assertTrue("nichts Übersetztes im Bild: ${onUi { app.player.subtitleText }}", waitFor(20_000) { app.player.subtitleText?.startsWith("DE:Line") == true })
        assertTrue(deepl.requests.toString(), deepl.requests.any { "\"FR\"" in it })
        // Beenden zeigt wieder die Zeilen des Films, die Spur bleibt gewählt.
        onUi { app.endTranslation() }
        assertNull(onUi { app.translating })
        assertTrue("Vorlage fehlt: ${onUi { app.player.subtitleText }}", waitFor(10_000) { app.player.subtitleText?.startsWith("Line") == true })
        assertTrue(onUi { app.player.subtitleTrack } >= 0)
    }

    @Test
    fun switchedOffMeansNoTranslation() {
        store.updateUser { it.copy(subtitleTranslation = de.ayutv.desktop.data.SubtitleTranslation.OFF) }
        onUi { app.chooseLanguage(film, "fr") }
        assertTrue(!waitFor(1_500) { app.translating != null })
        assertTrue(deepl.requests.none { "/translate" in it })
    }
}
