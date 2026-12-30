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
    private class Played(val offMs: List<Double>, val silenceMs: Long, val skipped: Int, val stretched: Int, val longest: Double)

    private fun play(times: List<Long>, drift: AudioDrift = AudioDrift()): Played {
        drift.start(times.first(), rate)
        val off = ArrayList<Double>()
        var written = 0L
        var silence = 0L
        var skipped = 0
        var stretched = 0
        var longest = 0.0
        times.forEachIndexed { i, t ->
            val fix = drift.check(t, (i * blockUs / 1000).toLong())
            if (fix < 0) {
                skipped++
                return@forEachIndexed
            }
            if (fix > 0) {
                val n = fix * rate / 1_000_000
                drift.wrote(n.toInt())
                written += n
                silence += fix / 1000
            }
            off += (t - times.first() - written * 1_000_000.0 / rate) / 1000
            val factor = drift.stretch()
            if (factor != 1.0) stretched++
            longest = maxOf(longest, abs(factor - 1))
            val n = Math.round(block * factor).toInt()
            drift.wrote(n)
            written += n
        }
        return Played(off, silence, skipped, stretched, longest)
    }

    private fun steady(count: Int, from: Double = 0.0, step: Double = blockUs) = (0 until count).map { (from + it * step).toLong() }

    private fun seconds(s: Int) = (s * 1_000_000 / blockUs).toInt()

    /** 150 ms Ton fehlen: Bis 0.80.2 lief der Ton danach für immer 150 ms zu früh. */
    @Test
    fun aSmallHoleIsFilled() {
        val n = seconds(20)
        val r = play(steady(n) + steady(n, n * blockUs + 150_000))
        assertTrue("Ton bleibt ${r.offMs.last()} ms neben dem Bild", abs(r.offMs.last()) < 10)
        assertEquals(150.0, r.silenceMs.toDouble(), 15.0)
        // Höchstens ein Viertelsekündchen lang daneben.
        assertTrue("${r.offMs.count { abs(it) > 40 }} Blöcke daneben", r.offMs.count { abs(it) > 40 } <= 10)
    }

    @Test
    fun aSmallRepeatIsSkipped() {
        val n = seconds(20)
        val r = play(steady(n) + steady(n, n * blockUs - 150_000))
        assertTrue("${r.offMs.last()}", abs(r.offMs.last()) < 40)
        assertEquals(7, r.skipped, 2)
    }

    private fun assertEquals(expected: Int, actual: Int, delta: Int) = assertTrue("$actual statt $expected", abs(expected - actual) <= delta)

    /** Viele winzige Lücken (je 20 ms): Zusammen wurde daraus bis zu einer Viertelsekunde Versatz. */
    @Test
    fun manyTinyHolesNeverAddUp() {
        val times = ArrayList<Long>()
        var t = 0.0
        for (i in 0 until seconds(600)) {
            if (i % 200 == 199) t += 20_000
            times += t.toLong()
            t += blockUs
        }
        val r = play(times)
        assertTrue("bis ${r.offMs.maxOf { abs(it) }} ms", r.offMs.all { abs(it) < 70 })
        assertTrue("höchstens 2 % länger: ${r.longest}", r.longest <= 0.0201)
        assertEquals("keine Stille nötig", 0L, r.silenceMs)
    }

    /** Die Zeiten laufen dem Ton langsam weg (0,05 % – nach 10 min 300 ms). */
    @Test
    fun slowlyDriftingTimesAreFollowed() {
        for (error in listOf(1.0005, 0.9995, 1.003, 0.997)) {
            val r = play(steady(seconds(1200), step = blockUs * error))
            assertTrue("Faktor $error: bis ${r.offMs.maxOf { abs(it) }} ms", r.offMs.all { abs(it) < 60 })
            assertEquals("Faktor $error: Stille", 0L, r.silenceMs)
            assertEquals("Faktor $error: ausgelassen", 0, r.skipped)
        }
    }

    /** Saubere Zeiten, auch leicht zitternde: Der Ton wird nie angefasst. */
    @Test
    fun cleanStreamsStayUntouched() {
        val random = java.util.Random(3)
        for (jitter in listOf(0, 5_000, 15_000)) {
            val r = play(steady(seconds(600)).map { it + if (jitter > 0) random.nextInt(2 * jitter) - jitter else 0 })
            assertEquals("Zittern $jitter", 0, r.stretched)
            assertEquals("Zittern $jitter", 0, r.skipped)
            assertEquals("Zittern $jitter", 0L, r.silenceMs)
        }
    }

    /** Eine schlechte Minute (dauernd große Lücken) lässt den Ton danach nicht für immer danebenliegen. */
    @Test
    fun aBadMinuteIsForgiven() {
        val times = ArrayList<Long>()
        var t = 0.0
        for (i in 0 until seconds(400)) {
            // In den ersten 40 s fehlen alle 2 s 400 ms.
            if (i < seconds(40) && i % seconds(2) == seconds(2) - 1) t += 400_000
            times += t.toLong()
            t += blockUs
        }
        val drift = AudioDrift()
        val r = play(times, drift)
        assertFalse(drift.givenUp)
        assertTrue("Ton bleibt ${r.offMs.last()} ms daneben", abs(r.offMs.last()) < 40)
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
