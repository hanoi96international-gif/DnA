package de.ayutv.player.dna.engine

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.floor

/**
 * Ton (PCM 16 Bit) um wenige Prozent länger oder kürzer machen, nahtlos über die Blöcke hinweg: So kommt der Ton unhörbar an seine Zeit
 * zurück, statt Stille einzufügen oder Stücke wegzulassen (siehe [AudioDrift.stretch]). Kubisch zwischen den Proben gerechnet – linear
 * klangen Zischlaute rau.
 */
internal class PcmStretch {
    private var channels = 0
    /** Die letzten drei Proben je Kanal vom vorigen Block. */
    private var tail = ShortArray(0)
    private var tailFrames = 0
    /** Stelle der nächsten Probe, gezählt ab dem Anfang des nächsten Blocks. */
    private var at = 0.0

    fun reset() {
        tailFrames = 0
        at = 0.0
    }

    /** [factor] 1,01 = 1 % länger. */
    fun apply(input: ByteBuffer, channels: Int, factor: Double): ByteBuffer {
        val frames = input.remaining() / (2 * channels)
        if (frames < TAIL) return input
        if (channels != this.channels) {
            this.channels = channels
            tail = ShortArray(TAIL * channels)
            reset()
        }
        val src = input.duplicate().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        fun sample(frame: Int, ch: Int): Float = when {
            frame >= 0 -> src.get(frame * channels + ch)
            -frame <= tailFrames -> tail[(TAIL + frame) * channels + ch]
            else -> src.get(ch)
        }.toFloat()
        val step = 1 / factor
        val out = ByteBuffer.allocate(((frames + TAIL) / step + 2).toInt() * 2 * channels).order(ByteOrder.LITTLE_ENDIAN)
        while (at < frames - 2) {
            val i = floor(at).toInt()
            val f = (at - i).toFloat()
            for (ch in 0 until channels) {
                val a = sample(i - 1, ch)
                val b = sample(i, ch)
                val c = sample(i + 1, ch)
                val d = sample(i + 2, ch)
                val v = b + 0.5f * f * (c - a + f * (2 * a - 5 * b + 4 * c - d + f * (3 * (b - c) + d - a)))
                out.putShort(Math.round(v).coerceIn(-32768, 32767).toShort())
            }
            at += step
        }
        at -= frames
        for (k in 0 until TAIL) for (ch in 0 until channels) tail[k * channels + ch] = src.get((frames - TAIL + k) * channels + ch)
        tailFrames = TAIL
        out.flip()
        return out
    }

    private companion object {
        const val TAIL = 3
    }
}
