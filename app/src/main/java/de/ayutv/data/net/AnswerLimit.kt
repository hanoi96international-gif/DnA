package de.ayutv.data.net

import okhttp3.ResponseBody
import java.io.BufferedInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.GZIPInputStream

/**
 * Grenzen für Antworten. Ohne sie reichte eine einzige endlose Antwort (kaputter oder böswilliger Server, Fehlerseite), um die App mitten im
 * Film zu beenden oder das ganze Gerät lahmzulegen: Arbeitsspeicher oder Speicher voll.
 */
object AnswerLimit {
    /** Texte, die ganz in den Arbeitsspeicher kommen: Untertitel, Auskünfte. Die größten echten liegen weit darunter. */
    const val TEXT = 24L * 1024 * 1024

    /** Ein Stück Video: 10 Sekunden 4K mit 60 Mbit/s sind 75 MB. */
    const val PIECE = 112L * 1024 * 1024

    /** Was Stück für Stück gelesen oder gespeichert wird: Playlists, TV-Guide, Sprachmodelle, Updates. Eine Playlist mit 300 000 Filmen hat gut 100 MB. */
    const val FILE = 768L * 1024 * 1024

    /** Ein TV-Guide nach dem Entpacken. Ein paar MB gepackte Nullen ergäben sonst Terabytes, und das Einlesen hörte nie auf. */
    const val UNPACKED = 3L * 1024 * 1024 * 1024

    /** So viel bleibt beim Herunterladen auf dem Gerät frei: Ist gar nichts mehr da, kann auch die Datenbank nichts mehr schreiben. */
    const val KEEP_FREE = 24L * 1024 * 1024

    class TooLarge(max: Long) : IOException("Antwort größer als ${max / 1024 / 1024} MB – verworfen")
}

private fun ResponseBody.within(max: Long): ResponseBody {
    // Sagt der Server die Größe vorher, wird gar nicht erst geladen.
    if (contentLength() > max || source().request(max + 1)) {
        close()
        throw AnswerLimit.TooLarge(max)
    }
    return this
}

/** Wie `string()`, aber höchstens [max] Byte. */
fun ResponseBody.textUpTo(max: Long = AnswerLimit.TEXT): String = within(max).string()

/** Wie `bytes()`, aber höchstens [max] Byte. */
fun ResponseBody.bytesUpTo(max: Long = AnswerLimit.TEXT): ByteArray = within(max).bytes()

/** Liest höchstens [max] Byte, danach [AnswerLimit.TooLarge]. */
fun InputStream.upTo(max: Long = AnswerLimit.FILE): InputStream = object : FilterInputStream(this) {
    private var left = max

    private fun count(n: Long) {
        left -= n
        if (left < 0) throw AnswerLimit.TooLarge(max)
    }

    override fun read(): Int = super.read().also { if (it >= 0) count(1) }
    override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) count(it.toLong()) }
    override fun skip(n: Long): Long = super.skip(n).also(::count)
    override fun markSupported() = false
}

/** Der Inhalt, auch wenn er mit gzip gepackt ist. Das zeigen seine ersten zwei Byte, nicht der Name: Viele Anbieter packen, ohne es zu sagen. */
fun InputStream.unpacked(max: Long = AnswerLimit.UNPACKED): InputStream {
    val buffered = BufferedInputStream(this, 64 * 1024)
    buffered.mark(2)
    val packed = buffered.read() == 0x1f && buffered.read() == 0x8b
    buffered.reset()
    return if (packed) BufferedInputStream(GZIPInputStream(buffered, 64 * 1024).upTo(max), 64 * 1024) else buffered
}

/**
 * Für das Lesen fremder Listen: Passt etwas daraus nicht in den Arbeitsspeicher (ein einziger Text von 200 MB zum Beispiel), ist nur diese Liste
 * unlesbar. Sonst beendete das die ganze App, auch mitten in einem Film, denn für Java ist es kein gewöhnlicher Fehler.
 */
inline fun <T> withinMemory(block: () -> T): T = try {
    block()
} catch (e: OutOfMemoryError) {
    throw IOException("Antwort passt nicht in den Arbeitsspeicher – verworfen", e)
}
