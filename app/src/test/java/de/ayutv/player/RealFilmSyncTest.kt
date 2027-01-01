package de.ayutv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

/**
 * Ausrichtung am Ton an echten Filmen: erkannte Sprache aus „Tears of Steel“ und „Sintel“ gegen ihre Untertitel (nur Zeiten,
 * siehe speech/README.md). Künstliche Sprache wie in [SpeechSyncTest] ist zu einfach – damit bestand auch die alte Auswertung
 * der Lautstärke, die an diesen beiden Filmen keinen einzigen Abschnitt sicher ausrichtete.
 */
class RealFilmSyncTest {
    private class Film(val voice: FloatArray, val cues: List<Pair<Long, Long>>) {
        val durationMs = voice.size * 100L
        /** Wie in einem ganzen Spielfilm: Der gehörte Teil beginnt bei Minute 40, davor und danach stehen weitere Zeilen. */
        fun file(seed: Int) = other(seed, 40).filter { it.second < START - 2_000 } + cues.map { (a, b) -> a + START to b + START } +
            other(seed + 500, 45).map { (a, b) -> a + START + durationMs to b + START + durationMs }

        fun signal(fromS: Int, toS: Int): SpeechSignal {
            val from = (START / 100).toInt()
            val out = FloatArray(from + toS * 10) { Float.NaN }
            for (i in fromS * 10 until minOf(toS * 10, voice.size)) out[from + i] = voice[i]
            return SpeechSignal(out, voice = true)
        }
    }

    private fun load(name: String): Film {
        val voice = javaClass.getResourceAsStream("/speech/$name.voice")!!.use { it.readBytes() }
        val cues = javaClass.getResourceAsStream("/speech/$name.cues")!!.use { String(it.readBytes()) }.trim().lines()
            .map { line -> line.split(' ').let { it[0].toLong() to it[1].toLong() } }
        return Film(FloatArray(voice.size) { (voice[it].toInt() and 0xFF) / 255f }, cues)
    }

    private val tears = load("tos")
    private val sintel = load("sintel")

    private fun shifted(cues: List<Pair<Long, Long>>, ratio: Double, offsetMs: Long) =
        cues.map { (a, b) -> ((a - offsetMs) / ratio).toLong() to ((b - offsetMs) / ratio).toLong() }.filter { it.first >= 0 }

    /** Abweichung an der Stelle [videoMs], wenn die Datei um [offsetMs] daneben lag. */
    private fun error(timing: SubtitleTiming, videoMs: Long, offsetMs: Long, ratio: Double = 1.0) =
        abs(timing.toVideo(((videoMs - offsetMs) / ratio).toLong()) - videoMs)

    @Test
    fun alignsRealFilmsAfterFiveMinutes() {
        for ((film, seed, needed) in listOf(Triple(tears, 1, 85), Triple(sintel, 2, 50))) {
            val file = film.file(seed)
            var found = 0
            var total = 0
            for (start in 0..420 step 60) {
                val end = start + 300
                if (end * 1_000L > film.durationMs) continue
                val signal = film.signal(start, end)
                for (offset in listOf(0L, 20_900L, -7_400L)) {
                    total++
                    val fit = SpeechSync.estimate(signal, shifted(file, 1.0, offset)) ?: continue
                    val off = error(fit.timing, START + (start + 150) * 1_000L, offset)
                    assertTrue("falsch ausgerichtet: $off ms daneben (ab $start s, Versatz $offset)", off <= 600)
                    found++
                }
            }
            assertTrue("nur $found von $total ausgerichtet", found * 100 >= total * needed)
        }
    }

    @Test
    fun findsOtherFrameRate() {
        val ratio = 25.0 / 23.976
        val fit = SpeechSync.estimate(tears.signal(0, 700), shifted(tears.file(1), ratio, 5_000))
        assertTrue("nicht ausgerichtet", fit != null)
        for (s in listOf(100, 400, 650)) assertTrue(error(fit!!.timing, START + s * 1_000L, 5_000, ratio) <= 800)
    }

    @Test
    fun neverAcceptsSubtitlesOfAnotherFilm() {
        // Rückwärts gelesene Zeiten desselben Films: gleiche Dichte und Länge der Zeilen, aber falsch.
        fun mirror(film: Film) = Film(film.voice, film.cues.map { (a, b) -> film.durationMs - b to film.durationMs - a }.sortedBy { it.first }).file(77)
        for ((film, stranger) in listOf(tears to sintel.file(2), sintel to tears.file(1))) {
            val files = listOf(stranger, mirror(tears), mirror(sintel)) + (1..4).map { other(300 + it, 100) }
            var tries = 0
            for (seconds in listOf(60, 120, 240, 420)) for (start in 0..600 step 60) {
                if ((start + seconds) * 1_000L > film.durationMs) continue
                val signal = film.signal(start, start + seconds)
                for (file in files) {
                    tries++
                    assertEquals("fremde Datei angenommen ($seconds s ab $start s)", null, SpeechSync.estimate(signal, file))
                }
            }
            assertTrue(tries > 150)
        }
    }

