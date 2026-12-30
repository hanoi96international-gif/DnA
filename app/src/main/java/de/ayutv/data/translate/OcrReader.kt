package de.ayutv.data.translate

import de.ayutv.data.net.upTo
import de.ayutv.data.translate.kern.Session
import de.ayutv.data.translate.kern.Tensor
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.Closeable
import java.io.File
import java.io.IOException

/** Rechnet das Modell der Texterkennung: Eingabe [1, 3, 48, Breite], Ausgabe je Zeitschritt die Zeichen-Wahrscheinlichkeiten. */
interface Recognizer : Closeable {
    fun scores(input: FloatArray, width: Int): Array<FloatArray>
}

/** Mit dem DnA-Rechenkern (reines Kotlin). */
class KernRecognizer(file: File, threads: Int) : Recognizer {
    private val model = Session(file, threads)

    override fun scores(input: FloatArray, width: Int): Array<FloatArray> {
        val out = model.run(mapOf(model.inputNames.first() to Tensor.floats(intArrayOf(1, 3, OcrReader.HEIGHT, width), input))).values.first()
        val steps = out.shape[1]
        val classes = out.shape[2]
        val data = out.floats
        return Array(steps) { t -> data.copyOfRange(t * classes, (t + 1) * classes) }
    }

    override fun close() = model.close()
}

/**
 * Liest die Zeilen einer Bild-Untertitel-Einblendung (gemeinsam für Fire TV, Handy und Windows). Untertitel sind saubere Schrift vor
 * leerem Hintergrund: Zeilen werden per Helligkeitsprofil getrennt, eine eigene Erkennung für Bereiche ist unnötig.
 */
class OcrReader(private val recognizer: Recognizer, private val alphabet: List<String>) {
    /** Text einer Einblendung, Zeilen durch "\n" getrennt ("" wenn nichts erkennbar). */
    fun read(image: GrayImage): String =
        lines(image).mapNotNull { (top, bottom) -> line(image, top, bottom).trim().takeIf { it.isNotEmpty() } }.joinToString("\n")

    /** Zeilen finden: zusammenhängende Bildzeilen mit heller Schrift, kleine Lücken überbrückt. */
    private fun lines(image: GrayImage): List<Pair<Int, Int>> {
        val ink = BooleanArray(image.height) { y ->
            val offset = y * image.width
            var count = 0
            for (x in 0 until image.width) if (image.pixels[offset + x].toInt() and 0xFF > INK) count++
            count >= 2
        }
        val result = mutableListOf<Pair<Int, Int>>()
        var y = 0
        while (y < image.height) {
            if (!ink[y]) {
                y++
                continue
            }
            var end = y
            var gap = 0
            var k = y
            while (k < image.height && gap <= MAX_GAP) {
                if (ink[k]) {
                    end = k
                    gap = 0
                } else {
                    gap++
                }
                k++
            }
            if (end - y + 1 >= MIN_LINE) result += (y - PAD).coerceAtLeast(0) to (end + PAD).coerceAtMost(image.height - 1)
            y = end + 1
        }
        return result
    }

    private fun line(image: GrayImage, top: Int, bottom: Int): String {
        // Waagrecht auf die Schrift zuschneiden.
        var left = image.width
        var right = -1
        for (y in top..bottom) {
            val offset = y * image.width
            for (x in 0 until image.width) {
                if (image.pixels[offset + x].toInt() and 0xFF > INK) {
                    if (x < left) left = x
                    if (x > right) right = x
                }
            }
        }
        if (right < left) return ""
        left = (left - PAD).coerceAtLeast(0)
        right = (right + PAD).coerceAtMost(image.width - 1)
        val srcW = right - left + 1
        val srcH = bottom - top + 1
        val width = (srcW * HEIGHT / srcH).coerceIn(16, MAX_WIDTH)
        // Bilinear auf 48 px Höhe, Werte wie beim Training: (x/255 − 0,5) / 0,5, drei gleiche Kanäle.
        val plane = FloatArray(HEIGHT * width)
        for (ty in 0 until HEIGHT) {
            val sy = ((ty + 0.5f) * srcH / HEIGHT - 0.5f).coerceIn(0f, (srcH - 1).toFloat())
            val y0 = sy.toInt()
            val y1 = (y0 + 1).coerceAtMost(srcH - 1)
            val fy = sy - y0
            for (tx in 0 until width) {
                val sx = ((tx + 0.5f) * srcW / width - 0.5f).coerceIn(0f, (srcW - 1).toFloat())
                val x0 = sx.toInt()
                val x1 = (x0 + 1).coerceAtMost(srcW - 1)
                val fx = sx - x0
                fun p(x: Int, y: Int) = (image.pixels[(top + y) * image.width + left + x].toInt() and 0xFF).toFloat()
                val v = (p(x0, y0) * (1 - fx) + p(x1, y0) * fx) * (1 - fy) + (p(x0, y1) * (1 - fx) + p(x1, y1) * fx) * fy
                plane[ty * width + tx] = (v / 255f - 0.5f) / 0.5f
            }
        }
        val input = FloatArray(3 * plane.size)
        for (c in 0 until 3) plane.copyInto(input, c * plane.size)
        return decode(recognizer.scores(input, width))
    }

    /** CTC: je Zeitschritt das wahrscheinlichste Zeichen, Wiederholungen und Leerstellen (0) entfernen. */
    private fun decode(scores: Array<FloatArray>): String = buildString {
        var last = -1
        for (step in scores) {
            var best = 0
            for (k in 1 until step.size) if (step[k] > step[best]) best = k
            if (best != last && best != 0) append(if (best - 1 < alphabet.size) alphabet[best - 1] else " ")
            last = best
        }
    }.replace(DOUBLE_SPACES, " ")

    companion object {
        const val HEIGHT = 48
        private const val MAX_WIDTH = 2_000
        private const val INK = 140
        private const val MAX_GAP = 5
        private const val MIN_LINE = 8
        private const val PAD = 4
    }
}

/** Die Dateien der Texterkennung: PaddleOCR PP-OCRv5 für lateinische Schrift (Apache 2.0, einmalig ca. 8 MB). */
object OcrFiles {
    private const val BASE = "https://huggingface.co/monkt/paddleocr-onnx/resolve/main/languages/latin"
    const val MODEL = "rec.onnx"
    private const val DICT = "dict.txt"
    private val FILES = listOf(MODEL to 7_862_832L, DICT to 1_634L)

    fun installed(dir: File): Boolean = FILES.all { (name, size) -> File(dir, name).length() == size }

    fun alphabet(dir: File): List<String> = File(dir, DICT).readLines(Charsets.UTF_8).map { it.trimEnd('\r', '\n') }

    fun download(http: OkHttpClient, dir: File) {
        dir.mkdirs()
        for ((name, size) in FILES) {
            val target = File(dir, name)
            if (target.length() == size) continue
            val part = File(dir, "$name.part")
            http.newCall(Request.Builder().url("$BASE/$name").build()).execute().use { response ->
                if (!response.isSuccessful) throw IOException("Texterkennung nicht erreichbar (HTTP ${response.code})")
                response.body.byteStream().upTo(size).use { input -> part.outputStream().use { input.copyTo(it, 256 * 1024) } }
            }
            if (part.length() != size) {
                part.delete()
                throw IOException("Download der Texterkennung unvollständig, bitte erneut versuchen")
            }
            if (!part.renameTo(target)) throw IOException("Texterkennung konnte nicht gespeichert werden")
        }
    }
}

private val DOUBLE_SPACES = Regex(" {2,}")
