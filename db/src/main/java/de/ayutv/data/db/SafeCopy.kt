package de.ayutv.data.db

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Zweite Fassung dessen, was nur in der Datenbank steht und nicht vom Anbieter wiederkommt: Playlists, Favoriten, eigene Gruppen,
 * Reihenfolgen, Verlauf, ausgeblendete Gruppen. Wird die Datenbank beschädigt (Stecker gezogen, Speicherfehler), startete die App
 * sonst nie wieder: Jede Abfrage endete mit einem Fehler. So wird sie neu angelegt und von hier gefüllt; Sender, Filme und
 * TV-Guide lädt der nächste Abgleich.
 *
 * Verschlüsselt (AES-256 mit Prüfsumme), denn in Playlists und Verlauf stehen Zugangsdaten. Der Schlüssel ist von dem der
 * Datenbank abgeleitet und damit durch den Android-Keystore geschützt.
 */
class SafeCopy(private val file: File, rawKey: ByteArray) {
    /** Eine Tabelle: Spaltennamen und Zeilen (Werte: null, Long, Double, String). */
    class Table(val columns: List<String>, val rows: List<List<Any?>>)

    private val key = SecretKeySpec(MessageDigest.getInstance("SHA-256").digest("dna-sicher".toByteArray() + rawKey), "AES")
    private var lastDigest: ByteArray? = null

    /**
     * Schreiben, wenn sich etwas geändert hat. Ohne Playlist nicht: Eine leere Datenbank (gerade neu angelegt) darf den letzten
     * guten Stand nie ersetzen. true = geschrieben.
     */
    @Synchronized
    fun save(tables: Map<String, Table>): Boolean {
        if (tables["playlists"]?.rows.isNullOrEmpty()) return false
        val plain = encode(tables)
        val digest = MessageDigest.getInstance("SHA-256").digest(plain)
        if (digest.contentEquals(lastDigest) && file.isFile) return false
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }
        val sealed = cipher.iv + cipher.doFinal(plain)
        val fresh = File(file.path + ".neu")
        try {
            FileOutputStream(fresh).use { it.write(sealed); it.fd.sync() }
            if (!fresh.renameTo(file)) throw IOException("Zweite Fassung lässt sich nicht ersetzen")
        } finally {
            fresh.delete()
        }
        lastDigest = digest
        return true
    }

    /** Die zweite Fassung; null, wenn es keine gibt oder sie unlesbar ist (anderer Schlüssel, beschädigt). */
    @Synchronized
    fun read(): Map<String, Table>? = runCatching {
        val sealed = file.takeIf { it.isFile }?.readBytes() ?: return null
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, sealed, 0, IV)) }
        decode(cipher.doFinal(sealed, IV, sealed.size - IV))
    }.getOrNull()

    companion object {
        private const val IV = 12
        private const val FORMAT = 1

        val TABLES = listOf("playlists", "favorites", "custom_groups", "custom_group_items", "group_order", "hidden_groups", "history")

        /**
         * Was wieder in die neue Datenbank kommt: aus der beschädigten, was sich dort noch vollständig lesen lässt (neuer), sonst
         * aus der zweiten Fassung. Die Playlists gelten als nie geladen, damit der nächste Abgleich alles holt.
         */
        fun merge(salvaged: Map<String, Table>, copy: Map<String, Table>?): Map<String, Table> {
            // Ohne eine einzige Playlist ist es keine benutzte Datenbank (gerade neu angelegt, dann abgebrochen): Was darin leer
            // ist, kommt aus der zweiten Fassung.
            val used = !salvaged["playlists"]?.rows.isNullOrEmpty()
            return TABLES.mapNotNull { name ->
                val found = salvaged[name]?.takeIf { used || it.rows.isNotEmpty() }
                (found ?: copy?.get(name) ?: salvaged[name])?.let { name to if (name == "playlists") neverLoaded(it) else it }
            }.toMap()
        }

        private fun neverLoaded(table: Table) = Table(
            table.columns,
            table.rows.map { row -> row.mapIndexed { i, value -> if (table.columns[i] == "lastSync" || table.columns[i] == "lastEpgSync") 0L else value } },
        )

        fun encode(tables: Map<String, Table>): ByteArray {
            val bytes = ByteArrayOutputStream()
            DataOutputStream(GZIPOutputStream(bytes)).use { out ->
                fun text(s: String) = s.toByteArray().let { out.writeInt(it.size); out.write(it) }
                out.writeInt(FORMAT)
                out.writeInt(tables.size)
                for ((name, table) in tables) {
                    text(name)
                    out.writeInt(table.columns.size)
                    table.columns.forEach(::text)
                    out.writeInt(table.rows.size)
                    for (row in table.rows) for (value in row) when (value) {
                        null -> out.writeByte(0)
                        is Long -> { out.writeByte(1); out.writeLong(value) }
                        is Double -> { out.writeByte(2); out.writeDouble(value) }
                        else -> { out.writeByte(3); text(value.toString()) }
                    }
                }
            }
            return bytes.toByteArray()
        }

        fun decode(bytes: ByteArray): Map<String, Table> = DataInputStream(GZIPInputStream(ByteArrayInputStream(bytes))).use { input ->
            fun text() = String(ByteArray(input.readInt()).also(input::readFully))
            if (input.readInt() != FORMAT) throw IOException("Unbekanntes Format")
            (0 until input.readInt()).associate {
                val name = text()
                val columns = List(input.readInt()) { text() }
                name to Table(columns, List(input.readInt()) {
                    List(columns.size) {
                        when (input.readByte().toInt()) {
                            0 -> null
                            1 -> input.readLong()
                            2 -> input.readDouble()
                            else -> text()
                        }
                    }
                })
            }
        }
    }
}
