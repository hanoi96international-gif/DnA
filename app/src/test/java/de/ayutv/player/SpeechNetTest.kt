package de.ayutv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** Das selbst gerechnete Netz gegen die Werte des Originalmodells (Silero VAD mit ONNX Runtime), an echtem Filmton. */
class SpeechNetTest {
    private fun resource(name: String) = javaClass.getResourceAsStream("/speech/$name")!!.use { it.readBytes() }

    private val pcm: FloatArray = resource("snippet.s16").let { b -> FloatArray(b.size / 2) { ((b[2 * it + 1].toInt() shl 8) or (b[2 * it].toInt() and 0xFF)) / 32768f } }
    private val expected: List<Float> = String(resource("snippet.expected")).trim().lines().map { it.toFloat() }

    private fun run(net: SpeechNet): List<Float> {
        val block = FloatArray(SpeechNet.FRAME)
        return expected.indices.map { i ->
            System.arraycopy(pcm, i * SpeechNet.FRAME, block, 0, SpeechNet.FRAME)
            net.process(block)
        }
    }

    @Test
    fun matchesTheOriginalModel() {
        val net = SpeechNet.create()!!
        val first = run(net)
        for (i in expected.indices) assertEquals("Block $i", expected[i], first[i], 0.01f)
        // Nach dem Zurücksetzen (Spulen) wieder genau dasselbe, ohne Rest vom vorigen Stück.
        net.reset()
        assertEquals(first, run(net))
    }

    @Test
    fun findsSpeechInSoundOfAnyRateAndLoudness() {
        fun voice(rate: Int, gain: Float): FloatArray {
            val activity = SpeechActivity(maxMinutes = 3, detector = SpeechNet::create)
            activity.restart(60_000, rate)
            val sound = FloatArray((pcm.size.toLong() * rate / 16_000).toInt()) { i ->
                val at = i * 16_000.0 / rate
                val k = at.toInt().coerceAtMost(pcm.size - 2)
                gain * (pcm[k] + (pcm[k + 1] - pcm[k]) * (at - k).toFloat())
            }
            // In ungleichen Häppchen wie vom Decoder.
            var from = 0
            var size = 700
            while (from < sound.size) {
                val n = minOf(size, sound.size - from)
                activity.add(sound.copyOfRange(from, from + n), n)
                from += n
                size = if (size == 700) 1_152 else 700
            }
            // Für die Ausrichtung zu kurz: signal() nimmt dann die Lautstärke. Hier zählt der Rohwert.
            return activity.voice(60_000, 60_000 + pcm.size / 16L)
        }
        val reference = voice(16_000, 1f)
        assertEquals(pcm.size / 1_600, reference.size)
        assertTrue(reference.count { it > 0.5f } in 25..45)
        for ((rate, gain) in listOf(48_000 to 1f, 44_100 to 0.3f, 8_000 to 1f, 48_000 to 0.05f)) {
            val other = voice(rate, gain)
            val same = other.indices.count { (other[it] > 0.5f) == (reference[it] > 0.5f) || abs(other[it] - reference[it]) < 0.2f }
            assertTrue("$rate Hz, Pegel $gain: nur $same von ${other.size} gleich", same >= other.size * 85 / 100)
        }
    }

    @Test
    fun noiseAndTonesAreNotSpeech() {
        val random = kotlin.random.Random(4)
        val net = SpeechNet.create()!!
        val noise = FloatArray(SpeechNet.FRAME)
        var loud = 0
        repeat(200) { block ->
            for (i in noise.indices) noise[i] = if (block < 100) (random.nextFloat() - 0.5f) * 0.4f else 0.3f * kotlin.math.sin((block * 512 + i) * 0.17f)
            if (net.process(noise) > 0.5f) loud++
        }
        assertTrue("$loud von 200 Blöcken als Sprache", loud <= 10)
    }
}
