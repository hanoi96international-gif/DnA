package de.ayutv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

/** Ausrichten, wenn der Film nur Einblendungen für fremdsprachige Stellen hat ([SparseAlign]). */
class SparseAlignTest {
    private fun film(seed: Int, minutes: Int = 100): List<Pair<Long, Long>> {
        val random = Random(seed)
        val out = ArrayList<Pair<Long, Long>>()
        var at = random.nextLong(20_000, 90_000)
        while (at < minutes * 60_000L) {
            val length = random.nextLong(900, 4_500)
            out += at to at + length
            at += length + when {
                random.nextDouble() < 0.75 -> random.nextLong(40, 1_500)
                random.nextDouble() < 0.8 -> random.nextLong(1_500, 12_000)
                else -> random.nextLong(12_000, 90_000)
            }
        }
        return out
    }

    /** Fremdsprachige Stellen: [scenes] Szenen mit einigen aufeinanderfolgenden Zeilen. */
    private fun forced(cues: List<Pair<Long, Long>>, count: Int, scenes: Int, random: Random, jitter: Int, durations: Boolean, lost: Double): List<SparseAlign.Shown> {
        val picked = java.util.TreeSet<Int>()
        repeat(scenes) { var i = random.nextInt(cues.size - count); repeat(count / scenes) { picked += i; i += if (random.nextInt(4) == 0) 2 else 1 } }
        return picked.map { cues[it] }.map { (a, b) ->
            // Zeile fehlt in der Datei: irgendwo daneben
            val shift = if (random.nextDouble() < lost) random.nextLong(-9_000, 9_000) else 0L
            fun j() = if (jitter == 0) random.nextLong(-20, 21) else (java.util.Random(random.nextLong()).nextGaussian() * jitter).toLong()
            val s = a + shift + j()
            SparseAlign.Shown(s, if (durations) (b - a + if (jitter == 0) random.nextLong(-20, 21) else random.nextLong(-700, 700)).coerceAtLeast(500) else 0L)
        }
    }

    private fun shifted(cues: List<Pair<Long, Long>>, ratio: Double, offsetMs: Long) =
        cues.map { (a, b) -> ((a - offsetMs) / ratio).toLong() to ((b - offsetMs) / ratio).toLong() }.filter { it.first >= 0 }

    private val start = 40 * 60_000L
    private fun real(name: String): Pair<FloatArray, List<Pair<Long, Long>>> {
        val voice = javaClass.getResourceAsStream("/speech/$name.voice")!!.use { it.readBytes() }
        val cues = javaClass.getResourceAsStream("/speech/$name.cues")!!.use { String(it.readBytes()) }.trim().lines()
            .map { line -> line.split(' ').let { it[0].toLong() to it[1].toLong() } }
        val values = FloatArray(voice.size) { (voice[it].toInt() and 0xFF) / 255f }
        val whole = film(name.length, 40).filter { it.second < start - 2_000 } + cues.map { (a, b) -> a + start to b + start } +
            film(name.length + 500, 45).map { (a, b) -> a + start + voice.size * 100L to b + start + voice.size * 100L }
        return values to whole
    }

    private fun signal(voice: FloatArray, fromS: Int, seconds: Int): SpeechSignal {
        val from = (start / 100).toInt()
        val out = FloatArray(from + (fromS + seconds) * 10) { Float.NaN }
        for (i in fromS * 10 until minOf((fromS + seconds) * 10, voice.size)) out[from + i] = voice[i]
        return SpeechSignal(out, voice = true)
    }

    /** Ergebnis über viele Filme: gefunden, falsch (je Prozent bzw. Anzahl). */
    private fun result(films: Int, fit: (film: Int, random: Random) -> Boolean?): Pair<Int, Int> {
        val all = (0 until films).toList().parallelStream().map { fit(it, Random(it * 31)) }.toList()
        return all.count { it == true } * 100 / films to all.count { it == false }
    }

    private fun right(timing: SubtitleTiming, ratio: Double, offsetMs: Long, position: Long) =
        abs(timing.toVideo(((position - offsetMs) / ratio).toLong()) - position) < 700

    /** Lage der Datei in Film [k]: jede fünfte mit anderer Bildrate, dazu Versatz bis zu einer Minute. */
    private fun case(k: Int) = (if (k % 5 == 0) 25.0 / 23.976 else 1.0) to longArrayOf(0L, 4_300L, -12_000L, 61_000L)[k % 4]

    private fun aligned(films: Int, count: Int, scenes: Int, jitter: Int, lost: Double, durations: Boolean = true) = result(films) { k, random ->
        val cues = film(k)
        val refs = forced(cues, count, scenes, random, jitter, durations, lost)
        val (ratio, offset) = case(k)
        val position = random.nextLong(0, 90 * 60_000L)
        SparseAlign(refs, shifted(cues, ratio, offset)).fit(position)?.let { right(it.timing, ratio, offset, position) }
    }

