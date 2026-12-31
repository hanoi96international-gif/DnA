package de.ayutv.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RawQuery
import androidx.room.Upsert
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteQuery
import kotlinx.coroutines.flow.Flow

@Dao
interface PlaylistDao {
    @Query("SELECT * FROM playlists ORDER BY id")
    fun observeAll(): Flow<List<PlaylistEntity>>

    @Query("SELECT * FROM playlists ORDER BY id")
    suspend fun all(): List<PlaylistEntity>

    @Query("SELECT * FROM playlists WHERE id = :id")
    suspend fun byId(id: Long): PlaylistEntity?

    @Insert
    suspend fun insert(playlist: PlaylistEntity): Long

    // Jede Änderung setzt nur ihre eigenen Felder: Vorher schrieb das Ende des Ladens die ganze Zeile zurück, und was in dem Moment umbenannt
    // oder ausgeschaltet wurde, war wieder wie vorher.
    @Query("UPDATE playlists SET name = :name WHERE id = :id")
    suspend fun rename(id: Long, name: String)

    /** Geladen. Eine eingetragene Adresse für den TV-Guide bleibt. */
    @Query("UPDATE playlists SET lastSync = :time, timezone = :timezone, epgUrl = COALESCE(epgUrl, :epgUrl) WHERE id = :id")
    suspend fun loaded(id: Long, time: Long, timezone: String?, epgUrl: String?)

    /** Derselbe Zugang noch einmal eingegeben: wieder eingeschaltet, mit neuem Passwort und neuer Adresse für den TV-Guide, falls angegeben. */
    @Query("UPDATE playlists SET password = COALESCE(:password, password), epgUrl = COALESCE(:epgUrl, epgUrl), enabled = 1 WHERE id = :id")
    suspend fun entered(id: Long, password: String?, epgUrl: String?)

    /** Nur, solange noch [before] dasteht: Ein inzwischen neu eingegebenes Passwort bleibt. */
    @Query("UPDATE playlists SET password = :password WHERE id = :id AND password = :before")
    suspend fun setPassword(id: Long, before: String, password: String?)

    @Query("UPDATE playlists SET lastEpgSync = :time WHERE id = :id")
    suspend fun setLastEpgSync(id: Long, time: Long)

    @Query("SELECT id FROM playlists WHERE enabled = 1")
    suspend fun enabledIds(): List<Long>

    @Query("UPDATE playlists SET enabled = :enabled WHERE id = :id")
    suspend fun setEnabled(id: Long, enabled: Boolean)

    @Query("DELETE FROM playlists WHERE id = :id")
    fun delete(id: Long)
}

@Dao
interface ChannelDao {
    /** Je Server (Schema + Host + Port) eine Adresse der Playlist: für den Proxy je Playlist. */
    @Query("SELECT url FROM channels WHERE playlistId = :playlistId GROUP BY substr(url, 1, instr(substr(url, 9), '/') + 8)")
    suspend fun originsOf(playlistId: Long): List<String>

    /** Quer durch die Playlist: aus zufälligen Gruppen je ein Sender. */
    @Query("SELECT url FROM visible_channels WHERE playlistId = :playlistId GROUP BY groupTitle ORDER BY RANDOM() LIMIT :limit")
    suspend fun anyOf(playlistId: Long, limit: Int): List<String>

    // Blockierende Varianten für den Import, der auf einem eigenen Thread läuft.
    /** Mit fertiger Zeilennummer (Reihenfolge des Anbieters, siehe ListDiff); ersetzt dieselbe Nummer und denselben Schlüssel. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun putAll(channels: List<ChannelEntity>)

    /** Der Reihe nach lesen, in Stücken: Zeilen nach der Nummer [after]. */
    @Query("SELECT * FROM channels WHERE playlistId = :playlistId AND id > :after ORDER BY id LIMIT :limit")
    fun rowsAfter(playlistId: Long, after: Long, limit: Int): List<ChannelEntity>

    @Query("DELETE FROM channels WHERE id IN (:ids)")
    fun deleteRows(ids: List<Long>)

    /** Höchstens [limit] Einträge der Playlist löschen; liefert, wie viele es waren. */
    @Query("DELETE FROM channels WHERE id IN (SELECT id FROM channels WHERE playlistId = :playlistId LIMIT :limit)")
    fun deleteSome(playlistId: Long, limit: Int): Int

    /** Playlists, von denen noch Einträge da sind (auch von gelöschten). */
    @Query("SELECT DISTINCT playlistId FROM channels")
    fun playlistIds(): List<Long>

    /** Einträge einer Playlist (Abgleich: Ist der gespeicherte Stand noch da?). */
    @Query("SELECT COUNT(*) FROM channels WHERE playlistId = :playlistId")
    fun countFor(playlistId: Long): Int

