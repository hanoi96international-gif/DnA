package de.ayutv.data.update

import android.content.Context
import android.util.Log
import androidx.profileinstaller.ProfileInstaller
import de.ayutv.BuildConfig
import de.ayutv.data.DeviceInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Schnelle Menüs nach einem Update, ohne dass jemand darauf wartet (Android 9–11, Fire TV).
 *
 * Der Installer des Geräts bietet nach einem Update sofort „Öffnen“ an, übersetzt die App dabei aber nicht in schnellen
 * Maschinencode – das holt Android erst nach, wenn das Gerät lange ruht. Beim Installieren mitübersetzen (0.74.3 bis 0.74.5) ging,
 * sperrte die App aber eine Minute lang und zeigte kein „Öffnen“. Deshalb bittet die App hier selbst darum, sobald sie eine Weile nicht
 * zu sehen ist und nichts spielt oder aufnimmt. 0.74.8 tat es schon gleich nach dem Installieren, während „Öffnen“ zu sehen war: Das
 * nahm dem Stick Rechenzeit und Speicher genau dann, wenn jemand die App öffnen will, und brachte nichts – den schnellen Code benutzt
 * erst ein neu gestarteter Prozess. Der alte endet nach dem Übersetzen von selbst, solange niemand die App ansieht oder öffnet.
 * Lehnt das Gerät ab oder beendet es die App dabei, bleibt alles wie zuvor.
 */