    @Test
    fun fewLinesAreEnough() {
        // Aus derselben Quelle: vier Zeilen in zwei Szenen, auch wenn von zehn jede dritte in der Datei fehlt.
        val (four, fourWrong) = aligned(120, 4, 2, 0, 0.0)
        assertTrue("4 Zeilen: $four %", four >= 90)
        val (missing, missingWrong) = aligned(120, 10, 3, 0, 0.3)
        assertTrue("10 Zeilen, manche fehlen: $missing %", missing >= 85)
        // Von jemand anderem getippt: einige Zehntel daneben, andere Dauer.
        val (typed, typedWrong) = aligned(120, 10, 3, 250, 0.0)
        assertTrue("10 Zeilen, anders getippt: $typed %", typed >= 80)
        // Ohne Dauer im Verzeichnis.
        val (bare, bareWrong) = aligned(120, 8, 3, 0, 0.0, durations = false)
        assertTrue("8 Zeilen ohne Dauer: $bare %", bare >= 85)
        assertEquals(0, fourWrong + missingWrong + typedWrong + bareWrong)
    }

    @Test
    fun picturesWithGuessedTimes() {
        // Bild-Untertitel ohne Dauer im Verzeichnis: Dort steht auch jedes Ausblenden, und manches gilt als Einblendung.
        val (found, wrong) = result(120) { k, random ->
            val cues = film(k)
            val (ratio, offset) = case(k)
            val refs = forced(cues, 10, 3, random, 0, true, 0.0).flatMap { listOf(it, SparseAlign.Shown(it.start + it.duration, random.nextLong(200, 6_000))) }
            SparseAlign(refs, shifted(cues, ratio, offset)).fit(0L)?.let { right(it.timing, ratio, offset, 0L) }
        }
        assertTrue("$found %", found >= 85)
        assertEquals(0, wrong)
    }

    @Test
    fun foreignFilesAreNotTaken() {
        for ((count, jitter) in listOf(3 to 0, 4 to 0, 8 to 250, 40 to 250)) {
            val (_, taken) = result(700) { k, random ->
                val refs = forced(film(k), count, 2, random, jitter, k % 2 == 0, 0.0)
                SparseAlign(refs, film(k + 50_000)).fit(random.nextLong(0, 5_000_000))?.let { false }
            }
            assertTrue("$count Zeilen: $taken von 700 falsch übernommen", taken <= 1)
        }
    }

    @Test
    fun rightFileWithoutTheseLines() {
        // Die Datei gehört zum Film, übersetzt aber gerade die fremdsprachigen Stellen nicht: lieber nichts als etwas Falsches.
        val (_, wrong) = result(300) { k, random ->
            val cues = film(k)
            val refs = forced(cues, 8, 3, random, 0, true, 0.0)
            val file = cues.filter { cue -> refs.none { abs(it.start - cue.first) < 200 } }
            SparseAlign(refs, file).fit(0L)?.let { right(it.timing, 1.0, 0L, 0L) }
        }
        assertEquals(0, wrong)
    }

    @Test
    fun soundHelpsWhenLinesAreTooFew() {
        val (voice, cues) = real("tos")
        var alone = 0
        var together = 0
        var soundOnly = 0
        val starts = (0..600 step 40).filter { (it + 90) * 10 <= voice.size }
        for ((k, from) in starts.withIndex()) {
            val offset = longArrayOf(4_300L, -12_000L, 25_000L)[k % 3]
            val file = shifted(cues, 1.0, offset)
            val sound = signal(voice, from, 90)
            val position = start + from * 1_000L
            val align = SparseAlign(forced(cues, 6, 2, Random(k), 250, true, 0.0), file)
            if (align.fit(position) != null) alone++
            if (SpeechSync.estimate(sound, file) != null) soundOnly++
            align.fit(position, SpeechSync.voiceScores(sound, file, 15))?.let {
                assertTrue("Versatz $offset: ${it.timing}", right(it.timing, 1.0, offset, position))
                together++
            }
            // Der Ton hilft einer fremden Datei nicht.
            val stranger = film(9_000 + k)
            assertNull(SparseAlign(forced(cues, 3, 1, Random(k), 0, true, 0.0), stranger).fit(position, SpeechSync.voiceScores(sound, stranger, 15)))
        }
        assertTrue("zusammen $together, nur Einblendungen $alone, nur Ton $soundOnly von ${starts.size}", together * 10 >= starts.size * 7 && together > alone && together > soundOnly)
    }

    @Test
    fun tooFewLinesAreNoHint() {
        val cues = film(1)
        assertFalse(SparseAlign(emptyList(), cues).usable)
        assertFalse(SparseAlign(listOf(SparseAlign.Shown(cues[5].first)), cues).usable)
        assertNull(SparseAlign(cues.take(1).map { SparseAlign.Shown(it.first) }, cues).fit(0L))
    }

    @Test
    fun everySpotCountsOnce() {
        val german = listOf(1_000L, 2_200L, 60_000L).map { SparseAlign.Shown(it, 1_000) }
        val english = listOf(1_300L, 90_000L).map { SparseAlign.Shown(it, 900) }
        assertEquals(listOf(1_000L, 2_200L, 60_000L, 90_000L), SparseAlign.merge(listOf(english, german)).map { it.start })
    }
}
