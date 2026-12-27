package de.ayutv.desktop.translate

import de.ayutv.data.repo.Translator
import de.ayutv.data.translate.GrayImage
import de.ayutv.player.dna.engine.SubtitleImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Collections

/** Mitlesen, vorausübersetzen, zur richtigen Zeit zeigen – mit einem Übersetzer, der sofort antwortet. */
class LiveTranslationTest {
    private class Fake(private val fails: () -> Boolean = { false }) : Translator {
        override val name = "Test"
        val asked: MutableList<String> = Collections.synchronizedList(ArrayList())
        override fun supports(language: String) = true
        override suspend fun translate(texts: List<String>, target: String): List<String> {
            asked += texts
            if (fails()) throw IOException("kein Internet")
            return texts.map { "[$target] $it" }
        }
    }

    private class Kept(val texts: MutableMap<String, String> = HashMap()) : LiveTranslation.Memory {
        override fun lines(): Map<String, String> = texts
        override fun save(lines: Map<String, String>) { texts.putAll(lines) }
        override fun names(): Set<String> = emptySet()
        override fun save(names: Set<String>) {}
    }

    private fun cue(startMs: Long, text: String) = SourceCue(startMs, startMs + 2_000, text, text)

    private fun english(count: Int) = List(count) { cue(it * 4_000L, "This is the line with number $it and you have to read it.") }

    /** Laufen lassen, bis [until] stimmt; danach anhalten (wie beim Schließen des Players). */
    private fun run(translation: LiveTranslation, until: () -> Boolean): Boolean = runBlocking {
        val job = launch(Dispatchers.Default) { translation.run() }
        val ok = withTimeoutOrNull(20_000) { while (!until()) kotlinx.coroutines.delay(10); true } ?: false
        job.cancelAndJoin()
        ok
    }

    private fun live(
        cues: List<SourceCue>, translator: Translator, source: String? = "en", memory: LiveTranslation.Memory? = null, position: () -> Long = { 0 },
        recognize: suspend (GrayImage) -> String = { "" }, onSame: () -> Unit = {}, onFailed: (String) -> Unit = {},
    ) = LiveTranslation("de", source, translator, recognize, { from, max -> cues.filter { it.end >= from }.take(max) }, position, memory, onSame, onFailed)

    @Test
    fun translatesAheadAndShowsInTime() {
        val cues = english(6)
        val fake = Fake()
        val translation = live(cues, fake)
        // Noch nichts übersetzt: die Vorlage, nicht ein leeres Bild.
        assertEquals(LiveTranslation.Shown.Original, translation.shown(cues[0].key, 0, 100))
        assertTrue(run(translation) { cues.all { translation.shown(it.key, 0, 100) is LiveTranslation.Shown.Text } })
        val shown = translation.shown(cues[3].key, 0, 100) as LiveTranslation.Shown.Text
        assertTrue(shown.text, shown.text.startsWith("[de]") && "number 3" in shown.text)
        // Eine Zeile, die gerade erst kam, wartet jetzt kurz auf ihre Übersetzung und erscheint sonst im Original.
        assertEquals(LiveTranslation.Shown.Wait, translation.shown("neu", 10_000, 10_100))
        assertEquals(LiveTranslation.Shown.Original, translation.shown("neu", 10_000, 12_000))
    }

    @Test
    fun repeatedLinesCostNothing() {
        // Videotext schickt dieselbe Zeile mehrmals.
        val cues = List(8) { cue(it * 2_500L, if (it % 2 == 0) "Where have you been all night?" else "I was at the station with him.") }
        val fake = Fake()
        val translation = live(cues, fake)
        assertTrue(run(translation) { cues.all { translation.shown(it.key, 0, 0) is LiveTranslation.Shown.Text } })
        assertEquals(2, fake.asked.size)
    }

    @Test
    fun remembersAFilm() {
        val cues = english(5)
        val kept = Kept()
        val first = live(cues, Fake(), memory = kept)
        assertTrue(run(first) { cues.all { first.shown(it.key, 0, 0) is LiveTranslation.Shown.Text } })
        assertEquals(5, kept.texts.size)
        // Beim zweiten Schauen steht alles sofort da, ohne den Übersetzer zu fragen.
        val fake = Fake()
        val second = live(cues, fake, memory = kept)
        assertTrue(run(second) { cues.all { second.shown(it.key, 0, 0) is LiveTranslation.Shown.Text } })
        assertTrue(fake.asked.isEmpty())
    }

    @Test
    fun recognizesTheLanguageAndStopsWhenItIsAlreadyRight() {
        val german = List(12) { cue(it * 4_000L, "Das ist die Zeile Nummer $it und ich weiß nicht, was du damit willst.") }
        val fake = Fake()
        var same = false
        assertTrue(run(live(german, fake, source = null, onSame = { same = true })) { same })
        assertTrue(fake.asked.isEmpty())
        val translation = live(english(12), Fake(), source = null)
        assertTrue(run(translation) { translation.sourceLanguage == "en" })
    }

    @Test
    fun givesUpWithAReason() {
        val cues = english(40)
        var reason: String? = null
        // Vier Fehler hintereinander mit je 3 s Pause: dann die Vorlage zeigen und sagen, warum.
        assertTrue(run(live(cues, Fake { true }, onFailed = { reason = it })) { reason != null })
        assertEquals("kein Internet", reason)
        // Einmal kurz weg: weiter wie vorher.
        var calls = 0
        reason = null
        val translation = live(cues.take(6), Fake { calls++ == 1 }, onFailed = { reason = it })
        assertTrue(run(translation) { cues.take(6).count { translation.shown(it.key, 0, 0) is LiveTranslation.Shown.Text } == 5 })
        assertNull(reason)
    }

    @Test
    fun readsImagesFirst() {
        // Zwei Zeilen eines Blu-ray-Untertitels als Bilder, die untere zuerst in der Liste.
        fun image(y: Int) = SubtitleImage(0, y, 40, 10, IntArray(400) { 0xFFFFFFFF.toInt() }, 1920, 1080)
        val cue = SourceCue(0, 2_000, "bild:1", null, listOf(image(900), image(800)))
        val music = SourceCue(3_000, 5_000, "bild:2", null, listOf(image(900)))
        val sizes = ArrayList<Int>()
        val translation = live(listOf(cue, music), Fake(), recognize = { sizes += it.height; if (sizes.size == 1) "Hello, my friend." else "♪" })
        assertTrue(run(translation) { sizes.size == 2 && translation.shown("bild:1", 0, 0) is LiveTranslation.Shown.Text })
        assertEquals("[de] Hello, my friend.", (translation.shown("bild:1", 0, 0) as LiveTranslation.Shown.Text).text)
        assertTrue("beide Zeilen in einem Bild: ${sizes[0]}", sizes[0] > sizes[1])
        // Nur Noten: Das Bild bleibt, wie es ist.
        assertEquals(LiveTranslation.Shown.Original, translation.shown("bild:2", 0, 0))
    }
}