    /** Alle Gruppen aller Playlists, auch ausgeblendete (siehe GroupBook) – ganz aus dem Index, ohne die Sender selbst zu lesen. */
    @Query("SELECT playlistId, groupTitle AS name, COUNT(*) AS count, MIN(id) AS firstId FROM channels GROUP BY groupTitle, playlistId")
    suspend fun groupSizes(): List<GroupSize>

    /** Gruppe des Anbieters, in eigener Reihenfolge, wenn von Hand sortiert (sonst wie beim Anbieter). */
    @Query(
        """SELECT c.* FROM visible_channels c LEFT JOIN group_order o ON o.scope = c.groupTitle AND o.`key` = c.`key`
           WHERE c.groupTitle = :group ORDER BY o.position IS NULL, o.position, c.playlistId, c.number, c.id"""
    )
    suspend fun inGroup(group: String): List<ChannelEntity>

    @Query("SELECT * FROM visible_channels ORDER BY playlistId, number, id")
    suspend fun all(): List<ChannelEntity>

    @Query("SELECT * FROM channels WHERE `key` = :key")
    suspend fun byKey(key: String): ChannelEntity?

    /** Für „Auf dem Fernseher abspielen“: Die Schlüssel unterscheiden sich je Gerät, die Adresse nicht. */
    @Query("SELECT * FROM channels WHERE url = :url LIMIT 1")
    suspend fun byUrl(url: String): ChannelEntity?

    /** Sender einer Playlist nach Zeile, sonst (nach neuem Laden) nach Name. */
    @Query("SELECT * FROM channels WHERE playlistId = :playlistId AND (id = :rowId OR name = :name) ORDER BY (id = :rowId) DESC, id LIMIT 1")
    suspend fun find(playlistId: Long, rowId: Long, name: String): ChannelEntity?

    @Query("SELECT * FROM visible_channels WHERE number = :number ORDER BY id LIMIT 1")
    suspend fun byNumber(number: Int): ChannelEntity?

    /** Eigene Sendernummer setzen (oder die der Playlist wiederherstellen). */
    @Query("UPDATE channels SET number = :number WHERE `key` = :key")
    suspend fun setNumber(key: String, number: Int): Int

    /**
     * Favoriten bleiben, auch wenn ihre Gruppe beim Anbieter ausgeblendet ist ([USABLE_CHANNEL]). CROSS JOIN: zuerst die paar Favoriten,
     * dann deren Sender – SQLite ginge sonst alle Sender durch.
     */
    @Query(
        """SELECT c.* FROM favorites f CROSS JOIN channels c ON c.`key` = f.`key`
           WHERE $USABLE_CHANNEL ORDER BY f.position, f.addedAt, c.playlistId, c.id"""
    )
    suspend fun favorites(): List<ChannelEntity>

    /** Sender einer eigenen Gruppe, in ihrer Reihenfolge (auch aus ausgeblendeten Gruppen des Anbieters). */
    @Query(
        """SELECT c.* FROM custom_group_items i CROSS JOIN channels c ON c.`key` = i.`key`
           WHERE i.groupId = :groupId AND $USABLE_CHANNEL ORDER BY i.position, c.number, c.id"""
    )
    suspend fun inCustom(groupId: Long): List<ChannelEntity>

    @Query(
        """SELECT * FROM ($LISTED_CHANNELS_SQL) WHERE name LIKE '%' || :query || '%'
           ORDER BY CASE WHEN name LIKE :query || '%' THEN 0 ELSE 1 END, length(name), number
           LIMIT :limit"""
    )
    suspend fun search(query: String, limit: Int): List<ChannelEntity>

    @Query("SELECT * FROM visible_channels WHERE groupTitle IN (:groups) AND `key` NOT IN (:exclude) ORDER BY playlistId, number, id LIMIT :limit")
    suspend fun inGroupsExcluding(groups: List<String>, exclude: List<String>, limit: Int): List<ChannelEntity>

    @Query("SELECT * FROM ($LISTED_CHANNELS_SQL) WHERE epgId IN (:epgIds) GROUP BY epgId")
    suspend fun byEpgIds(epgIds: List<String>): List<ChannelEntity>

    /** Alle Sender (auch alle Fassungen) mit diesen EPG-Kennungen, auch aus Favoriten und eigenen Gruppen. */
    @Query("SELECT * FROM ($LISTED_CHANNELS_SQL) WHERE epgId IN (:epgIds)")
    suspend fun allByEpgIds(epgIds: List<String>): List<ChannelEntity>

