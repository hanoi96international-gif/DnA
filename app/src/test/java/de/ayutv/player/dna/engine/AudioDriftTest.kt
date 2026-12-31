package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/** Bleiben Bild und Ton zusammen, wenn im Strom Ton fehlt, doppelt kommt oder seine Zeiten langsam weglaufen? */
class AudioDriftTest {
    private val rate = 44_100
    private val block = 1024
    private val blockUs = block * 1_000_000.0 / rate

    /** Wie weit jeder gespielte Block neben seiner Zeit liegt (ms, + = Ton voraus), und was dazwischen geschah. */
    private class Played(val offMs: List<Double>, val silenceMs: Double, val cutMs: Double, val stretched: List<Int>, val longest: Double)

    /**
     * Spielt [times] wie die Ton-Schleife: Der Decoder hält drei Pakete zurück, dahinter liegen [queue] im Vorrat. [real]: wohin die Pakete
     * wirklich gehören (ihre Zeiten schwanken vielleicht darum).
     */
    private fun play(times: List<Long>, drift: AudioDrift = AudioDrift(), queue: Int = 40, real: List<Long> = times): Played {
        val ahead = SoundAhead()
        val dur = 1024 * 1_000_000L / rate
        val off = ArrayList<Double>()
        var written = 0L
        var silence = 0L
        var cut = 0L
        val stretched = ArrayList<Int>()
        var longest = 0.0
        var startUs = 0L
        times.forEachIndexed { i, t ->
            for (k in (if (i == 0) 0 else i + 3)..i + 3) if (k < times.size) ahead.take(times[k], dur)
            for (k in i + 4 until minOf(times.size, i + 4 + queue)) if (!ahead.coming(times[k], dur)) break
            if (i == 0) startUs = drift.start(t, rate, ahead)
            val fix = drift.check(t, (i * blockUs / 1000).toLong(), ahead)
            var frames = block
            if (fix < 0) {
                val n = minOf(block.toLong(), -fix * rate / 1_000_000).toInt()
                frames -= n
                cut += n
                if (frames == 0) return@forEachIndexed
            }
            if (fix > 0) {
                val n = fix * rate / 1_000_000
                drift.wrote(n.toInt())
                written += n
                silence += n
            }
            off += (real[i] + (block - frames) * 1_000_000.0 / rate - startUs - written * 1_000_000.0 / rate) / 1000
            val factor = drift.stretch()
            if (factor != 1.0) stretched += i
            longest = maxOf(longest, abs(factor - 1))
            val n = Math.round(frames * factor).toInt()
            drift.wrote(n)
            written += n
        }
        return Played(off, silence * 1000.0 / rate, cut * 1000.0 / rate, stretched, longest)
    }

    private fun Played.worst() = offMs.maxOf { abs(it) }

    private fun steady(count: Int, from: Double = 0.0, step: Double = blockUs) = (0 until count).map { (from + it * step).toLong() }

    private fun seconds(s: Int) = (s * 1_000_000 / blockUs).toInt()

    /** Bis 0.80.2 lief der Ton nach einer Lücke für immer zu früh, bis 0.80.5 noch 0,2 s lang. Jetzt liegt kein einziger Block daneben. */
    @Test
    fun aHoleIsFilledWhereItIs() {
        val n = seconds(20)
        for (missing in listOf(6, 23, 46, 150, 400, 2_000)) {
            val r = play(steady(n) + steady(n, n * blockUs + missing * 1_000))
            assertTrue("$missing ms fehlen: bis ${r.worst()} ms daneben", r.worst() < 1)
            assertEquals("$missing ms", missing.toDouble(), r.silenceMs, 1.0)
            assertTrue("gestreckt", r.stretched.isEmpty())
        }
    }

    /** Doppelter Ton wird auf die Probe genau herausgeschnitten, nicht nur in ganzen Blöcken. */
    @Test
    fun aRepeatIsCutOut() {
        val n = seconds(20)
        for (twice in listOf(8, 23, 150, 1_000)) {
            val r = play(steady(n) + steady(n, n * blockUs - twice * 1_000))
            assertTrue("$twice ms doppelt: bis ${r.worst()} ms daneben", r.worst() < 1.1)
            assertEquals("$twice ms", twice.toDouble(), r.cutMs, 1.1)
            assertEquals(0.0, r.silenceMs, 0.0)
        }
    }

