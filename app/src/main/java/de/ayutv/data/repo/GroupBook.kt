package de.ayutv.data.repo

import androidx.room.withTransaction
import de.ayutv.data.db.AyuDatabase
import de.ayutv.data.db.GroupCount
import de.ayutv.data.db.GroupKind
import de.ayutv.data.db.GroupSize
import de.ayutv.data.db.GroupToggle
import de.ayutv.data.db.HiddenGroupEntity
import de.ayutv.data.db.Kept
import de.ayutv.data.db.TableChanges
import de.ayutv.data.parse.Countries
import de.ayutv.data.toTheEnd
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/** Eine Gruppe einer Playlist. */
data class GroupKey(val playlistId: Long, val kind: GroupKind, val name: String)

/** Ein Land mit seinen Gruppen (Live, Filme, Serien) über alle Playlists. [visible]: mindestens eine Gruppe sichtbar. */
data class CountryChoice(val code: String, val label: String, val groups: Int, val items: Int, val visible: Boolean)

/**
 * Welche Gruppen es gibt, wie viele Einträge sie haben und welche ausgeblendet sind.
 *
 * Bis 0.80.5 zählte jedes Umschalten einer Gruppe alle Sender, Filme und Serien der Playlist neu, und erst danach wechselte das Häkchen; die
 * Länderauswahl tat dasselbe je Land. Bei einer Playlist mit 17.831 Sendern ging deshalb gar nichts mehr (Rückmeldung 31.12.2026). Jetzt wird
 * nur gezählt, wenn sich die Listen ändern. Was ausgeblendet ist, steht getrennt davon und gilt vom Tastendruck an – gespeichert wird
 * danach, auch wenn gerade ein Abgleich schreibt und alle anderen warten müssen.
 */
class GroupBook(private val source: Source, private val changes: TableChanges) {
    /** Woher die Gruppen kommen und wohin die Schalter gespeichert werden (für Tests austauschbar). */
    interface Source {
        suspend fun sizes(kind: GroupKind): List<GroupSize>
        suspend fun enabledPlaylists(): Set<Long>
        suspend fun hidden(): Set<GroupKey>
        suspend fun locked(): Set<GroupKey>
        /** In einem Zug: [hide] ausblenden, [show] einblenden. */
        suspend fun save(hide: List<GroupKey>, show: List<GroupKey>)
    }

    private class Stored(val enabled: Set<Long>, val hidden: Set<GroupKey>, val locked: Set<GroupKey>)

    /** Ein Tastendruck, der noch nicht gespeichert ist: Gruppe → ausgeblendet? */
    private class Wish(val changes: Map<GroupKey, Boolean>)

    private class View(val stored: Stored, val wishes: List<Wish>) {
        private val wanted: Map<GroupKey, Boolean> = if (wishes.isEmpty()) emptyMap() else HashMap<GroupKey, Boolean>().apply { wishes.forEach { putAll(it.changes) } }
        /** Wie es der Nutzer zuletzt wollte. */
        fun hides(group: GroupKey) = wanted[group] ?: (group in stored.hidden)
        /** Was in keiner Liste steht. Wieder eingeblendet zählt erst, wenn es gespeichert ist: Vorher wäre die Gruppe leer. */
        fun without(group: GroupKey) = group.playlistId !in stored.enabled || group in stored.hidden || group in stored.locked || wanted[group] == true
    }

    private val sizes = GroupKind.entries.associateWith { kind ->
        Kept(changes, TABLES.getValue(kind)) { withContext(Dispatchers.Default) { source.sizes(kind).sortedBy { it.firstId } } }
    }
    private val stored = Kept(changes, "playlists", "hidden_groups", "locked_groups") { Stored(source.enabledPlaylists(), source.hidden(), source.locked()) }
    private val view = MutableStateFlow<View?>(null)
    private val refreshing = Mutex()
    private val saving = Mutex()

    /** Den gespeicherten Stand übernehmen; [done]: Diese Wünsche stecken jetzt darin. Ein Schritt, damit kein Häkchen hin und her springt. */
    private suspend fun refresh(done: List<Wish> = emptyList()): View = refreshing.withLock {
        val fresh = stored.first()
        view.update { old -> View(fresh, old?.wishes.orEmpty() - done.toSet()) }
        view.value!!
    }

    private val current: Flow<View> = flow {
        refresh()
        coroutineScope {
            launch { stored.collect { refresh() } }
            emitAll(view.filterNotNull())
        }
    }

