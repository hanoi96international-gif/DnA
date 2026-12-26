package de.ayutv.data.record

import de.ayutv.data.security.writeSealed
import de.ayutv.data.security.readSealed
import de.ayutv.data.security.SealedMedia
import de.ayutv.data.security.SealedStore
import de.ayutv.data.toTheEnd
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Aufnahmen (Live-Sendungen, zur geplanten Zeit) und Downloads (Filme/Folgen fürs Handy unterwegs).
 * Beides lädt [RecordingService] im Vordergrund; die Liste liegt als JSON neben den Dateien.
 */
@Serializable
data class Recording(
    val id: String,
    val kind: Kind,
    val title: String,
    val subtitle: String? = null,
    val image: String? = null,
    val channelKey: String? = null,
    /** Schlüssel des Films/der Folge (Downloads): Weiterschauen und gesehen-Markierung teilen. */
    val sourceKey: String? = null,
    val url: String,
    val userAgent: String,
    /** Aufnahme: Sendungsbeginn und -ende; Download: Zeitpunkt des Auftrags, 0. */
    val start: Long,
    val stop: Long = 0,
    val state: State = State.SCHEDULED,
    val bytes: Long = 0,
    val totalBytes: Long = 0,
    val error: String? = null,
) {
    enum class Kind { RECORDING, DOWNLOAD }
    enum class State { SCHEDULED, RUNNING, DONE, FAILED }

    /** Live-Aufnahmen beginnen etwas früher und enden etwas später (Sender halten Zeiten selten genau ein). */
    val from: Long get() = if (kind == Kind.RECORDING) start - PAD_BEFORE else start
    val until: Long get() = if (kind == Kind.RECORDING) stop + PAD_AFTER else Long.MAX_VALUE

    companion object {
        const val PAD_BEFORE = 2 * 60_000L
        const val PAD_AFTER = 5 * 60_000L
    }
}

class Recordings(private val context: Context) {
    private val dir = File(context.getExternalFilesDir(null) ?: context.filesDir, "recordings").apply { mkdirs() }
    /**
     * Die Liste mit den Adressen des Anbieters (samt Zugangsdaten): verschlüsselt im eigenen Bereich der App. Früher lag sie lesbar
     * neben den Aufnahmen auf dem gemeinsamen Speicher ([oldIndex]) – sie wird übernommen und dort gelöscht.
     */
    private val index = File(context.filesDir, "recordings.dna")
    private val oldIndex = File(dir, "index.json")
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Mutex()
    private val _all = MutableStateFlow(load())
    val all: StateFlow<List<Recording>> = _all.asStateFlow()

    /**
     * Läuft gerade eine Aufnahme oder ein Download? Dann gehört die Verbindung zum Anbieter ihnen: Viele Zugänge erlauben nur
     * eine, und Hintergrundarbeiten (Sender-Check, Untertitel vorbereiten – beides nachts) ließen die Aufnahme abreißen.
     */
    val running: Boolean get() = all.value.any { it.state == Recording.State.RUNNING }

    fun file(r: Recording): File = File(dir, r.id + if (r.kind == Recording.Kind.DOWNLOAD && !isHls(r.url)) extensionOf(r.url) else ".ts")

    /** Wie weit ein Film ist, der in Teilen kommt (Nummer des Teils und Größe der Datei). */
    internal fun progressFile(r: Recording): File = File(dir, r.id + ".stand")

    fun freeBytes(): Long = dir.usableSpace

    /** Was [toggleRecording] getan hat. */
    enum class Toggled(val text: String) {
        ADDED("⏺ Wird aufgenommen"),
        REMOVED("Aufnahme entfernt"),
        ENDED("⏹ Aufnahme beendet und behalten"),
        KEPT("Schon aufgenommen – löschen auf der Startseite: zweimal lange OK"),
    }

