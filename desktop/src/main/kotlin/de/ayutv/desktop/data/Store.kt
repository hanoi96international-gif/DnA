package de.ayutv.desktop.data

import de.ayutv.data.parental.PinLock
import de.ayutv.data.parse.ChannelQuality
import de.ayutv.data.reminders.Declined
import de.ayutv.data.parse.ChannelVariants
import de.ayutv.data.parse.StreamEvidence
import de.ayutv.data.parse.Countries
import de.ayutv.data.security.Seal
import de.ayutv.data.security.SealedStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Alles, was die Windows-App weiß, im Speicher (ein PC hat dafür genug Platz) und als Dateien im Datenordner:
 * Playlists, ihre Sender/Filme/Serien, der TV-Guide und was der Nutzer festlegt. Kein Datenbank-Server, nichts zu
 * installieren; die Dateien überstehen Updates.
 */
class Store(val dir: File) {
    @Serializable
    data class Content(
        val channels: List<Channel> = emptyList(),
        val movies: List<Movie> = emptyList(),
        val series: List<Series> = emptyList(),
    ) {
        /** Jeder Schlüssel nur einmal (siehe [uniqueKeys]). */
        fun unique() = Content(
            uniqueKeys(channels, { it.key }, { it.group }) { c, key -> c.copy(key = key) },
            uniqueKeys(movies, { it.key }, { it.category }) { m, key -> m.copy(key = key) },
            uniqueKeys(series, { it.key }, { it.category }) { s, key -> s.copy(key = key) },
        )
    }

    private val _playlists = MutableStateFlow<List<Playlist>>(emptyList())
    val playlists: StateFlow<List<Playlist>> = _playlists.asStateFlow()

    private val _content = MutableStateFlow<Map<Long, Content>>(emptyMap())
    val content: StateFlow<Map<Long, Content>> = _content.asStateFlow()

    /** TV-Guide: Senderschlüssel → Sendungen, nach Beginn sortiert. */
    private val _guide = MutableStateFlow<Map<String, List<Programme>>>(emptyMap())
    val guide: StateFlow<Map<String, List<Programme>>> = _guide.asStateFlow()
    /** TV-Guide wie geladen (ohne Verschiebung); vor [init] angelegt, weil [load] ihn füllt. */
    @Volatile var rawGuide: Map<String, List<Programme>> = emptyMap(); private set
    /** Eben erst am Strom erkannt ([checkGuide]): gilt bis zum nächsten Laden des TV-Guides, danach nur, was sich bestätigt hat; ebenfalls vor [init]. */
    @Volatile private var guideMoves: Map<String, String> = emptyMap()

    /** Gelöschte Playlists: ihre Nummer und ein Fingerabdruck des Zugangs (keine Adresse, kein Benutzername). */
    @kotlinx.serialization.Serializable
    data class FormerPlaylist(val id: Long, val access: String)

    /** Vor [init] angelegt, weil [load] die Liste füllt. */
    @Volatile private var former: List<FormerPlaylist> = emptyList()

    private val _user = MutableStateFlow(UserData())
    val user: StateFlow<UserData> = _user.asStateFlow()

    /** Profile (das erste heißt „Ich“ und nutzt die alte user.json weiter). */
    private val _profiles = MutableStateFlow(listOf(Profile(0, "Ich")))
    val profiles: StateFlow<List<Profile>> = _profiles.asStateFlow()
    private val _profile = MutableStateFlow(0L)
    val profile: StateFlow<Long> = _profile.asStateFlow()

    init {
        dir.mkdirs()
        load()
    }

    // ---------------------------------------------------------------- Lesen

    private fun enabledIds(): Set<Long> = _playlists.value.filter { it.enabled }.map { it.id }.toSet()

    /** Sender aller eingeschalteten Playlists (auch aus ausgeblendeten Gruppen und alle Fassungen). */
    fun channels(): List<Channel> {
        val enabled = enabledIds()
        return _content.value.filterKeys { it in enabled }.values.flatMap { it.channels }
    }

    /** Alle Filme der eingeschalteten Playlists (auch ausgeblendete Kategorien). */
    fun allMovies(): List<Movie> {
        val enabled = enabledIds()
        return _content.value.filterKeys { it in enabled }.values.flatMap { it.movies }
    }

    fun allSeries(): List<Series> {
        val enabled = enabledIds()
        return _content.value.filterKeys { it in enabled }.values.flatMap { it.series }
    }

    /** Filme ohne ausgeblendete und gesperrte Kategorien. */
    fun movies(): List<Movie> {
        val hidden = _user.value.hiddenMovieGroups
        return allMovies().filter { "${it.playlistId}|${it.category}" !in hidden && !locked(GroupKind.MOVIES, it.playlistId, it.category) }
    }

    /** Serien ohne ausgeblendete und gesperrte Kategorien. */
    fun series(): List<Series> {
        val hidden = _user.value.hiddenSeriesGroups
        return allSeries().filter { "${it.playlistId}|${it.category}" !in hidden && !locked(GroupKind.SERIES, it.playlistId, it.category) }
    }

    // ---------------------------------------------------------------- Kindersicherung

    private fun lockKey(kind: GroupKind, playlistId: Long, name: String) = "${kind.lockName}|$playlistId|$name"

    /** Gruppe gesperrt (und nicht mit der PIN entsperrt)? */
    fun locked(kind: GroupKind, playlistId: Long, name: String): Boolean {
        val u = _user.value
        return !u.parentalUnlocked && u.lockedGroups.isNotEmpty() && lockKey(kind, playlistId, name) in u.lockedGroups
    }

    private fun lockedChannel(c: Channel) = locked(GroupKind.LIVE, c.playlistId, c.group)

    fun isGroupLocked(kind: GroupKind, playlistId: Long, name: String) = lockKey(kind, playlistId, name) in _user.value.lockedGroups

    /** Gruppe [name] in allen Playlists sperren bzw. freigeben (braucht eine PIN). */
    fun setLocked(kind: GroupKind, name: String, lock: Boolean) = updateUser { u ->
        val ids = _content.value.filterValues { c ->
            when (kind) {
                GroupKind.LIVE -> c.channels.any { it.group == name }
                GroupKind.MOVIES -> c.movies.any { it.category == name }
                GroupKind.SERIES -> c.series.any { it.category == name }
            }
        }.keys
        val keys = ids.map { lockKey(kind, it, name) }.toSet()
        u.copy(lockedGroups = if (lock) u.lockedGroups + keys else u.lockedGroups - keys)
    }