    /** Sender dieser Playlist, auf die Favoriten, eigene Gruppen oder eigene Reihenfolgen zeigen (vor dem Neuladen). */
    @Query(
        """SELECT `key`, name, epgId, groupTitle FROM channels WHERE playlistId = :playlistId
           AND (`key` IN (SELECT `key` FROM favorites) OR `key` IN (SELECT `key` FROM custom_group_items) OR `key` IN (SELECT `key` FROM group_order))"""
    )
    fun referenced(playlistId: Long): List<ChannelRef>

    /** Zuordnung zum TV-Guide und dessen Logo je Sender (vor dem Neuladen, siehe ProviderIds). */
    @Query("SELECT `key`, epgId, logo FROM channels WHERE playlistId = :playlistId AND epgId IS NOT NULL")
    fun links(playlistId: Long): List<ChannelLink>

    @Query("SELECT `key`, name, epgId, groupTitle FROM channels WHERE playlistId = :playlistId")
    fun refs(playlistId: Long): List<ChannelRef>

    /** Favorit, eigene Gruppen und Reihenfolge von Schlüssel [old] auf [new] umschreiben (schon vorhandene bleiben). */
    @Query("UPDATE OR IGNORE favorites SET `key` = :new WHERE `key` = :old")
    fun moveFavorite(old: String, new: String)

    @Query("UPDATE OR IGNORE custom_group_items SET `key` = :new WHERE `key` = :old")
    fun moveCustomItem(old: String, new: String)

    @Query("UPDATE OR IGNORE group_order SET `key` = :new WHERE `key` = :old")
    fun moveOrder(old: String, new: String)

    @Query("SELECT id, name, epgId, groupTitle FROM channels WHERE playlistId = :playlistId ORDER BY number, id")
    suspend fun forEpg(playlistId: Long): List<EpgChannel>

    /** Wie [forEpg], ohne Coroutine (innerhalb des TV-Guide-Imports). */
    @Query("SELECT id, name, epgId, groupTitle FROM channels WHERE playlistId = :playlistId ORDER BY number, id")
    fun forEpgNow(playlistId: Long): List<EpgChannel>

    @Query("SELECT * FROM visible_channels WHERE playlistId = :playlistId")
    suspend fun visibleInPlaylist(playlistId: Long): List<ChannelEntity>

    /** Sender, die irgendwo erscheinen: sichtbare Gruppen, dazu Favoriten und eigene Gruppen (für den TV-Guide). */
    @Query(
        """SELECT id FROM visible_channels WHERE playlistId = :playlistId
           UNION SELECT id FROM channels WHERE playlistId = :playlistId
           AND (`key` IN (SELECT `key` FROM favorites) OR `key` IN (SELECT `key` FROM custom_group_items))"""
    )
    suspend fun visibleIds(playlistId: Long): List<Long>

    /** Nur wenn sich etwas ändert: Jeder Schreibvorgang lässt die offenen Senderlisten neu laden. */
    @Query("UPDATE channels SET epgId = :epgId WHERE id = :id AND epgId IS NOT :epgId")
    fun setEpgId(id: Long, epgId: String)

    /** Logo aus dem TV-Guide, nur wenn der Anbieter keines liefert. */
    @Query("UPDATE channels SET logo = :logo WHERE id = :id AND (logo IS NULL OR logo = '')")
    fun setLogoIfMissing(id: Long, logo: String)

    @Query("SELECT id, `key` FROM channels WHERE playlistId = :playlistId")
    suspend fun keysFor(playlistId: Long): List<ChannelKeyId>

    @Query("SELECT COALESCE(MAX(catchupDays), 0) FROM channels WHERE playlistId = :playlistId")
    fun maxCatchupDays(playlistId: Long): Int

    @Query("SELECT COALESCE(MAX(catchupDays), 0) FROM visible_channels")
    suspend fun maxCatchupDaysAll(): Int
}

@Dao
interface ProgrammeDao {
    @Insert
    fun insertAll(programmes: List<ProgrammeEntity>)

    /** Höchstens [limit] Einträge der Playlist löschen; liefert, wie viele es waren. */
    @Query("DELETE FROM programmes WHERE id IN (SELECT id FROM programmes WHERE playlistId = :playlistId LIMIT :limit)")
    fun deleteSome(playlistId: Long, limit: Int): Int

    /** Playlists, von denen noch Einträge da sind (auch von gelöschten). */
    @Query("SELECT DISTINCT playlistId FROM programmes")
    fun playlistIds(): List<Long>

    /** Höchste vergebene Nummer: Alles bis dahin ist der bisherige TV-Guide, alles danach kommt vom laufenden Einlesen. */
    @Query("SELECT COALESCE(MAX(id), 0) FROM programmes")
    fun lastId(): Long

