package de.ayutv.player.dna.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.random.Random

class DownmixTest {
    /** So rechnete die App bis 0.80.5, Probe für Probe aus dem Puffer. */
    private fun before(input: ByteBuffer, channels: Int): List<Int> {
        val inp = input.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val c = 0.7071f
        val (left, right) = when (channels) {
            3 -> floatArrayOf(1f, 0f, c) to floatArrayOf(0f, 1f, c)
            4 -> floatArrayOf(1f, 0f, c, 0f) to floatArrayOf(0f, 1f, 0f, c)
            5 -> floatArrayOf(1f, 0f, c, c, 0f) to floatArrayOf(0f, 1f, c, 0f, c)
            6 -> floatArrayOf(1f, 0f, c, 0f, c, 0f) to floatArrayOf(0f, 1f, c, 0f, 0f, c)
            8 -> floatArrayOf(1f, 0f, c, 0f, c, 0f, c, 0f) to floatArrayOf(0f, 1f, c, 0f, 0f, c, 0f, c)
            else -> FloatArray(channels).also { it[0] = 1f } to FloatArray(channels).also { it[1] = 1f }
        }
        val norm = 1f / left.sum()
        return (0 until inp.remaining() / (2 * channels)).flatMap { f ->
            fun side(w: FloatArray) = ((0 until channels).fold(0f) { sum, ch -> sum + inp.getShort(inp.position() + (f * channels + ch) * 2) * w[ch] } * norm)
                .coerceIn(-32768f, 32767f).toInt()
            listOf(side(left), side(right))
        }
    }

    private fun ByteBuffer.shorts() = order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().let { b -> List(b.remaining()) { b.get().toInt() } }

    @Test
    fun soundsExactlyLikeBefore() {
        val r = Random(5)
        val mix = Downmix()
        // Verschiedene Längen und Kanalzahlen mit demselben Mischer: Es darf nichts vom vorigen Stück übrig bleiben.
        for (channels in listOf(6, 8, 3, 6, 4, 5, 7, 8)) for (frames in listOf(960, 40, 1536, 1, 0)) {
            val pcm = ByteBuffer.allocate(6 + frames * channels * 2).order(ByteOrder.LITTLE_ENDIAN)
            pcm.position(6)
            repeat(frames * channels) { pcm.putShort(r.nextInt(-32768, 32768).toShort()) }
            pcm.position(6)
            val want = before(pcm, channels)
            val out = mix.toStereo(pcm, channels)
            assertEquals("Eingang verbraucht", 6, pcm.position())
            assertEquals(frames * 4, out.remaining())
            val got = out.shorts()
            // Andere Reihenfolge beim Rechnen: höchstens die letzte Stelle.
            assertTrue("$channels Kanäle, $frames Proben", want.indices.all { abs(want[it] - got[it]) <= 1 })
        }
    }

    @Test
    fun nothingClipsAndTheVoiceStaysInTheMiddle() {
        fun mixed(vararg frame: Int) = Downmix().toStereo(ByteBuffer.allocate(frame.size * 2).order(ByteOrder.LITTLE_ENDIAN).apply { frame.forEach { putShort(it.toShort()) }; flip() }, frame.size).shorts()
        // Alles voll ausgesteuert: gerade noch ohne Übersteuern.
        assertTrue(mixed(32767, 32767, 32767, 32767, 32767, 32767).all { it in 32765..32767 })
        // Nur Dialog (Mitte): links und rechts gleich laut. Nur Bass: weg.
        val voice = mixed(0, 0, 20_000, 0, 0, 0)
        assertEquals(voice[0], voice[1])
        assertTrue(voice[0] > 5_000)
        assertEquals(listOf(0, 0), mixed(0, 0, 0, 30_000, 0, 0))
    }
}
