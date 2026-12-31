package de.ayutv.data.repo

import de.ayutv.data.security.securePrefs
import android.content.Context
import android.os.SystemClock
import de.ayutv.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import de.ayutv.AppContainer
import de.ayutv.AyuApp
import de.ayutv.data.db.ChannelEntity
import de.ayutv.data.parse.ChannelQuality
import de.ayutv.data.parse.ChannelVariants
import de.ayutv.player.PlayerActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Sender-Check in der Ruhezeit: Fassungen doppelt geführter Sender (und Favoriten) kurz unsichtbar anspielen,
 * ohne Bild und Ton zu dekodieren. Gemessen werden Auflösung, Startzeit und ob die Fassung überhaupt läuft.
 * Damit zeigt die Liste je Sender die wirklich beste Fassung, der Qualitätsfilter kennt die echte Auflösung, und
 * ausgefallene Fassungen landen hinten. Läuft nie, während ein Film oder Sender läuft (Verbindungslimit).
 */
class ChannelCheckWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val container = (applicationContext as AyuApp).container
        if (!container.settings.current().channelCheck) return Result.success()
        val quick = inputData.getBoolean(KEY_QUICK, false)
        // Schwaches Gerät und die Menüs sind offen: später noch einmal (in 10 Minuten), damit die Bedienung flüssig bleibt.
        if (quick && de.ayutv.ui.UiPerformance.reduced && container.foreground?.get() != null) return Result.retry()
        runCatching {
            val check = ChannelCheck(applicationContext, container)
            if (quick) check.run(QUICK_BUDGET_MS, maxChannels = QUICK_CHANNELS, quick = true) else check.run(BUDGET_MS)
        }.onFailure { Log.w(TAG, "Sender-Check", it) }
        return Result.success()
    }

    companion object {
        const val TAG = "DnAChannelCheck"
        private const val BUDGET_MS = 8 * 60_000L
        private const val QUICK_BUDGET_MS = 5 * 60_000L
        private const val QUICK_CHANNELS = 40
        private const val KEY_QUICK = "quick"

        private fun constraints(idle: Boolean) = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .apply { if (idle) setRequiresDeviceIdle(true) }
            .build()

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<ChannelCheckWorker>(6, TimeUnit.HOURS).setConstraints(constraints(idle = true)).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork("channel-check", ExistingPeriodicWorkPolicy.KEEP, request)
        }

        fun runNow(context: Context) {
            val request = OneTimeWorkRequestBuilder<ChannelCheckWorker>().setConstraints(constraints(idle = false)).build()
            WorkManager.getInstance(context).enqueueUniqueWork("channel-check-now", ExistingWorkPolicy.KEEP, request)
        }

        /**
         * Kurzer Check gleich nach dem Laden einer Playlist (nicht erst nachts): Favoriten, Sportsender und zuletzt
         * geschaute Sender, damit „Best of“ und die beste Fassung je Sender sofort etwas zeigen. Eine Minute
         * Verzögerung, damit der Import und das erste Umschalten nicht um die Verbindung konkurrieren.
         */
        fun runQuick(context: Context) {
            val request = OneTimeWorkRequestBuilder<ChannelCheckWorker>()
                .setConstraints(constraints(idle = false))
                .setInitialDelay(1, TimeUnit.MINUTES)
                .setBackoffCriteria(androidx.work.BackoffPolicy.LINEAR, 10, TimeUnit.MINUTES)
                .setInputData(androidx.work.workDataOf(KEY_QUICK to true))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("channel-check-quick", ExistingWorkPolicy.REPLACE, request)
        }
    }
}

/** Je Sendername nur eine Fassung (die nach Namen beste), damit der kurze Check viele verschiedene Sender schafft. */
internal object ContentPicks {
    fun onePerName(channels: List<ChannelEntity>): List<ChannelEntity> =
        channels.groupBy { ChannelVariants.key(it.name) ?: it.name.lowercase() }.values
            .map { group -> group.minBy { ChannelQuality.score(it.key, it.name) } }
}

/** Die eigentliche Prüfung (auch direkt aufrufbar, z. B. im Gerätetest). */
class ChannelCheck(private val context: Context, private val container: AppContainer) {
    private val prefs = context.securePrefs("channel_check")

    /** Ergebnis des letzten Laufs (für die Einstellungen). */
    val lastResult: String? get() = prefs.getString("last", null)

    /** Wird die Verbindung zum Anbieter gerade gebraucht: Player offen, Aufnahme oder Download läuft (auch nachts)? */
    private fun busy(): Boolean = container.foreground?.get() is PlayerActivity || container.recordings.running

    /** [quick]: nur Favoriten, Sportsender und zuletzt geschaute Sender (für „Best of“ gleich nach dem Import). */
    suspend fun run(budgetMs: Long, maxChannels: Int = Int.MAX_VALUE, quick: Boolean = false): String {
        running = true
        try {
            return check(budgetMs, maxChannels, quick)
        } finally {
            running = false
        }
    }