    /*
     * Neuer TV-Guide: zuerst unter der negativen Nummer der Playlist (die keine Abfrage zeigt), dann Sender für Sender mit dem
     * bisherigen getauscht. Das „+“ hält SQLite davon ab, für jeden Schritt alle Zeilen der Playlist durchzugehen.
     */
    @Query("DELETE FROM programmes WHERE channelEpgId IN (:epgIds) AND +playlistId = :playlistId")
    fun deleteFor(playlistId: Long, epgIds: List<String>)

    @Query("UPDATE programmes SET playlistId = :playlistId WHERE channelEpgId IN (:epgIds) AND +playlistId = -:playlistId")
    fun publish(playlistId: Long, epgIds: List<String>)

    /** Rest des bisherigen TV-Guides, in kurzen Schritten; liefert, wie viele Zeilen es noch waren. */
    @Query("DELETE FROM programmes WHERE id IN (SELECT id FROM programmes WHERE playlistId = :playlistId AND id <= :lastId LIMIT :limit)")
    fun deleteOldRest(playlistId: Long, lastId: Long, limit: Int): Int

    /** Einträge einer Playlist (Abgleich: Ist der gespeicherte Stand noch da?). */
    @Query("SELECT COUNT(*) FROM programmes WHERE playlistId = :playlistId")
    fun countFor(playlistId: Long): Int

    /** Sendungen je Kennung im Zeitraum (für die Wahl des besten TV-Guides unter den Fassungen eines Senders). */
    @Query(
        """SELECT channelEpgId AS name, COUNT(*) AS count FROM programmes
           WHERE playlistId = :playlistId AND stop > :from AND start < :to GROUP BY channelEpgId"""
    )
    fun countsByChannel(playlistId: Long, from: Long, to: Long): List<GroupCount>

    /** Wie [countsByChannel], ohne Platzhalter („Sendepause“, „Programmpause“, „Keine Sendung“). */
    @Query(
        """SELECT channelEpgId AS name, COUNT(*) AS count FROM programmes
           WHERE playlistId = :playlistId AND stop > :from AND start < :to
           AND title NOT LIKE 'Sendepause%' AND title NOT LIKE 'Programmpause%' AND title NOT LIKE 'Keine Sendung%'
           AND title NOT LIKE 'Kein Programm%' AND title NOT LIKE 'Sendeschluss%' GROUP BY channelEpgId"""
    )
    fun realCountsByChannel(playlistId: Long, from: Long, to: Long): List<GroupCount>

    /** Köpfe der Sendungen dieser Kennungen im Zeitraum (ohne Coroutine, innerhalb des TV-Guide-Imports). */
    @Query(
        """SELECT channelEpgId, title, subtitle, category, start, stop FROM programmes
           WHERE playlistId = :playlistId AND channelEpgId IN (:ids) AND stop > :from AND start < :to"""
    )
    fun headsFor(playlistId: Long, ids: List<String>, from: Long, to: Long): List<ProgrammeHead>

    /**
     * Höchstens [limit] Sendungen löschen, die vor [before] zu Ende waren; liefert, wie viele es waren. Springt im Index von Sender zu Sender
     * (wie [epgIdsFrom]). Bis 0.80.5 gab es dafür einen eigenen Index nach dem Ende. Der machte das Einlesen langsam: Tausend neue Sendungen
     * verteilen sich darin über die ganze Woche, und jede berührte Seite wird verschlüsselt neu geschrieben (70 % aller Seiten).
     */
    @Query(
        """DELETE FROM programmes WHERE id IN (
           WITH RECURSIVE ids(id) AS (SELECT MIN(channelEpgId) FROM programmes
           UNION ALL SELECT (SELECT MIN(p.channelEpgId) FROM programmes p WHERE p.channelEpgId > ids.id) FROM ids WHERE ids.id IS NOT NULL)
           SELECT p.id FROM ids JOIN programmes p ON p.channelEpgId = ids.id AND p.start < :before AND p.stop < :before LIMIT :limit)"""
    )
    fun deleteEnded(before: Long, limit: Int): Int

    /*
     * Das Programm liegt Sender für Sender in der Datei, und jede Seite davon wird beim Lesen entschlüsselt. Schnell ist deshalb nur der Weg
     * über Sender und Beginn. Die „+“ halten SQLite davon ab, stattdessen alle Sendungen der Playlist oder alle ab einer Uhrzeit
     * durchzugehen, quer durch die Datei: Das dauerte je Abfrage Sekunden, und die Startseite fragt jede Minute.
     */
    @Query(
        """SELECT * FROM programmes WHERE channelEpgId IN (:epgIds) AND +stop > :from AND start < :to
           AND +playlistId IN (SELECT id FROM playlists WHERE enabled = 1) ORDER BY start"""
    )
    suspend fun inRange(epgIds: List<String>, from: Long, to: Long): List<ProgrammeEntity>

