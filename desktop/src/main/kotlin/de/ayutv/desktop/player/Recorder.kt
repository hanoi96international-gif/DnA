package de.ayutv.desktop.player

import de.ayutv.desktop.Log
import de.ayutv.desktop.data.Network
import de.ayutv.player.TsContinuity
import de.ayutv.player.TsReplayFilter
import de.ayutv.player.dna.engine.HlsCopy
import de.ayutv.player.dna.engine.SenderCheck
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Aufnahmen: Der Stream wird im Hintergrund unverändert in eine Datei geschrieben (ohne Neukodieren), während man
 * weiter schaut – direkte Streams (TS) als Byte-Kopie, HLS Abschnitt für Abschnitt ([HlsCopy]). Bricht die Leitung ab, verbindet die Aufnahme neu und schreibt weiter. Jede laufende Aufnahme ist beim
 * Anbieter eine zweite Verbindung.
 */
class Recorder(val folder: File = defaultFolder(), private val minFreeBytes: Long = MIN_FREE_BYTES) {
    private class Job(val until: Long) {
        @Volatile var stopped = false
        /** Spätestens am Ende der Sendung von selbst fertig – auch wenn niemand mehr stoppt (Profil gewechselt). */
        val running: Boolean get() = !stopped && System.currentTimeMillis() < until
        @Volatile var thread: Thread? = null
        @Volatile var call: okhttp3.Call? = null
        @Volatile var parts: HlsCopy? = null
    }

    private val running = HashMap<Long, Job>()

    val available: Boolean get() = true

    /** Datei für eine Aufnahme: „2026-10-31 20.15 Sender – Titel.ts“. */
    fun fileFor(channelName: String, title: String, start: Long): File {
        folder.mkdirs()
        val name = "${NAME_TIME.format(Instant.ofEpochMilli(start))} $channelName – $title".replace(Regex("""[\\/:*?"<>|\p{Cntrl}]"""), "_").take(150)
        var file = File(folder, "$name.ts")
        var n = 2
        while (file.exists()) file = File(folder, "$name ($n).ts").also { n++ }
        return file
    }

    /** Auf dem Laufwerk von [file] ist kein Platz mehr für eine Aufnahme (lässt sich das nicht feststellen: false). */
    fun full(file: File): Boolean {
        val folder = file.absoluteFile.parentFile?.takeIf { it.isDirectory } ?: return false
        return folder.totalSpace > 0 && folder.usableSpace < minFreeBytes
    }

    /** False: kein Platz mehr auf dem Laufwerk. */
    @Synchronized
    fun start(recording: de.ayutv.desktop.data.Recording, url: String, userAgent: String): Boolean {
        if (recording.id in running) return true
        val file = File(recording.file)
        file.parentFile?.mkdirs()
        if (full(file)) return false
        val job = Job(until = recording.stop + AFTER_END_MS)
        running[recording.id] = job
        job.thread = Thread({
            try {
                record(job, url, userAgent, file)
            } catch (e: Exception) {
                // Ordner nicht beschreibbar: Beim nächsten Durchlauf noch einmal, statt „läuft“ ohne Datei.
                Log.warn("Aufnahme: ${recording.title}", e)
            } finally {
                synchronized(this) { if (running[recording.id] === job) running.remove(recording.id) }
            }
        }, "Aufnahme ${recording.id}").apply { isDaemon = true; start() }
        Log.info("Aufnahme gestartet: ${recording.title}")
        return true
    }

    private fun record(job: Job, url: String, userAgent: String, file: File) {
        val source = Source(job, url, userAgent)
        // Nach einem Neustart des Programms läuft die Uhr der Datei weiter, statt von vorn zu beginnen.
        runCatching { source.continuity.resume(file) }
        FileOutputStream(file, true).use { out ->
            var failures = 0
            while (job.running) {
                val before = file.length()
                val failed = runCatching { source.copy(out) }.onFailure { if (job.running) Log.warn("Aufnahme: ${it.message}") }.exceptionOrNull()
                val ok = file.length() > before
                if (!job.running) break
                if (failed is SenderCheck.Substitute) {
                    // Der Sender ist in Ordnung, nur die Verbindung ist noch belegt: Das zählt nicht als Ausfall.
                    runCatching { Thread.sleep(SenderCheck.rejected(url, Network.http, userAgent) { job.running }) }
                    continue
                }
                // Laufwerk voll: Neu verbinden hilft nicht, es hielte nur die Leitung beim Anbieter besetzt.
                if (!ok && full(file)) {
                    Log.warn("Aufnahme angehalten, das Laufwerk ist voll: ${file.name}")
                    break
                }
                failures = if (ok) 0 else failures + 1
                // Leitung weg oder Ende: kurz warten und neu verbinden (Live läuft weiter).
                runCatching { Thread.sleep(minOf(1_000L * (failures + 1), 10_000L)) }
            }
            source.finish(out)
        }
    }

