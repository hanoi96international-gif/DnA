package de.ayutv.data.update

import android.content.Context
import android.util.Log
import de.ayutv.BuildConfig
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
 * sperrte die App aber eine Minute lang und zeigte kein „Öffnen“. Deshalb bittet die App hier selbst darum: sobald sie eine Weile
 * nicht zu sehen ist und nichts spielt oder aufnimmt. Lehnt das Gerät ab, bleibt alles wie zuvor.
 */
class SelfCompile(
    private val context: Context,
    private val scope: CoroutineScope,
    /** Nicht zu sehen, nichts läuft: Jetzt stört das Übersetzen niemanden. */
    private val quiet: () -> Boolean,
    /** Darf der Prozess enden? Nur ein neu gestarteter benutzt den schnellen Code. */
    private val canEnd: () -> Boolean,
    private val end: () -> Unit,
) {
    private var waiting: Job? = null
    @Volatile private var working = false
    /** Übersetzt, seit dieser Prozess läuft – er selbst arbeitet noch mit dem langsamen Code. */
    @Volatile private var fresh = false

    /** Die App ist nicht mehr zu sehen (oder im Hintergrund gestartet). */
    @Synchronized fun onHidden() {
        // Debug-Fassungen übersetzt Android nie so; Testläufe soll es nicht stören.
        if (BuildConfig.DEBUG || !Precompiled.supported) return
        waiting?.cancel()
        waiting = scope.launch {
            delay(QUIET_MS)
            // Läuft gerade noch etwas (Aufnahme, Playlist), später noch einmal nachsehen.
            while (!quiet()) delay(QUIET_MS)
            // Ab hier nicht mehr abbrechen: Das System arbeitet weiter, auch wenn hier niemand mehr zuhört.
            scope.launch { work() }
        }
    }

    @Synchronized fun onVisible() {
        waiting?.cancel()
        waiting = null
    }

    private suspend fun work() {
        if (working) return
        working = true
        try {
            if (!fresh) fresh = withContext(Dispatchers.IO) { translate() }
        } finally {
            working = false
        }
        if (fresh && quiet() && canEnd()) {
            Log.i(TAG, "Übersetzt – Neustart im Hintergrund, damit der schnelle Code gilt")
            withContext(Dispatchers.Main) { if (quiet() && canEnd()) end() }
        }
    }

    /** true = jetzt übersetzt. Dauert je nach Gerät eine bis mehrere Minuten. */
    private fun translate(): Boolean {
        if (Precompiled.translated(context) != false) return false
        // Ohne Profil übersetzte Android nichts. Es liegt ab dem ersten Start der neuen Fassung bereit (ProfileInstaller).
        if (File("/data/misc/profiles/cur/0/${context.packageName}/primary.prof").length() == 0L) return false
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val tried = if (prefs.getInt(VERSION, 0) == BuildConfig.VERSION_CODE) prefs.getInt(TRIES, 0) else 0
        if (tried >= MAX_TRIES) return false
        prefs.edit().putInt(VERSION, BuildConfig.VERSION_CODE).putInt(TRIES, tried + 1).remove(ANSWER).commit()
        val started = System.nanoTime()
        val answer = runCatching {
            val process = ProcessBuilder("/system/bin/cmd", "package", "compile", "-m", "speed-profile", "-f", context.packageName)
                .redirectErrorStream(true).start()
            process.outputStream.close()
            process.inputStream.bufferedReader().use { it.readText() }.trim().also { process.waitFor() }
        }.getOrElse { it.message ?: it.javaClass.simpleName }
        val done = Precompiled.translated(context) == true
        Log.i(TAG, "Übersetzen angefragt: „$answer“ nach ${(System.nanoTime() - started) / 1_000_000_000} s, übersetzt: $done")
        if (!done) prefs.edit().putString(ANSWER, answer.lineSequence().firstOrNull().orEmpty().take(120)).apply()
        return done
    }

    companion object {
        private const val TAG = "DnASelfCompile"
        private const val PREFS = "self_compile"
        private const val VERSION = "version"
        private const val TRIES = "tries"
        private const val ANSWER = "answer"
        private const val QUIET_MS = 60_000L
        private const val MAX_TRIES = 3

        /** Für den Kurzbericht: Antwort des Geräts, wenn es das Übersetzen dieser Fassung abgelehnt hat. */
        fun refusal(context: Context): String? = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .takeIf { it.getInt(VERSION, 0) == BuildConfig.VERSION_CODE }?.getString(ANSWER, null)
    }
}
