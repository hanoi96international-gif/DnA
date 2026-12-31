package de.ayutv.player.dna.engine

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Mehrkanalton (PCM 16 Bit, Android-Reihenfolge: vorn links, rechts, Mitte, Bass, hinten links, rechts, Seite links, rechts) auf Stereo:
 * Mitte und Surround mit −3 dB dazu, Bass weg, so skaliert, dass nichts übersteuert. Kanal für Kanal über Felder statt Probe für Probe aus
 * dem Puffer: Das läuft auf dem Ton-Faden, auf einem Fire TV Stick zählt jede Millisekunde. Nicht gleichzeitig von zwei Fäden aus benutzen.
 * Alle Felder werden wiederverwendet, auch der Ausgang: Er gilt bis zum nächsten Aufruf.
 */
internal class Downmix {
    private var input = ShortArray(0)
    private var left = FloatArray(0)
    private var right = FloatArray(0)
    private var mixed = ShortArray(0)
    private var out = ByteBuffer.allocate(0)
    private var weightsFor = 0
    private var forLeft = FloatArray(0)
    private var forRight = FloatArray(0)

    fun toStereo(pcm: ByteBuffer, channels: Int): ByteBuffer {
        val frames = pcm.remaining() / (2 * channels)
        if (left.size < frames) {
            left = FloatArray(frames)
            right = FloatArray(frames)
            mixed = ShortArray(frames * 2)
            out = ByteBuffer.allocate(frames * 4).order(ByteOrder.LITTLE_ENDIAN)
        }
        if (input.size < frames * channels) input = ShortArray(frames * channels)
        pcm.duplicate().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(input, 0, frames * channels)
        if (weightsFor != channels) {
            val (l, r) = weights(channels)
            forLeft = l
            forRight = r
            weightsFor = channels
        }
        val norm = 1f / forLeft.sum().coerceAtLeast(1f)
        left.fill(0f, 0, frames)
        right.fill(0f, 0, frames)
        for (ch in 0 until channels) {
            add(left, frames, ch, channels, forLeft[ch] * norm)
            add(right, frames, ch, channels, forRight[ch] * norm)
        }
        for (f in 0 until frames) {
            mixed[f * 2] = left[f].coerceIn(-32768f, 32767f).toInt().toShort()
            mixed[f * 2 + 1] = right[f].coerceIn(-32768f, 32767f).toInt().toShort()
        }
        out.clear()
        out.limit(frames * 4)
        out.asShortBuffer().put(mixed, 0, frames * 2)
        return out
    }

    private fun add(sum: FloatArray, frames: Int, channel: Int, channels: Int, weight: Float) {
        if (weight == 0f) return
        var at = channel
        for (f in 0 until frames) {
            sum[f] += input[at] * weight
            at += channels
        }
    }

    /** Gewichte je Eingangskanal für links und rechts. */
    private fun weights(channels: Int): Pair<FloatArray, FloatArray> {
        val c = 0.7071f
        return when (channels) {
            3 -> floatArrayOf(1f, 0f, c) to floatArrayOf(0f, 1f, c)
            4 -> floatArrayOf(1f, 0f, c, 0f) to floatArrayOf(0f, 1f, 0f, c)
            5 -> floatArrayOf(1f, 0f, c, c, 0f) to floatArrayOf(0f, 1f, c, 0f, c)
            6 -> floatArrayOf(1f, 0f, c, 0f, c, 0f) to floatArrayOf(0f, 1f, c, 0f, 0f, c)
            8 -> floatArrayOf(1f, 0f, c, 0f, c, 0f, c, 0f) to floatArrayOf(0f, 1f, c, 0f, 0f, c, 0f, c)
            else -> FloatArray(channels).also { it[0] = 1f } to FloatArray(channels).also { if (channels > 1) it[1] = 1f }
        }
    }
}