class SelfCompile internal constructor(
    private val scope: CoroutineScope,
    /** Nicht zu sehen, nichts läuft: Jetzt stört das Übersetzen niemanden. */
    private val quiet: () -> Boolean,
    /** Darf der Prozess enden? Nur ein neu gestarteter benutzt den schnellen Code. */
    private val canEnd: () -> Boolean,
    private val end: () -> Unit,
    private val quietMs: Long,
    private val soonMs: Long,
    /** Übersetzen lassen; true = jetzt übersetzt. */
    private val translate: () -> Boolean,
) {
    constructor(context: Context, scope: CoroutineScope, quiet: () -> Boolean, canEnd: () -> Boolean, end: () -> Unit) :
        this(scope, quiet, canEnd, { android.os.Handler(android.os.Looper.getMainLooper()).post { if (!installing && quiet() && canEnd()) end() } }, QUIET_MS, SOON_MS, { translate(context) })

    private var waiting: Job? = null
    @Volatile private var working = false

    /** Die App ist nicht mehr zu sehen (oder im Hintergrund gestartet). */
    @Synchronized fun onHidden() {
        waiting?.cancel()
        waiting = scope.launch {
            // Schon übersetzt: Es fehlt nur der neue Prozess. Kurz warten, falls jemand gleich zurückkommt.
            delay(if (fresh) soonMs else quietMs)
            // Läuft gerade noch etwas (Aufnahme, Playlist, Update), später noch einmal nachsehen.
            while (installing || !quiet()) delay(if (fresh) soonMs else quietMs)
            // Ab hier nicht mehr abbrechen: Das System arbeitet weiter, auch wenn hier niemand mehr zuhört.
            scope.launch { work() }
        }
    }

    @Synchronized fun onVisible() {
        // Zurück aus dem Installer, ohne zu installieren (sonst liefe dieser Prozess nicht mehr).
        installing = false
        waiting?.cancel()
        waiting = null
    }

    private suspend fun work() {
        synchronized(this) {
            if (working) return
            working = true
        }
        try {
            if (!fresh) fresh = withContext(Dispatchers.IO) { translate() }
        } finally {
            working = false
        }
        if (fresh && !installing && quiet() && canEnd()) {
            Log.i(TAG, "Übersetzt – Neustart im Hintergrund, damit der schnelle Code gilt")
            end()
        }
    }

    companion object {
        private const val TAG = "DnASelfCompile"
        private const val PREFS = "self_compile"
        private const val VERSION = "version"
        private const val TRIES = "tries"
        private const val ANSWER = "answer"
        private const val RUNNING = "running"
        private const val KILLED = "killed"
        private const val LIKE_TV = "like_tv"
        private const val QUIET_MS = 60_000L
        private const val SOON_MS = 5_000L
        private const val MAX_TRIES = 3
        /** So oft endete die App beim Übersetzen (mit verschiedenen Fassungen): Dann verträgt es dieses Gerät nicht. */
        private const val MAX_KILLED = 2

        /** Der Installer des Geräts ist für ein Update offen (siehe [Updater.install]). */
        @Volatile var installing = false

        /** Übersetzt, seit dieser Prozess läuft – er selbst arbeitet noch mit dem langsamen Code. */
        @Volatile var fresh = false
            private set

        /** Für Tests. */
        internal fun reset() { fresh = false; installing = false }

        /**
         * Nur ein Fernseher beendet den alten Prozess von selbst. Handys übersetzen im Hintergrund vielleicht gerade für den Fernseher,
         * und wer dort kurz die App wechselt, füllt vielleicht gerade etwas aus; ihre Apps beendet Android ohnehin oft genug.
         */
        fun endsItself(context: Context): Boolean = !DeviceInfo.isPhone(context) ||
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(LIKE_TV, false)

        /** Für den Test im Emulator, der als Handy zählt: Nach dem Update verhält sich die App hier wie auf dem Fernseher. */
        @androidx.annotation.VisibleForTesting
        fun behaveLikeTv(context: Context) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(LIKE_TV, true).commit()
        }

        /** Für den Kurzbericht: Antwort des Geräts, wenn es das Übersetzen dieser Fassung abgelehnt hat. */
        fun refusal(context: Context): String? = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .takeIf { it.getInt(VERSION, 0) == BuildConfig.VERSION_CODE }?.getString(ANSWER, null)

        /** true = jetzt übersetzt. Dauert je nach Gerät eine bis mehrere Minuten. */
        private fun translate(context: Context): Boolean {
            // Debug-Fassungen übersetzt Android nie so; Testläufe soll es nicht stören.
            if (BuildConfig.DEBUG) return false
            if (Precompiled.translated(context) != false) return false
            // Ohne Profil übersetzte Android nichts. Von selbst läge es erst einige Sekunden nach dem ersten Öffnen bereit.
            runCatching { ProfileInstaller.writeProfile(context) }
            if (File("/data/misc/profiles/cur/0/${context.packageName}/primary.prof").length() == 0L) return false
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            // Beim letzten Mal kam keine Antwort mehr: Das Gerät beendete die App dabei. Mit dieser Fassung nicht noch einmal.
            if (prefs.getBoolean(RUNNING, false)) {
                val killed = prefs.getInt(KILLED, 0) + 1
                prefs.edit().remove(RUNNING).putInt(KILLED, killed).putInt(TRIES, MAX_TRIES).putString(ANSWER, "App dabei beendet ($killed.)").commit()
                Log.w(TAG, "Die App endete beim Übersetzen ($killed. Mal)")
            }
            if (prefs.getInt(KILLED, 0) >= MAX_KILLED) return false
            val tried = if (prefs.getInt(VERSION, 0) == BuildConfig.VERSION_CODE) prefs.getInt(TRIES, 0) else 0
            if (tried >= MAX_TRIES) return false
            prefs.edit().putInt(VERSION, BuildConfig.VERSION_CODE).putInt(TRIES, tried + 1).putBoolean(RUNNING, true).remove(ANSWER).commit()
            Log.i(TAG, "Übersetzen beginnt")
            val started = System.nanoTime()
            val answer = runCatching {
                val process = ProcessBuilder("/system/bin/cmd", "package", "compile", "-m", "speed-profile", "-f", context.packageName)
                    .redirectErrorStream(true).start()
                process.outputStream.close()
                process.inputStream.bufferedReader().use { it.readText() }.trim().also { process.waitFor() }
            }.getOrElse { it.message ?: it.javaClass.simpleName }
            val done = Precompiled.translated(context) == true
            prefs.edit().remove(RUNNING).commit()
            Log.i(TAG, "Übersetzen angefragt: „$answer“ nach ${(System.nanoTime() - started) / 1_000_000_000} s, übersetzt: $done")
            if (!done) prefs.edit().putString(ANSWER, answer.lineSequence().firstOrNull().orEmpty().take(120)).apply()
            return done
        }
    }
}
