package de.ayutv.data.parse

import de.ayutv.data.security.readSealedLines
import de.ayutv.data.security.writeSealed
import java.io.File
import java.security.MessageDigest

/**
 * Sparsamer Abgleich für den Fire TV: Was ein Abgleich zuletzt eingetragen hat, steht je Playlist in einer kleinen Datei
 * ([Memory]). Ist eine geladene Liste Byte für Byte dieselbe und der gespeicherte Stand noch vollständig da, bleibt die
 * Datenbank unberührt – vorher wurden alle 12 Stunden Sender, Filme und Serien gelöscht und neu geschrieben, der TV-Guide
 * etwa zweimal am Tag, auch wenn sich nichts geändert hatte. Von Hand ausgelöste Abgleiche laufen immer vollständig.
 */
object SparseSync {
    /** Filme und Serien im regelmäßigen Abgleich höchstens so oft laden (Sender weiter bei jedem Abgleich). */
    const val LIBRARY_MAX_AGE_MS = 24 * 60 * 60_000L
    /** Unveränderten TV-Guide höchstens so lange nicht neu einlesen (Zuordnungen hängen auch von der Uhrzeit ab). */
    const val GUIDE_SKIP_MAX_MS = 24 * 60 * 60_000L
    /** Freie TV-Guide-Quelle ohne einen einzigen Treffer: so lange nicht mehr laden. */
    const val PAUSE_MS = 7 * 24 * 60 * 60_000L

    /**
     * Ist nach [maxAgeMs] wieder ein Abgleich fällig? Auch dann, wenn der letzte in der Zukunft liegt: Ging die Uhr des Geräts
     * einmal vor, kamen sonst bis zu diesem Tag keine neuen Sender und kein TV-Guide mehr.
     */
    fun due(last: Long, maxAgeMs: Long, now: Long): Boolean = now - last > maxAgeMs || last - now > 24 * 60 * 60_000L

    /** Gespeicherter Stand einer Liste: Prüfsumme und Zahl der Einträge danach in der Datenbank. */
    fun stored(digest: String, count: Int) = "$digest\t$count"

    /** Gleiche Liste wie beim letzten Mal, und alle damals eingetragenen Einträge sind noch da. */
    fun unchanged(stored: String?, digest: String, countNow: Int): Boolean = stored != null && stored == stored(digest, countNow)

    /**
     * Leere, aber formal gültige Antwort, obwohl vorher Einträge da waren: Der Anbieter meldet „nicht angemeldet“, schickt eine
     * Wartungsseite oder hat gerade Probleme. Dann bleibt die bisherige Liste – früher löschte der Abgleich alle Sender, und
     * sie fehlten bis zum nächsten erfolgreichen Abgleich.
     */
    class LostAll(what: String) : java.io.IOException("Der Anbieter lieferte eine leere Liste ($what) – die bisherige bleibt")

    /** Wirft [LostAll], wenn die neue Liste leer ist und die alte ([before]) nicht. Innerhalb der Transaktion: macht sie rückgängig. */
    fun requireNotLost(now: Int, before: Int, what: String) {
        if (now == 0 && before > 0) throw LostAll(what)
    }

    /** Unveränderte Eingaben des TV-Guides ([inputs]), zuletzt vor weniger als [GUIDE_SKIP_MAX_MS] eingelesen? */
    fun guideUnchanged(storedInputs: String?, importedAt: String?, inputs: String?, now: Long): Boolean {
        if (inputs == null || storedInputs != inputs) return false
        val at = importedAt?.toLongOrNull() ?: return false
        return now >= at && now - at < GUIDE_SKIP_MAX_MS
    }

    /** Eintrag „pausiert“ für eine Quelle ohne Treffer bei dieser Senderliste ([names], siehe [namesKey]). */
    fun pause(now: Long, names: String) = "${now + PAUSE_MS}\t$names"

    /** Ist die Quelle noch pausiert? Nur bei unveränderter Senderliste – neue Sender bekommen jede Quelle wieder. */
    fun paused(entry: String?, names: String, now: Long): Boolean {
        val until = entry?.substringBefore('\t')?.toLongOrNull() ?: return false
        return now < until && entry.substringAfter('\t') == names
    }

    /** Welche Sender es gibt (Gruppe und Name, ohne Reihenfolge): bleibt gleich, wenn der Anbieter nur neu nummeriert. */
    fun namesKey(channels: List<Pair<String, String>>): String =
        digest(channels.map { (group, name) -> "${group.trim()}\t${name.trim()}" }.sorted())

    /** Prüfsumme aus Teilen (Reihenfolge zählt). */
    fun digest(parts: List<String>): String {
        val md = MessageDigest.getInstance("SHA-256")
        for (p in parts) {
            md.update(p.toByteArray())
            md.update(0)
        }
        return hex(md.digest())
    }

    /** Prüfsumme einer Datei, dazu was beim Eintragen außerdem zählt ([extra], z. B. Gruppennamen und Zugangsdaten). */
    fun digest(file: File, extra: String = ""): String = digest(file.inputStream(), extra)

    /** Dasselbe für den entschlüsselten Inhalt einer Datei. Schließt [source]. */
    fun digest(source: java.io.InputStream, extra: String = ""): String {
        val md = MessageDigest.getInstance("SHA-256")
        source.use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                md.update(buffer, 0, n)
            }
        }
        md.update(0)
        md.update(extra.toByteArray())
        return hex(md.digest())
    }

    private fun hex(bytes: ByteArray) = bytes.take(16).joinToString("") { "%02x".format(it) }

    /** Werte einer Playlist („Schlüssel\tWert“ je Zeile). Fehlt oder zerbricht die Datei, wird einfach alles neu eingetragen. */
    class Memory(private val file: File) {
        private val values = LinkedHashMap<String, String>()

        init {
            runCatching {
                if (file.isFile) file.readSealedLines().forEach { line ->
                    val tab = line.indexOf('\t')
                    if (tab > 0) values[line.substring(0, tab)] = line.substring(tab + 1)
                }
            }
        }

        operator fun get(key: String): String? = values[key]

        operator fun set(key: String, value: String?) {
            if (value == null) values.remove(key) else values[key] = value.replace('\n', ' ')
        }

        fun keys(prefix: String): List<String> = values.keys.filter { it.startsWith(prefix) }

        fun save() {
            runCatching {
                file.writeSealed(values.entries.joinToString("") { "${it.key}\t${it.value}\n" })
            }
        }
    }
}
