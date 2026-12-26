package de.ayutv.data.repo

import de.ayutv.data.attempt
import de.ayutv.data.parse.Episodes
import de.ayutv.data.db.ChannelEntity
import de.ayutv.data.db.FavoriteEntity
import de.ayutv.data.db.CustomGroupEntity
import de.ayutv.data.db.CustomGroupItemEntity
import de.ayutv.data.db.GroupOrderEntity
import de.ayutv.data.db.GroupKind
import de.ayutv.data.db.GroupToggle
import de.ayutv.data.db.HiddenGroupEntity
import de.ayutv.data.db.HistoryEntity
import de.ayutv.data.db.HistoryKind
import de.ayutv.data.db.Kept
import de.ayutv.data.db.KeptGroups
import de.ayutv.data.db.AyuDatabase
import de.ayutv.data.db.PlaylistType
import de.ayutv.data.db.ProgrammeEntity
import de.ayutv.data.db.SeriesEntity
import de.ayutv.data.db.VodEntity
import de.ayutv.data.db.sportRunning
import de.ayutv.data.db.sportStarting
import de.ayutv.data.parse.ChannelVariants
import de.ayutv.data.parse.ChannelQuality
import de.ayutv.data.db.ProgrammeFlags
import de.ayutv.data.parse.Countries
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import de.ayutv.data.parse.ProgrammeText
import de.ayutv.data.parse.Teams
import de.ayutv.data.parse.XtreamEpisode
import de.ayutv.data.parse.XtreamMovieInfo
import de.ayutv.data.parse.headline
import de.ayutv.data.parse.pairing
import de.ayutv.data.parse.sportHeadline
import de.ayutv.data.parse.isSportEvent
import de.ayutv.data.reminders.Reminder
import androidx.room.withTransaction
import de.ayutv.data.toTheEnd
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

data class SearchResults(
    val channels: List<ChannelEntity> = emptyList(),
    val programmes: List<Pair<ProgrammeEntity, ChannelEntity?>> = emptyList(),
    val movies: List<VodEntity> = emptyList(),
    val series: List<SeriesEntity> = emptyList(),
) {
    val isEmpty get() = channels.isEmpty() && programmes.isEmpty() && movies.isEmpty() && series.isEmpty()
}

data class Recommendation(val title: String, val channels: List<ChannelEntity>)

