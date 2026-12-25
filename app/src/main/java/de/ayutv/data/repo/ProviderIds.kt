package de.ayutv.data.repo

import de.ayutv.data.parse.ListDiff
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

/**
 * Welche TV-Guide-Kennung der Anbieter jedem Sender zuletzt gab (als Prüfsumme). Ändert sich die Senderliste, trägt der Abgleich alle
 * Sender neu ein. Ihre Zuordnung zum TV-Guide steht in derselben Spalte wie die Kennung des Anbieters: Sie ging dabei verloren, und
 * Sender ohne eigene Kennung standen ohne Programm da, bis der TV-Guide wieder eingelesen war (auf dem Fire TV Minuten). Hat der
 * Anbieter an der Kennung nichts geändert, gilt die Zuordnung weiter – wie bei einer unveränderten Liste.
 */
class ProviderIds(private val file: File) {
    private val before = HashMap<Long, Long>()
    private val now = LinkedHashMap<Long, Long>()

    init {
        runCatching {
            if (file.isFile) DataInputStream(file.inputStream().buffered()).use { input ->
                repeat(input.readInt()) { before[input.readLong()] = input.readLong() }
            }
        }.onFailure { before.clear() }
    }

    /** Kennung [epgId] des Senders [key] vormerken. true = dieselbe wie beim letzten Mal. */
    fun same(key: String, epgId: String?): Boolean {
        val sender = ListDiff.hash(key)
        val id = ListDiff.hash(epgId)
        // Steht ein Sender doppelt in der Liste, gilt der erste (so trägt ihn auch die Datenbank ein).
        val first = now.getOrPut(sender) { id }
        return first == id && before[sender] == id
    }

    fun save() {
        runCatching {
            file.parentFile?.mkdirs()
            val fresh = File(file.path + ".neu")
            DataOutputStream(fresh.outputStream().buffered()).use { out ->
                out.writeInt(now.size)
                for ((sender, id) in now) { out.writeLong(sender); out.writeLong(id) }
            }
            if (!fresh.renameTo(file)) { fresh.copyTo(file, overwrite = true); fresh.delete() }
        }
    }
}