    /** Alle Gruppen einer Playlist mit ihrem Schalter, in der Reihenfolge des Anbieters. */
    fun toggles(playlistId: Long, kind: GroupKind): Flow<List<GroupToggle>> = combine(sizes.getValue(kind), current) { all, now ->
        all.filter { it.playlistId == playlistId }.map { GroupToggle(it.name, it.count, now.hides(GroupKey(playlistId, kind, it.name))) }
    }.distinctUntilChanged().flowOn(Dispatchers.Default)

    /**
     * Sender-, Film- und Seriengruppen einer Playlist zusammen, erst wenn alle drei gezählt sind. Einzeln gelesen stand die Seite „Gruppen“ auf
     * „Filme“, sobald die Filme vor den Sendern fertig waren, und die Auswahl blieb dort (Messung 31.12.2026).
     */
    fun toggles(playlistId: Long): Flow<Map<GroupKind, List<GroupToggle>>> =
        combine(GroupKind.entries.map { toggles(playlistId, it) }) { lists -> GroupKind.entries.withIndex().associate { (i, kind) -> kind to lists[i] } }

    /** Die Gruppen, die in den Listen stehen: gleichnamige aus mehreren Playlists zusammen. */
    fun shown(kind: GroupKind): Kept<List<GroupCount>> = Kept(changes, TABLES.getValue(kind), *SWITCHES, WISHES) {
        withContext(Dispatchers.Default) {
            val now = refresh()
            val counts = LinkedHashMap<String, Int>()
            for (group in sizes.getValue(kind).first()) {
                if (!now.without(GroupKey(group.playlistId, kind, group.name))) counts.merge(group.name, group.count, Int::plus)
            }
            counts.map { (name, count) -> GroupCount(name, count) }
        }
    }

    /** Gruppen ein- oder ausblenden (Gruppe → ausgeblendet?). */
    suspend fun set(wanted: Map<GroupKey, Boolean>) {
        if (wanted.isNotEmpty()) change { wanted }
    }

    /**
     * Ein Druck auf eine Gruppe: umschalten, was jetzt gilt. Die Seite sagte bis 0.80.5, was werden soll, und ging dabei von dem aus, was sie zuletzt
     * gezeichnet hatte. Kam sie nicht nach, hieß der zweite Druck noch einmal „ausblenden“ statt „doch wieder zeigen“.
     */
    suspend fun toggle(group: GroupKey) = change { now -> mapOf(group to !now.hides(group)) }

    /** [wanted] sagt zu dem Stand, der in diesem Augenblick gilt, was sich ändern soll. */
    private suspend fun change(wanted: (View) -> Map<GroupKey, Boolean>) {
        toTheEnd {
            if (view.value == null) refresh()
            var wish = Wish(emptyMap())
            view.update { now -> wish = Wish(wanted(now!!)); if (wish.changes.isEmpty()) now else View(now.stored, now.wishes + wish) }
            if (wish.changes.isEmpty()) return@toTheEnd
            changes.touch(WISHES)
            saving.withLock {
                // Der Reihe nach und zusammen: Wer zehn Gruppen umschaltet, während ein Abgleich schreibt, wartet danach nicht zehnmal.
                val open = view.value!!.wishes
                if (wish !in open) return@withLock
                var done = listOf(wish)
                try {
                    val all = LinkedHashMap<GroupKey, Boolean>()
                    open.forEach { all.putAll(it.changes) }
                    source.save(hide = all.filterValues { it }.keys.toList(), show = all.filterValues { !it }.keys.toList())
                    changes.touch("hidden_groups")
                    done = open
                } finally {
                    // Ging es nicht (Speicher voll), zeigt das Häkchen wieder, was wirklich gilt.
                    refresh(done)
                }
            }
        }
    }

    /** Eine Gruppe in allen Playlists ausblenden, die sie enthalten. */
    suspend fun hideEverywhere(kind: GroupKind, name: String) =
        set(sizes.getValue(kind).first().filter { it.name == name }.associate { GroupKey(it.playlistId, kind, name) to true })

    // ---------------------------------------------------------------- Länder

    private val countryOf = ConcurrentHashMap<String, Countries.Country>()
    private fun country(name: String): Countries.Country = countryOf.getOrPut(name) { Countries.of(name) ?: NO_COUNTRY }

