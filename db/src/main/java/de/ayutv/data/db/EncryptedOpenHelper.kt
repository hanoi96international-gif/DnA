package de.ayutv.data.db

import android.content.Context
import android.util.Log
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteException
import net.zetetic.database.DatabaseErrorHandler
import net.zetetic.database.sqlcipher.SQLiteDatabase
import net.zetetic.database.sqlcipher.SQLiteNotADatabaseException
import net.zetetic.database.sqlcipher.SQLiteOpenHelper
import java.io.File

/**
 * Die ganze Datenbank verschlüsselt (SQLCipher, AES-256 je Seite, mit Prüfsumme): Senderlisten samt Adressen (die bei
 * vielen Anbietern Benutzer und Passwort enthalten), Verlauf, Favoriten, TV-Guide. Ohne den Schlüssel – der durch den
 * Android-Keystore geschützt ist – ist die Datei auch mit Root-Zugriff oder einer Kopie nicht lesbar.
 *
 * Eine vorhandene unverschlüsselte Datenbank (bis 0.61.16) wird beim ersten Öffnen einmal verschlüsselt umkopiert –
 * auf dem Thread, der sie zuerst öffnet (Room: im Hintergrund), nicht beim App-Start. Gelingt das nicht, bleibt sie
 * vorerst unverschlüsselt in Gebrauch (nichts geht verloren) und wird beim nächsten Start erneut versucht.
 *
 * [rawKey]: 32 Byte. [keyLost]: Der bisherige Schlüssel ließ sich nicht mehr entschlüsseln (Keystore zurückgesetzt);
 * eine damit verschlüsselte Datei ist unlesbar und wird beiseitegelegt (nicht gelöscht), statt bei jedem Start abzustürzen.
 *
 * Beschädigte Datei (Stecker gezogen, Speicherfehler): Beim Öffnen fällt es gleich auf, mitten in der Datei erst bei einer Abfrage
 * – dann merkt es sich eine Markierung, und der nächste Start behebt es. Gerettet wird, was sich noch lesen lässt, der Rest kommt
 * aus der zweiten Fassung ([safeCopy]).
 */
