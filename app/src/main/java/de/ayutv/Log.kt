package de.ayutv

import de.ayutv.data.Redaction

/**
 * Systemprotokoll wie [android.util.Log], aber ohne Adressen, Zugangsdaten und Kennungen ([Redaction]): Über USB-Debugging und in
 * Fehlerberichten des Systems können andere es lesen, und in Fehlermeldungen des Netzes steht sonst der Server des Anbieters.
 */
object Log {
    fun v(tag: String, message: String): Int = android.util.Log.v(tag, Redaction.apply(message))
    fun d(tag: String, message: String): Int = android.util.Log.d(tag, Redaction.apply(message))
    fun i(tag: String, message: String): Int = android.util.Log.i(tag, Redaction.apply(message))
    fun w(tag: String, message: String): Int = android.util.Log.w(tag, Redaction.apply(message))
    fun e(tag: String, message: String): Int = android.util.Log.e(tag, Redaction.apply(message))

    fun d(tag: String, message: String, error: Throwable?): Int = android.util.Log.d(tag, with(message, error))
    fun i(tag: String, message: String, error: Throwable?): Int = android.util.Log.i(tag, with(message, error))
    fun w(tag: String, message: String, error: Throwable?): Int = android.util.Log.w(tag, with(message, error))
    fun e(tag: String, message: String, error: Throwable?): Int = android.util.Log.e(tag, with(message, error))

    private fun with(message: String, error: Throwable?): String =
        Redaction.apply(if (error == null) message else message + "\n" + trace(error))

    // Kein Netz ist kein Programmfehler: eine Zeile genügt (so hält es auch Android).
    private fun trace(error: Throwable): String =
        if (generateSequence(error) { it.cause }.take(6).any { it is java.net.UnknownHostException }) error.toString() else error.stackTraceToString().trimEnd()

    /** Auch der Player (Media3) schreibt ins Systemprotokoll, samt Adressen des laufenden Senders. */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun guardPlayer() = androidx.media3.common.util.Log.setLogger(object : androidx.media3.common.util.Log.Logger {
        override fun d(tag: String, message: String, throwable: Throwable?) { this@Log.d(tag, message, throwable) }
        override fun i(tag: String, message: String, throwable: Throwable?) { this@Log.i(tag, message, throwable) }
        override fun w(tag: String, message: String, throwable: Throwable?) { this@Log.w(tag, message, throwable) }
        override fun e(tag: String, message: String, throwable: Throwable?) { this@Log.e(tag, message, throwable) }
    })
}