    /** Mit der PIN entsperren (bis zum Beenden) bzw. wieder sperren. */
    fun unlock(pin: String): Boolean = checkPin(pin).also { right -> if (right) updateUser { it.copy(parentalUnlocked = true) } }

    fun setPin(pin: String) = updateUser { it.copy(parentalPin = PinLock.hash(pin), parentalTries = "") }

    /** PIN entfernen (nur mit der richtigen PIN): Danach ist nichts mehr gesperrt. */
    fun removePin(pin: String): Boolean =
        checkPin(pin).also { right -> if (right) updateUser { it.copy(parentalPin = "", lockedGroups = emptySet(), parentalUnlocked = false) } }

    /** Was nach einer abgelehnten Eingabe dasteht (siehe [PinLock.Tries]). */
    fun pinRefusal(now: Long = System.currentTimeMillis()): String =
        PinLock.Tries.of(_user.value.parentalTries).waitSeconds(now).let { if (it > 0) PinLock.waitText(it) else "Falsche PIN." }

    @Synchronized private fun checkPin(pin: String, now: Long = System.currentTimeMillis()): Boolean {
        val stored = _user.value.parentalPin
        val tries = PinLock.Tries.of(_user.value.parentalTries)
        if (pin.isEmpty() || stored.isEmpty() || tries.waitSeconds(now) > 0) return false
        val right = PinLock.matches(pin, stored)
        if (!right) updateUser { it.copy(parentalTries = tries.failed(now).toString()) }
        else if (tries.wrong > 0 || PinLock.outdated(stored)) {
            updateUser { it.copy(parentalTries = "", parentalPin = if (PinLock.outdated(stored)) PinLock.hash(pin) else stored) }
        }
        return right
    }

    fun relock() = updateUser { it.copy(parentalUnlocked = false) }

    fun channel(key: String): Channel? = _content.value.values.firstNotNullOfOrNull { c -> c.channels.firstOrNull { it.key == key } }

    private fun visible(channel: Channel, hidden: Set<String>) = "${channel.playlistId}|${channel.group}" !in hidden && !lockedChannel(channel)

    /** Doppelte Fassungen zusammenfassen (wenn eingeschaltet): jeder Sender einmal, in der besten Fassung. */
    private fun merged(list: List<Channel>): List<Channel> {
        judge()
        // Erst die Mindestqualität (und ausgefallene, falls gewünscht), dann je Sender die beste Fassung.
        val passing = list.filter { ChannelQuality.passes(it.key, it.name) }
        return if (_user.value.mergeVariants) ChannelVariants.merge(passing, { it.name }, { it.playlistId }, { ChannelQuality.score(it.key, it.name) }) else passing
    }

    /** Nach welchen Wünschen Fassungen bewertet werden (gilt je Profil). */
    private fun judge() = _user.value.let { ChannelQuality.configure(it.minQuality.height, it.preferUhd, it.hideBrokenChannels) }

    /** Gruppen des Anbieters (Live), die nicht ausgeblendet sind, mit Anzahl, in der Reihenfolge der Playlist. */
    fun liveGroups(): List<Pair<String, Int>> {
        val hidden = _user.value.hiddenGroups
        return merged(channels().filter { visible(it, hidden) })
            .groupingBy { it.group }.eachCount().toList()
    }

    /** Sender einer Gruppe des Anbieters, in eigener Reihenfolge (falls sortiert), sonst wie beim Anbieter. */
    fun inGroup(group: String): List<Channel> {
        val hidden = _user.value.hiddenGroups
        val list = merged(channels().filter { it.group == group && visible(it, hidden) })
        return Ordering.apply(list, _user.value.groupOrder[group].orEmpty()) { it.key }
    }

    /** Alle sichtbaren Sender (ohne ausgeblendete Gruppen, doppelte Fassungen zusammengefasst). */
    fun allVisible(): List<Channel> {
        val hidden = _user.value.hiddenGroups
        return merged(channels().filter { visible(it, hidden) })
    }

    /**
     * Sender, die irgendwo erscheinen: sichtbare Gruppen, dazu Favoriten und eigene Gruppen – auch wenn deren Sender
     * aus einer ausgeblendeten Gruppe stammen. Für Sport, Suche und Handy-Fernbedienung (wie auf dem Fire TV).
     */
    fun listedChannels(): List<Channel> {
        val visible = allVisible()
        val seen = visible.mapTo(HashSet()) { it.key }
        val u = _user.value
        val extra = byKeys(u.favorites + u.customGroups.flatMap { it.keys }).filter { seen.add(it.key) }
        return visible + extra
    }

    /**
     * Andere Fassungen desselben Senders (beste zuerst), auf die der Player ausweicht, wenn [channel] nicht läuft.
     * Auch Fassungen aus ausgeblendeten Gruppen zählen (sie sind nur in den Listen verborgen).
     */
    fun alternatives(channel: Channel): List<Channel> {
        judge()
        return ChannelVariants.alternatives(
            channel, _content.value[channel.playlistId]?.channels.orEmpty(), { it.name }, { it.playlistId }, { a, b -> a.key == b.key || a.url == b.url },
            score = { ChannelQuality.score(it.key, it.name) },
        )
    }

    /** Archiv-Adresse (Catch-up) für eine vergangene oder laufende Sendung; null = kein Archiv. */
    fun archiveUrl(channel: Channel, start: Long, stop: Long, now: Long = System.currentTimeMillis()): String? {
        val playlist = _playlists.value.firstOrNull { it.id == channel.playlistId }
        return de.ayutv.data.parse.CatchupUrls.url(
            channel.url, channel.catchupDays, channel.catchupType, channel.catchupSource,
            xtreamPlaylist = playlist?.type == PlaylistType.XTREAM, timezone = playlist?.timezone,
            start = start, stop = stop, now = now,
        )
    }

