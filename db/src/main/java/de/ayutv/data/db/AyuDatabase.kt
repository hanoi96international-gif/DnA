package de.ayutv.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Database(
    entities = [
        PlaylistEntity::class,
        ChannelEntity::class,
        ProgrammeEntity::class,
        VodEntity::class,
        SeriesEntity::class,
        FavoriteEntity::class,
        HistoryEntity::class,
        HiddenGroupEntity::class,
        LockedGroupEntity::class,
        CustomGroupEntity::class,
        CustomGroupItemEntity::class,
        GroupOrderEntity::class,
    ],
    views = [VisibleChannelView::class, VisibleVodView::class, VisibleSeriesView::class],
    version = AyuDatabase.VERSION,
    exportSchema = true,
)
abstract class AyuDatabase : RoomDatabase() {
    abstract fun playlists(): PlaylistDao
    abstract fun channels(): ChannelDao
    abstract fun programmes(): ProgrammeDao
    abstract fun vod(): VodDao
    abstract fun series(): SeriesDao
    abstract fun favorites(): FavoriteDao
    abstract fun history(): HistoryDao
    abstract fun hiddenGroups(): HiddenGroupDao
    abstract fun lockedGroups(): LockedGroupDao
    abstract fun customGroups(): CustomGroupDao
    abstract fun groupOrder(): GroupOrderDao

    private var safeCopy: SafeCopy? = null

    /**
     * Hält die zweite Fassung aktuell (siehe [SafeCopy]), läuft, bis die Aufgabe endet. Der Verlauf ändert sich beim Schauen alle
     * paar Sekunden und wird deshalb erst gesichert, wenn eine Minute Ruhe ist.
     */
    suspend fun keepSafeCopy() = coroutineScope {
        val copy = safeCopy ?: return@coroutineScope
        suspend fun keep(waitMs: Long, vararg tables: String) = invalidationTracker.createFlow(*tables).collectLatest {
            delay(waitMs)
            withContext(Dispatchers.IO) {
                try {
                    val db = openHelper.readableDatabase
                    copy.save(SafeCopy.TABLES.associateWith { EncryptedOpenHelperFactory.read(db, it) })
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    android.util.Log.w("AyuDatabase", "Zweite Fassung der Datenbank", e)
                }
            }
        }
        launch { keep(5_000, *(SafeCopy.TABLES - "history").toTypedArray()) }
        launch { keep(60_000, "history") }
    }

    /** Woran sich zuletzt etwas geändert hat; „playlists“ zählt nur, wenn eine dazukommt, wegfällt oder umgeschaltet wird. */
    val changes = TableChanges()

    /**
     * Beobachtet alles, was Seiten anzeigen, solange die App läuft; ohne das bleiben die Listen ([Kept]) leer. Öffnet sich sonst eine Seite,
     * deren Tabelle gerade niemand beobachtet, richtet Room die Beobachtung erst ein – mit einem Schreibzugriff. Trägt gerade ein Abgleich
     * Sender oder Filme ein, wartet die Seite auf dessen Ende und bleibt so lange leer.
     */
    suspend fun watchChanges() {
        var enabled: Set<Long>? = null
        while (true) {
            try {
                changes.watch(invalidationTracker.createFlow(*OBSERVED).map { tables ->
                    if ("playlists" !in tables) return@map tables
                    // Jede Aktualisierung trägt dort auch ihre Uhrzeit ein. Deshalb gleich alle Listen neu zu lesen, wäre umsonst.
                    val now = playlists().enabledIds().toSet()
                    if (now == enabled) tables - "playlists" else tables.also { enabled = now }
                })
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                android.util.Log.w("AyuDatabase", "Beobachten", e)
            }
            // Ging es nicht (Speicher voll, Datei gesperrt), gleich wieder: Sonst sähe keine Seite mehr eine Änderung.
            delay(1_000)
        }
    }

