package de.ayutv.player

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import de.ayutv.data.AudioMode
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin
import kotlin.random.Random

/** Die Schritte auf dem Ton-Faden rechnen seit 0.81.0 am Stück statt Probe für Probe. Herauskommen muss genau dasselbe. */
class SoundTapsTest {
    /** Lautstärke je 100 ms, gerechnet wie bis 0.80.5: jede Probe einzeln durch beide Filter. */
    private fun levelsBefore(samples: FloatArray, rate: Int, bins: Int): FloatArray {
        class Filter(f: Double, low: Boolean) {
            val w = 2 * PI * f / rate
            val alpha = sin(w) / (2 * 0.7071)
            val a0 = 1 + alpha
            val b0 = (if (low) (1 - cos(w)) / 2 else (1 + cos(w)) / 2) / a0
            val b1 = (if (low) 1 - cos(w) else -(1 + cos(w))) / a0
            val a1 = -2 * cos(w) / a0
            val a2 = (1 - alpha) / a0
            var x1 = 0.0; var x2 = 0.0; var y1 = 0.0; var y2 = 0.0
            fun process(x: Double): Double {
                val y = b0 * x + b1 * x1 + b0 * x2 - a1 * y1 - a2 * y2
                x2 = x1; x1 = x; y2 = y1; y1 = y
                return y
            }
        }
        val hp = Filter(300.0, low = false)
        val lp = Filter(3000.0, low = true)
        val sum = DoubleArray(bins)
        val frames = IntArray(bins)
        val size = rate / 100
        for (frame in 0 until samples.size / size) {
            var energy = 0.0
            for (k in 0 until size) lp.process(hp.process(samples[frame * size + k].toDouble())).let { energy += it * it }
            val bin = (frame.toLong() * size * 1000 / rate / 100).toInt()
            if (bin < bins) {
                sum[bin] += ln(energy / size + 1e-10)
                frames[bin]++
            }
        }
        return FloatArray(bins) { (sum[it] / frames[it]).toFloat() }
    }

    @Test
    fun loudnessIsTheSameInPiecesOfAnySize() {
        for (rate in listOf(48_000, 44_100)) {
            val r = Random(3)
            val samples = FloatArray(rate * 4) { (sin(it * 0.05) * 0.3 + r.nextDouble(-0.4, 0.4)).toFloat() }
            val want = levelsBefore(samples, rate, 39)
            for (piece in listOf(1, 40, 480, 960, 1021, 5000)) {
                val activity = SpeechActivity()
                activity.restart(0, rate)
                for (at in samples.indices step piece) {
                    val part = samples.copyOfRange(at, minOf(at + piece, samples.size))
                    activity.add(part, part.size)
                }
                val got = activity.levels(0, 3_900)
                assertTrue("$rate Hz in Stücken von $piece: ${want.toList()} / ${got.toList()}", want.indices.all { abs(want[it] - got[it]) < 1e-5f })
            }
        }
    }

    private fun pcm16(samples: ShortArray): ByteBuffer =
        ByteBuffer.allocate(samples.size * 2).order(ByteOrder.nativeOrder()).also { b -> samples.forEach { b.putShort(it) }; b.flip() }

    private fun shorts(b: ByteBuffer): ShortArray = b.order(ByteOrder.nativeOrder()).asShortBuffer().let { s -> ShortArray(s.remaining()) { s.get() } }

    @Test
    fun theTapHearsTheVoiceAndPassesTheSoundOn() {
        for (channels in listOf(1, 2, 3, 6, 8)) {
            val r = Random(channels)
            val rate = 48_000
            val all = ShortArray(rate * 2 * channels) { r.nextInt(-20_000, 20_000).toShort() }
            // Was gehört werden soll: der Center, sonst die Mitte aus links und rechts.
            val voice = FloatArray(rate * 2) {
                val at = it * channels
                when {
                    channels == 3 || channels >= 6 -> all[at + 2] / 32768f
                    channels == 2 -> (all[at] / 32768f + all[at + 1] / 32768f) * 0.5f
                    else -> all[at] / 32768f
                }
            }
            val want = SpeechActivity().also { it.restart(0, rate); it.add(voice, voice.size) }.levels(0, 1_900)
            val activity = SpeechActivity()
            val tap = SpeechTapProcessor(activity)
            tap.configure(AudioProcessor.AudioFormat(rate, channels, C.ENCODING_PCM_16BIT))
            tap.flush(AudioProcessor.StreamMetadata.DEFAULT)
            for (at in all.indices step 960 * channels) {
                val piece = all.copyOfRange(at, at + 960 * channels)
                val input = pcm16(piece)
                tap.queueInput(input)
                assertEquals("verbraucht", 0, input.remaining())
                assertArrayEquals("$channels Kanäle: Ton unverändert", piece, shorts(tap.output))
            }
            assertArrayEquals("$channels Kanäle", want, activity.levels(0, 1_900), 0f)
        }
    }

    @Test
    fun theLoudnessStepWorksOnEveryPieceAlike() {
        val r = Random(9)
        val all = ShortArray(48_000 * 2) { r.nextInt(-3_000, 3_000).toShort() }
        val want = FloatArray(all.size) { all[it] / 32768f }
        val step = 960 * 2
        AudioEnhance().also { it.mode = AudioMode.NIGHT }.let { e ->
            for (at in want.indices step step) {
                val piece = want.copyOfRange(at, at + step)
                e.process(piece, 960, 2, 48_000)
                piece.copyInto(want, at)
            }
        }
        val processor = AudioEnhanceProcessor(AudioEnhance().also { it.mode = AudioMode.NIGHT })
        processor.configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT))
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)
        for (at in all.indices step step) {
            val input = pcm16(all.copyOfRange(at, at + step))
            processor.queueInput(input)
            assertEquals("verbraucht", 0, input.remaining())
            val out = shorts(processor.output)
            assertEquals(step, out.size)
            for (i in out.indices) assertEquals((want[at + i] * 32767f).coerceIn(-32768f, 32767f).toInt().toShort(), out[i])
        }
    }
}