class EncryptedOpenHelperFactory(
    private val context: Context,
    private val rawKey: ByteArray,
    private val keyLost: Boolean = false,
    private val safeCopy: SafeCopy? = null,
) : SupportSQLiteOpenHelper.Factory {
    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
        val name = configuration.name
        val key = keyLiteral(rawKey)
        val file = name?.let { context.getDatabasePath(it) }
        val mark = file?.let { File(it.path + DAMAGED) }
        fun open(key: ByteArray): SupportSQLiteOpenHelper = Helper(configuration, key) { error ->
            Log.e(TAG, "Datenbank beschädigt – der nächste Start legt sie neu an", error)
            mark?.let { runCatching { it.createNewFile() } }
        }
        /**
         * Was in die neu angelegte Datenbank muss, sobald sie offen ist. Die Markierung bleibt bis dahin stehen: Endet die App
         * dazwischen, beginnt der nächste Start noch einmal, statt mit einer leeren Datenbank weiterzumachen.
         */
        var refill: Map<String, SafeCopy.Table>? = null
        var chosen: SupportSQLiteOpenHelper? = null
        // Room stellt WAL schon beim Anlegen ein (auf dem Haupt-Thread): erst merken, beim ersten Öffnen anwenden – das
        // Umkopieren einer alten Datenbank darf den Start nicht aufhalten.
        var wal: Boolean? = null
        fun helper(): SupportSQLiteOpenHelper = synchronized(this) {
            chosen ?: run {
                // Abbruch mitten im Tausch (siehe encryptExisting): die beiseitegelegte alte Datei zurückholen.
                val backup = file?.let { File(it.path + "-plain") }
                if (file != null && backup != null && !file.exists() && backup.exists()) backup.renameTo(file)
                if (keyLost && file != null && file.exists() && !isPlain(file)) {
                    Log.w(TAG, "Schlüssel der Datenbank verloren – sie wird neu angelegt (alte Datei beiseitegelegt)")
                    listOf("", "-wal", "-shm").forEach { File(file.path + it).renameTo(File(file.path + ".unlesbar" + it)) }
                }
                // Nur einmal: Hat [database] sie eben beiseitegelegt, steht die Markierung noch, das Gerettete aber schon in refill.
                if (file != null && refill == null && mark?.exists() == true) refill = setAside(file, key)
                // Verschwunden oder leer, obwohl es sie schon gab: aus der zweiten Fassung füllen.
                if (file != null && refill == null && (!file.exists() || file.length() == 0L)) {
                    refill = safeCopy?.read()?.let { SafeCopy.merge(emptyMap(), it) }?.also { runCatching { mark?.createNewFile() } }
                }
                val useEncrypted = when {
                    file == null -> true
                    !file.exists() -> true
                    !isPlain(file) -> true
                    else -> encryptExisting(file, key)
                }
                open(if (useEncrypted) key else ByteArray(0)).also { h ->
                    wal?.let { h.setWriteAheadLoggingEnabled(it) }
                    chosen = h
                }
            }
        }
        /** Öffnen; ist die Datei beschädigt, einmal neu anlegen und füllen. */
        fun database(writable: Boolean): SupportSQLiteDatabase = synchronized(this) {
            fun get() = helper().let { if (writable) it.writableDatabase else it.readableDatabase }
            val db = try {
                get()
            } catch (e: SQLiteException) {
                if (file == null || !isDamage(e)) throw e
                Log.e(TAG, "Datenbank lässt sich nicht öffnen – sie wird neu angelegt", e)
                runCatching { chosen?.close() }
                chosen = null
                refill = setAside(file, key)
                get()
            }
            refill?.let { tables ->
                refill = null
                runCatching { write(helper().writableDatabase, tables); mark?.delete() }
                    .onSuccess {
                        recovered = "Datenbank war beschädigt und wurde neu angelegt: " +
                            tables.entries.joinToString { "${it.key} ${it.value.rows.size}" }.ifEmpty { "nichts zu retten" }
                    }
                    .onFailure {
                        recovered = "Datenbank war beschädigt, die zweite Fassung ließ sich nicht einspielen: $it"
                        // Nur bei vollem Speicher lohnt ein neuer Versuch; sonst finge jeder Start wieder von vorn an.
                        if (it !is android.database.sqlite.SQLiteFullException) mark?.delete()
                    }
                Log.w(TAG, recovered.orEmpty())
            }
            db
        }
        return object : SupportSQLiteOpenHelper {
            override val databaseName: String? get() = name
            override val writableDatabase: SupportSQLiteDatabase get() = database(writable = true)
            override val readableDatabase: SupportSQLiteDatabase get() = database(writable = false)
            override fun setWriteAheadLoggingEnabled(enabled: Boolean) {
                synchronized(this@EncryptedOpenHelperFactory) {
                    chosen?.setWriteAheadLoggingEnabled(enabled) ?: run { wal = enabled }
                }
            }
            override fun close() {
                synchronized(this@EncryptedOpenHelperFactory) { chosen?.close() }
            }
        }
    }

    /**
     * Beschädigte Datenbank aus dem Weg räumen; liefert, was davon wieder in die neue kommt. Ließ sich gar nichts retten, bleibt
     * die alte Datei liegen („.unlesbar“), sonst wird sie gelöscht: Auf dem kleinen Speicher kostet sie nur Platz.
     */
    private fun setAside(file: File, key: ByteArray): Map<String, SafeCopy.Table> {
        File(file.path + DAMAGED).createNewFile()
        val tables = SafeCopy.merge(salvage(file, if (isPlain(file)) ByteArray(0) else key), safeCopy?.read())
        // Erst das Gerettete sichern, dann die alte Datei löschen.
        runCatching { safeCopy?.save(tables) }.onFailure { Log.w(TAG, "Gerettetes ließ sich nicht sichern", it) }
        val old = File(file.path + ".unlesbar")
        val saved = !tables["playlists"]?.rows.isNullOrEmpty()
        if (saved) deleteFiles(old)
        // Eine schon aufgehobene nicht ersetzen: Nach einer abgebrochenen Reparatur wäre die neue nur leer.
        else if (!old.isFile) listOf("", "-wal", "-shm").forEach { File(file.path + it).renameTo(File(old.path + it)) }
        deleteFiles(file)
        return tables
    }

    /** Tabellen aus der beschädigten Datei, die sich noch vollständig lesen lassen. */
    private fun salvage(file: File, key: ByteArray): Map<String, SafeCopy.Table> = runCatching {
        val db = SQLiteDatabase.openDatabase(file.path, key, null, SQLiteDatabase.OPEN_READWRITE, DatabaseErrorHandler { _, _ -> }, null)
        try {
            SafeCopy.TABLES.mapNotNull { name -> runCatching { name to read(db, name) }.getOrNull() }.toMap()
        } finally {
            db.close()
        }
    }.getOrDefault(emptyMap())

    /** Wie der Öffner von SQLCipher, meldet aber eine Beschädigung ([damaged]): Dessen eigener tut bei verschlüsselten Dateien nichts. */
    private class Helper(private val configuration: SupportSQLiteOpenHelper.Configuration, key: ByteArray, damaged: (SQLiteException) -> Unit) :
        SQLiteOpenHelper(
            configuration.context, configuration.name, key, null, configuration.callback.version, 0,
            DatabaseErrorHandler { _, error -> damaged(error) }, null, false,
        ) {
        private val callback = configuration.callback
        override fun onConfigure(db: SQLiteDatabase) = callback.onConfigure(db)
        override fun onCreate(db: SQLiteDatabase) = callback.onCreate(db)
        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = callback.onUpgrade(db, oldVersion, newVersion)
        override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = callback.onDowngrade(db, oldVersion, newVersion)
        override fun onOpen(db: SQLiteDatabase) = callback.onOpen(db)
    }

    /** Unverschlüsselte Datenbank verschlüsselt umkopieren; true, wenn das geklappt hat. */
    private fun encryptExisting(file: File, key: ByteArray): Boolean {
        val target = File(file.path + "-encrypting")
        return try {
            deleteFiles(target)
            val started = android.os.SystemClock.elapsedRealtime()
            // CREATE_IF_NECESSARY: Angehängte Datenbanken übernehmen die Öffnungsart – ohne sie lässt sich die neue,
            // verschlüsselte Datei nicht anlegen („unable to open database … (code 14)“).
            val db = SQLiteDatabase.openDatabase(
                file.path, ByteArray(0), null, SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.CREATE_IF_NECESSARY, null, null,
            )
            try {
                val version = db.version
                // Nur eine Verbindung: Android öffnet sonst mehrere (WAL), und ATTACH hing an einer anderen als der
                // Export („invalid target database enc“). execSQL erkennt ATTACH und bleibt danach bei einer Verbindung.
                db.rawExecSQL("PRAGMA wal_checkpoint(TRUNCATE)")
                db.disableWriteAheadLogging()
                db.execSQL("ATTACH DATABASE '${target.path.replace("'", "''")}' AS enc KEY \"${String(key)}\"")
                db.rawExecSQL("SELECT sqlcipher_export('enc')")
                db.rawExecSQL("PRAGMA enc.user_version = $version")
                db.rawExecSQL("DETACH DATABASE enc")
            } finally {
                db.close()
            }
            // Die Kopie prüfen (mit dem Schlüssel lesbar, gleiche Tabellen), erst dann tauschen – die alte bleibt dabei
            // bis zuletzt erhalten, damit auch ein Abbruch mitten im Tausch nichts kostet.
            val check = SQLiteDatabase.openDatabase(target.path, key, null, SQLiteDatabase.OPEN_READWRITE, null, null)
            try {
                check.rawQuery("SELECT count(*) FROM sqlite_master").use { if (!it.moveToFirst() || it.getInt(0) == 0) error("Kopie leer") }
            } finally {
                check.close()
            }
            val backup = File(file.path + "-plain")
            deleteFiles(backup)
            File(file.path + "-wal").delete()
            File(file.path + "-shm").delete()
            if (!file.renameTo(backup)) error("Umbenennen der alten Datei fehlgeschlagen")
            if (!target.renameTo(file)) {
                backup.renameTo(file)
                error("Umbenennen der Kopie fehlgeschlagen")
            }
            deleteFiles(backup)
            Log.i(TAG, "Datenbank verschlüsselt (${file.length() / 1024} KB, ${android.os.SystemClock.elapsedRealtime() - started} ms)")
            true
        } catch (e: Exception) {
            Log.w(TAG, "Datenbank konnte nicht verschlüsselt werden – vorerst unverschlüsselt", e)
            deleteFiles(target)
            false
        }
    }

    companion object {
        private const val TAG = "AyuDatabase"
        private const val DAMAGED = ".beschaedigt"

        /** Was beim letzten Öffnen repariert wurde (für den Bericht), null = nichts. */
        @Volatile var recovered: String? = null
            private set

        /** Beschädigte Datei, erkennbar an der Prüfsumme je Seite oder am Aufbau (nicht: Speicher voll, gerade belegt). */
        internal fun isDamage(e: Throwable): Boolean =
            generateSequence(e) { it.cause }.take(8).any { it is SQLiteDatabaseCorruptException || it is SQLiteNotADatabaseException }

        /** Eine kleine Tabelle ganz lesen. */
        internal fun read(db: SupportSQLiteDatabase, table: String): SafeCopy.Table = db.query("SELECT * FROM `$table`").use { c ->
            val rows = ArrayList<List<Any?>>(c.count)
            while (c.moveToNext()) rows += List(c.columnCount) { i ->
                when (c.getType(i)) {
                    android.database.Cursor.FIELD_TYPE_NULL -> null
                    android.database.Cursor.FIELD_TYPE_INTEGER -> c.getLong(i)
                    android.database.Cursor.FIELD_TYPE_FLOAT -> c.getDouble(i)
                    else -> c.getString(i)
                }
            }
            SafeCopy.Table(c.columnNames.toList(), rows)
        }

        /** Tabellen eintragen; Spalten, die es nicht (mehr) gibt, bleiben weg. */
        private fun write(db: SupportSQLiteDatabase, tables: Map<String, SafeCopy.Table>) {
            db.beginTransaction()
            try {
                for ((name, table) in tables) {
                    val known = db.query("SELECT * FROM `$name` LIMIT 0").use { it.columnNames.toSet() }
                    val use = table.columns.indices.filter { table.columns[it] in known }
                    if (use.isEmpty()) continue
                    val sql = "INSERT OR REPLACE INTO `$name` (" + use.joinToString { "`${table.columns[it]}`" } + ") VALUES (" + use.joinToString { "?" } + ")"
                    for (row in table.rows) try {
                        db.execSQL(sql, Array(use.size) { row[use[it]] })
                    } catch (e: android.database.sqlite.SQLiteConstraintException) {
                        // Eine Zeile passt nicht mehr (Fassung einer älteren App): Die übrigen sollen trotzdem hinein.
                        Log.w(TAG, "$name: eine Zeile passt nicht", e)
                    }
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        private val HEADER = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)

        init {
            System.loadLibrary("sqlcipher")
        }

        /** Rohschlüssel in der Form x'…' (64 Hex-Zeichen): SQLCipher nutzt ihn direkt, ohne langsame Ableitung je Verbindung. */
        fun keyLiteral(raw: ByteArray): ByteArray = ("x'" + raw.joinToString("") { "%02x".format(it) } + "'").toByteArray(Charsets.US_ASCII)

        /** Ist die Datei eine unverschlüsselte SQLite-Datenbank (Kopfzeile lesbar)? */
        fun isPlain(file: File): Boolean = runCatching {
            if (file.length() < HEADER.size) return@runCatching false
            val head = ByteArray(HEADER.size)
            file.inputStream().use { it.read(head) }
            head.contentEquals(HEADER)
        }.getOrDefault(false)

        private fun deleteFiles(file: File) {
            listOf("", "-wal", "-shm", "-journal").forEach { File(file.path + it).delete() }
        }
    }
}
