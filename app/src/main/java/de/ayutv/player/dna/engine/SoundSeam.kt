package de.ayutv.player.dna.engine

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Mitten im Ton löst ein Decoder einen anderen ab: An welcher Probe macht der neue weiter?
 *
 * Die Zeiten der Pakete sagen es nicht genau genug. MKV rundet sie auf ganze Millisekunden, und jeder Decoder hat seinen eigenen Vorlauf. Je nach Paket fehlte
 * eine Drittelmillisekunde Ton oder kam doppelt, und das knackt (Gerätetest 01.01.: Sprung um 83 % der Höhe, beim Paket daneben keiner). Der neue dekodiert
 * die letzten Pakete deshalb noch einmal, und hier wird gesucht, wo in seinem Ton das Ende dessen liegt, was der alte schon geschrieben hat.
 *
 * Reine Logik ohne Android, ein Thread, Zeiten in µs. Ton: 16 Bit, Kanäle verschränkt.
 */
internal class SoundSeam {
    // Das Ende des alten Tons, Mitte aller Kanäle, als Ring.
    private val tail = FloatArray(TAIL)
    private var count = 0L
    private var tailRate = 0
    private var endUs = NONE

    // Der neue, bis die Stelle gefunden ist.
    private var bytes = ByteArray(0)
    private var length = 0
    private var startUs = 0L
    private var rate = 0
    private var channels = 0

    /** Der neue ist dran, und die Stelle steht noch nicht fest. */
    var open = false
        private set

    /** Der alte schrieb [pcm], und damit ist der Ton bis [untilUs] geschrieben. */
    fun wrote(pcm: ByteBuffer, channels: Int, rate: Int, untilUs: Long) {
        if (rate != tailRate) count = 0
        tailRate = rate
        endUs = untilUs
        val shorts = pcm.duplicate().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val frames = shorts.remaining() / channels
        for (n in maxOf(0, frames - TAIL) until frames) tail[(count++ % TAIL).toInt()] = middle(channels) { shorts.get(n * channels + it) }
    }

    /** Ab jetzt kommt der Ton vom neuen, einige Pakete früher beginnend. */
    fun begin() {
        open = endUs != NONE
        length = 0
    }

    fun reset() {
        count = 0
        endUs = NONE
        open = false
        length = 0
    }

    class Rest(val pcm: ByteBuffer, val atUs: Long)

    /** Der neue lieferte [size] Bytes ab der Zeit [atUs]. Steht die Stelle fest, kommt zurück, was ab ihr zu schreiben ist; bis dahin null. */
    fun add(data: ByteArray, size: Int, channels: Int, rate: Int, atUs: Long): Rest? {
        val frame = 2 * channels
        // Fehlt zwischen den Paketen Ton (oder ist es ein anderes Format), zählt nur, was danach kommt.
        if (length == 0 || rate != this.rate || channels != this.channels || abs(atUs - (startUs + length / frame * 1_000_000L / rate)) > APART_US) {
            length = 0
            startUs = atUs
            this.rate = rate
            this.channels = channels
        }
        if (bytes.size < length + size) bytes = bytes.copyOf(length + size)
        data.copyInto(bytes, length, 0, size)
        length += size
        val frames = length / frame
        val guess = ((endUs - startUs) * rate + 500_000).floorDiv(1_000_000L).toInt()
        val reach = (REACH_US * rate / 1_000_000).toInt()
        if (frames < guess + reach) return null
        open = false
        val at = place(frames, guess, reach).coerceIn(0, frames)
        return Rest(ByteBuffer.wrap(bytes, at * frame, (frames - at) * frame).order(ByteOrder.LITTLE_ENDIAN), if (guess in 0..frames) endUs else startUs)
    }

    /** Wo passt das Ende des alten Tons am besten hinein? [guess] = nach den Zeiten. */
    private fun place(frames: Int, guess: Int, reach: Int): Int {
        val size = minOf(count, TAIL.toLong(), (MATCH_US * rate / 1_000_000)).toInt()
        if (rate != tailRate || size < LEAST) return guess
        val old = FloatArray(size) { tail[((count - size + it) % TAIL).toInt()] }
        val shorts = ByteBuffer.wrap(bytes, 0, length).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val from = maxOf(guess - reach, size)
        val until = minOf(guess + reach, frames)
        if (from > until) return guess
        val new = FloatArray(until - from + size) { n -> middle(channels) { shorts.get((from - size + n) * channels + it) } }
        val oldPower = old.sumOf { it.toDouble() * it }
        var best = guess
        var bestScore = ENOUGH
        for (at in from..until) {
            var both = 0.0
            var power = 0.0
            for (i in 0 until size) {
                val v = new[at - from + i]
                both += old[i].toDouble() * v
                power += v.toDouble() * v
            }
            // Stille passt überall: Dann gilt die Zeit.
            if (power < size || oldPower < size) continue
            val score = both / sqrt(power * oldPower) - abs(at - guess) * NEARER
            if (score > bestScore) {
                bestScore = score
                best = at
            }
        }
        return best
    }

    private inline fun middle(channels: Int, read: (Int) -> Short): Float {
        var sum = 0
        for (c in 0 until channels) sum += read(c)
        return sum.toFloat() / channels
    }

    private companion object {
        const val NONE = Long.MIN_VALUE
        /** So viel vom alten Ton wird behalten (bei 48 kHz 21 ms). */
        const val TAIL = 1024
        /** Verglichen werden die letzten Millisekunden davon. */
        const val MATCH_US = 5_000L
        const val LEAST = 32
        /** So weit kann die Stelle neben der Zeit liegen: gerundet wird an beiden Enden. */
        const val REACH_US = 1_500L
        /** Weniger Ähnlichkeit ist keine. */
        const val ENOUGH = 0.8
        /** Passt es an zwei Stellen gleich gut (ein hoher Ton), gilt die nähere. */
        const val NEARER = 1e-7
        const val APART_US = 5_000L
    }
}