    companion object {
        const val VERSION = 6

        /** Alle Tabellen außer dem Programm: Das beobachtet keine Seite, und es bekommt beim Einlesen Zehntausende Zeilen. */
        val OBSERVED = arrayOf(
            "playlists", "channels", "vod", "series", "favorites", "history", "hidden_groups", "locked_groups",
            "custom_groups", "custom_group_items", "group_order",
        )

        /** 1 → 2: Playlists ein-/ausschaltbar. Views neu anlegen, damit sie ausgeschaltete Playlists ausblenden. */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `playlists` ADD COLUMN `enabled` INTEGER NOT NULL DEFAULT 1")
                // Die Views verweisen inzwischen auf locked_groups (kommt mit Version 3): Tabelle schon hier anlegen.
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `locked_groups` (`playlistId` INTEGER NOT NULL, `kind` TEXT NOT NULL, " +
                        "`name` TEXT NOT NULL, PRIMARY KEY(`playlistId`, `kind`, `name`))"
                )
                recreateViews(db)
            }
        }

        /** 2 → 3: Archiv (Catch-up): Art und Vorlage je Sender, Server-Zeitzone je Playlist. */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `channels` ADD COLUMN `catchupType` TEXT")
                db.execSQL("ALTER TABLE `channels` ADD COLUMN `catchupSource` TEXT")
                db.execSQL("ALTER TABLE `playlists` ADD COLUMN `timezone` TEXT")
                // Kindersicherung
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `locked_groups` (`playlistId` INTEGER NOT NULL, `kind` TEXT NOT NULL, " +
                        "`name` TEXT NOT NULL, PRIMARY KEY(`playlistId`, `kind`, `name`))"
                )
                // Die Views lesen "SELECT *": neu anlegen, damit sie die neuen Spalten sicher enthalten.
                recreateViews(db)
            }
        }

        /** 3 → 4: Untertitel der Sendungen (Paarung beim Fußball, Folgentitel bei Serien), Bild, Live/Wiederholung. */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `programmes` ADD COLUMN `subtitle` TEXT")
                db.execSQL("ALTER TABLE `programmes` ADD COLUMN `icon` TEXT")
                db.execSQL("ALTER TABLE `programmes` ADD COLUMN `flags` INTEGER NOT NULL DEFAULT 0")
            }
        }

        /** 4 → 5: Eigene Gruppen, Reihenfolge in Favoriten, eigenen Gruppen und Gruppen des Anbieters. */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `favorites` ADD COLUMN `position` INTEGER NOT NULL DEFAULT 0")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `custom_groups` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`name` TEXT NOT NULL, `position` INTEGER NOT NULL)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `custom_group_items` (`groupId` INTEGER NOT NULL, `key` TEXT NOT NULL, " +
                        "`position` INTEGER NOT NULL, PRIMARY KEY(`groupId`, `key`))"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_custom_group_items_key` ON `custom_group_items` (`key`)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `group_order` (`scope` TEXT NOT NULL, `key` TEXT NOT NULL, " +
                        "`position` INTEGER NOT NULL, PRIMARY KEY(`scope`, `key`))"
                )
            }
        }

        /**
         * 5 → 6: Der Index der Gruppen enthält auch die Playlist. So zählt die App alle Gruppen, ohne einen Sender oder Film zu lesen –
         * vorher las und entschlüsselte sie dafür jedes Mal die ganze Liste. Und der Index nach dem Ende der Sendungen fällt weg
         * (siehe ProgrammeDao.deleteEnded).
         */
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                for ((table, column) in listOf("channels" to "groupTitle", "vod" to "category", "series" to "category")) {
                    db.execSQL("DROP INDEX IF EXISTS `index_${table}_$column`")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_${table}_${column}_playlistId` ON `$table` (`$column`, `playlistId`)")
                }
                db.execSQL("DROP INDEX IF EXISTS `index_programmes_stop`")
            }
        }

        private fun recreateViews(db: SupportSQLiteDatabase) {
            listOf(
                "visible_channels" to VISIBLE_CHANNELS_SQL,
                "visible_vod" to VISIBLE_VOD_SQL,
                "visible_series" to VISIBLE_SERIES_SQL,
            ).forEach { (name, sql) ->
                db.execSQL("DROP VIEW IF EXISTS `$name`")
                db.execSQL("CREATE VIEW `$name` AS $sql")
            }
        }

        /**
         * [key]: Schlüssel der verschlüsselten Datenbank (32 Byte, siehe [EncryptedOpenHelperFactory]). [keyLost]: Der
         * bisherige Schlüssel ist verloren (Keystore zurückgesetzt) – eine damit verschlüsselte Datei wird beiseitegelegt.
         */
        fun build(context: Context, key: ByteArray, keyLost: Boolean = false, name: String = "ayu.db"): AyuDatabase {
            val copy = SafeCopy(java.io.File(context.getDatabasePath(name).path + ".sicher"), key)
            return Room.databaseBuilder(context, AyuDatabase::class.java, name)
                .openHelperFactory(EncryptedOpenHelperFactory(context, key, keyLost, copy))
                // WAL erzwingen: Die Oberfläche kann lesen, während im Hintergrund EPG geschrieben wird.
                // Fire TV Sticks melden sich oft als "low RAM", dann würde Room sonst TRUNCATE wählen.
                .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6)
                // Nur für unbekannte Versionssprünge: Playlists sollen Updates sonst immer überstehen.
                .fallbackToDestructiveMigration(dropAllTables = true)
                .build()
                .also { it.safeCopy = copy }
        }
    }
}
