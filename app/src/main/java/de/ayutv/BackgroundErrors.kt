package de.ayutv

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Fehler in Aufgaben neben der Oberfläche (Einstellung oder Verlauf speichern, Liste laden …). Unbehandelt beendete jeder davon die
 * ganze App, auch mitten im Fernsehen: Ist der Speicher des Geräts voll, reichte ein Senderwechsel (der Verlauf ließ sich nicht
 * schreiben). Jetzt scheitert nur die eine Aufgabe, und der Kurzbericht nennt sie.
 */
object BackgroundErrors {
    private const val TAG = "AyuHintergrund"
    private const val KEEP = 6

    val handler = CoroutineExceptionHandler { _, error -> record(error) }

    /** Speicher des Geräts voll: aufräumen (setzt [AyuApp]). */
    @Volatile var onStorageFull: () -> Unit = {}

    private val lines = ArrayDeque<String>()

    fun record(error: Throwable) {
        android.util.Log.e(TAG, "Aufgabe im Hintergrund fehlgeschlagen", error)
        val time = SimpleDateFormat("dd.MM. HH:mm", Locale.GERMANY).format(Date())
        synchronized(lines) {
            lines.addLast("$time ${describe(error)}")
            while (lines.size > KEEP) lines.removeFirst()
        }
        if (storageFull(error)) runCatching { onStorageFull() }
    }

    /** Die letzten Fehler seit dem Start der App, für den Bericht. */
    fun recent(): List<String> = synchronized(lines) { lines.toList() }

    /** Art, Meldung und die erste eigene Stelle im Code. */
    internal fun describe(error: Throwable): String {
        val at = error.stackTrace.firstOrNull { it.className.startsWith("de.ayutv") }
        return "${error.javaClass.simpleName}: ${error.message.orEmpty().lineSequence().first().take(160)}" + (at?.let { " (${it.fileName}:${it.lineNumber})" } ?: "")
    }

    internal fun storageFull(error: Throwable): Boolean = generateSequence(error) { it.cause }.take(8).any { e ->
        e.javaClass.simpleName == "SQLiteFullException" || FULL.any { e.message.orEmpty().contains(it, ignoreCase = true) }
    }

    private val FULL = listOf("ENOSPC", "No space left", "disk is full")

    /** [block] ist eine Schleife, die nie ausfallen darf (Wächter über das Bild): Nach einem Fehler beginnt sie neu. */
    suspend fun restarting(pauseMs: Long = 1_000, block: suspend () -> Unit) {
        while (true) {
            try {
                return block()
            } catch (e: Throwable) {
                // Die Aufgabe selbst ist zu Ende: auch hier.
                currentCoroutineContext().ensureActive()
                if (e !is CancellationException) record(e)
                delay(pauseMs)
            }
        }
    }
}

/** Derselbe Bereich, in dem eine gescheiterte Aufgabe nur sich selbst beendet (siehe [BackgroundErrors]). Endet mit dem ursprünglichen. */
fun CoroutineScope.guarded(): CoroutineScope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[Job]) + BackgroundErrors.handler)