    /** Gruppen je Art (für „Gruppen ein- und ausblenden“): Name, Anzahl, ausgeblendet. */
    fun groupsOf(playlistId: Long, kind: GroupKind): List<Triple<String, Int, Boolean>> {
        val c = _content.value[playlistId] ?: return emptyList()
        val (names, hidden) = when (kind) {
            GroupKind.LIVE -> c.channels.map { it.group } to _user.value.hiddenGroups
            GroupKind.MOVIES -> c.movies.map { it.category } to _user.value.hiddenMovieGroups
            GroupKind.SERIES -> c.series.map { it.category } to _user.value.hiddenSeriesGroups
        }
        return names.groupingBy { it }.eachCount().map { (name, count) -> Triple(name, count, "$playlistId|$name" in hidden) }
    }

    /** Der erste Bereich, in dem diese Playlist etwas hat (Live TV, wenn nirgends etwas ist). */
    fun firstKindOf(playlistId: Long): GroupKind = _content.value[playlistId]?.let { c ->
        when {
            c.channels.isNotEmpty() -> GroupKind.LIVE
            c.movies.isNotEmpty() -> GroupKind.MOVIES
            c.series.isNotEmpty() -> GroupKind.SERIES
            else -> null
        }
    } ?: GroupKind.LIVE

    /** Gruppen ein- ([show]) oder ausblenden. */
    fun setGroupsHidden(playlistId: Long, kind: GroupKind, names: Collection<String>, hide: Boolean) = updateUser { u ->
        val keys = names.map { "$playlistId|$it" }.toSet()
        fun Set<String>.apply() = if (hide) this + keys else this - keys
        when (kind) {
            GroupKind.LIVE -> u.copy(hiddenGroups = u.hiddenGroups.apply())
            GroupKind.MOVIES -> u.copy(hiddenMovieGroups = u.hiddenMovieGroups.apply())
            GroupKind.SERIES -> u.copy(hiddenSeriesGroups = u.hiddenSeriesGroups.apply())
        }
    }

    /** Ein Klick auf eine Gruppe: umschalten, was jetzt gilt, nicht was das Fenster zuletzt gezeichnet hat (wie auf dem Fire TV). */
    fun toggleGroup(playlistId: Long, kind: GroupKind, name: String) = updateUser { u ->
        val key = "$playlistId|$name"
        fun Set<String>.toggled() = if (key in this) this - key else this + key
        when (kind) {
            GroupKind.LIVE -> u.copy(hiddenGroups = u.hiddenGroups.toggled())
            GroupKind.MOVIES -> u.copy(hiddenMovieGroups = u.hiddenMovieGroups.toggled())
            GroupKind.SERIES -> u.copy(hiddenSeriesGroups = u.hiddenSeriesGroups.toggled())
        }
    }

    /**
     * Länder aus den Gruppennamen aller Playlists („DE | Sport“, „AT: News“, „|UK| …“), mit Anzahl der Gruppen und ob
     * gerade sichtbar (mindestens eine Gruppe des Landes nicht ausgeblendet). Gruppen ohne erkennbares Land bleiben
     * von der Länderauswahl unberührt.
     */
    fun countries(): List<CountryChoice> {
        val u = _user.value
        val byCountry = LinkedHashMap<String, MutableList<String>>()
        val labels = HashMap<String, String>()
        val enabled = enabledIds()
        for ((id, c) in _content.value) {
            if (id !in enabled) continue
            fun add(name: String, hidden: Set<String>) {
                val country = Countries.of(name) ?: return
                labels[country.code] = country.label
                byCountry.getOrPut(country.code) { ArrayList() } += if ("$id|$name" in hidden) "-" else "+"
            }
            c.channels.map { it.group }.distinct().forEach { add(it, u.hiddenGroups) }
            c.movies.map { it.category }.distinct().forEach { add(it, u.hiddenMovieGroups) }
            c.series.map { it.category }.distinct().forEach { add(it, u.hiddenSeriesGroups) }
        }
        return byCountry.map { (code, marks) -> CountryChoice(code, labels[code] ?: code, marks.size, marks.any { it == "+" }) }
            .sortedByDescending { it.groups }
    }

    /** Nur die Gruppen der Länder [keep] zeigen (Live, Filme, Serien); Gruppen ohne Land bleiben, wie sie sind. */
    fun keepCountries(keep: Set<String>) = updateUser { u ->
        var live = u.hiddenGroups
        var movies = u.hiddenMovieGroups
        var series = u.hiddenSeriesGroups
        for ((id, c) in _content.value) {
            fun Set<String>.apply(names: List<String>): Set<String> {
                var set = this
                for (name in names.distinct()) {
                    val code = Countries.of(name)?.code ?: continue
                    set = if (code in keep) set - "$id|$name" else set + "$id|$name"
                }
                return set
            }
            live = live.apply(c.channels.map { it.group })
            movies = movies.apply(c.movies.map { it.category })
            series = series.apply(c.series.map { it.category })
        }
        u.copy(hiddenGroups = live, hiddenMovieGroups = movies, hiddenSeriesGroups = series, countriesAsked = true)
    }

    /** Favoriten in ihrer Reihenfolge; auch Sender aus ausgeblendeten Gruppen. */
    fun favorites(): List<Channel> = byKeys(_user.value.favorites)

    fun inCustom(id: Long): List<Channel> = byKeys(_user.value.customGroups.firstOrNull { it.id == id }?.keys.orEmpty())

    /** Zuletzt geschaute Sender, neuester zuerst. */
    fun recentChannels(): List<Channel> = byKeys(_user.value.recent)

    /** Sender nach Schlüssel (Favoriten, eigene Gruppen, Verlauf), ohne gesperrte Gruppen. */
    private fun byKeys(keys: List<String>): List<Channel> {
        val all = channels().associateBy { it.key }
        return keys.mapNotNull { all[it] }.filterNot(::lockedChannel)
    }

    fun programmes(channel: Channel): List<Programme> = _guide.value[channel.key].orEmpty()

    fun nowPlaying(channel: Channel, at: Long = System.currentTimeMillis()): Programme? =
        programmes(channel).firstOrNull { it.start <= at && it.stop > at }

    fun upcoming(channel: Channel, count: Int, at: Long = System.currentTimeMillis()): List<Programme> =
        programmes(channel).filter { it.stop > at }.take(count)

    // ---------------------------------------------------------------- Ändern (Nutzer)

