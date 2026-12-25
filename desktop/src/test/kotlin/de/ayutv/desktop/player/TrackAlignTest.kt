package de.ayutv.desktop.player

import de.ayutv.player.dna.engine.Codec
import de.ayutv.player.dna.engine.TextIndex
import de.ayutv.player.dna.engine.Track
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

class TrackAlignTest {
    private val film = 100 * 60_000L

    /** Gesprochene Zeilen eines Films: Beginn in ms, unregelmäßig wie im Leben. */
    private fun talk(seed: Int): List<Long> {
        val random = Random(seed)
        val out = ArrayList<Long>()
        var at = 40_000L
        while (at < film - 60_000) {
            out += at
            at += random.nextLong(1_300, 5_000) + if (random.nextInt(9) == 0) random.nextLong(5_000, 45_000) else 0
        }
        return out
    }

    private fun index(starts: List<Long>, forced: Boolean = false, id: Int = 3): TextIndex = TextIndex.of(
        Track(id, Codec.SRT, "en", null, forced = forced),
        LongArray(starts.size) { starts[it] * 1000 }, LongArray(starts.size) { 2_000_000 }, film * 1000,
    )!!

    @Test
    fun fileOfAnotherCutFitsLineByLine() {
        val lines = talk(1)
        // Eigene Spur in anderer Aufteilung: jede zehnte Zeile fehlt dort. Der Datei fehlt eine Szene (90 s) in der Mitte.
        val own = index(lines.filterIndexed { i, _ -> i % 10 != 4 })
        val cut = film / 2
        val kept = lines.filter { it < cut || it >= cut + 90_000 }
        val file = kept.map { (if (it < cut) it else it - 90_000) - 3_200 }
        val fit = TrackAlign.fit(listOf(own), file)
        assertNotNull(fit)
        assertTrue("passt ${fit!!.percent} %", fit.sure)
        val wrong = file.indices.count { abs(fit.timing!!.toVideo(file[it]) - kept[it]) > 400 }
        assertTrue("$wrong von ${file.size} Zeilen falsch", wrong * 50 < file.size)
    }

    @Test
    fun fileOfAnotherFilmIsRecognised() {
        val fit = TrackAlign.fit(listOf(index(talk(1))), talk(2))
        assertNotNull(fit)
        assertFalse("passt ${fit!!.percent} %", fit.usable || fit.sure)
    }

    @Test
    fun signsAreNoMeasure() {
        val lines = talk(1)
        val signs = index(lines.filterIndexed { i, _ -> i % 12 == 0 }, id = 4)
        assertNull(TrackAlign.fit(emptyList(), lines))
        assertNull(TrackAlign.fit(listOf(signs), lines))
        assertNull(TrackAlign.fit(listOf(index(lines, forced = true)), lines))
        // Neben der vollständigen Spur stören sie nicht.
        assertEquals(true, TrackAlign.fit(listOf(signs, index(lines)), lines)?.sure)
    }

    @Test
    fun foreignPartsAreEnough() {
        val random = Random(5)
        val lines = talk(1).map { it to it + random.nextLong(900, 1_300) }
        val parts = lines.filterIndexed { i, _ -> i in 200..204 || i in 610..613 }
        val texts = listOf(TextIndex.of(
            Track(4, Codec.SRT, "de", null, forced = true),
            LongArray(parts.size) { parts[it].first * 1000 }, LongArray(parts.size) { (parts[it].second - parts[it].first) * 1000 }, film * 1000,
        )!!)
        val file = lines.map { (a, b) -> a - 7_400 to b - 7_400 }
        assertNull(TrackAlign.fit(texts, file.map { it.first }))
        val fit = TrackAlign.sparse(texts, file)?.fit(0L)
        assertNotNull(fit)
        assertEquals(7_400.0, fit!!.timing.offsetMs.toDouble(), 60.0)
        assertNull(TrackAlign.sparse(texts, talk(2).map { it to it + 1_100 })?.fit(0L))
        assertNull(TrackAlign.sparse(emptyList(), file))
    }
}