    /** Wie [inRange], aber nur Sendungen, die nach [since] begannen: So bleibt das Archiv davor ungelesen. */
    @Query(
        """SELECT * FROM programmes WHERE channelEpgId IN (:epgIds) AND +stop > :from AND start > :since AND start < :to
           AND +playlistId IN (SELECT id FROM playlists WHERE enabled = 1) ORDER BY start"""
    )
    suspend fun inRangeSince(epgIds: List<String>, since: Long, from: Long, to: Long): List<ProgrammeEntity>

    /**
     * EPG-Kennungen mit Programm ab jetzt (für die Wahl der Fassung doppelter Sender: TV-Guide nicht verlieren). Springt im Index von
     * Kennung zu Kennung und sieht je Sender zuerst die späteste Sendung an, statt alle durchzugehen.
     */
    @Query(
        """WITH RECURSIVE ids(id) AS (SELECT MIN(channelEpgId) FROM programmes
           UNION ALL SELECT (SELECT MIN(p.channelEpgId) FROM programmes p WHERE p.channelEpgId > ids.id) FROM ids WHERE ids.id IS NOT NULL)
           SELECT id FROM ids WHERE id IS NOT NULL AND (SELECT 1 FROM programmes p WHERE p.channelEpgId = ids.id AND +p.stop > :now
           AND +p.playlistId > 0 ORDER BY p.start DESC LIMIT 1) IS NOT NULL"""
    )
    suspend fun epgIdsFrom(now: Long): List<String>

    /**
     * Für Abfragen, die Room beim Bauen nicht prüfen soll (lange OR-Ketten bringen dessen SQL-Parser auf über eine
     * Stunde). Aufruf über [sportStarting] und [sportRunning].
     */
    @RawQuery
    suspend fun rawProgrammes(query: SupportSQLiteQuery): List<ProgrammeEntity>

    @Query(
        """SELECT * FROM programmes WHERE channelEpgId = :epgId AND +stop > :from
           AND +playlistId IN (SELECT id FROM playlists WHERE enabled = 1) ORDER BY start LIMIT :limit"""
    )
    suspend fun upcoming(epgId: String, from: Long, limit: Int): List<ProgrammeEntity>

    /** Sieht alle Sendungen an, der Reihe nach wie in der Datei. */
    @Query("""SELECT * FROM programmes WHERE +stop > :now AND (title LIKE '%' || :query || '%' OR subtitle LIKE '%' || :query || '%')
           AND +playlistId IN (SELECT id FROM playlists WHERE enabled = 1) ORDER BY start LIMIT :limit""")
    suspend fun search(query: String, now: Long, limit: Int): List<ProgrammeEntity>

    @Query("SELECT COUNT(*) FROM programmes")
    fun observeCount(): Flow<Int>
}

@Dao
interface VodDao {
    /** Quer durch die Playlist: aus zufälligen Kategorien je ein Film. */
    @Query("SELECT url FROM visible_vod WHERE playlistId = :playlistId GROUP BY category ORDER BY RANDOM() LIMIT :limit")
    suspend fun anyOf(playlistId: Long, limit: Int): List<String>

    @Query("SELECT url FROM vod WHERE playlistId = :playlistId GROUP BY substr(url, 1, instr(substr(url, 9), '/') + 8)")
    suspend fun originsOf(playlistId: Long): List<String>

    /** Mit fertiger Zeilennummer (Reihenfolge des Anbieters, siehe ListDiff); ersetzt dieselbe Nummer und denselben Schlüssel. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun putAll(items: List<VodEntity>)

    /** Der Reihe nach lesen, in Stücken: Zeilen nach der Nummer [after]. */
    @Query("SELECT * FROM vod WHERE playlistId = :playlistId AND id > :after ORDER BY id LIMIT :limit")
    fun rowsAfter(playlistId: Long, after: Long, limit: Int): List<VodEntity>

    @Query("DELETE FROM vod WHERE id IN (:ids)")
    fun deleteRows(ids: List<Long>)

    /** Höchstens [limit] Einträge der Playlist löschen; liefert, wie viele es waren. */
    @Query("DELETE FROM vod WHERE id IN (SELECT id FROM vod WHERE playlistId = :playlistId LIMIT :limit)")
    fun deleteSome(playlistId: Long, limit: Int): Int

    /** Playlists, von denen noch Einträge da sind (auch von gelöschten). */
    @Query("SELECT DISTINCT playlistId FROM vod")
    fun playlistIds(): List<Long>

    /** Einträge einer Playlist (Abgleich: Ist der gespeicherte Stand noch da?). */
    @Query("SELECT COUNT(*) FROM vod WHERE playlistId = :playlistId")
    fun countFor(playlistId: Long): Int

