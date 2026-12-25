package de.ayutv

import de.ayutv.data.security.readSealed
import de.ayutv.data.security.writeSealed
import de.ayutv.data.security.securePrefs
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import java.io.File
import java.text.DateFormat
import java.util.Date

/**
 * Was beim letzten Mal schiefging: Programmfehler (mit den wichtigsten Zeilen), Abstürze im
 * nativen Code (Decoder, Modelle) und Beenden wegen Speichermangel. Wird beim nächsten Start
 * einmal angezeigt, damit man es fotografieren und melden kann.
 */
object CrashReport {
    internal const val FILE = "last_crash.txt"
    private const val PREFS = "crash_report"
    private const val SEEN = "exit_seen"

    fun install(context: Context, process: String) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                File(context.filesDir, FILE).writeSealed("$process · ${thread.name}\n${error.stackTraceToString().take(8_000)}")
            }
            // Android schreibt die Meldung ins Systemprotokoll und hebt sie auf: dort ohne Server und Zugangsdaten.
            previous?.uncaughtException(thread, runCatching { de.ayutv.data.Redaction.clean(error) }.getOrDefault(error))
        }
    }

    /**
     * Bericht über den letzten Absturz, oder null. Jeder Vorfall wird nur einmal gemeldet. Nicht im Hauptthread aufrufen:
     * Nach einem nativen Absturz wird dafür das Systemprotokoll gelesen, nach „reagierte nicht mehr“ die Stapel aller Threads.
     */
    fun takePending(context: Context): String? {
        val file = File(context.filesDir, FILE)
        val trace = file.takeIf { it.isFile }?.let { f -> runCatching { f.readSealed() }.getOrNull().also { f.delete() } }
        // Endete die letzte Wiedergabe nicht geordnet (Gerät neu gestartet, App beendet): was lief und was die Engine zuletzt sah.
        val beacon = de.ayutv.data.PlaybackBeacon.takePending(context)
        return listOfNotNull(exitReason(context), trace?.let(::summarize), beacon).joinToString("\n\n").ifEmpty { null }?.let { de.ayutv.data.Redaction.apply(it) }
    }

    /** Erste Zeile und die eigenen Stellen im Code: genug, um den Fehler zu finden. */
    private fun summarize(trace: String): String {
        val lines = trace.lines()
        val own = lines.filter { "de.ayutv" in it && it.trim().startsWith("at ") }.take(4)
        val causes = lines.filter { it.startsWith("Caused by") }.take(2)
        return (lines.take(2) + own + causes).joinToString("\n")
    }

    private fun exitReason(context: Context): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val prefs = context.securePrefs(PREFS)
        val seen = prefs.getLong(SEEN, -1L)
        val exits = runCatching {
            context.getSystemService(ActivityManager::class.java)?.getHistoricalProcessExitReasons(context.packageName, 0, 10)
        }.getOrNull().orEmpty()
        prefs.edit().putLong(SEEN, exits.maxOfOrNull { it.timestamp } ?: maxOf(seen, 0L)).apply()
        // Erster Start mit dieser Funktion: alte Vorfälle nicht melden.
        if (seen < 0) return null
        // Speichermangel im Hintergrund ist Aufräumen, kein Absturz: Android beendet ungenutzte Prozesse (etwa den Übersetzer,
        // wenn der Film zu Ende ist). Kurzbericht 12.12.: „Letzter Absturz – Übersetzer um 00:59: zu wenig Speicher“ eine
        // Minute nach dem Film; der eigentliche Absturz des Sticks stand nirgends. Gemeldet wird er nur, wenn er sichtbar lief.
        val bad = exits.filter { it.timestamp > seen && it.reason in BAD && !(it.reason == ApplicationExitInfo.REASON_LOW_MEMORY && it.importance >= ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED) }
            .maxByOrNull { it.timestamp } ?: return null
        val what = when (bad.reason) {
            ApplicationExitInfo.REASON_CRASH -> "Programmfehler"
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "Absturz im nativen Code (Decoder oder Modell)"
            ApplicationExitInfo.REASON_LOW_MEMORY -> "vom System beendet: zu wenig Speicher"
            ApplicationExitInfo.REASON_ANR -> "reagierte nicht mehr"
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "zu viel Rechenlast"
            else -> "Grund ${bad.reason}"
        }
        val part = if (bad.processName.endsWith(":mt")) "Übersetzer" else "App"
        val time = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(bad.timestamp))
        // Nativer Absturz: Signal und Stelle aus dem eigenen Protokoll (falls noch vorhanden).
        val native = if (bad.reason == ApplicationExitInfo.REASON_CRASH_NATIVE) NativeCrashLog.capture(context.filesDir, bad.timestamp) else null
        // Reagierte nicht mehr: Woran der Hauptthread hing, steht in den Stapeln, die das System beilegt (Kurzbericht 04.12.:
        // „reagierte nicht mehr · 616 MB belegt“ – ohne sie war nicht zu sehen, wo).
        val anr = if (bad.reason == ApplicationExitInfo.REASON_ANR) runCatching {
            bad.traceInputStream?.bufferedReader()?.use { AnrTrace.summary(readLimited(it)) }
        }.getOrNull() else null
        return "$part um $time: $what · ${bad.pss / 1024} MB belegt" + (bad.description?.let { "\n$it" } ?: "") +
            (native?.let { "\n$it" } ?: "") + (anr?.let { "\n$it" } ?: "")
    }

    /** Höchstens [max] Zeichen lesen (die Stapel aller Threads können einige MB groß sein). */
    private fun readLimited(reader: java.io.Reader, max: Int = 3_000_000): String {
        val out = StringBuilder()
        val buffer = CharArray(16 * 1024)
        while (out.length < max) {
            val n = reader.read(buffer)
            if (n < 0) break
            out.append(buffer, 0, n)
        }
        return out.toString()
    }

    private val BAD = setOf(
        ApplicationExitInfo.REASON_CRASH,
        ApplicationExitInfo.REASON_CRASH_NATIVE,
        ApplicationExitInfo.REASON_LOW_MEMORY,
        ApplicationExitInfo.REASON_ANR,
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE,
    )
}
