package de.ayutv.desktop.ui

import de.ayutv.data.security.SealedStore
import de.ayutv.data.security.writeSealed
import de.ayutv.desktop.data.Store
import de.ayutv.desktop.data.Sync
import de.ayutv.desktop.data.TimingMark
import de.ayutv.desktop.player.SubtitleFiles
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.swing.Swing
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import javax.swing.SwingUtilities
import kotlin.math.abs
import kotlin.random.Random

/** Untertitel laden wie im Player (Taste L), mit einem Film, der eigene Untertitel hat. Die Dateien liegen schon im Speicher der App. */
class SubtitleLoadTest {
    private val store = Store(Files.createTempDirectory("dna-untertitel").toFile())
    private val scope = CoroutineScope(SupervisorJob() + kotlinx.coroutines.Dispatchers.Swing)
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

    /** Film öffnen; liefert die Zeiten seiner eigenen Zeilen (ms). */
    private fun open(): List<Long> {
        onUi {
            app = AppState(store, Sync(store), scope)
            app.player.muted = true
            app.play(film)
        }
        assertTrue("Film startet nicht: ${onUi { app.player.error }}", waitFor(20_000) { app.player.textIndexes.isNotEmpty() })
        return app.player.textIndexes.first { it.sure }.startsUs.map { it / 1000 }
    }

    /** Datei Nr. [number] der Suche, schon geladen: Zeile k heißt „Zeile k“ und beginnt bei [starts]. */
    private fun cached(number: Int, starts: List<Long>, name: String = "Zeile") {
        val dir = File(store.dir, "subtitles").apply { mkdirs() }
        File(dir, "$FILE.de${if (number > 0) ".$number" else ""}.srt").writeSealed(
            starts.withIndex().filter { it.value >= 0 }.joinToString("\n") { (i, at) ->
                "${i + 1}\n${SubtitleFiles.formatMs(at)} --> ${SubtitleFiles.formatMs(at + 1_200)}\n$name $i\n"
            },
        )
    }

    /** Im Namen der Datei steht nicht, um welchen Film es geht. */
    private val FILE get() = SealedStore.files.hiddenName("test_1")

    private fun checkShown(lines: List<Long>, name: String = "Zeile") {
        val shown = onUi { app.subtitleCues }
        val right = shown.count { (at, text) -> text.startsWith("$name ") && abs(at - lines[text.substringAfterLast(' ').toInt()]) <= 300 }
        assertTrue("$right von ${shown.size} Zeilen richtig", shown.size > 40 && right >= shown.size * 95 / 100)
    }

    @After
    fun close() {
        onUi { app.close() }
        scope.cancel()
        store.dir.deleteRecursively()
    }

    @Test
    fun alignsAtOnceToTheFilmsOwnSubtitles() {
        val lines = open()
        cached(0, lines.map { it - 1_700 })
        val started = System.currentTimeMillis()
        onUi { app.loadSubtitles(film, "de") }
        assertTrue("nicht ausgerichtet: ${onUi { app.subtitleSync }}", waitFor(10_000) { app.subtitleSync?.startsWith("An den Untertiteln") == true })
        val ms = System.currentTimeMillis() - started
        assertTrue("erst nach $ms ms", ms < 5_000)
        checkShown(lines)
        // Für den Ton des Films muss er dafür nicht neu starten.
        assertEquals(false, onUi { app.player.tapAudio })
        assertEquals(TimingMark(1.0, 1_700, "de", 0), store.user.value.subtitleTimings[film.key]?.let { it.copy(offsetMs = (it.offsetMs + 50) / 100 * 100) })
    }

    @Test
    fun fileOfAnotherFilmIsReplacedAtOnce() {
        val lines = open()
        val random = Random(5)
        var at = 2_000L
        cached(0, lines.map { at.also { at += random.nextLong(1_500, 9_000) } }, "Falsch")
        cached(1, lines.map { it + 2_400 })
        onUi { app.loadSubtitles(film, "de") }
        assertTrue("nicht ausgerichtet: ${onUi { app.subtitleSync }}", waitFor(10_000) { app.subtitleSync?.startsWith("An den Untertiteln") == true })
        checkShown(lines)
        assertEquals(1, store.user.value.subtitleTimings[film.key]?.variant)
        // Beim nächsten Mal gleich die richtige.
        onUi { app.subtitlesOff() }
        File(store.dir, "subtitles/$FILE.de.srt").delete()
        onUi { app.loadSubtitles(film, "de") }
        assertTrue(waitFor(10_000) { app.shownSubtitle == "de" })
        checkShown(lines)
    }
}
