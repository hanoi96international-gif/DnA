package de.ayutv.desktop.player

import de.ayutv.player.SpeechSignal
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Der Testfilm des Gerätetests (speech/README.md der App): die passende Datei liegt 9 s daneben, die anderen gehören zu einem anderen Film. */
class SoundCompareTest {
    private val dir = File("../app/src/test/resources/speech")
    private val voice = File(dir, "gesprochen.voice").readBytes()
    private fun cues(name: String) = File(dir, "gesprochen_$name.cues").readText().trim().lines().map { line -> line.split(' ').let { it[0].toLong() to it[1].toLong() } }
    private fun heard(seconds: Int) = SpeechSignal(FloatArray(seconds * 10) { (voice[it].toInt() and 0xFF) / 255f }, voice = true)

    private class Run(val pick: SoundCompare.Pick<String>?, val after: Int, val loaded: List<Int>)

    private fun play(mine: String, others: List<String>, limit: Int = 2): Run = runBlocking {
        val loaded = ArrayList<Int>()
        val compare = SoundCompare<String>(cues(mine), limit, ::cues) { number -> loaded += number; others.getOrNull(number - 1) }
        for (seconds in 45..300 step 5) if (compare.due(seconds)) compare.round(seconds, heard(seconds))?.let { return@runBlocking Run(it, seconds, loaded) }
        Run(null, 300, loaded)
    }

    @Test
    fun theFileOfAnotherFilmIsReplaced() {
        for (wrong in listOf("falsch", "knapp")) for (others in listOf(listOf("versatz"), listOf("falsch", "versatz"))) {
            val run = play(wrong, others)
            val pick = assertNotNull(run.pick, "$wrong bleibt trotz $others")
            assertEquals("versatz", pick.file)
            assertEquals(others.size, pick.number)
            assertTrue(run.after <= 180, "erst nach ${run.after} s")
            // Wo die App die Datei allein hinlegt, liegt sie auch hier.
            val alone = assertNotNull(de.ayutv.player.SpeechSync.estimate(heard(300), cues("versatz"))).timing
            assertTrue(abs(pick.timing.toVideo(60_000) - alone.toVideo(60_000)) < 600, "${pick.timing} statt $alone")
        }
    }

    /** Die geladene war doch die richtige: Sie bleibt. */
    @Test
    fun theRightFileStays() {
        val run = play("versatz", listOf("falsch", "knapp"))
        val pick = assertNotNull(run.pick)
        assertNull(pick.file)
        assertEquals(0, pick.number)
    }

    /** Gibt es keine weitere, wird nicht bei jeder Runde neu gefragt: Jede Anfrage zählt beim Anbieter der Untertitel. */
    @Test
    fun asksOnlyOnceWhenThereIsNoOther() {
        val run = play("falsch", emptyList())
        assertNull(run.pick)
        assertEquals(listOf(1), run.loaded)
        assertEquals(listOf(1), play("falsch", listOf("knapp"), limit = 1).loaded)
    }
}