    /**
     * Sendung aufnehmen; nochmal = geplante Aufnahme entfernen, laufende beenden (was da ist, bleibt). Eine fertige löscht das
     * nicht: Dafür gibt es die Startseite mit Rückfrage – hier genügte bisher ein Tastendruck zu viel.
     */
    suspend fun toggleRecording(channelKey: String, channelName: String, title: String, url: String, userAgent: String, start: Long, stop: Long, image: String?): Toggled {
        val id = "rec-" + "$channelKey@$start".hashCode().toUInt().toString(16)
        val old = all.value.firstOrNull { it.id == id }
        val action = toggled(old)
        when (action) {
            Toggled.REMOVED -> delete(old!!)
            Toggled.ENDED -> end(old!!)
            Toggled.KEPT -> Unit
            Toggled.ADDED -> add(Recording(id, Recording.Kind.RECORDING, title, channelName, image, channelKey = channelKey, url = url, userAgent = userAgent, start = start, stop = stop))
        }
        return action
    }

    /** Laufende Aufnahme jetzt beenden: Der Dienst schließt die Datei ab, sie bleibt in der Liste. */
    suspend fun end(r: Recording) = update(r.id) { it.copy(stop = System.currentTimeMillis() - Recording.PAD_AFTER) }

    /** Aufnahme, die gerade von diesem Sender läuft (auch ohne Programmdaten begonnen), sonst null. */
    fun runningOn(channelKey: String): Recording? =
        all.value.firstOrNull { it.kind == Recording.Kind.RECORDING && it.state == Recording.State.RUNNING && it.channelKey == channelKey }

    suspend fun download(sourceKey: String, title: String, subtitle: String?, image: String?, url: String, userAgent: String) {
        val id = "dl-" + sourceKey.hashCode().toUInt().toString(16)
        if (all.value.any { it.id == id && it.state != Recording.State.FAILED }) return
        add(Recording(id, Recording.Kind.DOWNLOAD, title, subtitle, image, sourceKey = sourceKey, url = url, userAgent = userAgent, start = System.currentTimeMillis()))
    }

    private suspend fun add(r: Recording) {
        update { list -> list.filterNot { it.id == r.id } + r }
        schedule(r)
    }

    /** Aufnahme/Download beenden, Datei löschen, aus der Liste nehmen (ganz: Sonst bliebe die große Datei liegen, ohne in der Liste zu stehen). */
    suspend fun delete(r: Recording): Unit = toTheEnd {
        cancelAlarm(r)
        update { list -> list.filterNot { it.id == r.id } }
        // Läuft sie gerade, bemerkt der Dienst das Fehlen in der Liste und hört auf.
        withContext(Dispatchers.IO) {
            file(r).delete()
            progressFile(r).delete()
        }
    }

    suspend fun update(id: String, transform: (Recording) -> Recording) = update { list -> list.map { if (it.id == id) transform(it) else it } }

    private suspend fun update(transform: (List<Recording>) -> List<Recording>) = lock.withLock {
        val next = transform(_all.value).sortedBy { it.start }
        _all.value = next
        withContext(Dispatchers.IO) {
            index.writeSealed(json.encodeToString(LIST, next))
        }
    }

    private fun load(): List<Recording> {
        val old = runCatching { if (oldIndex.isFile) json.decodeFromString(LIST, oldIndex.readText()) else null }.getOrNull()
        val known = runCatching { json.decodeFromString(LIST, index.readSealed()) }.getOrNull()
        if (known == null && old != null) runCatching { index.writeSealed(json.encodeToString(LIST, old)) }.onFailure { return old }
        oldIndex.delete()
        File(dir, "index.json.tmp").delete()
        return known ?: old.orEmpty()
    }

    /** Aufnahmen und Downloads früherer Versionen, die noch lesbar auf dem Speicher liegen. */
    fun readable(): List<File> = dir.listFiles().orEmpty().filter { it.isFile && !it.name.endsWith(".stand") && it.length() > 0 && !SealedMedia.isSealed(it) }