    /** Ein Sender über alle Verbindungen einer Aufnahme hinweg: nichts doppelt, und die Uhr der Datei läuft durch. */
    private class Source(private val job: Job, private val url: String, private val userAgent: String) {
        val continuity = TsContinuity()
        private val replay = TsReplayFilter()
        private var parts: HlsCopy? = if (isHls(url)) newParts() else null

        private fun newParts() = HlsCopy(Network.http, userAgent, continuity) { job.running }

        private fun clocked(b: ByteArray, o: Int, l: Int, write: (ByteArray, Int, Int) -> Unit) =
            if (replay.isTs) continuity.process(b, o, l, write) else write(b, o, l)

        /** Ende der Aufnahme: Das letzte Bild wartete noch auf seine Fortsetzung. */
        fun finish(out: FileOutputStream) {
            val write: (ByteArray, Int, Int) -> Unit = { b, o, l -> out.write(b, o, l) }
            replay.flush { b, o, l -> clocked(b, o, l, write) }
            continuity.flush(write)
        }

        /** Bis die Verbindung endet oder die Aufnahme fertig ist. */
        fun copy(out: FileOutputStream) {
            val write: (ByteArray, Int, Int) -> Unit = { b, o, l -> out.write(b, o, l) }
            parts?.let { return copyParts(it, write) }
            val call = Network.http.newCall(Request.Builder().url(url).header("User-Agent", userAgent).build())
            job.call = call
            replay.reconnected()
            call.execute().use { r ->
                if (!r.isSuccessful) throw java.io.IOException("HTTP ${r.code}")
                // Aufgenommen wird nur der Sender, nie der Ersatzfilm des Anbieters.
                val input = SenderCheck.admit(url, r.body.byteStream())
                val buffer = ByteArray(256 * 1024)
                var first = true
                while (job.running) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    // Die Adresse verrät es nicht immer: Es kommt nur die Liste der Teile.
                    if (first && HlsCopy.isList(buffer, n)) {
                        parts = newParts()
                        return
                    }
                    first = false
                    replay.process(buffer, 0, n) { b, o, l -> clocked(b, o, l, write) }
                }
                continuity.flush(write)
            }
        }

        /** HLS: Teil für Teil, entschlüsselt; Ton in eigenen Teilen kommt mit hinein. */
        private fun copyParts(parts: HlsCopy, write: (ByteArray, Int, Int) -> Unit) {
            job.parts = parts
            try {
                parts.open(url, write)
                while (parts.step()) Unit
            } finally {
                parts.close()
            }
        }

        private fun isHls(url: String): Boolean {
            val path = url.substringBefore('?').lowercase()
            return path.endsWith(".m3u8") || path.endsWith(".m3u")
        }
    }

    @Synchronized
    fun stop(id: Long) {
        val job = running.remove(id) ?: return
        job.stopped = true
        runCatching { job.call?.cancel() }
        runCatching { job.parts?.abort() }
        job.thread?.interrupt()
        Log.info("Aufnahme beendet: $id")
    }

    /** Läuft gerade eine Aufnahme? */
    val busy: Boolean get() = synchronized(this) { running.isNotEmpty() }

    @Synchronized
    fun isRunning(id: Long) = id in running

    @Synchronized
    fun release() {
        running.keys.toList().forEach(::stop)
    }

    companion object {
        /** So lange nach dem Ende läuft eine Aufnahme weiter (Sendungen überziehen). */
        const val AFTER_END_MS = 120_000L
        /** Mit weniger freiem Platz wird nicht aufgenommen: Windows selbst braucht auch noch welchen. */
        const val MIN_FREE_BYTES = 200L * 1024 * 1024
        private val NAME_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH.mm").withZone(ZoneId.systemDefault())

        /** Videos\DnA-TV im Benutzerordner. */
        fun defaultFolder(): File = File(System.getProperty("user.home"), "Videos" + File.separator + "DnA-TV")
    }
}
