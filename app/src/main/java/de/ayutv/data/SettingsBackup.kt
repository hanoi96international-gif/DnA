package de.ayutv.data

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataMigration
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferencesSerializer
import androidx.datastore.preferences.core.emptyPreferences
import okio.buffer
import okio.sink
import okio.source
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Zweite Fassung der Einstellungen. Ist die Datei beschädigt oder leer (Strom weg, Speicherfehler), gilt sie – sonst ginge die
 * App mit leeren Einstellungen auf: ohne Proxy (der Anbieter sähe die eigene IP), ohne PIN, und niemand merkte es.
 */
object SettingsBackup {
    private const val TAG = "AyuSettings"

    fun file(context: Context) = File(context.filesDir, "settings.sicher")

    /** Beschädigte Datei: leer beginnen, [restore] füllt sie gleich darauf aus der zweiten Fassung. */
    val onCorruption = ReplaceFileCorruptionHandler<Preferences> {
        Log.e(TAG, "Einstellungen beschädigt", it)
        emptyPreferences()
    }

    /** Läuft beim ersten Lesen: Ist gar nichts eingestellt, obwohl es eine zweite Fassung gibt, kommt sie zurück. */
    fun restore(file: File) = object : DataMigration<Preferences> {
        override suspend fun shouldMigrate(currentData: Preferences) = currentData.asMap().isEmpty() && file.isFile

        override suspend fun migrate(currentData: Preferences): Preferences =
            (read(file) ?: currentData).also { Log.w(TAG, "Einstellungen aus der zweiten Fassung: ${it.asMap().size}") }

        override suspend fun cleanUp() = Unit
    }

    /** Die zweite Fassung, null wenn es keine gibt oder auch sie unlesbar ist. */
    suspend fun read(file: File): Preferences? = attempt {
        file.source().buffer().use { PreferencesSerializer.readFrom(it) }
    }.getOrNull()?.takeIf { it.asMap().isNotEmpty() }

    /** Nach jeder Änderung: daneben schreiben, auf den Speicher zwingen, dann tauschen. Leeres überschreibt nie etwas. */
    suspend fun save(prefs: Preferences, file: File) {
        if (prefs.asMap().isEmpty() || prefs == read(file)) return
        val fresh = File(file.path + ".neu")
        try {
            FileOutputStream(fresh).use { out ->
                val sink = out.sink().buffer()
                PreferencesSerializer.writeTo(prefs, sink)
                sink.flush()
                out.fd.sync()
            }
            if (!fresh.renameTo(file)) throw IOException("Zweite Fassung lässt sich nicht ersetzen")
        } finally {
            fresh.delete()
        }
    }
}