    private suspend fun check(budgetMs: Long, maxChannels: Int, quick: Boolean): String {
        val started = SystemClock.elapsedRealtime()
        val now = System.currentTimeMillis()
        val all = container.db.channels().all()
        val favorites = container.db.favorites().keys().toHashSet()
        val recent = container.db.history().recentLiveKeys(40).toHashSet()
        fun sport(c: ChannelEntity) = de.ayutv.data.parse.ProgrammeText.isSportChannel(c.name) || c.groupTitle.contains("sport", ignoreCase = true)
        // Zuerst Favoriten, dann zuletzt geschaute, dann Sport, dann Fassungen doppelter Sender (dort entscheidet der
        // Check); je seit drei Tagen ungeprüft.
        val variants = if (quick) emptyList() else ChannelVariants.groups(all, { it.name }, { it.playlistId }).flatten()
        val sportChannels = if (quick) all.filter(::sport).let { list -> ContentPicks.onePerName(list) } else emptyList()
        val candidates = (all.filter { it.key in favorites } + all.filter { it.key in recent } + sportChannels + variants).distinctBy { it.key }
            .filter { ChannelQuality.info(it.key)?.let { info -> de.ayutv.data.parse.SparseSync.due(info.checkedAt, RECHECK_MS, now) } ?: true }
            .sortedBy { if (it.key in favorites) 0 else if (it.key in recent) 1 else 2 }
        var checked = 0
        var working = 0
        // Ein Ausfall zählt erst, wenn kurz danach ein anderer Sender läuft: Bei einer Störung der Leitung, des Proxys oder des
        // Anbieters galten sonst alle geprüften Sender als defekt, und die Listen zeigten andere Fassungen.
        val failed = de.ayutv.player.FailedChannels()
        var failedInRow = 0
        // Schwaches Gerät: nicht prüfen, während jemand die Menüs bedient (Netz und Rechner gehören der Bedienung).
        val weak = de.ayutv.ui.UiPerformance.reduced
        for (channel in candidates) {
            if (checked >= maxChannels || SystemClock.elapsedRealtime() - started > budgetMs) break
            // Läuft etwas im Player oder eine Aufnahme: aufhören, sonst nähme der Check die einzige Verbindung beim Anbieter weg.
            val shown = container.foreground?.get()
            if (busy() || (weak && shown != null)) break
            val result = probe(channel, stopWhenWatching = true)
            // Mitten im Test wurde ein Sender gestartet: sofort aufgehört, nichts eintragen.
            if (result.first < 0 && busy()) break
            if (result.first < 0) {
                // Ersatzfilm statt des Senders: Die vorige Verbindung ist beim Anbieter noch nicht zu. Über den Sender sagt das nichts.
                delay(3_000)
                continue
            }
            checked++
            val at = SystemClock.elapsedRealtime()
            if (result.first > 0) {
                working++
                failedInRow = 0
                ChannelQuality.recordCheck(channel.key, result.first, result.second)
                failed.works(channel.key, at).forEach { ChannelQuality.recordCheck(it, 0, 0) }
            } else {
                failedInRow++
                failed.failed(channel.key, at)
            }
            Log.i(ChannelCheckWorker.TAG, "${channel.name}: ${if (result.first > 0) "${result.first}p, ${result.second} ms" else "läuft nicht"}")
            // Gar nichts läuft: Störung statt defekter Sender – beim nächsten Mal weiter.
            if (failedInRow >= OUTAGE_AFTER) break
        }
        ChannelQuality.saveIfChanged(container.qualityFile)
        val summary = "$checked Fassungen geprüft, $working laufen" + (if (candidates.size > checked) ", ${candidates.size - checked} folgen beim nächsten Mal" else "")
        prefs.edit().putString("last", "${java.text.SimpleDateFormat("dd.MM. HH:mm", java.util.Locale.GERMANY).format(java.util.Date())}: $summary").apply()
        return summary
    }

    /**
     * Auflösung (Höhe, 0 = läuft nicht) und Zeit bis zur ersten Bildinformation. Mit [stopWhenWatching] bricht der Test
     * sofort ab (Höhe −1), sobald der Player startet: Viele Zugänge erlauben nur eine Verbindung, und der Test darf
     * sie dem gerade gestarteten Sender nicht wegnehmen.
     */
    suspend fun probe(channel: ChannelEntity, stopWhenWatching: Boolean = false): Pair<Int, Long> = coroutineScope {
        val started = SystemClock.elapsedRealtime()
        fun late() = SystemClock.elapsedRealtime() - started > PROBE_TIMEOUT_MS
        // Eigene Aufrufliste, damit sich genau dieser Test kappen lässt: Er steht meist in einem blockierenden Lesen, und ohne
        // Kappen hielt er die einzige Verbindung beim Anbieter bis zu 30 Sekunden fest – auch wenn schon ein Sender startete.
        val stopped = java.util.concurrent.atomic.AtomicBoolean(false)
        val calls = de.ayutv.data.net.LoadCalls(stopped::get)
        val http = de.ayutv.data.net.ProviderTls.aside(container.http).newBuilder().addInterceptor(calls).build()
        val guard = launch(Dispatchers.Default) {
            try {
                while (!late() && !(stopWhenWatching && busy())) delay(200)
            } finally {
                stopped.set(true)
                calls.cancelAll()
            }
        }
        val height = withContext(Dispatchers.IO) {
            runCatching {
                de.ayutv.player.dna.engine.DnaProbe.videoHeight(http, de.ayutv.data.net.ProviderTls.playable(channel.url), channel.userAgent ?: DEFAULT_AGENT) { stopped.get() }
            }.getOrDefault(0)
        }
        guard.cancel()
        val result = when {
            height > 0 -> height to SystemClock.elapsedRealtime() - started
            height < 0 && !stopped.get() || stopWhenWatching && busy() -> -1 to 0L
            else -> 0 to 0L
        }
        // Dem Anbieter Zeit geben, die Verbindung zu schließen (sonst 403 „zu viele Verbindungen“ beim nächsten).
        if (result.first >= 0) delay(600)
        result
    }

    companion object {
        /** Prüft gerade: Die Verbindung zum Anbieter ist belegt. */
        @Volatile var running = false
            private set
        private const val RECHECK_MS = 3 * 24 * 3_600_000L
        private const val PROBE_TIMEOUT_MS = 10_000L
        private const val OUTAGE_AFTER = 8
        private const val DEFAULT_AGENT = de.ayutv.data.AppSettings.DEFAULT_USER_AGENT
    }
}
