package de.ayutv.player

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Erkennt Sprache im Ton: ein kleines neuronales Netz (Silero VAD, MIT-Lizenz, 243 000 Gewichte), hier selbst gerechnet –
 * ohne zusätzliche Bibliothek, gleich auf Fire TV, Handy und Windows. Liefert je 32 ms die Wahrscheinlichkeit, dass
 * gesprochen wird, auch unter Musik und Geräuschen und unabhängig von der Lautstärke.
 *
 * Warum: Aus Lautstärke und Silbenrhythmus allein ([SpeechActivity.signal]) ließen sich Untertitel an echtem Filmton kaum
 * ausrichten. Gemessen an „Tears of Steel“ und „Sintel“ (134 Abschnitte, 1–7,5 Minuten): früher keiner sicher
 * ausgerichtet, mit dem Netz nach 5 Minuten Ton alle Abschnitte des Films mit normalem Dialoganteil.
 *
 * Aufbau: Spektrum (4 Fenster zu 256 Proben) → vier Faltungen → LSTM mit 128 Zellen → ein Wert. Rund 350 000
 * Multiplikationen je 32 ms. Nicht für mehrere Threads zugleich gedacht: Der Zustand gehört zu einem Tonstrom.
 */
class SpeechNet private constructor(private val w: Weights) {
    private val input = FloatArray(CONTEXT + FRAME + CONTEXT)
    private val spectrum = Array(WINDOWS) { FloatArray(BINS) }
    private val a = Array(WINDOWS) { FloatArray(128) }
    private val b = Array(2) { FloatArray(64) }
    private val c = FloatArray(64)
    private val d = FloatArray(128)
    private val gates = FloatArray(4 * CELLS)
    private val hidden = FloatArray(CELLS)
    private val cell = FloatArray(CELLS)
    private val re = FloatArray(FFT)
    private val im = FloatArray(FFT)

    /** Neuer Abschnitt (Start, Spulen): Gedächtnis löschen. */
    fun reset() {
        input.fill(0f)
        hidden.fill(0f)
        cell.fill(0f)
    }

    /** Die nächsten [FRAME] Proben (16 kHz, −1…1): Wahrscheinlichkeit für Sprache (0–1). */
    fun process(samples: FloatArray): Float {
        // Davor die letzten 64 Proben des vorigen Blocks, dahinter 64 gespiegelte.
        System.arraycopy(input, FRAME, input, 0, CONTEXT)
        System.arraycopy(samples, 0, input, CONTEXT, FRAME)
        val end = CONTEXT + FRAME
        for (i in 0 until CONTEXT) input[end + i] = input[end - 2 - i]
        // Je zwei Fenster in einer Rechnung (reelle Folgen als Real- und Imaginärteil).
        spectra(0)
        spectra(2)

        for (t in 0 until WINDOWS) {
            w.bias1.copyInto(a[t])
            for (k in 0..2) spectrum.getOrNull(t + k - 1)?.let { addScaled(it, BINS, w.conv1, k * BINS * 128, a[t], 128) }
            relu(a[t])
        }
        for (t in 0..1) {
            w.bias2.copyInto(b[t])
            for (k in 0..2) a.getOrNull(2 * t + k - 1)?.let { addScaled(it, 128, w.conv2, k * 128 * 64, b[t], 64) }
            relu(b[t])
        }
        w.bias3.copyInto(c)
        for (k in 1..2) addScaled(b[k - 1], 64, w.conv3, k * 64 * 64, c, 64)
        relu(c)
        w.bias4.copyInto(d)
        addScaled(c, 64, w.conv4, 64 * 128, d, 128)
        relu(d)

        w.lstmBias.copyInto(gates)
        addScaled(d, 128, w.lstmIn, 0, gates, 4 * CELLS)
        addScaled(hidden, CELLS, w.lstmHidden, 0, gates, 4 * CELLS)
        var sum = w.outBias
        for (i in 0 until CELLS) {
            val state = sigmoid(gates[CELLS + i]) * cell[i] + sigmoid(gates[i]) * tanh(gates[2 * CELLS + i])
            cell[i] = state
            hidden[i] = sigmoid(gates[3 * CELLS + i]) * tanh(state)
            if (hidden[i] > 0f) sum += hidden[i] * w.out[i]
        }
        return sigmoid(sum)
    }