    @Query("SELECT playlistId, category AS name, COUNT(*) AS count, MIN(id) AS firstId FROM vod GROUP BY category, playlistId")
    suspend fun groupSizes(): List<GroupSize>

    @Query("SELECT * FROM visible_vod WHERE category = :category ORDER BY id")
    suspend fun inCategory(category: String): List<VodEntity>

    /** Neueste zuerst, direkt über den Index: Das „+“ hält SQLite davon ab, alle Filme zu lesen und zu sortieren. */
    @Query(
        """SELECT v.* FROM vod v WHERE +v.playlistId IN (SELECT id FROM playlists WHERE enabled = 1)
           $SHOWN_VOD ORDER BY v.added DESC, v.id DESC LIMIT :limit"""
    )
    suspend fun recent(limit: Int): List<VodEntity>

    @Query("SELECT * FROM vod WHERE url = :url LIMIT 1")
    suspend fun byUrl(url: String): VodEntity?

    /** Merkliste: gemerkte Filme, zuletzt gemerkte zuerst. */
    @Query("SELECT v.* FROM favorites f CROSS JOIN visible_vod v ON v.`key` = f.`key` ORDER BY f.addedAt DESC, v.playlistId, v.id")
    suspend fun favorites(): List<VodEntity>

    @Query(
        """SELECT * FROM visible_vod WHERE name LIKE '%' || :query || '%'
           ORDER BY CASE WHEN name LIKE :query || '%' THEN 0 ELSE 1 END, added DESC LIMIT :limit"""
    )
    suspend fun search(query: String, limit: Int): List<VodEntity>
}

@Dao
interface SeriesDao {
    /** Mit fertiger Zeilennummer (Reihenfolge des Anbieters, siehe ListDiff); ersetzt dieselbe Nummer und denselben Schlüssel. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun putAll(items: List<SeriesEntity>)

    /** Der Reihe nach lesen, in Stücken: Zeilen nach der Nummer [after]. */
    @Query("SELECT * FROM series WHERE playlistId = :playlistId AND id > :after ORDER BY id LIMIT :limit")
    fun rowsAfter(playlistId: Long, after: Long, limit: Int): List<SeriesEntity>

    @Query("DELETE FROM series WHERE id IN (:ids)")
    fun deleteRows(ids: List<Long>)

    /** Höchstens [limit] Einträge der Playlist löschen; liefert, wie viele es waren. */
    @Query("DELETE FROM series WHERE id IN (SELECT id FROM series WHERE playlistId = :playlistId LIMIT :limit)")
    fun deleteSome(playlistId: Long, limit: Int): Int

    /** Playlists, von denen noch Einträge da sind (auch von gelöschten). */
    @Query("SELECT DISTINCT playlistId FROM series")
    fun playlistIds(): List<Long>

    /** Einträge einer Playlist (Abgleich: Ist der gespeicherte Stand noch da?). */
    @Query("SELECT COUNT(*) FROM series WHERE playlistId = :playlistId")
    fun countFor(playlistId: Long): Int

    @Query("SELECT playlistId, category AS name, COUNT(*) AS count, MIN(id) AS firstId FROM series GROUP BY category, playlistId")
    suspend fun groupSizes(): List<GroupSize>

    @Query("SELECT * FROM visible_series WHERE category = :category ORDER BY id")
    suspend fun inCategory(category: String): List<SeriesEntity>

    /** Neueste zuerst, direkt über den Index (siehe [VodDao.recent]). */
    @Query(
        """SELECT s.* FROM series s WHERE +s.playlistId IN (SELECT id FROM playlists WHERE enabled = 1)
           $SHOWN_SERIES ORDER BY s.added DESC, s.id DESC LIMIT :limit"""
    )
    suspend fun recent(limit: Int): List<SeriesEntity>

    /** Merkliste: gemerkte Serien, zuletzt gemerkte zuerst. */
    @Query("SELECT s.* FROM favorites f CROSS JOIN visible_series s ON s.`key` = f.`key` ORDER BY f.addedAt DESC, s.playlistId, s.id")
    suspend fun favorites(): List<SeriesEntity>

    @Query("SELECT * FROM series WHERE `key` = :key")
    suspend fun byKey(key: String): SeriesEntity?

    @Query(
        """SELECT * FROM visible_series WHERE name LIKE '%' || :query || '%'
           ORDER BY CASE WHEN name LIKE :query || '%' THEN 0 ELSE 1 END, added DESC LIMIT :limit"""
    )
    suspend fun search(query: String, limit: Int): List<SeriesEntity>
}