    @Test
    fun choosesTheRightOneOfSeveralFiles() {
        val others = listOf(sintel.file(2), other(301, 100), other(302, 100), other(303, 100))
        var right = 0
        for (start in 0..420 step 60) {
            val signal = tears.signal(start, start + 300)
            val files = others + listOf(shifted(tears.file(1), 1.0, 12_000))
            val evaluations = files.map { SpeechSync.evaluate(signal, it) }
            val pick = SpeechSync.pickBest(evaluations) ?: SpeechSync.pickFitting(signal, files, evaluations)?.first ?: continue
            assertEquals("falsche Datei gewählt (ab $start s)", 4, pick)
            right++
        }
        assertTrue("nur $right von 8", right >= 7)
    }

    /**
     * Der Testfilm des Gerätetests (SubtitleSearchTest). 31.12.: Die Datei eines anderen Films lag am Ton mit Güte 5,0 und 48 % gerade noch über der
     * Grenze, galt als ausgerichtet und blieb den ganzen Film. Solche Treffer sind vorläufig, und im Vergleich gewinnt die richtige Datei.
     */
    @Test
    fun aNarrowMatchOfAnotherFilmIsNeverFinal() {
        val voice = javaClass.getResourceAsStream("/speech/gesprochen.voice")!!.use { it.readBytes() }
        fun file(name: String) = javaClass.getResourceAsStream("/speech/gesprochen_$name.cues")!!.use { String(it.readBytes()) }.trim().lines()
            .map { line -> line.split(' ').let { it[0].toLong() to it[1].toLong() } }
        val right = file("versatz")
        for ((name, least) in listOf("falsch" to 2, "knapp" to 15)) {
            val wrong = file(name)
            var accepted = 0
            for (seconds in 60..300 step 3) {
                val signal = SpeechSignal(FloatArray(seconds * 10) { (voice[it].toInt() and 0xFF) / 255f }, voice = true)
                val fit = SpeechSync.estimateAt(signal, wrong, 3_000).fit ?: continue
                accepted++
                assertTrue("$name gilt nach $seconds s als sicher: $fit", SpeechSync.marginal(fit))
                val files = listOf(wrong, right)
                assertEquals("$name nach $seconds s", 1, SpeechSync.pickBest(signal, files, files.map { SpeechSync.evaluate(signal, it) }))
                assertTrue("richtige Datei nach $seconds s nur knapp", !SpeechSync.marginal(SpeechSync.estimateAt(signal, right, 3_000).fit!!))
            }
            // Sonst prüft der Test nichts.
            assertTrue("$name: nur $accepted knappe Treffer", accepted >= least)
        }
    }

    /**
     * Mit umgerechneter Bildrate gibt es mehr zufällige Gipfel: Fremde Dateien kamen gemessen bis 8,0 und galten als sicher. Die richtige, auch mit
     * anderer Bildrate, wird es trotzdem.
     */
    @Test
    fun anotherFrameRateNeverMakesAWrongFileFinal() {
        val spoken = Film(
            javaClass.getResourceAsStream("/speech/gesprochen.voice")!!.use { it.readBytes() }.let { v -> FloatArray(v.size) { (v[it].toInt() and 0xFF) / 255f } },
            emptyList(),
        )
        val wrong = javaClass.getResourceAsStream("/speech/gesprochen_falsch.cues")!!.use { String(it.readBytes()) }.trim().lines()
            .map { line -> line.split(' ').let { it[0].toLong() to it[1].toLong() } }
        fun hits(film: Film, file: List<Pair<Long, Long>>): List<SubtitleSync.Fit> = buildList {
            for (start in 0..600 step 60) for (seconds in listOf(60, 90, 120)) {
                if ((start + seconds) * 10 > film.voice.size) continue
                val signal = SpeechSignal(FloatArray((start + seconds) * 10) { if (it < start * 10) Float.NaN else film.voice[it] }, voice = true)
                SpeechSync.trusted(SpeechSync.Local(SpeechSync.estimate(signal, file), signal), file)?.let(::add)
            }
        }
        val ratios = listOf(1.0, 25.0 / 23.976, 23.976 / 25.0)
        val strangers = ratios.flatMap { ratio ->
            hits(tears, shifted(wrong, ratio, 0)) + hits(spoken, shifted(tears.cues, ratio, 0))
        }
        assertTrue("nur ${strangers.size} fremde Treffer", strangers.any { it.votes >= 65 })
        for (fit in strangers) assertTrue("fremde Datei gilt als sicher: $fit", SpeechSync.marginal(fit))
        // Die richtige gilt von selbst als sicher, oder sie gewinnt den Vergleich mit der fremden.
        var alone = 0
        var total = 0
        for (ratio in ratios.drop(1)) for (start in 0..420 step 60) {
            val right = shifted(tears.cues, ratio, 5_000)
            val signal = SpeechSignal(FloatArray((start + 300) * 10) { if (it < start * 10 || it >= tears.voice.size) Float.NaN else tears.voice[it] }, voice = true)
            val fit = SpeechSync.trusted(SpeechSync.Local(SpeechSync.estimate(signal, right), signal), right) ?: continue
            total++
            if (!SpeechSync.marginal(fit)) { alone++; continue }
            val files = listOf(right, shifted(wrong, ratio, 0))
            assertEquals("ab $start s, Faktor $ratio: $fit", 0, SpeechSync.pickBest(signal, files, files.map { SpeechSync.evaluate(signal, it) }))
        }
        assertTrue("$alone von $total sicher", total >= 8 && alone * 2 >= total)
    }

