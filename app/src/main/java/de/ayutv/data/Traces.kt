package de.ayutv.data

import android.app.NotificationManager
import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import de.ayutv.AppContainer
import de.ayutv.AyuApp
import de.ayutv.CrashReport
import de.ayutv.Log
import de.ayutv.NativeCrashLog
import de.ayutv.data.security.Vault
import de.ayutv.data.security.securePrefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Spuren löschen, sobald die App geschlossen ist: Protokolle und Berichte (was wann lief, was schiefging), die letzten Suchen, Reste von
 * Live-Pause und Downloads und was auf der Startseite des Fire TV stand. Es bleibt, was der Nutzer wiederfinden will: Playlists, Favoriten,
 * Einstellungen, „Weiter schauen“ und Aufnahmen, alles verschlüsselt.
 *
 * „Geschlossen“ heißt auf dem Fernseher meist: Startseite-Taste. Die App läuft dann unsichtbar weiter, bis das System sie beendet. Deshalb
 * wird kurz nach dem Verschwinden gelöscht, und nicht erst beim Ende des Prozesses. Beendet das System sie vorher, holt es eine Aufgabe
 * nach ([Sweep]), spätestens der nächste Start.
 */
class Traces(private val context: Context, private val container: AppContainer, private val busy: () -> Boolean) {
    private val prefs by lazy { context.securePrefs("traces") }
    private val lock = Mutex()
    private var pending: Job? = null
    @Volatile private var away = false

    /** Die App ist nicht mehr zu sehen. */
    fun hidden() {
        away = true
        pending?.cancel()
        pending = container.scope.launch(Dispatchers.IO) {
            if (!container.settings.current().wipeOnClose) return@launch
            lock.withLock { prefs.edit().putBoolean(OWED, true).commit() }
            runCatching {
                WorkManager.getInstance(context).enqueueUniqueWork(
                    WORK, ExistingWorkPolicy.REPLACE, OneTimeWorkRequestBuilder<Sweep>().setInitialDelay(2, TimeUnit.MINUTES).build(),
                )
            }
            // Nur kurz weg (andere App nachsehen, Erlaubnis bestätigen): Das ist kein Schließen.
            delay(GRACE_MS)
            while (!sweep()) delay(30_000)
        }
    }

    /** Die App ist wieder da. Beim allerersten Mal nach dem Start: nachholen, was beim letzten Schließen nicht mehr ging. */
    fun shown() {
        away = false
        pending?.cancel()
        pending = container.scope.launch(Dispatchers.IO) {
            runCatching { WorkManager.getInstance(context).cancelUniqueWork(WORK) }
            catchUp()
            lock.withLock { if (!away) prefs.edit().putBoolean(OWED, false).commit() }
        }
    }

    /**
     * Einmal nach dem Start nachholen, was beim letzten Schließen nicht mehr ging. Danach darf die App wieder ansehen, was vom letzten Mal
     * übrig ist: Der Bericht über einen Absturz entsteht aus dem alten Protokoll. Ohne dieses Warten lag er manchmal nach dem Löschen wieder da.
     */
    suspend fun catchUp() = withContext(Dispatchers.IO) {
        lock.withLock {
            if (caughtUp) return@withContext
            if (prefs.getBoolean(OWED, false) && container.settings.current().wipeOnClose) wipe(context, container, timeshift = false)
            caughtUp = true
        }
    }

    /** true = erledigt (oder nichts zu tun); false = gerade läuft noch etwas (Aufnahme, Übertragung zum Fernseher, Abgleich). */
    suspend fun sweep(): Boolean = lock.withLock {
        if (!container.settings.current().wipeOnClose || !prefs.getBoolean(OWED, false)) return true
        if (busy()) return false
        wipe(context, container, timeshift = (context.applicationContext as AyuApp).playersClosed)
        prefs.edit().putBoolean(OWED, false).commit()
        true
    }

    /** Nachholen, falls das System die App gleich nach dem Schließen beendet hat. */
    class Sweep(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
        override suspend fun doWork(): Result = if ((applicationContext as AyuApp).traces.sweep()) Result.success() else Result.retry()
    }

    companion object {
        private const val TAG = "AyuTraces"
        private const val OWED = "owed"
        private const val WORK = "traces"
        internal const val GRACE_MS = 15_000L
        @Volatile private var caughtUp = false

        /** Dateien, in denen steht, was lief und was schiefging. */
        val FILES: List<String> = Diagnostics.FILES + listOf(CrashReport.FILE, NativeCrashLog.FILE, PlaybackBeacon.FILE, de.ayutv.data.translate.RemoteTranslator.STEP_FILE)

        /** [timeshift]: auch die Live-Pause (nur, wenn kein Player mehr offen ist, der sie noch braucht). */
        suspend fun wipe(context: Context, container: AppContainer, timeshift: Boolean): Unit = withContext(Dispatchers.IO) {
            suspend fun step(what: String, block: suspend () -> Unit) = try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, what, e)
            }
            step("Protokolle") { for (name in FILES) for (file in listOf(File(context.filesDir, name), File(context.filesDir, "$name.neu"))) file.delete() }
            step("Suchen") { container.settings.clearSearchHistory() }
            step("Startseite des Geräts") { FireTvHome.remove(context) }
            step("Reste") {
                if (timeshift) File(context.cacheDir, "timeshift").listFiles().orEmpty().forEach { it.deleteRecursively() }
                if (container.playlists.state.value !is de.ayutv.data.repo.SyncState.Running) File(context.cacheDir, "import").listFiles().orEmpty().forEach { it.deleteRecursively() }
            }
            step("Meldungen") {
                // Alte Erinnerungen („Jetzt: …“) und fertige Aufnahmen bleiben sonst in der Benachrichtigungsliste stehen.
                val manager = context.getSystemService(NotificationManager::class.java)
                val old = System.currentTimeMillis() - 3 * 3_600_000L
                for (n in manager.activeNotifications) if (!n.isOngoing && n.postTime < old) manager.cancel(n.tag, n.id)
            }
            step("Merkwerte") { Vault.flush() }
        }
    }
}