@Dao
interface FavoriteDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun add(favorite: FavoriteEntity)

    @Query("DELETE FROM favorites WHERE `key` = :key")
    suspend fun remove(key: String)

    @Query("SELECT `key` FROM favorites")
    suspend fun keys(): List<String>

    @Query("SELECT * FROM favorites")
    suspend fun all(): List<FavoriteEntity>

    @Query("DELETE FROM favorites")
    suspend fun clear()

    @Query("SELECT EXISTS(SELECT 1 FROM favorites WHERE `key` = :key)")
    suspend fun isFavorite(key: String): Boolean

    @Query("SELECT COALESCE(MAX(position), 0) FROM favorites")
    suspend fun maxPosition(): Int

    @Query("UPDATE favorites SET position = :position WHERE `key` = :key")
    suspend fun setPosition(key: String, position: Int)
}

@Dao
interface CustomGroupDao {
    @Query(
        """SELECT g.id, g.name, (SELECT COUNT(*) FROM custom_group_items i INNER JOIN channels c ON c.`key` = i.`key`
           WHERE i.groupId = g.id) AS count FROM custom_groups g ORDER BY g.position, g.id"""
    )
    suspend fun counts(): List<CustomGroupCount>

    @Query("SELECT * FROM custom_groups ORDER BY position, id")
    suspend fun groups(): List<CustomGroupEntity>

    @Query("SELECT * FROM custom_groups WHERE id = :id")
    suspend fun group(id: Long): CustomGroupEntity?

    @Insert
    suspend fun insert(group: CustomGroupEntity): Long

    @Query("UPDATE custom_groups SET name = :name WHERE id = :id")
    suspend fun rename(id: Long, name: String)

    @Query("UPDATE custom_groups SET position = :position WHERE id = :id")
    suspend fun setGroupPosition(id: Long, position: Int)

    @Query("DELETE FROM custom_groups WHERE id = :id")
    suspend fun deleteGroup(id: Long)

    @Query("DELETE FROM custom_group_items WHERE groupId = :id")
    suspend fun deleteItems(id: Long)

    @Query("SELECT COALESCE(MAX(position), 0) FROM custom_groups")
    suspend fun maxGroupPosition(): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun addItem(item: CustomGroupItemEntity)

    @Query("DELETE FROM custom_group_items WHERE groupId = :groupId AND `key` = :key")
    suspend fun removeItem(groupId: Long, key: String)

    @Query("SELECT COALESCE(MAX(position), 0) FROM custom_group_items WHERE groupId = :groupId")
    suspend fun maxItemPosition(groupId: Long): Int

    @Query("UPDATE custom_group_items SET position = :position WHERE groupId = :groupId AND `key` = :key")
    suspend fun setItemPosition(groupId: Long, key: String, position: Int)

    /** Eigene Gruppen, in denen der Sender steht. */
    @Query("SELECT groupId FROM custom_group_items WHERE `key` = :key")
    suspend fun groupsOf(key: String): List<Long>

    @Query("SELECT * FROM custom_group_items ORDER BY groupId, position")
    suspend fun allItems(): List<CustomGroupItemEntity>

    @Query("DELETE FROM custom_groups")
    suspend fun clearGroups()

    /** Einträge in eigenen Gruppen, deren Sender es nicht mehr gibt (für den Fehlerbericht). */
    @Query("SELECT COUNT(*) FROM custom_group_items WHERE `key` NOT IN (SELECT `key` FROM channels)")
    suspend fun orphanItems(): Int

    @Query("DELETE FROM custom_group_items")
    suspend fun clearItems()
}

@Dao
interface GroupOrderDao {
    @Upsert
    suspend fun upsert(order: List<GroupOrderEntity>)

    @Query("DELETE FROM group_order WHERE scope = :scope")
    suspend fun clear(scope: String)

    @Query("SELECT * FROM group_order")
    suspend fun all(): List<GroupOrderEntity>
}

@Dao
interface HistoryDao {
    @Upsert
    suspend fun upsert(entry: HistoryEntity)

    @Query("SELECT * FROM history WHERE `key` = :key")
    suspend fun byKey(key: String): HistoryEntity?

    @Query("SELECT * FROM history WHERE kind = 'LIVE' ORDER BY watchedAt DESC LIMIT :limit")
    suspend fun recentLive(limit: Int): List<HistoryEntity>

    /** Filme und Folgen, zuletzt geschaute zuerst (für „Weiter schauen“: je Serie nur die neueste Folge). */
    @Query("SELECT * FROM history WHERE kind IN ('VOD', 'EPISODE') ORDER BY watchedAt DESC LIMIT :limit")
    suspend fun recentVod(limit: Int): List<HistoryEntity>

    @Query(
        """SELECT groupTitle FROM history WHERE kind = 'LIVE' AND groupTitle IS NOT NULL AND groupTitle != ''
           GROUP BY groupTitle ORDER BY SUM(playCount) DESC LIMIT :limit"""
    )
    suspend fun topLiveGroups(limit: Int): List<String>