    // Gesperrt: Sonst schrieb von zwei gleichzeitigen Änderungen (Oberfläche, Aufnahmen, Abgleich) die ältere zuletzt, und
    // beim Profilwechsel konnte der Stand des alten Profils in der Datei des neuen landen.
    @Synchronized
    fun updateUser(transform: (UserData) -> UserData) {
        _user.update(transform)
        save(userFile(_profile.value), UserData.serializer(), _user.value)
    }

    /** Eigene Sendernummer setzen ([number] null: entfernen). Eine schon vergebene Nummer wird dem anderen Sender genommen. */
    fun setChannelNumber(key: String, number: Int?) {
        updateUser { u ->
            val rest = u.channelNumbers.filter { (k, n) -> k != key && n != number }
            u.copy(channelNumbers = if (number == null || number <= 0) rest else rest + (key to number))
        }
    }

    fun toggleFavorite(key: String): Boolean {
        var now = false
        updateUser { u ->
            now = key !in u.favorites
            u.copy(favorites = if (now) u.favorites + key else u.favorites - key)
        }
        return now
    }

    fun addFavorites(keys: List<String>): Int {
        var added = 0
        updateUser { u ->
            val fresh = keys.filter { it !in u.favorites }.distinct()
            added = fresh.size
            u.copy(favorites = u.favorites + fresh)
        }
        return added
    }

    fun createGroup(name: String, keys: List<String> = emptyList()): Long {
        val id = (_user.value.customGroups.maxOfOrNull { it.id } ?: 0) + 1
        updateUser { it.copy(customGroups = it.customGroups + CustomGroup(id, name.trim(), keys.distinct())) }
        return id
    }

    fun renameGroup(id: Long, name: String) = updateUser { u ->
        u.copy(customGroups = u.customGroups.map { if (it.id == id) it.copy(name = name.trim()) else it })
    }

    fun deleteGroup(id: Long) = updateUser { u -> u.copy(customGroups = u.customGroups.filterNot { it.id == id }) }

    fun moveGroup(id: Long, delta: Int) = updateUser { u ->
        val list = u.customGroups.toMutableList()
        val from = list.indexOfFirst { it.id == id }
        val to = (from + delta).coerceIn(0, list.lastIndex)
        if (from >= 0 && from != to) list.add(to, list.removeAt(from))
        u.copy(customGroups = list)
    }

    /** Sender in eine eigene Gruppe aufnehmen (schon enthaltene bleiben). Liefert die Anzahl neuer. */
    fun addToGroup(id: Long, keys: List<String>): Int {
        var added = 0
        updateUser { u ->
            u.copy(customGroups = u.customGroups.map { g ->
                if (g.id != id) g else {
                    val fresh = keys.filter { it !in g.keys }.distinct()
                    added = fresh.size
                    g.copy(keys = g.keys + fresh)
                }
            })
        }
        return added
    }

    fun removeFromGroup(id: Long, keys: Collection<String>) = updateUser { u ->
        u.copy(customGroups = u.customGroups.map { g -> if (g.id == id) g.copy(keys = g.keys - keys.toSet()) else g })
    }

    fun removeFavorites(keys: Collection<String>) = updateUser { u -> u.copy(favorites = u.favorites - keys.toSet()) }

    /** Von Hand sortierte Reihenfolge speichern. */
    fun saveOrder(list: GroupRef, keys: List<String>) = updateUser { u ->
        when (list) {
            GroupRef.Favorites -> u.copy(favorites = Ordering.reorder(u.favorites, keys))
            is GroupRef.Custom -> u.copy(customGroups = u.customGroups.map { g -> if (g.id == list.id) g.copy(keys = Ordering.reorder(g.keys, keys)) else g })
            is GroupRef.Provider -> u.copy(groupOrder = u.groupOrder + (list.name to keys))
            GroupRef.All -> u
        }
    }

    fun hasReminder(channel: Channel, start: Long): Boolean = _user.value.reminders.any { it.channelKey == channel.key && it.start == start }

    /** Erinnerung setzen oder entfernen; true = jetzt gesetzt. */
    fun toggleReminder(channel: Channel, programme: Programme): Boolean {
        var set = false
        updateUser { u ->
            val existing = u.reminders.firstOrNull { it.channelKey == channel.key && it.start == programme.start }
            set = existing == null
            if (existing != null) u.without(existing) else Reminder(channel.key, channel.name, programme.title, programme.start).let {
                // Wieder gewollt: auch unter dem Titel, unter dem sie von selbst käme.
                u.copy(reminders = u.reminders + it, declinedReminders = u.declinedReminders - Declined.mark(it.start, it.title) - Declined.mark(it.start, programme.display()))
            }
        }
        return set
    }

    /** „Zuletzt gesehen“ und „Weiter schauen“ leeren. */
    fun clearHistory() = updateUser { it.copy(recent = emptyList(), positions = emptyMap(), durations = emptyMap(), watchedAt = emptyMap()) }

    fun removeReminder(reminder: Reminder) = updateUser { it.without(reminder) }

    private fun UserData.without(reminder: Reminder) =
        copy(reminders = reminders - reminder, declinedReminders = Declined.upcoming(declinedReminders) + Declined.mark(reminder.start, reminder.title))

    /** Mehrere auf einmal eintragen, die niemand von Hand gesetzt hat: Was schon da ist oder gelöscht wurde, bleibt so. */
    fun addReminders(found: List<Reminder>) {
        val u = _user.value
        val known = u.reminders.mapTo(HashSet()) { it.channelKey to it.start }
        // Zur selben Zeit nur eine Erinnerung (gleiche Sendung auf mehreren Sendern).
        val marks = u.reminders.mapTo(HashSet(u.declinedReminders)) { Declined.mark(it.start, it.title) }
        val fresh = found.filter { (it.channelKey to it.start) !in known && marks.add(Declined.mark(it.start, it.title)) }
        if (fresh.isNotEmpty()) updateUser { u -> u.copy(reminders = u.reminders + fresh) }
    }

    fun toggleTeam(team: String): Boolean {
        var now = false
        updateUser { u ->
            now = team !in u.followedTeams
            u.copy(followedTeams = if (now) u.followedTeams + team else u.followedTeams - team, reminders = if (now) u.reminders else u.reminders.filterNot { it.team && it.title.contains(team, ignoreCase = true) })
        }
        return now
    }

