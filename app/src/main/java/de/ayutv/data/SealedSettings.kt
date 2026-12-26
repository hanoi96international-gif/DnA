package de.ayutv.data

import android.content.Context
import de.ayutv.Log
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataMigration
import androidx.datastore.core.DataStore
import androidx.datastore.core.FileStorage
import androidx.datastore.core.Serializer
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferencesSerializer
import androidx.datastore.preferences.core.emptyPreferences
import de.ayutv.data.security.SealedStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okio.Buffer
import java.io.File
import java.io.InputStream
import java.io.OutputStream

/**
 * Die Einstellungen, ganz verschlüsselt. Früher waren nur Passwörter und Schlüssel darin geschützt; Proxy-Adresse, Benutzernamen,
 * Suchverlauf, Sender-Vorlieben und die Prüfsumme der PIN standen lesbar in der Datei.
 */
object SealedSettings {
    private const val TAG = "AyuSettings"
    private const val NAME = "settings"

    fun file(context: Context) = File(context.filesDir, "settings.dna")
    /** Datei früherer Versionen (lesbar): Sie wird übernommen und gelöscht. */
    private fun oldFile(context: Context) = File(context.filesDir, "datastore/settings.preferences_pb")

    @Volatile private var store: DataStore<Preferences>? = null

    /** Eine einzige Instanz: Zwei für dieselbe Datei sind nicht erlaubt. */
    fun of(context: Context): DataStore<Preferences> = store ?: synchronized(this) {
        store ?: (context.applicationContext ?: context).let { app ->
            create(file(app), oldFile(app), SettingsBackup.file(app), CoroutineScope(Dispatchers.IO + SupervisorJob() + de.ayutv.BackgroundErrors.handler))
        }.also { store = it }
    }

    /**
     * Beschädigt: weiter mit der zweiten Fassung ([SettingsBackup]). Ohne das warf jedes Lesen einen Fehler, und die App
     * ließ sich gar nicht mehr öffnen.
     */
    fun create(file: File, old: File, copy: File, scope: CoroutineScope): DataStore<Preferences> = PreferenceDataStoreFactory.create(
        storage = FileStorage(Format) { file },
        corruptionHandler = SettingsBackup.onCorruption,
        migrations = listOf(takeOver(old), SettingsBackup.restore(copy)),
        scope = scope,
    )

    suspend fun pack(prefs: Preferences): ByteArray = Buffer().also { PreferencesSerializer.writeTo(prefs, it) }.readByteArray()

    suspend fun unpack(bytes: ByteArray): Preferences = PreferencesSerializer.readFrom(Buffer().write(bytes))

    /** Die Einstellungen als eine versiegelte Datei. */
    private object Format : Serializer<Preferences> {
        override val defaultValue: Preferences get() = emptyPreferences()

        override suspend fun readFrom(input: InputStream): Preferences {
            val plain = SealedStore.files.seal.open(NAME, input.readBytes()) ?: throw CorruptionException("Einstellungen nicht lesbar")
            return unpack(plain)
        }

        override suspend fun writeTo(t: Preferences, output: OutputStream) = output.write(SealedStore.files.seal.seal(NAME, pack(t)))
    }

    /** Einstellungen früherer Versionen übernehmen. Gelöscht wird die lesbare Datei erst, wenn die verschlüsselte sicher steht. */
    private fun takeOver(old: File) = object : DataMigration<Preferences> {
        override suspend fun shouldMigrate(currentData: Preferences) = old.isFile

        override suspend fun migrate(currentData: Preferences): Preferences {
            // Schon übernommen, nur das Löschen fehlte noch.
            if (currentData.asMap().isNotEmpty()) return currentData
            val before = attempt { unpack(old.readBytes()) }.onFailure { Log.e(TAG, "Alte Einstellungen beschädigt", it) }.getOrNull()
            return (before ?: currentData).also { Log.i(TAG, "Einstellungen übernommen und verschlüsselt: ${it.asMap().size}") }
        }

        override suspend fun cleanUp() {
            old.delete()
            old.parentFile?.takeIf { it.list().isNullOrEmpty() }?.delete()
        }
    }
}