    /** Live an der Kante: Im Vorrat liegt nichts, was die Lücke bestätigt. Dann ein paar Blöcke später. */
    @Test
    fun withoutSupplyAHoleIsFilledSoon() {
        val n = seconds(20)
        val r = play(steady(n) + steady(n, n * blockUs + 150_000), queue = 0)
        assertTrue("Ton bleibt ${r.offMs.last()} ms neben dem Bild", abs(r.offMs.last()) < 5)
        assertTrue("${r.offMs.count { abs(it) > 10 }} Blöcke daneben", r.offMs.count { abs(it) > 10 } <= 5)
    }

    /** Schlechter Empfang: Alle zwei Sekunden fehlt ein Rahmen, manchmal zwei kurz nacheinander. */
    @Test
    fun lostFramesNeverAddUp() {
        val times = ArrayList<Long>()
        for (i in 0 until seconds(600)) if (i % 97 != 50 && i % 970 != 53) times += (i * blockUs).toLong()
        val r = play(times)
        assertTrue("bis ${r.worst()} ms", r.worst() < 10)
    }

    /** Ganz schlechter Empfang: Jede halbe Sekunde fehlt etwas. Bis 0.80.5 gab die App nach 40 Lücken auf, der Ton lief davon. */
    @Test
    fun evenVeryManyLostFramesNeverAddUp() {
        val drift = AudioDrift()
        val r = play((0 until seconds(300)).filter { it % 22 != 9 }.map { (it * blockUs).toLong() }, drift)
        assertFalse(drift.givenUp)
        assertTrue("bis ${r.worst()} ms", r.worst() < 10)
    }

    /** Die Zeiten springen alle paar Pakete um 15 ms hin und her, der Ton ist ganz: nicht dauernd Stille und Schnitte. */
    @Test
    fun timesThatSwingInPiecesAreNotHoles() {
        val real = steady(seconds(300))
        val r = play(real.mapIndexed { i, t -> t + if (i / 20 % 2 == 0) 0 else 15_000 }, real = real)
        assertTrue("${r.silenceMs} ms Stille", r.silenceMs <= 5 * 6 * 15)
        assertTrue("${r.cutMs} ms geschnitten", r.cutMs <= 5 * 6 * 15)
    }

    /** Viele winzige Lücken, jede für sich zu klein, um sie zu erkennen: Zusammen wurde daraus bis zu einer Viertelsekunde Versatz. */
    @Test
    fun manyTinyHolesNeverAddUp() {
        val times = ArrayList<Long>()
        var t = 0.0
        for (i in 0 until seconds(600)) {
            if (i % 200 == 199) t += 4_000
            times += t.toLong()
            t += blockUs
        }
        val r = play(times)
        assertTrue("bis ${r.worst()} ms", r.worst() < 10)
        assertTrue("höchstens 2 % länger: ${r.longest}", r.longest <= 0.0201)
        assertEquals("keine Stille nötig", 0.0, r.silenceMs, 0.0)
    }

    /** Die Zeiten laufen dem Ton langsam weg (0,05 % sind nach 10 min 300 ms). */
    @Test
    fun slowlyDriftingTimesAreFollowed() {
        for (error in listOf(1.0005, 0.9995, 1.001, 0.999, 1.003, 0.997, 1.005, 0.995)) {
            val r = play(steady(seconds(1200), step = blockUs * error))
            assertTrue("Faktor $error: bis ${r.worst()} ms", r.worst() < 10)
            assertTrue("Faktor $error: ${r.longest}", r.longest < 0.0101)
            assertEquals("Faktor $error: Stille", 0.0, r.silenceMs, 0.0)
            assertEquals("Faktor $error: ausgelassen", 0.0, r.cutMs, 0.0)
        }
    }

    /** Saubere Zeiten, auch zitternde: Der Ton wird nicht angefasst, und es zählt die Mitte. */
    @Test
    fun cleanStreamsStayUntouched() {
        for (seed in 1L..8L) for (jitter in listOf(0, 500, 5_000, 15_000)) {
            val random = java.util.Random(seed)
            val real = steady(seconds(300))
            val r = play(real.map { it + if (jitter > 0) random.nextInt(2 * jitter) - jitter else 0 }, real = real)
            assertEquals("Zittern $jitter", 0.0, r.cutMs, 0.0)
            assertEquals("Zittern $jitter", 0.0, r.silenceMs, 0.0)
            // Nur der allererste Block kann danebenliegen, das gleicht sich am Anfang aus. Bei ±15 ms steht die Mitte selbst nicht so genau fest:
            // Dort darf es in fünf Minuten einmal für einen Augenblick nachrücken.
            val later = r.stretched.count { it >= seconds(8) }
            assertTrue("Zittern $jitter: $later Blöcke gestreckt", later <= if (jitter < 15_000) 0 else 120)
            assertTrue("Zittern $jitter: danach ${r.offMs.drop(seconds(8)).maxOf { abs(it) }} ms", r.offMs.drop(seconds(8)).all { abs(it) < 10 })
        }
    }