    @Test
    fun followsACutWithoutJumpingBack() {
        // Datei einer längeren Fassung: Ab Minute 5 des Films liegt dort alles 40 s später.
        val cut = START + 300_000
        val file = tears.file(1).map { (a, b) -> if (a < cut) a to b else a + 40_000 to b + 40_000 }
        var followedAt = 0
        for (after in 30..330 step 15) {
            val position = cut + after * 1_000L
            // Wie im Player: alles bisher Gehörte, dazu 25 s Vorrat.
            val fit = SpeechSync.estimateAt(tears.signal(0, 300 + after + 25), file, position).fit ?: continue
            val off = abs(fit.timing.toVideo(position + 40_000) - position)
            if (off <= 600) { if (followedAt == 0) followedAt = after } else assertEquals("nach dem Schnitt wieder zurückgesprungen (nach $after s)", 0, followedAt)
        }
        assertTrue("Schnitt erst nach $followedAt s bemerkt", followedAt in 1..150)
        // Ohne Schnitt ändert die Prüfung der letzten Minuten nichts.
        val whole = tears.signal(0, 600)
        val position = START + 575_000
        assertTrue(error(SpeechSync.estimateAt(whole, tears.file(1), position).fit!!.timing, position, 0) <= 600)
    }

    /** Datei laut Hash genau passend: Der Ton bestätigt sie – oder deckt auf, dass der Hash an der falschen Fassung hängt. */
    @Test
    fun checksHashMatchesAgainstTheSpeech() {
        fun verdict(film: Film, file: List<Pair<Long, Long>>): SpeechRecheck.Verdict {
            val check = SpeechRecheck.HashCheck()
            // Wie im Player: alle 20 s mit allem bisher Gehörten und 25 s Vorrat; die Datei wird unverändert gezeigt.
            for (at in 60..minOf(700, (film.durationMs / 1_000).toInt() - 30) step 20) {
                val position = START + at * 1_000L
                val local = SpeechSync.estimateAt(film.signal(0, at + 25), file, position)
                val off = local.fit?.let { it.timing.toVideo(position) - position } ?: 0L
                check.judge(local, off).takeIf { it != SpeechRecheck.Verdict.OPEN }?.let { return it }
            }
            return SpeechRecheck.Verdict.OPEN
        }
        assertEquals(SpeechRecheck.Verdict.CONFIRMED, verdict(tears, tears.file(1)))
        for (offset in listOf(4_000L, -30_000L, 95_000L)) assertEquals("Versatz $offset", SpeechRecheck.Verdict.WRONG, verdict(tears, shifted(tears.file(1), 1.0, offset)))
        // Wenig Dialog oder gar keine passende Zeile: nie fälschlich verwerfen.
        assertTrue(verdict(sintel, sintel.file(2)) != SpeechRecheck.Verdict.WRONG)
        for (seed in 301..304) assertEquals(SpeechRecheck.Verdict.OPEN, verdict(tears, other(seed, 100)))
    }

    private companion object {
        const val START = 40 * 60_000L

        /** Zeilen eines anderen Films: Gespräche mit kurzen, Szenenwechsel mit langen Pausen. */
        fun other(seed: Int, minutes: Int): List<Pair<Long, Long>> {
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
    }
}
