package de.ayutv.data.repo

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import de.ayutv.AyuApp
import java.util.concurrent.TimeUnit

/**
 * Hält Playlists und TV-Guide aktuell, auch wenn die App gerade nicht offen ist: Beim nächsten
 * Einschalten ist „Jetzt läuft“ sofort richtig, statt erst nach einem Abgleich.
 */
class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val container = (applicationContext as AyuApp).container
        // Läuft gerade etwas im Player oder geht jemand durch die Menüs: später (der Import würde Speicher und Rechner mit ihnen teilen).
        // Bis 0.75.0 begann er sofort beim Öffnen der App, wenn er überfällig war: genau dann, wenn alles am langsamsten ist. Zuerst nach
        // 30 Sekunden, dann immer später (nach zwei Stunden auf jeden Fall).
        if (container.inUse && runAttemptCount < 8) return Result.retry()
        return runCatching {
            container.playlists.syncAll()
            container.refreshTeamReminders()
        }.fold({ Result.success() }, { Result.retry() })
    }

    companion object {
        fun schedule(context: Context) {
            // Alle 8 Stunden (vorher 6): Fällig wird der TV-Guide nach 8, Sender und Filme nach 12 Stunden – öfter weckte
            // nur die App im Hintergrund, ohne dass etwas zu tun war. UPDATE übernimmt den neuen Abstand für bestehende Geräte.
            val request = PeriodicWorkRequestBuilder<SyncWorker>(8, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork("sync", ExistingPeriodicWorkPolicy.UPDATE, request)
        }
    }
}