    /** Einzelne Pakete mit falscher Zeit sind keine Lücke. */
    @Test
    fun singleWrongTimesChangeNothing() {
        val real = steady(seconds(60))
        val r = play(real.mapIndexed { i, t -> if (i % 50 == 20) t + 40_000 else if (i % 50 == 40) t - 30_000 else t }, real = real)
        assertEquals(0.0, r.silenceMs, 0.0)
        assertEquals(0.0, r.cutMs, 0.0)
        assertTrue("${r.worst()}", r.worst() < 5)
    }

    /** Eine Lücke in einem Strom, dessen Zeiten zittern. */
    @Test
    fun aHoleIsFoundInAShakyStream() {
        val random = java.util.Random(5)
        val n = seconds(20)
        val real = steady(n) + steady(n, n * blockUs + 120_000)
        val r = play(real.map { it + random.nextInt(6_000) - 3_000 }, real = real)
        assertTrue("bis ${r.worst()} ms", r.worst() < 10)
        assertEquals(120.0, r.silenceMs, 6.0)
    }

    /** Eine schlechte Minute (dauernd große Lücken) lässt den Ton danach nicht für immer danebenliegen. */
    @Test
    fun aBadMinuteIsForgiven() {
        val times = ArrayList<Long>()
        var t = 0.0
        for (i in 0 until seconds(400)) {
            // In den ersten 40 s fehlen alle halben Sekunden 400 ms.
            if (i < seconds(40) && i % (seconds(1) / 2) == 5) t += 400_000
            times += t.toLong()
            t += blockUs
        }
        val drift = AudioDrift()
        val r = play(times, drift)
        assertFalse(drift.givenUp)
        assertTrue("Ton bleibt ${r.offMs.last()} ms daneben", abs(r.offMs.last()) < 10)
    }

    // ---------------------------------------------------------------- unhörbar strecken

    private fun sine(frames: Int, channels: Int, from: Int = 0): ByteBuffer {
        val b = ByteBuffer.allocate(frames * channels * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) for (ch in 0 until channels) b.putShort((sin(2 * PI * 1_000 * (from + i) / rate) * 20_000 * if (ch == 0) 1 else -1).toInt().toShort())
        b.flip()
        return b
    }

    @Test
    fun stretchedSoundStaysSmooth() {
        for (channels in 1..2) for (factor in listOf(1.02, 1.004, 0.98)) {
            val stretch = PcmStretch()
            val left = ArrayList<Short>()
            val blocks = 100
            for (n in 0 until blocks) {
                val out = stretch.apply(sine(block, channels, n * block), channels, factor).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                while (out.hasRemaining()) {
                    left += out.get()
                    if (channels == 2) assertEquals("Kanäle vertauscht", -left.last().toDouble(), out.get().toDouble(), 2.0)
                }
            }
            assertEquals("Länge bei $factor", blocks * block * factor, left.size.toDouble(), 6.0)
            // Ein glatter Ton von 1000 Hz ändert sich von Probe zu Probe höchstens um 2π·1000/44100 seiner Höhe: kein Knacken an den Nähten.
            val most = 20_000 * 2 * PI * 1_000 / rate / factor * 1.02
            val worst = left.zipWithNext { a, b -> abs(b - a) }.max()
            assertTrue("Knacken bei $factor, $channels Kanäle: Sprung $worst statt höchstens $most", worst <= most)
            assertTrue("zu leise", left.max() > 19_500)
        }
    }

    @Test
    fun stretchingStartsAndEndsWithoutAClick() {
        val stretch = PcmStretch()
        val all = ArrayList<Short>()
        fun add(b: ByteBuffer) = b.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().let { while (it.hasRemaining()) all += it.get() }
        add(sine(block, 1, 0))
        for (n in 1..5) add(stretch.apply(sine(block, 1, n * block), 1, 1.02))
        add(sine(block, 1, 6 * block))
        val worst = all.zipWithNext { a, b -> abs(b - a) }.max()
        assertTrue("Sprung $worst", worst < 20_000 * 2 * PI * 1_000 / rate * 3.2)
    }
}