    /**
     * Sie nacheinander verschlüsseln und die lesbare Fassung löschen. Braucht vorübergehend so viel Platz wie die Datei groß ist;
     * reicht er nicht, bleibt sie bis zum nächsten Mal. [idle] = false (es wird geschaut) hört sofort auf.
     */
    suspend fun protectOld(idle: () -> Boolean) = withContext(Dispatchers.IO) {
        dir.listFiles().orEmpty().filter { it.name.endsWith(".neu") }.forEach { it.delete() }
        for (file in readable()) {
            if (!idle() || running) return@withContext
            if (file.length() < dir.usableSpace - RESERVE) runCatching { SealedMedia.protect(file) { idle() && !running } }
        }
    }

    /** Reste, deren Schlüssel verloren ging: Niemand kann sie je wieder abspielen, sie belegten nur noch den Speicher. */
    fun dropLost() {
        val listed = all.value.flatMap { listOf(file(it).name, progressFile(it).name) }.toSet()
        for (file in dir.listFiles().orEmpty()) {
            if (file.name !in listed && !SealedStore.files.dropIfLost(file) && SealedMedia.isLost(file)) file.delete()
        }
    }

    /** Nach Neustart: offene Aufträge wieder einplanen. */
    fun rescheduleAll() = all.value.filter { it.state == Recording.State.SCHEDULED || it.state == Recording.State.RUNNING }.forEach(::schedule)

    private fun schedule(r: Recording) {
        val now = System.currentTimeMillis()
        if (r.from <= now) {
            RecordingService.start(context)
            return
        }
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        val pending = pendingIntent(r)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !alarms.canScheduleExactAlarms()) {
            alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, r.from, pending)
        } else {
            alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, r.from, pending)
        }
    }

    private fun cancelAlarm(r: Recording) {
        context.getSystemService(AlarmManager::class.java)?.cancel(pendingIntent(r))
    }

    private fun pendingIntent(r: Recording): PendingIntent {
        val intent = Intent(context, RecordingService::class.java).setAction(RecordingService.ACTION_CHECK).putExtra("id", r.id)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) PendingIntent.getForegroundService(context, r.id.hashCode(), intent, flags)
        else PendingIntent.getService(context, r.id.hashCode(), intent, flags)
    }

    companion object {
        private val LIST = ListSerializer(Recording.serializer())
        private const val RESERVE = 500L * 1024 * 1024

        /** Was ein weiterer Druck auf „Aufnehmen“ bei der vorhandenen Aufnahme [old] tut (null = noch keine). */
        internal fun toggled(old: Recording?): Toggled = when {
            old == null || old.state == Recording.State.FAILED -> Toggled.ADDED
            old.state == Recording.State.SCHEDULED -> Toggled.REMOVED
            // Noch nichts in der Datei: nichts zu behalten.
            old.state == Recording.State.RUNNING -> if (old.bytes > 0) Toggled.ENDED else Toggled.REMOVED
            else -> Toggled.KEPT
        }

        /**
         * Aufnahme aufgeben, wenn von Anfang an nichts kommt? Erst nach vielen Versuchen und eine Weile nach dem geplanten
         * Beginn [start]: Event-Sender schalten oft erst kurz nach dem Anstoß ein, die Aufnahme beginnt aber zwei Minuten davor.
         */
        internal fun givesUp(failures: Int, empty: Boolean, start: Long, now: Long): Boolean =
            failures > MAX_FAILURES && empty && now > start + LATE_START_MS

        internal const val MAX_FAILURES = 30
        private const val LATE_START_MS = 20 * 60_000L

        /** Nur eine Liste von Teilen, keine fortlaufende Datei (siehe [de.ayutv.player.dna.engine.HlsCopy]). */
        internal fun isHls(url: String): Boolean = url.contains(".m3u8", ignoreCase = true)

        fun extensionOf(url: String): String =
            Regex("""\.([A-Za-z0-9]{2,4})(?:\?.*)?$""").find(url)?.groupValues?.get(1)?.let { ".$it" } ?: ".mp4"
    }
}