    fun hideGroup(name: String) = updateUser { u ->
        val pairs = channels().filter { it.group == name }.map { "${it.playlistId}|$name" }.toSet()
        u.copy(hiddenGroups = u.hiddenGroups + pairs)
    }

    fun showAllGroups() = updateUser { it.copy(hiddenGroups = emptySet()) }

    fun hideMovieGroup(name: String, series: Boolean) = updateUser { u ->
        if (series) u.copy(hiddenSeriesGroups = u.hiddenSeriesGroups + allSeries().filter { it.category == name }.map { "${it.playlistId}|$name" })
        else u.copy(hiddenMovieGroups = u.hiddenMovieGroups + allMovies().filter { it.category == name }.map { "${it.playlistId}|$name" })
    }

    fun rememberWatched(key: String) = updateUser { u ->
        u.copy(recent = (listOf(key) + u.recent.filter { it != key }).take(30), watchedAt = u.watchedAt + (key to System.currentTimeMillis()))
    }

    fun savePosition(key: String, positionMs: Long, durationMs: Long) = updateUser { u ->
        u.copy(
            positions = u.positions + (key to positionMs),
            durations = if (durationMs > 0) u.durations + (key to durationMs) else u.durations,
            watchedAt = u.watchedAt + (key to System.currentTimeMillis()),
        )
    }

    // ---------------------------------------------------------------- Ändern (Playlists, Inhalte)

    /** Eine Nummer, die noch keine Playlist hatte. */
    fun nextPlaylistId(): Long = maxOf(_playlists.value.maxOfOrNull { it.id } ?: 0, former.maxOfOrNull { it.id } ?: 0) + 1

    /**
     * Nummer für einen neu eingetragenen Zugang. Favoriten, eigene Gruppen und Ausgeblendetes hängen an dieser Nummer:
     * Derselbe Zugang bekommt nach dem Löschen seine alte wieder, ein anderer nie eine schon benutzte – sonst zeigten die
     * Favoriten des alten Anbieters auf irgendwelche Sender des neuen.
     */
    fun playlistIdFor(type: PlaylistType, url: String, username: String?): Long {
        val access = fingerprint(type, url, username)
        return former.firstOrNull { old -> old.access == access && _playlists.value.none { it.id == old.id } }?.id ?: nextPlaylistId()
    }

