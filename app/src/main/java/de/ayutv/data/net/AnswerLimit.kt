package de.ayutv.data.net

import okhttp3.ResponseBody
import java.io.IOException

/**
 * Grenzen für Antworten, die ganz in den Arbeitsspeicher kommen. Ohne sie reichte eine einzige endlose Antwort (kaputter oder böswilliger
 * Server, Fehlerseite), um die App mitten im Film zu beenden: Speicher voll.
 */
object AnswerLimit {
    /** Texte: Listen, Untertitel, Auskünfte. Die größten echten liegen weit darunter; Playlists und TV-Guide gehen nicht hier durch. */
    const val TEXT = 24L * 1024 * 1024

    /** Ein Stück Video: 10 Sekunden 4K mit 60 Mbit/s sind 75 MB. */
    const val PIECE = 112L * 1024 * 1024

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