    /** Gruppen der eingeschalteten Playlists, nach Land. */
    private fun byCountry(all: List<Pair<GroupKind, GroupSize>>, now: View): Map<Countries.Country, List<Pair<GroupKey, Int>>> =
        all.filter { it.second.playlistId in now.stored.enabled }
            .groupBy({ country(it.second.name) }) { (kind, group) -> GroupKey(group.playlistId, kind, group.name) to group.count }

    private val everything: Flow<List<Pair<GroupKind, GroupSize>>> =
        combine(GroupKind.entries.map { sizes.getValue(it) }) { lists -> GroupKind.entries.flatMapIndexed { i, kind -> lists[i].map { kind to it } } }

    /** Länder nach Gruppennamen („DE | Sport“, „UK: News“); Gruppen ohne Länderkennung als eigener Eintrag (code ""). */
    val countries: Flow<List<CountryChoice>> = combine(everything, current) { all, now ->
        byCountry(all, now).map { (country, groups) ->
            CountryChoice(country.code, country.label, groups.size, groups.sumOf { it.second }, visible = shows(groups, now))
        }.sortedWith(compareBy({ it.code.isEmpty() }, { it.code !in PREFERRED }, { -it.items }))
    }.distinctUntilChanged().flowOn(Dispatchers.Default)

    private fun shows(groups: List<Pair<GroupKey, Int>>, now: View) = groups.any { !now.hides(it.first) }

    /** Alle Gruppen dieser Länder ein- oder ausblenden (Kürzel → sichtbar?), in einem Schritt. */
    suspend fun setCountries(visible: Map<String, Boolean>) = changeCountries { code, _ -> visible[code] }

    /** Ein Druck auf ein Land: umschalten, was jetzt gilt (siehe [toggle]). */
    suspend fun toggleCountry(code: String) = changeCountries { each, shown -> if (each == code) !shown else null }

    /** [wanted]: Kürzel und ob das Land gerade zu sehen ist → soll es zu sehen sein? null = so lassen. */
    private suspend fun changeCountries(wanted: (code: String, shown: Boolean) -> Boolean?) = withContext(Dispatchers.Default) {
        refresh()
        val all = everything.first()
        change { now ->
            val changed = HashMap<GroupKey, Boolean>()
            for ((country, groups) in byCountry(all, now)) {
                val show = wanted(country.code, shows(groups, now)) ?: continue
                for ((group, _) in groups) if (now.hides(group) == show) changed[group] = !show
            }
            changed
        }
    }

    companion object {
        /** Zählt mit, wenn der Nutzer etwas umschaltet, das noch nicht gespeichert ist. Keine Tabelle, nur ein Zähler. */
        private const val WISHES = "group_wishes"
        private val SWITCHES = arrayOf("playlists", "hidden_groups", "locked_groups")
        private val TABLES = mapOf(GroupKind.LIVE to "channels", GroupKind.VOD to "vod", GroupKind.SERIES to "series")
        private val PREFERRED = setOf("DE", "AT", "CH")
        private val NO_COUNTRY = Countries.Country("", "Ohne Länderkennung")
        private const val SQL_CHUNK = 500

        fun of(db: AyuDatabase) = GroupBook(object : Source {
            override suspend fun sizes(kind: GroupKind) = when (kind) {
                GroupKind.LIVE -> db.channels().groupSizes()
                GroupKind.VOD -> db.vod().groupSizes()
                GroupKind.SERIES -> db.series().groupSizes()
            }
            override suspend fun enabledPlaylists() = db.playlists().enabledIds().toSet()
            override suspend fun hidden() = db.hiddenGroups().all().mapTo(HashSet()) { GroupKey(it.playlistId, it.kind, it.name) }
            override suspend fun locked() = db.lockedGroups().all().mapTo(HashSet()) { GroupKey(it.playlistId, it.kind, it.name) }
            override suspend fun save(hide: List<GroupKey>, show: List<GroupKey>) = db.withTransaction {
                for (some in hide.chunked(SQL_CHUNK)) db.hiddenGroups().hide(some.map { HiddenGroupEntity(it.playlistId, it.kind, it.name) })
                for ((where, groups) in show.groupBy { it.playlistId to it.kind }) {
                    for (some in groups.chunked(SQL_CHUNK)) db.hiddenGroups().show(where.first, where.second, some.map { it.name })
                }
            }
        }, db.changes)
    }
}