    private fun fingerprint(type: PlaylistType, url: String, username: String?): String {
        val user = if (type == PlaylistType.XTREAM) username.orEmpty().trim() else ""
        val text = "$type|${de.ayutv.data.parse.PlaylistIdentity.address(url)}|$user"
        return java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    private fun setFormer(list: List<FormerPlaylist>) {
        if (list == former) return
        former = list
        save(FORMER, ListSerializer(FormerPlaylist.serializer()), list)
    }

    /**
     * Playlists und ihr Inhalt ändern sich nur unter dieser Sperre. Sonst kam eine Playlist, die mitten im Eintragen des frisch Geladenen
     * gelöscht wurde, samt Inhalt zurück, und ein Umbenennen im selben Moment ging verloren.
     */
    private val lists = Any()

    private fun has(id: Long) = _playlists.value.any { it.id == id }

    /** Ändert die Playlist, wie sie jetzt ist. False: Es gibt sie nicht mehr. */
    fun updatePlaylist(id: Long, change: (Playlist) -> Playlist): Boolean = synchronized(lists) {
        savePlaylist(change(_playlists.value.firstOrNull { it.id == id } ?: return false))
        true
    }

    /** Ein Klick auf „Aktiv“: umschalten, was jetzt gilt. Liefert, ob sie jetzt an ist. */
    fun togglePlaylist(id: Long): Boolean {
        var on = false
        updatePlaylist(id) { it.copy(enabled = !it.enabled).also { now -> on = now.enabled } }
        return on
    }

    fun savePlaylist(playlist: Playlist) = synchronized(lists) {
        // Wieder in Gebrauch.
        setFormer(former.filterNot { it.id == playlist.id })
        _playlists.update { list -> if (list.any { it.id == playlist.id }) list.map { if (it.id == playlist.id) playlist else it } else list + playlist }
        save(PLAYLISTS, ListSerializer(Playlist.serializer()), _playlists.value)
    }

    /**
     * Favoriten, eigene Gruppen, Reihenfolgen und Verlauf behalten ihre Sender, wenn der Anbieter beim neuen Laden
     * Adresse, Token oder Stream-Nummer geändert hat (wie auf dem Fire TV, gleiche Regeln in KeyRescue).
     */
    private fun rescueKeys(before: List<Channel>, after: List<Channel>) {
        if (before.isEmpty() || after.isEmpty()) return
        val u = _user.value
        val used = (u.favorites + u.customGroups.flatMap { it.keys } + u.groupOrder.values.flatten() + u.recent +
            u.channelNumbers.keys + u.reminders.map { it.channelKey } + u.recordings.map { it.channelKey }).toHashSet()
        val referenced = before.filter { it.key in used }
        if (referenced.isEmpty()) return
        fun Channel.ref() = de.ayutv.data.parse.KeyRescue.Ref(key, name, epgId, group)
        val moves = de.ayutv.data.parse.KeyRescue.remap(referenced.map { it.ref() }, after.map { it.ref() })
        if (moves.isEmpty()) return
        fun List<String>.moved() = map { moves[it] ?: it }.distinct()
        updateUser { x ->
            x.copy(
                favorites = x.favorites.moved(),
                customGroups = x.customGroups.map { it.copy(keys = it.keys.moved()) },
                groupOrder = x.groupOrder.mapValues { (_, keys) -> keys.moved() },
                recent = x.recent.moved(),
                // Geplante Aufnahmen und Erinnerungen fanden ihren Sender sonst nicht mehr.
                channelNumbers = x.channelNumbers.mapKeys { (key, _) -> moves[key] ?: key },
                reminders = x.reminders.map { r -> moves[r.channelKey]?.let { r.copy(channelKey = it) } ?: r },
                recordings = x.recordings.map { r -> moves[r.channelKey]?.let { r.copy(channelKey = it) } ?: r },
            )
        }
    }

    fun deletePlaylist(id: Long) = synchronized(lists) {
        _playlists.value.firstOrNull { it.id == id }?.let { p ->
            setFormer(former.filterNot { it.id == id } + FormerPlaylist(id, fingerprint(p.type, p.url, p.username)))
        }
        // Der Inhalt zuerst: Wer auf das Verschwinden der Playlist wartet, findet dann auch von ihm nichts mehr.
        _content.update { it - id }
        _playlists.update { list -> list.filterNot { it.id == id } }
        save(PLAYLISTS, ListSerializer(Playlist.serializer()), _playlists.value)
        dropFiles(id)
    }

    private fun dropFiles(id: Long) {
        File(dir, "content-$id.json.gz").delete()
        File(dir, "content-$id.json.gz.tmp").delete()
    }

    fun setContent(playlistId: Long, content: Content) {
        val unique = content.unique()
        synchronized(lists) { put(playlistId, unique) }
        save("content-$playlistId.json.gz", Content.serializer(), unique)
    }

    private fun put(id: Long, content: Content) {
        rescueKeys(_content.value[id]?.channels.orEmpty(), content.channels)
        _content.update { it + (id to content) }
    }

    /** Frisch geladen. False: Die Playlist ist inzwischen gelöscht, dann bleibt von ihr auch nichts liegen. */
    fun contentLoaded(id: Long, content: Content): Boolean {
        val unique = content.unique()
        synchronized(lists) { if (has(id)) put(id, unique) else return false }
        // Nicht unter der Sperre: Eine große Liste zu schreiben dauert, so lange soll das Löschen nicht warten.
        save("content-$id.json.gz", Content.serializer(), unique)
        return synchronized(lists) { has(id).also { if (!it) dropFiles(id) } }
    }

    fun setGuide(guide: Map<String, List<Programme>>) {
        rawGuide = guide
        guideMoves = emptyMap()
        _guide.value = shown(guide)
        save(GUIDE, MapSerializer(String.serializer(), ListSerializer(Programme.serializer())), guide)
    }

    /** TV-Guide um [hours] verschieben (Anbieter mit falscher Zeitzone). */
    fun setEpgShift(hours: Int) {
        updateUser { it.copy(epgShiftHours = hours.coerceIn(-12, 12)) }
        _guide.value = shown(rawGuide)
    }

    /** Sender, die das Programm eines anderen zeigen: von Hand gewählt, sonst eben erkannt, sonst bestätigt gelernt. */
    private fun guideSources(now: Long): Map<String, String> {
        val user = _user.value
        val learned = user.guideLearned.mapNotNull { (key, text) -> StreamEvidence.decode(text)?.takeIf { it.holds(now) }?.let { key to it.storage } }
        return learned.toMap() + guideMoves + user.guideChoices
    }

    /** TV-Guide zum Anzeigen: verschoben und mit den Zuordnungen. Hat der gewählte Sender kein Programm, bleibt das eigene. */
    private fun shown(guide: Map<String, List<Programme>>): Map<String, List<Programme>> {
        val base = shifted(guide)
        val sources = guideSources(System.currentTimeMillis()).filterValues { it in base }
        return if (sources.isEmpty()) base else base + sources.mapValues { (_, source) -> base.getValue(source) }
    }

    /** Der Sender [key] und seine Fassungen (HD, UHD …) zeigen ab jetzt das Programm von [source]; null = wieder automatisch. */
    fun setGuideSource(key: String, source: String?) {
        val all = channels()
        val channel = all.firstOrNull { it.key == key }
        val variant = channel?.let { ChannelVariants.key(it.name) }
        val keys = setOf(key) + if (variant == null) emptyList() else all.filter { it.playlistId == channel.playlistId && ChannelVariants.key(it.name) == variant }.map { it.key }
        updateUser { u -> u.copy(guideChoices = if (source == null) u.guideChoices - keys else u.guideChoices + (keys - source).associateWith { source }, guideLearned = u.guideLearned - keys) }
        guideMoves = guideMoves - keys
        _guide.value = shown(rawGuide)
    }

    /** Laut Sender läuft gerade [title] (Beginn [startMs]): TV-Guide prüfen und, wenn er falsch ist, das richtige Programm nehmen. */
    fun checkGuide(channel: Channel, title: String, startMs: Long, now: Long = System.currentTimeMillis()): StreamGuide.Outcome {
        val user = _user.value
        val outcome = StreamGuide.check(
            channel, title, startMs, channels(), rawGuide, guideSources(now), channel.key in user.guideChoices,
            StreamEvidence.decode(user.guideLearned[channel.key]), now, user.epgShiftHours * 3_600_000L,
        )
        val learned = outcome.evidence?.encode()
        if (learned != user.guideLearned[channel.key]) updateUser { u ->
            // Verfallenes gleich mit wegräumen.
            val kept = u.guideLearned.filter { (key, text) -> key != channel.key && StreamEvidence.decode(text)?.let { now - it.at <= StreamEvidence.KEEP_MS } == true }
            u.copy(guideLearned = if (learned == null) kept else kept + (channel.key to learned))
        }
        if (outcome.moves.isNotEmpty()) {
            guideMoves = guideMoves + outcome.moves
            _guide.value = shown(rawGuide)
        }
        return outcome
    }

    private fun shifted(guide: Map<String, List<Programme>>): Map<String, List<Programme>> {
        val shift = _user.value.epgShiftHours * 3_600_000L
        if (shift == 0L) return guide
        return guide.mapValues { (_, list) -> list.map { it.copy(start = it.start + shift, stop = it.stop + shift) } }
    }

    // ---------------------------------------------------------------- Profile

    private fun userFile(profile: Long) = if (profile == 0L) USER else "user-$profile.json"

    fun currentProfile(): Profile = _profiles.value.firstOrNull { it.id == _profile.value } ?: _profiles.value.first()

    /**
     * Neues Profil: übernimmt Einstellungen (Schlüssel, Proxy, ausgeblendete Gruppen, Kindersicherung), aber keine
     * Favoriten, eigenen Gruppen, Verlauf, Erinnerungen und Aufnahmen.
     */
    fun createProfile(name: String, pin: String = ""): Profile {
        val id = (_profiles.value.maxOfOrNull { it.id } ?: 0) + 1
        val profile = Profile(id, name.trim().ifEmpty { "Profil $id" }, if (pin.isEmpty()) "" else PinLock.hash(pin))
        val base = _user.value.copy(
            favorites = emptyList(), customGroups = emptyList(), groupOrder = emptyMap(), recent = emptyList(),
            positions = emptyMap(), durations = emptyMap(), watchedAt = emptyMap(), reminders = emptyList(), declinedReminders = emptySet(),
            followedTeams = emptySet(), alertKeywords = emptySet(), recordings = emptyList(), subtitleTimings = emptyMap(), intros = emptyMap(),
            parentalUnlocked = false,
        )
        save(userFile(id), UserData.serializer(), base)
        _profiles.update { it + profile }
        save(PROFILES, ListSerializer(Profile.serializer()), _profiles.value)
        return profile
    }

    fun updateProfile(profile: Profile) {
        _profiles.update { list -> list.map { if (it.id == profile.id) profile else it } }
        save(PROFILES, ListSerializer(Profile.serializer()), _profiles.value)
    }

    /** Profil löschen (nicht das erste und nicht das aktuelle). */
    fun deleteProfile(id: Long) {
        if (id == 0L || id == _profile.value) return
        _profiles.update { list -> list.filterNot { it.id == id } }
        save(PROFILES, ListSerializer(Profile.serializer()), _profiles.value)
        File(dir, userFile(id)).delete()
        File(dir, userFile(id) + ".tmp").delete()
        File(dir, userFile(id) + ".sicher").delete()
    }

    /** PIN eines Profils festlegen. Hat es schon eine, geht das nur mit ihr ([removeProfilePin]). */
    fun setProfilePin(id: Long, pin: String) {
        val profile = _profiles.value.firstOrNull { it.id == id && it.pin.isEmpty() } ?: return
        updateProfile(profile.copy(pin = PinLock.hash(pin), tries = ""))
    }

    /** Nur mit der PIN: Bis 0.80.5 ließ sie sich aus jedem Profil heraus ohne sie entfernen. */
    fun removeProfilePin(id: Long, pin: String): Boolean = checkProfilePin(id, pin).also { right ->
        if (right) _profiles.value.firstOrNull { it.id == id }?.let { updateProfile(it.copy(pin = "", tries = "")) }
    }

    fun profilePinRefusal(id: Long, now: Long = System.currentTimeMillis()): String =
        PinLock.Tries.of(_profiles.value.firstOrNull { it.id == id }?.tries).waitSeconds(now).let { if (it > 0) PinLock.waitText(it) else "Falsche PIN." }

    @Synchronized private fun checkProfilePin(id: Long, pin: String, now: Long = System.currentTimeMillis()): Boolean {
        val profile = _profiles.value.firstOrNull { it.id == id } ?: return false
        if (profile.pin.isEmpty()) return true
        val tries = PinLock.Tries.of(profile.tries)
        if (pin.isEmpty() || tries.waitSeconds(now) > 0) return false
        val right = PinLock.matches(pin, profile.pin)
        if (!right) updateProfile(profile.copy(tries = tries.failed(now).toString()))
        else if (tries.wrong > 0 || PinLock.outdated(profile.pin)) {
            updateProfile(profile.copy(tries = "", pin = if (PinLock.outdated(profile.pin)) PinLock.hash(pin) else profile.pin))
        }
        return right
    }

    /** Zu Profil [id] wechseln; false bei falscher PIN. */
    @Synchronized
    fun switchProfile(id: Long, pin: String = ""): Boolean {
        if (_profiles.value.none { it.id == id } || !checkProfilePin(id, pin)) return false
        if (id == _profile.value) return true
        save(userFile(_profile.value), UserData.serializer(), _user.value)
        _profile.value = id
        _user.value = read(userFile(id), UserData.serializer()) ?: UserData()
        save(CURRENT_PROFILE, Long.serializer(), id)
        _guide.value = shown(rawGuide)
        return true
    }

    // ---------------------------------------------------------------- Dateien

    private fun load() {
        _playlists.value = read(PLAYLISTS, ListSerializer(Playlist.serializer())) ?: emptyList()
        former = read(FORMER, ListSerializer(FormerPlaylist.serializer())) ?: emptyList()
        _profiles.value = read(PROFILES, ListSerializer(Profile.serializer())) ?: listOf(Profile(0, "Ich"))
        _profile.value = _profiles.value.firstOrNull { it.id == (read(CURRENT_PROFILE, Long.serializer()) ?: 0L) }?.id ?: 0L
        _user.value = read(userFile(_profile.value), UserData.serializer()) ?: UserData()
        _content.value = _playlists.value.mapNotNull { p -> read("content-${p.id}.json.gz", Content.serializer())?.let { p.id to it.unique() } }.toMap()
        // Vergangenes nicht wieder laden.
        val now = System.currentTimeMillis()
        rawGuide = read(GUIDE, MapSerializer(String.serializer(), ListSerializer(Programme.serializer())))
            ?.mapValues { (_, list) -> list.filter { it.stop > now - DAY } }.orEmpty()
        _guide.value = shown(rawGuide)
    }

    /**
     * Datei lesen. Liegt daneben noch eine fertige „.tmp“, ließ sich die Datei beim letzten Speichern nicht ersetzen
     * (Virenscanner, Absturz): Dann gilt sie. Eine unlesbare Datei bleibt als „.defekt“ liegen, statt beim nächsten Speichern
     * mit leeren Einstellungen überschrieben zu werden, und es gilt der Stand vom letzten Start („.sicher“): Sonst liefe die App
     * ohne Proxy und ohne Kindersicherung weiter, und niemand merkte es.
     */
    private fun <T> read(name: String, serializer: KSerializer<T>): T? {
        fun decode(file: File): T? = runCatching {
            val raw = file.readBytes()
            // Alles ist verschlüsselt; lesbar sind nur Dateien früherer Versionen (siehe [WindowsVault.protectLeftovers]).
            val bytes = if (Seal.isSealed(raw)) SealedStore.files.seal.open(name, raw) ?: return@runCatching null else raw
            val text = if (name.endsWith(".gz")) GZIPInputStream(bytes.inputStream()).bufferedReader().use { it.readText() } else bytes.toString(Charsets.UTF_8)
            JSON.decodeFromString(serializer, text)
        }.getOrNull()
        val file = File(dir, name)
        val temp = File(dir, "$name.tmp")
        if (temp.isFile && (!file.isFile || temp.lastModified() >= file.lastModified())) decode(temp)?.let { return it }
        if (!file.isFile) return null
        val safe = File(dir, "$name.sicher")
        decode(file)?.let { value ->
            // Sender und TV-Guide (.gz) kommen ohnehin neu vom Anbieter.
            if (!name.endsWith(".gz")) runCatching { file.copyTo(safe, overwrite = true) }
            return value
        }
        runCatching { file.copyTo(File(dir, "$name.defekt"), overwrite = true) }
        val last = if (safe.isFile) decode(safe) else null
        de.ayutv.desktop.Log.warn("$name ist unlesbar (Kopie: $name.defekt)" + if (last != null) ", es gilt der Stand vom letzten Start" else "")
        return last
    }

    @Synchronized
    private fun <T> save(name: String, serializer: KSerializer<T>, value: T) {
        val target = File(dir, name)
        val temp = File(dir, "$name.tmp")
        val text = JSON.encodeToString(serializer, value)
        // Platte voll oder Ordner gesperrt: Die Änderung gilt bis zum Beenden, gespeichert bleibt der letzte Stand. Vorher
        // endete die App mitten im Klick.
        try {
            val plain = if (!name.endsWith(".gz")) text.toByteArray()
                else java.io.ByteArrayOutputStream().also { out -> GZIPOutputStream(out).bufferedWriter().use { it.write(text) } }.toByteArray()
            // Der Name gehört zum Siegel, auch in den Kopien daneben: Eine Datei lässt sich nicht gegen eine andere tauschen.
            val sealed = SealedStore.files.seal.seal(name, plain)
            temp.outputStream().use {
                it.write(sealed)
                // Erst auf der Platte, dann tauschen: Nach einem Stromausfall stand sonst eine leere Datei da.
                it.fd.sync()
            }
        } catch (e: IOException) {
            // Eine halbe „.tmp“ stört nicht: [read] nimmt sie nur, wenn sie vollständig ist.
            de.ayutv.desktop.Log.warn("$name ließ sich nicht speichern: $e")
            return
        }
        // Unteilbar ersetzen. Hält ein Virenscanner die Datei kurz fest, noch einmal; bleibt es dabei, liest [read] die
        // „.tmp“. Früher wurde die alte Datei dann erst gelöscht – ging auch das Umbenennen schief, war alles weg.
        repeat(REPLACE_TRIES) { n ->
            try {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                return
            } catch (e: IOException) {
                if (n == REPLACE_TRIES - 1) de.ayutv.desktop.Log.warn("$name ließ sich nicht ersetzen: $e") else Thread.sleep(30L * (n + 1))
            }
        }
    }

    companion object {
        private const val PLAYLISTS = "playlists.json"
        private const val FORMER = "former-playlists.json"
        private const val USER = "user.json"
        private const val PROFILES = "profiles.json"
        private const val CURRENT_PROFILE = "profile.json"
        private const val GUIDE = "guide.json.gz"
        private const val DAY = 24 * 3_600_000L
        private const val REPLACE_TRIES = 4
        val JSON = Json { ignoreUnknownKeys = true; encodeDefaults = false }

        /** Datenordner: unter Windows %APPDATA%\DnA-TV, sonst ~/.dna-tv. */
        fun defaultDir(): File =
            System.getenv("APPDATA")?.let { File(it, "DnA-TV") } ?: File(System.getProperty("user.home"), ".dna-tv")
    }
}

/**
 * Manche Anbieter führen denselben Sender oder Film mehrfach. Listen brauchen eindeutige Schlüssel, sonst stürzt die App beim
 * Anzeigen ab: Steht er in einer weiteren Gruppe, bekommt er dort einen eigenen Schlüssel; in derselben Gruppe entfällt der zweite.
 */
internal fun <T> uniqueKeys(items: List<T>, key: (T) -> String, group: (T) -> String, withKey: (T, String) -> T): List<T> {
    val used = HashSet<String>(items.size * 2)
    val places = HashSet<Pair<String, String>>()
    val duplicates = items.filterNotTo(HashSet()) { used.add(key(it)) }.mapTo(HashSet()) { key(it) }
    if (duplicates.isEmpty()) return items
    val first = HashSet<String>()
    return items.mapNotNull { item ->
        val k = key(item)
        when {
            k !in duplicates -> item
            !places.add(k to group(item)) -> null
            first.add(k) -> item
            else -> withKey(item, "$k@${group(item)}")
        }
    }
}

/** Art der Gruppen (Gruppen ein- und ausblenden). */
enum class GroupKind(val label: String, val lockName: String) { LIVE("Live TV", "LIVE"), MOVIES("Filme", "VOD"), SERIES("Serien", "SERIES") }

/** Ein Land in der Länderauswahl: Kürzel, Name, Anzahl Gruppen, gerade sichtbar. */
data class CountryChoice(val code: String, val label: String, val groups: Int, val visible: Boolean)

/** Welche Liste gerade gezeigt wird (für Sortieren und Zappen). */
sealed interface GroupRef {
    data object All : GroupRef
    data object Favorites : GroupRef
    data class Custom(val id: Long) : GroupRef
    data class Provider(val name: String) : GroupRef
}

/** Reihenfolgen: von Hand sortierte Schlüssel zuerst, der Rest wie gehabt dahinter. */
object Ordering {
    fun <T> apply(list: List<T>, order: List<String>, keyOf: (T) -> String): List<T> {
        if (order.isEmpty()) return list
        val position = order.withIndex().associate { (i, k) -> k to i }
        return list.withIndex().sortedWith(compareBy({ position[keyOf(it.value)] ?: Int.MAX_VALUE }, { it.index })).map { it.value }
    }

    /** [current] (alle Schlüssel) so umstellen, dass die in [shown] genannten in deren Reihenfolge stehen. */
    fun reorder(current: List<String>, shown: List<String>): List<String> {
        val shownSet = shown.toSet()
        val rest = current.filterNot { it in shownSet }
        return shown.filter { it in current } + rest
    }
}