    @Query("SELECT `key` FROM history WHERE kind = 'LIVE' ORDER BY watchedAt DESC LIMIT :limit")
    suspend fun recentLiveKeys(limit: Int): List<String>

    /** Verlauf aller Folgen einer Serie (Schlüssel „<Serie>:e:…“): gesehen, angefangen. */
    @Query("SELECT * FROM history WHERE `key` LIKE :prefix || '%'")
    fun observeWithPrefix(prefix: String): Flow<List<HistoryEntity>>

    @Query("SELECT * FROM history WHERE `key` = :key")
    fun observeByKey(key: String): Flow<HistoryEntity?>

    /** Für den Abgleich mit anderen Geräten: die zuletzt gesehenen Einträge. */
    @Query("SELECT * FROM history ORDER BY watchedAt DESC LIMIT :limit")
    suspend fun recent(limit: Int): List<HistoryEntity>

    @Query("DELETE FROM history")
    suspend fun clear()
}

@Dao
interface HiddenGroupDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun hide(groups: List<HiddenGroupEntity>)

    @Query("DELETE FROM hidden_groups WHERE playlistId = :playlistId AND kind = :kind AND name IN (:names)")
    suspend fun show(playlistId: Long, kind: GroupKind, names: List<String>)

    @Query("DELETE FROM hidden_groups WHERE playlistId = :playlistId")
    fun deleteForPlaylist(playlistId: Long)

    @Query("SELECT * FROM hidden_groups")
    suspend fun all(): List<HiddenGroupEntity>
}

@Dao
interface LockedGroupDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAll(groups: List<LockedGroupEntity>)

    @Query("SELECT * FROM locked_groups")
    suspend fun all(): List<LockedGroupEntity>

    @Query("DELETE FROM locked_groups")
    suspend fun clear()
}

/**
 * Mögliche Sportsendungen auf sichtbaren Sendern (auch aus Favoriten und eigenen Gruppen) (grob; genau prüft ProgrammeText.isSportEvent):
 * was zwischen [from] und [to] beginnt.
 */
suspend fun ProgrammeDao.sportStarting(from: Long, to: Long, limit: Int): List<ProgrammeEntity> =
    rawProgrammes(SimpleSQLiteQuery(SPORT_SQL, arrayOf<Any>(from, from - 1, to, limit)))

/** Wie [sportStarting]: was um [at] läuft. Seit mehr als einem Tag laufende fehlen: So bleibt das Archiv davor ungelesen. */
suspend fun ProgrammeDao.sportRunning(at: Long, limit: Int): List<ProgrammeEntity> =
    rawProgrammes(SimpleSQLiteQuery(SPORT_SQL, arrayOf<Any>(at, at - 24 * 3_600_000L, at + 1, limit)))

private const val SPORT_SQL = """SELECT * FROM programmes WHERE +stop > ? AND start > ? AND start < ? AND +playlistId > 0 AND (
           category LIKE '%ball%' OR category LIKE '%sport%' OR category LIKE '%tennis%' OR category LIKE '%darts%'
           OR category LIKE '%hockey%' OR category LIKE '%formel%' OR category LIKE '%box%' OR category LIKE '%golf%'
           OR title LIKE '%ball%' OR title LIKE '%liga%' OR title LIKE '%league%' OR title LIKE '%sport%' OR title LIKE '%live%'
           OR title LIKE '%pokal%' OR title LIKE '%tennis%' OR title LIKE '%darts%' OR title LIKE '%formel%' OR title LIKE '%NFL%'
           OR title LIKE '%NBA%' OR title LIKE '%NHL%' OR title LIKE '%UFC%' OR title LIKE '%box%' OR subtitle LIKE '% – %'
           OR subtitle LIKE '% - %' OR title LIKE '% – %' OR title LIKE '% - %' OR title LIKE '% vs%' OR subtitle LIKE '% vs%'
           OR title LIKE '% v %' OR subtitle LIKE '% v %' OR title LIKE '% gegen %' OR subtitle LIKE '% gegen %'
           OR title LIKE '%konferenz%' OR subtitle LIKE '%konferenz%' OR title LIKE '%multiview%' OR title LIKE '%ᴸᶦᵛᵉ%'
           OR channelEpgId IN (SELECT epgId FROM ($LISTED_CHANNELS_SQL) WHERE name LIKE '%sport%'
              OR name LIKE '%bundesliga%' OR name LIKE '%liga%' OR name LIKE '%football%' OR name LIKE '%fussball%' OR name LIKE '%fußball%'))
           AND channelEpgId IN (SELECT epgId FROM ($LISTED_CHANNELS_SQL) WHERE epgId IS NOT NULL AND epgId != '')
           ORDER BY start, stop, id LIMIT ?"""