class ContentRepository(
    private val db: AyuDatabase,
    private val http: OkHttpClient,
    private val scope: CoroutineScope,
) {
    // Alles, was Seiten zeigen, bleibt im Speicher, bis sich daran etwas ändert (siehe [Kept]).
    val groups = Kept(db.changes, *LIVE_TABLES) { db.channels().groups() }
    /** Alle sichtbaren Sender, mit allen Fassungen. */
    val channelCount: Flow<Int> = groups.map { list -> list.sumOf { it.count } }
    val favoriteChannels = Kept(db.changes, "favorites", *LIVE_TABLES) { db.channels().favorites() }
    val favoriteKeys = Kept(db.changes, "favorites") { db.favorites().keys() }
    val vodCategories = Kept(db.changes, "vod", *GROUP_TABLES) { db.vod().categories() }
    val seriesCategories = Kept(db.changes, "series", *GROUP_TABLES) { db.series().categories() }
    /** Angefangene Filme und je Serie die zuletzt geschaute Folge ([ContinueWatching]). */
    // Auswahl aus bis zu 400 Einträgen abseits der Oberfläche (sonst lief sie im Sammler auf dem Hauptthread).
    val continueWatching = Kept(db.changes, "history") { withContext(Dispatchers.Default) { ContinueWatching.select(db.history().recentVod(400), 20) } }
    val recentLive = Kept(db.changes, "history") { db.history().recentLive(20) }
    val recentMovies = Kept(db.changes, "vod", *GROUP_TABLES) { db.vod().recent(30) }
    val recentSeries = Kept(db.changes, "series", *GROUP_TABLES) { db.series().recent(30) }
    /** Merkliste auf der Startseite: gemerkte Filme und Serien. */
    val watchlistMovies = Kept(db.changes, "favorites", "vod", *GROUP_TABLES) { db.vod().favorites() }
    val watchlistSeries = Kept(db.changes, "favorites", "series", *GROUP_TABLES) { db.series().favorites() }

    /** Eigene Gruppen mit Anzahl, in ihrer Reihenfolge. */
    val customGroups = Kept(db.changes, "custom_groups", "custom_group_items", "channels") { db.customGroups().counts() }

    private val allChannels = Kept(db.changes, *LIVE_TABLES) { db.channels().all() }
    private val channelGroups = KeptGroups(12) { group ->
        val custom = customGroupId(group)
        if (custom != null) Kept(db.changes, "custom_group_items", *LIVE_TABLES) { db.channels().inCustom(custom) }
        else Kept(db.changes, "group_order", *LIVE_TABLES) { db.channels().inGroup(group) }
    }
    private val movieGroups = KeptGroups(2) { category -> Kept(db.changes, "vod", *GROUP_TABLES) { db.vod().inCategory(category) } }
    private val seriesGroups = KeptGroups(2) { category -> Kept(db.changes, "series", *GROUP_TABLES) { db.series().inCategory(category) } }

    /** Sender einer Gruppe des Anbieters oder einer eigenen; null = alle. */
    fun channelsIn(group: String?): Kept<List<ChannelEntity>> = if (group == null) allChannels else channelGroups[group]
    fun moviesIn(category: String): Kept<List<VodEntity>> = movieGroups[category]
    fun seriesIn(category: String): Kept<List<SeriesEntity>> = seriesGroups[category]

    /** Alle sichtbaren Sender einer Playlist, mit allen Fassungen. */
    private suspend fun visibleIn(playlistId: Long): List<ChannelEntity> = allChannels.first().filter { it.playlistId == playlistId }

    /** Speicher freigeben: Die langen Listen werden beim nächsten Öffnen neu gelesen. */
    fun forget() {
        allChannels.forget()
        channelGroups.forget()
        movieGroups.forget()
        seriesGroups.forget()
        sportDays.forget()
        synchronized(mergedLists) { mergedLists.clear() }
    }

    /**
     * Im Hintergrund lesen, was die Seiten gleich brauchen: So stehen Live TV, TV-Guide, Filme und Serien schon beim ersten Öffnen sofort da.
     * Das Aufwendigste ist, die Namen aller Sender zu vergleichen – einmal je Start und nach jedem Abgleich, sobald er fertig ist.
     */
    suspend fun keepWarm(merge: Boolean) = groups.collectLatest {
        delay(WARM_UP_AFTER_MS)
        attempt { warmUp(merge) }
    }

    private suspend fun warmUp(merge: Boolean) {
        groups.first(); customGroups.first(); favoriteKeys.first()
        val favorites = favoriteChannels.first()
        // Der TV-Guide beginnt bei den Favoriten, ohne welche bei der ersten Gruppe.
        if (favorites.isEmpty()) groups.first().firstOrNull()?.let { zapList(it.name, favoritesOnly = false, merge) }
        zapList(null, favoritesOnly = false, merge)
        vodCategories.first().firstOrNull()?.let { moviesIn(it.name).first() }
        seriesCategories.first().firstOrNull()?.let { seriesIn(it.name).first() }
    }

    suspend fun channel(key: String) = db.channels().byKey(key)
    suspend fun channelByNumber(number: Int) = db.channels().byNumber(number)

    /** Liste, durch die im Player mit hoch/runter gezappt wird; mit [merge] jeder Sender nur in seiner besten Fassung. */
    suspend fun zapList(group: String?, favoritesOnly: Boolean, merge: Boolean = false): List<ChannelEntity> {
        val list = (if (favoritesOnly) favoriteChannels else channelsIn(group)).first()
        // Favoriten und eigene Gruppen bleiben, wie zusammengestellt.
        return if (merge && !favoritesOnly && group?.let(::customGroupId) == null) mergeVariants(list) else list
    }

    /** Zusammengefasste Fassung der Liste [source]; gilt, solange sich an den Senderqualitäten ([quality]) nichts ändert. */
    private class Merged(val source: List<ChannelEntity>, val quality: Int, val guide: Set<String>, val list: List<ChannelEntity>)
    private val mergedLists = ArrayDeque<Merged>()

    private fun mergedFrom(channels: List<ChannelEntity>): Merged? =
        synchronized(mergedLists) { mergedLists.firstOrNull { it.source === channels && it.quality == ChannelQuality.version } }

    /** Wie [mergeVariants], wenn es schon ausgerechnet ist (für das erste Bild einer Seite); sonst null. */
    fun mergedNow(channels: List<ChannelEntity>): List<ChannelEntity>? = mergedFrom(channels)?.list

    /** Jeder Sender einmal, in seiner besten Fassung (SD/HD/4K/RAW/Backup zusammengefasst). */
    suspend fun mergeVariants(channels: List<ChannelEntity>): List<ChannelEntity> = withContext(Dispatchers.Default) {
        val guide = guideIds()
        mergedFrom(channels)?.takeIf { it.guide === guide }?.let { return@withContext it.list }
        val quality = ChannelQuality.version
        // Erst die Mindestqualität (und ausgefallene, falls gewünscht), dann je Sender die beste Fassung.
        val passing = channels.filter { ChannelQuality.passes(it.key, it.name) }
        val merged = ChannelVariants.merge(passing, { it.name }, { it.playlistId }, { ChannelQuality.score(it.key, it.name) })
        withGuideOfVariant(merged, passing, guide).also { list ->
            synchronized(mergedLists) {
                mergedLists.removeAll { it.source === channels }
                mergedLists.addFirst(Merged(channels, quality, guide, list))
                while (mergedLists.size > MERGED_KEPT) mergedLists.removeLast()
            }
        }
    }

    @Volatile private var guideIds: Set<String> = emptySet()
    @Volatile private var guideIdsAt = 0L

    /**
     * EPG-Kennungen, zu denen es ab jetzt Programm gibt (höchstens alle 5 Minuten neu gelesen – im Hintergrund, auf die neuen wartet keine
     * Seite).
     */
    private suspend fun guideIds(): Set<String> {
        val now = System.currentTimeMillis()
        if (guideIds.isEmpty()) readGuideIds(now)
        else if (now - guideIdsAt > 5 * 60_000L) {
            guideIdsAt = now
            scope.launch { readGuideIds(now) }
        }
        return guideIds
    }

    private suspend fun readGuideIds(now: Long) {
        val read = attempt { db.programmes().epgIdsFrom(now).toHashSet() }.getOrNull() ?: return
        guideIdsAt = now
        // Unverändert: die bisherige Menge behalten, dann gelten auch die zusammengefassten Listen weiter.
        if (read != guideIds) guideIds = read
    }

    /**
     * EPG-Kennung für [channel]: die eigene, wenn es dazu Programm gibt, sonst die einer anderen Fassung desselben Senders
     * (Player, Detailspalte: Sie lesen den Sender direkt aus der Datenbank, ohne [mergeVariants]).
     */
    suspend fun guideEpgId(channel: ChannelEntity): String? = withContext(Dispatchers.Default) {
        val own = channel.epgId?.takeIf(String::isNotEmpty)
        val ids = guideIds()
        if (own != null && (ids.isEmpty() || own in ids)) return@withContext own
        val variant = ChannelVariants.key(channel.name) ?: return@withContext own
        visibleIn(channel.playlistId)
            .firstOrNull { it.key != channel.key && !it.epgId.isNullOrBlank() && it.epgId in ids && ChannelVariants.key(it.name) == variant }
            ?.epgId ?: own
    }

    /**
     * Die gewählte Fassung hat kein Programm, eine andere Fassung desselben Senders schon: deren TV-Guide übernehmen.
     * Seit 0.61.40 zählt bei gleicher Auflösung die gemessene Datenrate; danach gewann bei DAZN eine Fassung ohne
     * Programmzuordnung, und der TV-Guide war weg (Rückmeldung 29.11.). Bild und Ton kommen weiter von der besten Fassung.
     */
    private fun withGuideOfVariant(merged: List<ChannelEntity>, all: List<ChannelEntity>, ids: Set<String>): List<ChannelEntity> {
        if (ids.isEmpty()) return merged
        fun hasGuide(c: ChannelEntity) = !c.epgId.isNullOrBlank() && c.epgId in ids
        if (merged.all { hasGuide(it) || ChannelVariants.key(it.name) == null }) return merged
        val guideByVariant = HashMap<Pair<Long, String>, String>()
        for (c in all) {
            if (!hasGuide(c)) continue
            val variant = ChannelVariants.key(c.name) ?: continue
            guideByVariant.putIfAbsent(c.playlistId to variant, c.epgId!!)
        }
        return merged.map { c ->
            if (hasGuide(c)) return@map c
            val variant = ChannelVariants.key(c.name) ?: return@map c
            guideByVariant[c.playlistId to variant]?.let { c.copy(epgId = it) } ?: c
        }
    }

    /**
     * Für Sport: die beste Fassung dieses Senders (4K vor Full HD vor HD), auch wenn sie im TV-Guide unter einer
     * anderen Kennung steht oder sonst Full HD bevorzugt wird.
     */
    suspend fun bestForSport(channel: ChannelEntity): ChannelEntity = withContext(Dispatchers.Default) {
        if (ChannelVariants.key(channel.name) == null) return@withContext channel
        val candidates = listOf(channel) + ChannelVariants.alternatives(
            channel, visibleIn(channel.playlistId), { it.name }, { it.playlistId },
            same = { a, b -> a.key == b.key }, score = { ChannelQuality.sportScore(it.key, it.name) },
        )
        candidates.filter { ChannelQuality.passes(it.key, it.name) }.ifEmpty { candidates }
            .minBy { ChannelQuality.sportScore(it.key, it.name) }
    }

    /** Andere Fassungen desselben Senders, beste zuerst (für den Wechsel, wenn eine ausfällt). */
    suspend fun variantsOf(channel: ChannelEntity): List<ChannelEntity> = withContext(Dispatchers.Default) {
        if (ChannelVariants.key(channel.name) == null) return@withContext emptyList()
        ChannelVariants.alternatives(
            channel, visibleIn(channel.playlistId), { it.name }, { it.playlistId },
            same = { a, b -> a.key == b.key }, score = { ChannelQuality.score(it.key, it.name) },
        )
    }

    /** Ein Spiel auf dem besten Sender [channel]; [alsoOn]: dieselbe Übertragung auf anderen Sendern (je die beste Fassung). */
    data class SportEvent(val programme: ProgrammeEntity, val channel: ChannelEntity, val alsoOn: List<ChannelEntity> = emptyList()) {
        val otherChannels: Int get() = alsoOn.size

        /** Dasselbe Spiel auf weiteren Sendern: deren Sender kommen zu „auch auf“ (nicht doppelt, nicht dieser selbst). */
        fun mergedWith(other: SportEvent): SportEvent {
            // Hauptsendung mit Paarung im Titel bevorzugen (dann steht der Name überall gleich).
            val (main, extra) = if (de.ayutv.data.parse.ProgrammeText.pairing(programme.title, programme.subtitle, programme.description) == null &&
                de.ayutv.data.parse.ProgrammeText.pairing(other.programme.title, other.programme.subtitle, other.programme.description) != null) other to this else this to other
            val channels = (main.alsoOn + extra.channel + extra.alsoOn).distinctBy { it.key }.filter { it.key != main.channel.key }
            return main.copy(alsoOn = channels)
        }
    }

    /**
     * Sport von jetzt bis [hours] Stunden: nur Spiele und Live-Übertragungen (keine Magazine, Wiederholungen).
     * Läuft dasselbe Spiel auf mehreren Sendern, erscheint es einmal (bevorzugt auf einem Favoriten).
     */
    // Komplett abseits der Oberfläche: Der Sportbereich sieht alle 5 Minuten zehntausende Sendungen durch.
    suspend fun sportEvents(hours: Int = 36, now: Long = System.currentTimeMillis()): List<SportEvent> =
        withContext(Dispatchers.Default) { sportEventsNow(hours, now) }

    private suspend fun sportEventsNow(hours: Int, now: Long): List<SportEvent> {
        val found = ArrayList<Pair<ProgrammeEntity, ChannelEntity>>()
        // Alle Fassungen je EPG-Kennung (HD, 4K, SD teilen sich oft eine): daraus die beste wählen. Dazu, ob es ein Sportsender ist.
        val channels = HashMap<String, List<Pair<ChannelEntity, Boolean>>>()
        suspend fun keep(programmes: List<ProgrammeEntity>) {
            val missing = programmes.mapTo(LinkedHashSet()) { it.channelEpgId }.filter { it !in channels }
            for (chunk in missing.chunked(SQL_CHUNK)) {
                val read = db.channels().allByEpgIds(chunk).groupBy { it.epgId }
                for (id in chunk) channels[id] = read[id].orEmpty().map { it to ProgrammeText.isSportChannel(it.name) }
            }
            for (p in programmes) {
                // Das Urteil hängt nur daran, ob es ein Sportsender ist: einmal für alle Fassungen des Senders.
                val onSportChannel by lazy(LazyThreadSafetyMode.NONE) { p.isSportEvent(true) }
                val onAnyChannel by lazy(LazyThreadSafetyMode.NONE) { p.isSportEvent(false) }
                for ((channel, sport) in channels.getValue(p.channelEpgId)) if (if (sport) onSportChannel else onAnyChannel) found += p to channel
            }
        }
        // Was jetzt läuft, vollständig (höchstens eine Sendung je Sender); danach die kommenden bis zur Grenze.
        // Vorher war eine gemeinsame Grenze von 4000 bei großen Senderlisten schnell erreicht.
        keep(db.programmes().sportRunning(now, 50_000))
        // Die kommenden in Abschnitten von 6 Stunden, je mit eigener Grenze: Bei großen Senderlisten war eine gemeinsame
        // Grenze (15.000) schon nach wenigen Stunden erreicht, spätere Spiele fehlten dann ganz.
        // Im Speicher bleiben aus jedem Abschnitt nur die Spiele, nicht alles, was vielleicht Sport ist.
        val until = now + hours * HOUR
        for (from in now + 1 until until step 6 * HOUR) keep(db.programmes().sportStarting(from, minOf(until, from + 6 * HOUR), 8_000))
        if (found.isEmpty()) return emptyList()
        val favorites = db.favorites().keys().toHashSet()
        return withContext(Dispatchers.Default) {
            found
                .groupBy { (p, c) ->
                    (p.start / (5 * 60_000L)) to
                        ProgrammeText.sportGroupKey(p.title, p.subtitle, p.description, p.channelEpgId, ChannelVariants.key(c.name) ?: c.key)
                }
                .values.map { same ->
                    // Weitere Sender, nicht weitere Fassungen desselben Senders: je Sender die beste Fassung.
                    fun variant(channel: ChannelEntity) = ChannelVariants.key(channel.name) ?: channel.key
                    // Favorit entscheidet zwischen verschiedenen Sendern, die Qualität zwischen den Fassungen eines
                    // Senders: Ist „Sendername“ Favorit, läuft trotzdem „Sendername“, wenn es die gibt.
                    val favoriteVariants = same.filter { it.second.key in favorites }.mapTo(HashSet()) { variant(it.second) }
                    val best = compareBy<Pair<ProgrammeEntity, ChannelEntity>>(
                        { if (variant(it.second) in favoriteVariants) 0 else 1 },
                        { ChannelQuality.sportScore(it.second.key, it.second.name) },
                        // Bei Gleichstand immer derselbe: Sonst wechselte der Sender einer Zeile von einem Lesen zum nächsten.
                        { it.second.key },
                        { it.first.channelEpgId },
                    )
                    val (p, c) = same.minWith(best)
                    val others = same.filter { variant(it.second) != variant(c) }
                        .groupBy { variant(it.second) }.values
                        .map { it.minWith(best).second }
                        .sortedWith(compareBy({ if (it.key in favorites) 0 else 1 }, { it.name }))
                    SportEvent(p, c, others)
                }
                .sortedWith(compareBy({ it.programme.start }, { it.channel.name }))
                .let { list ->
                    // Dasselbe Spiel aus verschiedenen TV-Guides (leicht andere Anfangszeit) nur einmal, Wiederholungen nicht.
                    ProgrammeText.mergeSameMatch(list, { it.programme.start }, { ProgrammeText.pairing(it.programme.title, it.programme.subtitle, it.programme.description) }) { a, b -> a.mergedWith(b) }
                }
        }
    }

    /** Sport der nächsten 48 Stunden (Sport-Seite); gelesen wird mit [Kept.since]. */
    val sportDays = Kept(db.changes, *GROUP_TABLES) { sportEvents(hours = 48) }

    /** Spiele der Vereine in [teams] in den nächsten [days] Tagen, als Erinnerungen. */
    suspend fun teamReminders(teams: Set<String>, days: Int = 7): List<Reminder> {
        if (teams.isEmpty()) return emptyList()
        return sportEvents(hours = days * 24).filter { e ->
            val p = e.programme
            val pairing = p.pairing() ?: return@filter false
            p.start > System.currentTimeMillis() && teams.any { Teams.plays(it, pairing, p.title + " " + p.subtitle.orEmpty()) }
        }.map { Reminder(it.channel.key, it.channel.name, it.programme.sportHeadline(), it.programme.start) }
    }

    /**
     * Stichwort-Alarm: kommende Sendungen mit einem der [words] im Titel oder Untertitel (keine Wiederholungen),
     * je auf dem besten Sender, höchstens [perWord] je Begriff.
     */
    suspend fun keywordReminders(words: Set<String>, days: Int = 7, perWord: Int = 20): List<Reminder> {
        val now = System.currentTimeMillis()
        val until = now + days * 24 * HOUR
        val out = ArrayList<Reminder>()
        for (word in words.map { it.trim() }.filter { it.length >= 3 }) {
            val found = db.programmes().search(word, now, 400)
                .filter { it.start > now && it.start < until && (it.flags and ProgrammeFlags.REPEAT) == 0 }
                .distinctBy { it.start to it.title.lowercase() }
                .sortedBy { it.start }
                .take(perWord)
            if (found.isEmpty()) continue
            val channels = found.map { it.channelEpgId }.distinct().chunked(SQL_CHUNK)
                .flatMap { db.channels().allByEpgIds(it) }.groupBy { it.epgId }
            for (p in found) {
                val channel = channels[p.channelEpgId]?.minByOrNull { ChannelQuality.score(it.key, it.name) } ?: continue
                out += Reminder(channel.key, channel.name, p.headline(), p.start)
            }
        }
        return out
    }

    /**
     * Änderungen des Nutzers an [tables]: ganz oder gar nicht, auch wenn die Seite gleich schließt, und die Listen laden danach nur einmal
     * neu – sofort, wer gleich danach liest, bekommt den neuen Stand.
     */
    private suspend fun <T> change(vararg tables: String, block: suspend () -> T): T = toTheEnd {
        db.withTransaction { block() }.also { db.changes.touch(*tables) }
    }

    suspend fun toggleFavorite(key: String): Boolean = toTheEnd {
        // Vorher lesen, was gerade gilt: Muss das Schreiben warten und der Nutzer drückt noch einmal, meint er dasselbe.
        val favorite = db.favorites().isFavorite(key)
        change("favorites") {
            if (favorite) db.favorites().remove(key) else db.favorites().add(FavoriteEntity(key, System.currentTimeMillis(), db.favorites().maxPosition() + 1))
        }
        !favorite
    }

    // ---------------------------------------------------------------- Eigene Gruppen und Reihenfolge

    /** Name für Anzeigen (Player-Liste): eigene Gruppe → ihr Name, sonst der Gruppenname selbst. */
    suspend fun groupLabel(group: String): String =
        customGroupId(group)?.let { id -> db.customGroups().group(id)?.name?.let { "📁 $it" } } ?: group

    /** Neue eigene Gruppe (am Ende), auf Wunsch gleich mit den Sendern [firstKeys]. Liefert die Kennung für die Liste. */
    suspend fun createGroup(name: String, firstKeys: List<String> = emptyList()): String = change("custom_groups", "custom_group_items") {
        val id = db.customGroups().insert(CustomGroupEntity(name = name.trim(), position = db.customGroups().maxGroupPosition() + 1))
        firstKeys.forEachIndexed { index, key -> db.customGroups().addItem(CustomGroupItemEntity(id, key, index + 1)) }
        customGroupKey(id)
    }

    /** Mehrere Sender in eine eigene Gruppe aufnehmen (ans Ende, schon enthaltene bleiben, wo sie sind). Liefert die Anzahl neuer. */
    suspend fun addToGroup(group: String, keys: List<String>): Int {
        val id = customGroupId(group) ?: return 0
        return change("custom_group_items") {
            var position = db.customGroups().maxItemPosition(id)
            var added = 0
            for (key in keys) {
                if (id in db.customGroups().groupsOf(key)) continue
                db.customGroups().addItem(CustomGroupItemEntity(id, key, ++position))
                added++
            }
            added
        }
    }

    suspend fun removeFromGroup(group: String, keys: List<String>) {
        val id = customGroupId(group) ?: return
        change("custom_group_items") { keys.forEach { db.customGroups().removeItem(id, it) } }
    }

    /** Mehrere Sender zu den Favoriten (ans Ende). Liefert die Anzahl neuer. */
    suspend fun addFavorites(keys: List<String>): Int = change("favorites") {
        var position = db.favorites().maxPosition()
        var added = 0
        val now = System.currentTimeMillis()
        for (key in keys) {
            if (db.favorites().isFavorite(key)) continue
            db.favorites().add(FavoriteEntity(key, now, ++position))
            added++
        }
        added
    }

    suspend fun removeFavorites(keys: List<String>) = change("favorites") { keys.forEach { db.favorites().remove(it) } }

    suspend fun renameGroup(group: String, name: String) {
        customGroupId(group)?.let { change("custom_groups") { db.customGroups().rename(it, name.trim()) } }
    }

    suspend fun deleteGroup(group: String) {
        val id = customGroupId(group) ?: return
        change("custom_groups", "custom_group_items") {
            db.customGroups().deleteItems(id)
            db.customGroups().deleteGroup(id)
        }
    }

    /** Eigene Gruppe eine Stelle nach oben ([delta] = -1) oder unten (+1) in der Gruppenspalte. */
    suspend fun moveGroup(group: String, delta: Int) {
        val id = customGroupId(group) ?: return
        // Lesen und Schreiben in einem Zug: Bei zweimal schnell Drücken rechnete der zweite Schritt sonst noch mit der alten Reihenfolge.
        change("custom_groups") {
            val ordered = db.customGroups().groups().map { it.id }.toMutableList()
            val from = ordered.indexOf(id)
            val to = (from + delta).coerceIn(0, maxOf(0, ordered.lastIndex))
            if (from >= 0 && from != to) {
                ordered.add(to, ordered.removeAt(from))
                ordered.forEachIndexed { index, groupId -> db.customGroups().setGroupPosition(groupId, index + 1) }
            }
        }
    }

    /** Eigene Gruppen, in denen der Sender steht (Kennungen wie in der Gruppenspalte). */
    suspend fun groupsOf(key: String): Set<String> = db.customGroups().groupsOf(key).map(::customGroupKey).toSet()

    /** Sender in eine eigene Gruppe aufnehmen (ans Ende) oder herausnehmen. true = jetzt drin. */
    suspend fun toggleInGroup(group: String, key: String): Boolean {
        val id = customGroupId(group) ?: return false
        return toTheEnd {
            val inside = id in db.customGroups().groupsOf(key)
            change("custom_group_items") {
                if (inside) db.customGroups().removeItem(id, key)
                else db.customGroups().addItem(CustomGroupItemEntity(id, key, db.customGroups().maxItemPosition(id) + 1))
            }
            !inside
        }
    }

    /**
     * Von Hand sortierte Reihenfolge [keys] speichern: Favoriten ([favorites]), eigene Gruppe oder Gruppe des Anbieters
     * ([group], gilt über neues Laden der Playlist hinweg).
     */
    suspend fun saveOrder(group: String?, favorites: Boolean, keys: List<String>) {
        val custom = group?.let(::customGroupId)
        change("favorites", "custom_group_items", "group_order") {
            when {
                favorites -> keys.forEachIndexed { index, key -> db.favorites().setPosition(key, index + 1) }
                custom != null -> keys.forEachIndexed { index, key -> db.customGroups().setItemPosition(custom, key, index + 1) }
                group != null -> {
                    db.groupOrder().clear(group)
                    db.groupOrder().upsert(keys.mapIndexed { index, key -> GroupOrderEntity(group, key, index + 1) })
                }
            }
        }
    }

    /** Aktuelle Sendung je EPG-ID. */
    // Abseits der Oberfläche: Live TV fragt das jede Minute für tausende Sender ab.
    suspend fun nowPlaying(channels: List<ChannelEntity>, at: Long = System.currentTimeMillis()): Map<String, ProgrammeEntity> =
        withContext(Dispatchers.Default) { nowPlayingNow(channels, at) }

    private suspend fun nowPlayingNow(channels: List<ChannelEntity>, at: Long): Map<String, ProgrammeEntity> {
        val ids = channels.mapNotNull { it.epgId?.takeIf(String::isNotEmpty) }.distinct()
        if (ids.isEmpty()) return emptyMap()
        return between(ids, at, at + 1).mapValues { (_, list) -> list.first() }
    }

    /** Sendungen, die zwischen [from] und [to] laufen, je EPG-Kennung nach Beginn. */
    private suspend fun between(ids: List<String>, from: Long, to: Long): Map<String, List<ProgrammeEntity>> {
        val found = HashMap<String, List<ProgrammeEntity>>()
        for (chunk in ids.chunked(SQL_CHUNK)) {
            // Fast alles, was läuft, begann in den letzten 24 Stunden: Das Archiv davor (bis zu 7 Tage) bleibt ungelesen.
            found += db.programmes().inRangeSince(chunk, from - 24 * HOUR, from, to).groupBy { it.channelEpgId }
            // Außer bei Sendern, auf denen zu Beginn nichts zu laufen scheint: Vielleicht ist es eine noch längere Sendung.
            val rest = chunk.filter { id -> found[id]?.first()?.let { it.start > from } ?: true }
            if (rest.isNotEmpty()) found += db.programmes().inRange(rest, from, to).groupBy { it.channelEpgId }
        }
        return found
    }

    /** Alles, was gerade läuft, auf allen Sendern mit TV-Guide. */
    suspend fun airing(at: Long = System.currentTimeMillis()): List<ProgrammeEntity> = withContext(Dispatchers.Default) {
        guideIds().chunked(SQL_CHUNK).flatMap { db.programmes().inRangeSince(it, at - 24 * HOUR, at, at + 1) }
    }

    suspend fun programmesInRange(channels: List<ChannelEntity>, from: Long, to: Long): Map<String, List<ProgrammeEntity>> {
        val ids = channels.mapNotNull { it.epgId?.takeIf(String::isNotEmpty) }.distinct()
        if (ids.isEmpty()) return emptyMap()
        // Mehrere Playlists mit denselben Sendern: jede Sendung nur einmal. Abseits der Oberfläche (tausende Sendungen).
        return withContext(Dispatchers.Default) { between(ids, from, to).mapValues { (_, list) -> list.distinctBy { it.start } } }
    }

    /** Archiv-Adresse einer vergangenen Sendung oder null (Sender ohne Archiv, zu alt). */
    suspend fun catchupUrl(channel: ChannelEntity, programme: ProgrammeEntity): String? =
        Catchup.url(db.playlists().byId(channel.playlistId), channel, programme.start, programme.stop)

    suspend fun upcoming(channel: ChannelEntity, limit: Int = 8): List<ProgrammeEntity> {
        val id = guideEpgId(channel) ?: return emptyList()
        // Nutzen mehrere Playlists dieselben EPG-IDs, käme jede Sendung mehrfach: die eigene Playlist
        // bevorzugen und doppelte Startzeiten entfernen.
        return db.programmes().upcoming(id, System.currentTimeMillis(), limit * 3)
            .sortedWith(compareBy({ it.start }, { if (it.playlistId == channel.playlistId) 0 else 1 }))
            .distinctBy { it.start }
            .take(limit)
    }

    // Auf Dispatchers.Default: Die Suche wird aus der Oberfläche gestartet; Zusammenführen und Zuordnen von bis zu
    // Tausenden Sendungen lief bisher auf dem Hauptthread (Kurzbericht 28.11.: Suche 62 % der Bilder über 25 ms).
    suspend fun search(query: String): SearchResults = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { coroutineScope {
        val q = query.trim()
        if (q.length < 2) return@coroutineScope SearchResults()
        val now = System.currentTimeMillis()
        // Alle Treffer zeigen (die Reihen laden lazy). Die Grenze schützt nur vor Speicherproblemen
        // bei Ein-Buchstaben-artigen Suchen in Playlists mit Hunderttausenden Einträgen.
        val channels = async { db.channels().search(q, SEARCH_MAX) }
        val programmes = async { db.programmes().search(q, now, SEARCH_MAX) }
        val movies = async { db.vod().search(q, SEARCH_MAX) }
        val series = async { db.series().search(q, SEARCH_MAX) }

        val programmeList = programmes.await().distinctBy { Triple(it.channelEpgId, it.start, it.title) }
        // Zu jeder gefundenen Sendung den passenden Sender (für "Jetzt einschalten").
        val epgIds = programmeList.map { it.channelEpgId }.distinct()
        // In Stücken: Ältere Fire-OS-SQLite erlaubt höchstens 999 Platzhalter pro Abfrage.
        val channelsByEpg = epgIds.chunked(SQL_CHUNK).flatMap { db.channels().byEpgIds(it) }.associateBy { it.epgId }
        SearchResults(
            channels = channels.await(),
            programmes = programmeList.map { it to channelsByEpg[it.channelEpgId] },
            movies = movies.await(),
            series = series.await(),
        )
    } }

    /**
     * Empfehlungen ohne Cloud: Gruppen, die der Nutzer am häufigsten schaut, liefern weitere
     * Sender, die er noch nicht kennt. Dazu kommt, was dort gerade läuft.
     */
    suspend fun recommendations(): List<Recommendation> {
        val groups = db.history().topLiveGroups(3)
        if (groups.isEmpty()) return emptyList()
        val seen = db.history().recentLiveKeys(200)
        return groups.mapNotNull { group ->
            val channels = db.channels().inGroupsExcluding(listOf(group), seen, 20)
            channels.takeIf { it.isNotEmpty() }?.let { Recommendation("Mehr aus $group", it) }
        }
    }

    suspend fun recordLive(channel: ChannelEntity) {
        val existing = db.history().byKey(channel.key)
        db.history().upsert(
            HistoryEntity(
                key = channel.key,
                kind = HistoryKind.LIVE,
                title = channel.name,
                subtitle = channel.groupTitle,
                image = channel.logo,
                url = channel.url,
                groupTitle = channel.groupTitle,
                playCount = (existing?.playCount ?: 0) + 1,
                watchedAt = System.currentTimeMillis(),
            )
        )
        db.changes.touch("history")
    }

    suspend fun recordProgress(entry: HistoryEntity) {
        val existing = db.history().byKey(entry.key)
        db.history().upsert(entry.copy(playCount = existing?.playCount ?: 1))
        db.changes.touch("history")
    }

    /**
     * Wo ein Film weiterläuft: ein paar Sekunden vor der letzten Stelle (Wiedereinstieg). Zu Ende
     * oder fast zu Ende geschaut beginnt er von vorn, statt sofort wieder zu enden.
     */
    suspend fun resumePosition(key: String): Long {
        val entry = db.history().byKey(key) ?: return 0L
        return if (ContinueWatching.isFinished(entry)) 0L else (entry.positionMs - 3_000).coerceAtLeast(0)
    }

    suspend fun clearHistory() = change("history") { db.history().clear() }

    fun historyOf(key: String) = db.history().observeByKey(key)

    /** Verlauf aller Folgen einer Serie, nach Folgen-Kennung. */
    fun episodeHistory(seriesKey: String) = db.history().observeWithPrefix(Episodes.key(seriesKey, ""))

    /** Von Hand als gesehen / nicht gesehen markieren (lange OK auf einer Folge). */
    suspend fun setWatched(entry: HistoryEntity, watched: Boolean) {
        val duration = entry.durationMs.takeIf { it > 0 } ?: 1L
        change("history") { db.history().upsert(entry.copy(positionMs = if (watched) duration else 0L, durationMs = duration, watchedAt = System.currentTimeMillis())) }
    }

    /** Angaben zum Film beim Anbieter (Handlung, Besetzung, Trailer); null, wenn das Panel keine liefert. */
    suspend fun movieInfo(movie: VodEntity): XtreamMovieInfo? = withContext(Dispatchers.IO) {
        val playlist = db.playlists().byId(movie.playlistId) ?: return@withContext null
        if (playlist.type != PlaylistType.XTREAM) return@withContext null
        val id = XtreamClient.movieIdOf(movie.url) ?: return@withContext null
        runCatching { XtreamClient.of(http, playlist).movieInfo(id) }.getOrNull()
    }

    // ---------------------------------------------------------------- Gruppen ein-/ausblenden

    fun groupToggles(playlistId: Long, kind: GroupKind): Flow<List<GroupToggle>> = when (kind) {
        GroupKind.LIVE -> db.hiddenGroups().observeLive(playlistId)
        GroupKind.VOD -> db.hiddenGroups().observeVod(playlistId)
        GroupKind.SERIES -> db.hiddenGroups().observeSeries(playlistId)
    }

    val hiddenGroupCount = db.hiddenGroups().observeHiddenCount()

    suspend fun setGroupsHidden(playlistId: Long, kind: GroupKind, names: List<String>, hidden: Boolean) = change("hidden_groups") {
        names.chunked(SQL_CHUNK).forEach { chunk ->
            if (hidden) {
                db.hiddenGroups().hide(chunk.map { HiddenGroupEntity(playlistId, kind, it) })
            } else {
                db.hiddenGroups().show(playlistId, kind, chunk)
            }
        }
    }

    /** Ein Land mit seinen Gruppen (Live, Filme, Serien) über alle Playlists. [visible]: mindestens eine Gruppe sichtbar. */
    data class CountryChoice(val code: String, val label: String, val groups: Int, val items: Int, val visible: Boolean)

    private suspend fun allGroups(): List<Triple<Long, GroupKind, GroupToggle>> = db.playlists().all().filter { it.enabled }.flatMap { playlist ->
        GroupKind.entries.flatMap { kind -> groupToggles(playlist.id, kind).first().map { Triple(playlist.id, kind, it) } }
    }

    /** Länder nach Gruppennamen („DE | Sport“, „UK: News“); Gruppen ohne Länderkennung als eigener Eintrag (code ""). */
    suspend fun countryChoices(): List<CountryChoice> = withContext(Dispatchers.Default) {
        allGroups().groupBy { (_, _, g) -> Countries.of(g.name) }.map { (country, groups) ->
            CountryChoice(
                code = country?.code.orEmpty(),
                label = country?.label ?: "Ohne Länderkennung",
                groups = groups.size,
                items = groups.sumOf { it.third.count },
                visible = groups.any { !it.third.hidden },
            )
        }.sortedWith(compareBy({ it.code.isEmpty() }, { it.code !in PREFERRED }, { -it.items }))
    }

    /** Alle Gruppen eines Landes ([code], "" = ohne Länderkennung) ein- oder ausblenden. */
    suspend fun setCountryVisible(code: String, visible: Boolean) = toTheEnd {
        val groups = allGroups().filter { (_, _, g) -> Countries.of(g.name)?.code.orEmpty() == code }
            .groupBy({ it.first to it.second }, { it.third.name })
        change("hidden_groups") { groups.forEach { (key, names) -> setGroupsHidden(key.first, key.second, names, hidden = !visible) } }
    }

    /** Schnellaktion aus den Listen: Gruppe in allen Playlists ausblenden, die sie enthalten. */
    suspend fun hideGroupEverywhere(kind: GroupKind, name: String) = change("hidden_groups") {
        when (kind) {
            GroupKind.LIVE -> db.hiddenGroups().hideLiveEverywhere(name)
            GroupKind.VOD -> db.hiddenGroups().hideVodEverywhere(name)
            GroupKind.SERIES -> db.hiddenGroups().hideSeriesEverywhere(name)
        }
    }

    suspend fun episodes(series: SeriesEntity): List<Pair<XtreamEpisode, String>> = withContext(Dispatchers.IO) {
        val playlist = db.playlists().byId(series.playlistId) ?: return@withContext emptyList()
        if (playlist.type != PlaylistType.XTREAM) return@withContext emptyList()
        val client = XtreamClient.of(http, playlist)
        client.episodes(series.seriesId).map { it to client.episodeUrl(it.id, it.extension) }
    }

    data class NextEpisode(val series: SeriesEntity, val episode: XtreamEpisode, val url: String)

    /** Die nächsten [count] Folgen nach [episodeKey] (eine Abfrage beim Anbieter für alle). */
    suspend fun nextEpisodes(episodeKey: String, count: Int): List<NextEpisode> {
        val seriesKey = Episodes.seriesKeyOf(episodeKey) ?: return emptyList()
        var currentId = Episodes.episodeIdOf(episodeKey) ?: return emptyList()
        val series = db.series().byKey(seriesKey) ?: return emptyList()
        val list = runCatching { episodes(series) }.getOrNull() ?: return emptyList()
        val plain = list.map { it.first }
        val out = ArrayList<NextEpisode>()
        repeat(count) {
            val next = Episodes.next(plain, currentId) ?: return out
            val url = list.firstOrNull { it.first.id == next.id }?.second ?: return out
            out += NextEpisode(series, next, url)
            currentId = next.id
        }
        return out
    }

    /** Die Folge nach [episodeKey] („<Serie>:e:<Folge>“), über das Staffelende hinweg; null bei der letzten. */
    suspend fun nextEpisode(episodeKey: String): NextEpisode? {
        val seriesKey = Episodes.seriesKeyOf(episodeKey) ?: return null
        val currentId = Episodes.episodeIdOf(episodeKey) ?: return null
        val series = db.series().byKey(seriesKey) ?: return null
        val list = runCatching { episodes(series) }.getOrNull() ?: return null
        val next = Episodes.next(list.map { it.first }, currentId) ?: return null
        val url = list.firstOrNull { it.first.id == next.id }?.second ?: return null
        return NextEpisode(series, next, url)
    }

    companion object {
        /** Woran hängt, welche Gruppen zu sehen sind. */
        val GROUP_TABLES = arrayOf("playlists", "hidden_groups", "locked_groups")
        /** Woran hängt, welche Sender zu sehen sind. */
        val LIVE_TABLES = arrayOf("channels", *GROUP_TABLES)
        private val PREFERRED = setOf("DE", "AT", "CH")
        private const val HOUR = 3_600_000L
        private const val MERGED_KEPT = 4
        /** Zuerst gehört das Gerät der Seite, die gerade aufgeht; während eines Abgleichs ändert sich zudem laufend etwas. */
        private const val WARM_UP_AFTER_MS = 2_000L
        private const val SQL_CHUNK = 500
        private const val SEARCH_MAX = 20_000
    }
}

/** Kennung einer eigenen Gruppe in Gruppenlisten (Player, TV-Guide): kann nicht mit einem Gruppennamen kollidieren. */
const val CUSTOM_GROUP_PREFIX = "\u0000eigene:"

fun customGroupKey(id: Long) = "$CUSTOM_GROUP_PREFIX$id"

fun customGroupId(group: String): Long? = group.takeIf { it.startsWith(CUSTOM_GROUP_PREFIX) }?.removePrefix(CUSTOM_GROUP_PREFIX)?.toLongOrNull()