    /** Beträge der Spektren von Fenster [first] und dem nächsten. */
    private fun spectra(first: Int) {
        val from = first * HOP
        for (i in 0 until FFT) {
            val j = REVERSED[i]
            re[j] = input[from + i] * HANN[i]
            im[j] = input[from + HOP + i] * HANN[i]
        }
        var len = 2
        while (len <= FFT) {
            val half = len / 2
            val step = FFT / len
            var i = 0
            while (i < FFT) {
                for (k in 0 until half) {
                    val cr = COS[k * step]; val ci = -SIN[k * step]
                    val p = i + k; val q = p + half
                    val xr = re[q] * cr - im[q] * ci
                    val xi = re[q] * ci + im[q] * cr
                    re[q] = re[p] - xr; im[q] = im[p] - xi
                    re[p] += xr; im[p] += xi
                }
                i += len
            }
            len *= 2
        }
        val x = spectrum[first]
        val y = spectrum[first + 1]
        for (k in 0 until BINS) {
            val m = (FFT - k) and (FFT - 1)
            val xr = re[k] + re[m]; val xi = im[k] - im[m]
            val yr = im[k] + im[m]; val yi = re[m] - re[k]
            x[k] = 0.5f * sqrt(xr * xr + xi * xi)
            y[k] = 0.5f * sqrt(yr * yr + yi * yi)
        }
    }

    /**
     * [out] += Σ [x]i · Gewichte ab [offset] (je Eingang [n] hintereinander). Vier Eingänge zugleich und ohne Summe in der
     * innersten Schleife: So rechnet auch der kleine Prozessor des Fire TV Stick mehrere Werte auf einmal. Nullen (nach
     * relu sind es viele) kosten nichts.
     */
    private fun addScaled(x: FloatArray, count: Int, weights: FloatArray, offset: Int, out: FloatArray, n: Int) {
        var i = 0
        while (i + 4 <= count) {
            val x0 = x[i]; val x1 = x[i + 1]; val x2 = x[i + 2]; val x3 = x[i + 3]
            if (x0 != 0f || x1 != 0f || x2 != 0f || x3 != 0f) {
                val o0 = offset + i * n; val o1 = o0 + n; val o2 = o1 + n; val o3 = o2 + n
                for (j in 0 until n) out[j] += x0 * weights[o0 + j] + x1 * weights[o1 + j] + x2 * weights[o2 + j] + x3 * weights[o3 + j]
            }
            i += 4
        }
        while (i < count) {
            val v = x[i]
            val o = offset + i * n
            if (v != 0f) for (j in 0 until n) out[j] += v * weights[o + j]
            i++
        }
    }

    private fun relu(x: FloatArray) {
        for (i in x.indices) if (x[i] < 0f) x[i] = 0f
    }

    private fun sigmoid(v: Float): Float = 1f / (1f + exp(-v))

    private class Weights(data: ByteArray) {
        private var at = 0
        private val bytes = data
        val conv1 = next(3 * BINS * 128); val bias1 = next(128)
        val conv2 = next(3 * 128 * 64); val bias2 = next(64)
        val conv3 = next(3 * 64 * 64); val bias3 = next(64)
        val conv4 = next(3 * 64 * 128); val bias4 = next(128)
        val lstmIn = next(128 * 4 * CELLS); val lstmHidden = next(CELLS * 4 * CELLS); val lstmBias = next(4 * CELLS)
        val out = next(CELLS); val outBias = next(1)[0]

        init {
            require(at == data.size) { "Unerwartete Größe: ${data.size}" }
        }

        /** Gewichte liegen als 16-Bit-Gleitkomma in der Datei (halb so groß, ohne messbaren Unterschied). */
        private fun next(count: Int) = FloatArray(count) {
            val h = (bytes[at].toInt() and 0xFF) or (bytes[at + 1].toInt() shl 8)
            at += 2
            half(h)
        }

        private fun half(h: Int): Float {
            val sign = if (h and 0x8000 != 0) -1f else 1f
            val exponent = (h shr 10) and 0x1F
            val mantissa = h and 0x3FF
            return if (exponent == 0) sign * mantissa / (1 shl 24)
            else sign * Float.fromBits(((exponent + 112) shl 23) or (mantissa shl 13))
        }
    }

    companion object {
        /** Abtastrate des Netzes. */
        const val RATE = 16_000
        /** Proben je Aufruf (32 ms). */
        const val FRAME = 512
        private const val CONTEXT = 64
        private const val WINDOWS = 4
        private const val HOP = 128
        private const val FFT = 256
        private const val BINS = FFT / 2 + 1
        private const val CELLS = 128

        private val HANN = FloatArray(FFT) { (0.5 - 0.5 * cos(2 * PI * it / FFT)).toFloat() }
        private val COS = FloatArray(FFT / 2) { cos(2 * PI * it / FFT).toFloat() }
        private val SIN = FloatArray(FFT / 2) { sin(2 * PI * it / FFT).toFloat() }
        private val REVERSED = IntArray(FFT) { Integer.reverse(it) ushr 24 }

        private val weights: Weights? by lazy {
            runCatching {
                SpeechNet::class.java.getResourceAsStream("/dna/speech.bin")!!.use { Weights(it.readBytes()) }
            }.getOrNull()
        }

        /** Neues Netz für einen Tonstrom; null, wenn die Gewichte fehlen (dann zählt wie früher nur die Lautstärke). */
        fun create(): SpeechNet? = weights?.let(::SpeechNet)
    }
}
