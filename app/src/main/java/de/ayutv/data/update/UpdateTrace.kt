package de.ayutv.data.update

import de.ayutv.data.security.securePrefs
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import de.ayutv.BuildConfig
import java.text.DateFormat
import java.util.Date
import java.util.Locale

/**
 * Ablauf des letzten Updates, für den Kurzbericht: wann der Installer aufging, wann die neue Fassung da war, wann sie zum ersten Mal zu
 * sehen war und warum Android die App dabei beendete. Anlass: Auf dem Fire TV verschwand das Fenster des Installers, und die App ließ
 * sich 1–2 Minuten lang nicht öffnen (Rückmeldungen vom 24. und 25.12.) – im Emulator ist davon nichts zu sehen.
 */
object UpdateTrace {
    private const val PREFS = "update_trace"
    private const val FROM = "from"
    private const val TO = "to"
    private const val ASKED = "asked"
    private const val REPLACED = "replaced"
    private const val OPENED = "opened"

    private fun prefs(context: Context) = context.securePrefs(PREFS)

    /**
     * Der Installer wird gleich für [version] geöffnet. true = schon einmal für ein Update, das dann nicht installiert wurde: Von damals
     * kann noch ein Fenster offen sein. Sofort gespeichert, denn Android beendet die App gleich.
     */
    fun asked(context: Context, version: String, now: Long = System.currentTimeMillis()): Boolean {
        val prefs = prefs(context)
        val before = prefs.getLong(ASKED, 0L) > 0 && prefs.getLong(REPLACED, 0L) == 0L && prefs.getString(FROM, null) == BuildConfig.VERSION_NAME
        prefs.edit().clear().putString(FROM, BuildConfig.VERSION_NAME).putString(TO, version).putLong(ASKED, now).commit()
        return before
    }

    /** Android meldet: Diese Fassung wurde eben installiert. */
    fun replaced(context: Context) = noteInstalled(context)

    /** Die App ist zu sehen. */
    fun opened(context: Context, now: Long = System.currentTimeMillis()) {
        noteInstalled(context)
        val prefs = prefs(context)
        if (prefs.getLong(REPLACED, 0L) > 0 && prefs.getLong(OPENED, 0L) == 0L) prefs.edit().putLong(OPENED, now).apply()
    }

    /**
     * Wann diese Fassung wirklich installiert wurde, sagt Android selbst. Seine Meldung darüber kommt oft viel später, auf dem Stick auch
     * erst, nachdem die App schon wieder offen war: Dann stand hier der Zeitpunkt der Meldung, und das Öffnen fehlte ganz (Bericht 26.12.).
     */
    private fun noteInstalled(context: Context) {
        val info = runCatching { context.packageManager.getPackageInfo(context.packageName, 0) }.getOrNull() ?: return
        val prefs = prefs(context)
        val known = prefs.getLong(REPLACED, 0L)
        if (!isNewInstall(info.firstInstallTime, info.lastUpdateTime, known, prefs.getString(TO, null) == BuildConfig.VERSION_NAME)) return
        // Nicht von der App angestoßen (Downloader, Kabel): Der Zeitpunkt zählt trotzdem.
        val edit = if (prefs.getLong(ASKED, 0L) in 1..info.lastUpdateTime && known == 0L) prefs.edit() else prefs.edit().clear()
        edit.putString(TO, BuildConfig.VERSION_NAME).putLong(REPLACED, info.lastUpdateTime).commit()
    }

    /** Eine Installation, die hier noch nicht steht? [sameVersion]: Eingetragen ist schon diese Fassung ([known], bis 0.75.0 zu spät). */
    internal fun isNewInstall(first: Long, last: Long, known: Long, sameVersion: Boolean): Boolean =
        last > first && (known == 0L || known < last || !sameVersion)

    /** Für den Kurzbericht; null = seit der Installation kein Update. */
    fun text(context: Context): String? {
        val prefs = prefs(context)
        val exits = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) emptyList() else runCatching {
            context.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(context.packageName, 0, 12).map { exit(it) }
        }.getOrDefault(emptyList())
        return describe(
            prefs.getString(FROM, null), prefs.getString(TO, null), prefs.getLong(ASKED, 0L), prefs.getLong(REPLACED, 0L), prefs.getLong(OPENED, 0L), exits,
        )
    }

    /** Ein Ende des Prozesses: wann, warum, war die App zu sehen? */
    data class Exit(val at: Long, val text: String)

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private fun exit(info: ApplicationExitInfo): Exit {
        val why = when (info.reason) {
            ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE -> "Absturz"
            ApplicationExitInfo.REASON_LOW_MEMORY -> "zu wenig Speicher"
            ApplicationExitInfo.REASON_ANR -> "reagierte nicht"
            ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "zusammen mit einer anderen App"
            ApplicationExitInfo.REASON_EXIT_SELF -> "von selbst"
            ApplicationExitInfo.REASON_SIGNALED -> "Signal ${info.status}"
            ApplicationExitInfo.REASON_USER_REQUESTED, ApplicationExitInfo.REASON_OTHER -> "vom System"
            else -> "Grund ${info.reason}"
        }
        val part = info.processName.substringAfter(':', "")
        val seen = if (info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND) ", zu sehen" else ""
        return Exit(info.timestamp, why + seen + (if (part.isEmpty()) "" else " ($part)") + info.description?.let { " – ${it.take(70)}" }.orEmpty())
    }

    internal fun describe(from: String?, to: String?, asked: Long, replaced: Long, opened: Long, exits: List<Exit>): String? {
        if (asked <= 0 && replaced <= 0) return null
        fun clock(at: Long) = DateFormat.getTimeInstance(DateFormat.MEDIUM, Locale.GERMANY).format(Date(at))
        val text = StringBuilder()
        if (asked > 0) text.append("${from ?: "?"} → ${to ?: "?"}, Installer geöffnet ${clock(asked)}") else text.append("auf ${to ?: "?"}, nicht aus der App heraus")
        text.append(when {
            replaced <= 0 -> ", nicht installiert"
            asked > 0 -> ", installiert nach ${(replaced - asked) / 1000} s"
            else -> ", installiert ${clock(replaced)}"
        })
        if (replaced > 0) text.append(if (opened > 0) ", geöffnet ${(opened - replaced) / 1000} s danach" else ", noch nicht geöffnet")
        // Nur was mit dem Update zu tun hat: vom Öffnen des Installers bis zehn Minuten nach dem Installieren.
        val start = if (asked > 0) asked else replaced - 5 * 60_000L
        val end = (if (replaced > 0) replaced else asked) + 10 * 60_000L
        val near = exits.filter { it.at in start..end }.sortedBy { it.at }
        if (near.isNotEmpty()) text.append(near.joinToString("; ", prefix = "; beendet: ") { "${clock(it.at)} ${it.text}" })
        return text.toString()
    }
}
