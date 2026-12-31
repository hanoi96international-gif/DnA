package de.ayutv

import androidx.sqlite.db.SupportSQLiteDatabase

/** Bringt eine Datenbank auf den Aufbau von 0.80.5 (Version 5) zurück, damit sich die Umstellung mit echten Daten prüfen lässt. */
fun SupportSQLiteDatabase.backToVersion5() {
    for ((table, column) in listOf("channels" to "groupTitle", "vod" to "category", "series" to "category")) {
        execSQL("DROP INDEX `index_${table}_${column}_playlistId`")
        execSQL("CREATE INDEX `index_${table}_$column` ON `$table` (`$column`)")
    }
    execSQL("CREATE INDEX `index_programmes_stop` ON `programmes` (`stop`)")
}
