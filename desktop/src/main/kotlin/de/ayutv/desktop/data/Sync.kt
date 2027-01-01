package de.ayutv.desktop.data

import de.ayutv.data.net.unpacked
import de.ayutv.data.net.upTo
import de.ayutv.data.net.withinMemory
import de.ayutv.data.parse.EpgMatcher
import de.ayutv.data.parse.GuideChoice
import de.ayutv.data.parse.GuidePlausibility
import de.ayutv.data.parse.EventNames
import de.ayutv.data.parse.EpgSources
import de.ayutv.data.parse.M3uParser
import de.ayutv.data.parse.SparseSync
import de.ayutv.data.parse.XmltvParser
import de.ayutv.data.parse.XtreamEpisode
import de.ayutv.data.parse.XtreamParsing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.io.InputStream
import java.net.URLEncoder

/**
 * Playlists laden (M3U und Xtream) und den TV-Guide (XMLTV) einlesen. Dieselben Leser wie in der Fire-TV-App,
 * deshalb gleiche Sender, Gruppen und Schlüssel.
 */
class Sync(private val store: Store, val http: OkHttpClient = Network.http) {
    private val mutex = Mutex()
    private val _status = MutableStateFlow<String?>(null)
    /** Was gerade geladen wird (null = nichts). */
    val status: StateFlow<String?> = _status.asStateFlow()

    /** Alles neu laden. Liefert die Fehler wie [refreshDue] (früher gingen sie verloren, die Oberfläche meldete nichts). */
    suspend fun syncAll(): List<String> {
        val problems = ArrayList<String>()
        for (p in store.playlists.value.filter { it.enabled }) {
            runCatching { syncPlaylist(p.id) }.onFailure { problems += "${p.name}: ${de.ayutv.data.net.NetError.tell(it)}" }
        }
        runCatching { syncGuide() }.onFailure { problems += "TV-Guide: ${de.ayutv.data.net.NetError.tell(it)}" }
        return problems
    }

    /**
     * Was fällig ist, im Hintergrund nachladen (wie auf dem Fire TV): Playlists alle 12 Stunden, TV-Guide alle
     * 8 Stunden (und sofort, wenn noch keiner da ist). Liefert die Fehler (Playlist → Meldung), leer = alles gut.
     */
    suspend fun refreshDue(now: Long = System.currentTimeMillis()): List<String> {
        val problems = ArrayList<String>()
        var loaded = false
        for (p in store.playlists.value.filter { it.enabled && de.ayutv.data.parse.SparseSync.due(it.lastSync, PLAYLIST_EVERY, now) }) {
            runCatching { if (syncPlaylist(p.id)) loaded = true }.onFailure { problems += "${p.name}: ${de.ayutv.data.net.NetError.tell(it)}" }
        }
        val guideDue = de.ayutv.data.parse.SparseSync.due(store.user.value.guideSyncedAt, GUIDE_EVERY, now) || store.guide.value.isEmpty()
        if (store.playlists.value.any { it.enabled } && (loaded || guideDue)) {
            runCatching { syncGuide() }.onFailure { problems += "TV-Guide: ${de.ayutv.data.net.NetError.tell(it)}" }
        }
        return problems
    }

    /** Die Playlist [id] ist wieder an: laden, was ihr fehlt (Sender nur, wenn sie fällig sind, Programm nur, wenn keiner ihrer Sender eins hat). */
    suspend fun switchedOn(id: Long, now: Long = System.currentTimeMillis()) {
        fun playlist() = store.playlists.value.firstOrNull { it.id == id && it.enabled }
        if (de.ayutv.data.parse.SparseSync.due((playlist() ?: return).lastSync, PLAYLIST_EVERY, now)) syncPlaylist(id)
        if (playlist() == null) return
        val channels = store.content.value[id]?.channels.orEmpty()
        if (channels.isNotEmpty() && channels.none { it.key in store.rawGuide }) syncGuide()
    }

    /** Eine Playlist laden. false = inzwischen gelöscht oder ausgeschaltet, es gibt nichts zu melden. */
    suspend fun syncPlaylist(id: Long): Boolean {
        // Eine ausgeschaltete lädt nur, wer das ausdrücklich will. Wird sie erst danach ausgeschaltet, auch in der Warteschlange, will es niemand mehr.
        val on = store.playlists.value.any { it.id == id && it.enabled }
        return load(id) { all -> all.any { it.id == id && (it.enabled || !on) } }
    }

    private suspend fun load(id: Long, wanted: (List<Playlist>) -> Boolean): Boolean = mutex.withLock {
        val playlist = store.playlists.value.takeIf(wanted)?.firstOrNull { it.id == id } ?: return@withLock false
        try {
            _status.value = "${playlist.name} wird geladen …"
            val (content, epg) = whileWanted(wanted) { client ->
                when (playlist.type) {
                    PlaylistType.M3U -> importM3u(playlist, client)
                    PlaylistType.XTREAM -> importXtream(playlist, client)
                }
            } ?: return@withLock false
            // Leere Antwort (Anmeldung kurz abgelehnt, Wartungsseite): die bisherige Liste behalten.
            val old = store.content.value[playlist.id] ?: Store.Content()
            if (playlist.type == PlaylistType.M3U) {
                SparseSync.requireNotLost(content.channels.size + content.movies.size, old.channels.size + old.movies.size, "Sender")
            } else {
                SparseSync.requireNotLost(content.channels.size, old.channels.size, "Sender")
            }
            // Während des Ladens gelöscht: nicht wieder anlegen.
            if (!store.contentLoaded(id, content)) return@withLock false
            // Zeitzone des Servers (Xtream): die Archiv-Adressen rechnen in Serverzeit.
            val timezone = if (playlist.type == PlaylistType.XTREAM) {
                (whileWanted(wanted) { client -> runCatching { account(playlist, client)?.timezone }.getOrNull().orEmpty() } ?: return@withLock false).ifEmpty { null }
            } else null
            // Aktuellen Stand nehmen: Umbenannt, ausgeschaltet oder neues Passwort während des Ladens bleibt so.
            store.updatePlaylist(id) { now -> now.copy(lastSync = System.currentTimeMillis(), epgUrl = now.epgUrl ?: epg, timezone = timezone ?: now.timezone) }
        } finally {
            _status.value = null
        }
    }

    /**
     * [load] ausführen, solange die Playlist [wanted] ist. Wird sie dabei gelöscht oder ausgeschaltet, verschwindet die Meldung sofort, ihre Abrufe enden,
     * neue gibt es nicht, und das Ergebnis ist null – wie auf dem Fire TV. Bis 0.80.5 lud Windows sie zu Ende, und alles andere wartete so lange.
     */
    private suspend fun <T : Any> whileWanted(wanted: (List<Playlist>) -> Boolean, load: (OkHttpClient) -> T): T? = coroutineScope {
        // Einmal aus heißt zu Ende, auch wenn sie gleich wieder eingeschaltet wurde: Ihre Abrufe sind da schon gekappt, und das wäre als Fehler erschienen.
        val ended = java.util.concurrent.atomic.AtomicBoolean()
        val calls = de.ayutv.data.net.LoadCalls { ended.get() || !wanted(store.playlists.value) }
        val client = http.newBuilder().addInterceptor(calls).build()
        val watch = launch(Dispatchers.Default) {
            store.playlists.first { !wanted(it) }
            ended.set(true)
            _status.value = null
            calls.cancelAll()
        }
        val loaded = withContext(Dispatchers.IO) { runCatching { load(client) } }
        watch.cancelAndJoin()
        if (!ended.get() && wanted(store.playlists.value)) loaded.getOrThrow() else null
    }

    /** Konto beim Anbieter (Xtream). Nennt er seinen HTTPS-Port, merkt sich die App ihn – bis 0.75.3 tat das nur die Fire-TV-App. */
    fun account(playlist: Playlist, client: OkHttpClient = http): de.ayutv.data.parse.XtreamAccount? {
        if (playlist.type != PlaylistType.XTREAM) return null
        val api = Xtream(playlist, client)
        return api.get(api.info(), XtreamParsing::account)?.also { de.ayutv.data.net.ProviderTls.hint(api.base, it.httpsPort) }
    }

    private fun importM3u(playlist: Playlist, client: OkHttpClient): Pair<Store.Content, String?> {
        val channels = ArrayList<Channel>()
        val movies = ArrayList<Movie>()
        var position = 0
        val header = reading(playlist.url, client) { input ->
            M3uParser.parse(input.bufferedReader()) { entry ->
                position++
                if (entry.isVod) {
                    movies += Movie("${playlist.id}:v:${entry.url}", playlist.id, entry.name, entry.groupTitle.ifEmpty { "Filme" }, entry.logo, url = entry.url)
                } else {
                    channels += Channel(
                        key = "${playlist.id}:c:${entry.tvgId ?: entry.name}:${entry.url}",
                        playlistId = playlist.id,
                        name = entry.name,
                        group = entry.groupTitle.ifEmpty { "Ohne Gruppe" },
                        logo = entry.logo,
                        url = entry.url,
                        epgId = entry.tvgId,
                        number = entry.number ?: position,
                        catchupDays = entry.catchupDays,
                        catchupType = entry.catchupType,
                        catchupSource = entry.catchupSource,
                    )
                }
            }
        }
        return Store.Content(channels, movies) to header.epgUrls.joinToString(",").ifEmpty { null }
    }

    /** Xtream-Zugang vor dem Speichern prüfen: null = angenommen, sonst was nicht stimmt. */
    suspend fun verify(playlist: Playlist): String? = withContext(Dispatchers.IO) {
        try {
            val account = account(playlist)
            when {
                account == null -> "Anmeldung fehlgeschlagen. Bitte Benutzername und Passwort prüfen."
                account.status != null && !account.status.equals("Active", ignoreCase = true) -> "Konto ist nicht aktiv (Status: ${account.status})."
                else -> null
            }
        } catch (e: Exception) {
            de.ayutv.data.net.NetError.tell(e)
        }
    }

    private fun importXtream(playlist: Playlist, client: OkHttpClient): Pair<Store.Content, String?> {
        val api = Xtream(playlist, client)
        val liveGroups = api.get(api.action("get_live_categories"), XtreamParsing::categories)
        // Filme oder Serien nicht (ganz) geladen: die bisherigen behalten. Früher waren sie nach einem Aussetzer beim Anbieter weg.
        val old = store.content.value[playlist.id] ?: Store.Content()
        val vodGroups = runCatching { api.get(api.action("get_vod_categories"), XtreamParsing::categories) }.getOrNull()
        val seriesGroups = runCatching { api.get(api.action("get_series_categories"), XtreamParsing::categories) }.getOrNull()
        val channels = ArrayList<Channel>()
        var position = 0
        api.get(api.action("get_live_streams")) { input ->
            XtreamParsing.liveStreams(input) { live ->
                position++
                channels += Channel(
                    key = "${playlist.id}:c:${live.streamId}",
                    playlistId = playlist.id,
                    name = live.name,
                    group = liveGroups[live.categoryId] ?: "Ohne Gruppe",
                    logo = live.icon,
                    url = api.live(live.streamId),
                    epgId = live.epgId,
                    number = live.number ?: position,
                    catchupDays = live.archiveDays,
                )
            }
        }
        val movies = ArrayList<Movie>()
        val moviesLoaded = runCatching {
            api.get(api.action("get_vod_streams")) { input ->
                XtreamParsing.vodStreams(input) { item ->
                    movies += Movie(
                        "${playlist.id}:v:${item.streamId}", playlist.id, item.name, vodGroups?.get(item.categoryId) ?: "Filme",
                        item.icon, item.rating, api.movie(item.streamId, item.extension), item.added,
                    )
                }
            }
        }
        val series = ArrayList<Series>()
        val seriesLoaded = runCatching {
            api.get(api.action("get_series")) { input ->
                XtreamParsing.series(input) { item ->
                    series += Series(
                        "${playlist.id}:s:${item.seriesId}", playlist.id, item.seriesId, item.name, seriesGroups?.get(item.categoryId) ?: "Serien",
                        item.cover, item.plot, item.rating, item.added,
                    )
                }
            }
        }
        fun <T> keep(loaded: Boolean, now: List<T>, before: List<T>) = if (before.isNotEmpty() && (!loaded || now.isEmpty())) before else now
        return Store.Content(
            channels,
            keep(moviesLoaded.isSuccess && vodGroups != null, movies, old.movies),
            keep(seriesLoaded.isSuccess && seriesGroups != null, series, old.series),
        ) to null
    }

    /** Folgen einer Serie (Xtream), mit abspielbarer Adresse. */
    suspend fun episodes(series: Series): List<Pair<XtreamEpisode, String>> = withContext(Dispatchers.IO) {
        val playlist = store.playlists.value.firstOrNull { it.id == series.playlistId } ?: return@withContext emptyList()
        if (playlist.type != PlaylistType.XTREAM) return@withContext emptyList()
        val api = Xtream(playlist)
        api.get(api.action("get_series_info", "series_id" to series.seriesId), XtreamParsing::episodes)
            .distinctBy { it.id }
            .sortedWith(compareBy({ it.season }, { it.episode }))
            .map { it to api.episode(it.id, it.extension) }
    }

    /**
     * TV-Guide aller Playlists einlesen: eigene Adressen und die des Anbieters, danach das freie EPG für Sender ohne
     * Programm. Nur die nächsten 7 Tage (und der heutige Rückblick) der Sender, die es in den Playlists gibt.
     *
     * Fällt eine Quelle aus, behalten die Sender ohne neues Programm ihr bisheriges; fallen alle aus, bleibt der TV-Guide,
     * wie er ist (früher war er dann bis zum nächsten Laden in 8 Stunden leer).
     */
    suspend fun syncGuide() = mutex.withLock {
        try {
            val failures = ArrayList<String>()
            var loaded = 0
            val before = store.rawGuide
            val result = withContext(Dispatchers.IO) {
                val channels = store.channels()
                val guide = HashMap<String, MutableList<Programme>>()
                val partial = HashMap<String, MutableList<Programme>>()
                val now = System.currentTimeMillis()
                val from = now - DAY
                val until = now + 7 * DAY
                val sources = guideSources()
                // Sender, deren TV-Guide eine spätere freie Quelle noch verbessern darf – wie auf dem Fire TV (siehe [GuideChoice]).
                val grades = HashMap<String, GuideChoice.Grade>()
                // Jeden Namen einmal zerlegen, nicht je Quelle.
                val names = EpgMatcher.Names()
                for (url in sources) {
                    val lands = EpgSources.countries(url)
                    val missing = channels.filter {
                        (it.key !in guide || lands != null && it.key in grades) &&
                            (lands == null || names[it.name].key.country in lands)
                    }
                    if (missing.isEmpty()) continue
                    _status.value = "TV-Guide: ${EpgSources.label(url)} …"
                    val part = HashMap<String, MutableList<Programme>>()
                    runCatching { readGuide(url, missing, from, until, part, names, nameFirst = lands != null) }
                        .onSuccess { links ->
                            loaded++
                            for (c in missing) {
                                val shows = part[c.key] ?: continue
                                val grade = GuideChoice.grade(
                                    c.name, links[c.key]?.fits != false, links[c.key]?.home != false,
                                    shows.map { GuidePlausibility.Item(it.title, it.subtitle, it.category, it.start, it.stop) }, now,
                                )
                                if (grades[c.key]?.let { old -> !GuideChoice.better(grade, old) } == true) continue
                                guide[c.key] = shows
                                if (grade.settled) grades -= c.key else grades[c.key] = grade
                            }
                        }
                        .onFailure {
                            de.ayutv.desktop.Log.warn("TV-Guide: ${EpgSources.label(url)} nicht geladen (${it.javaClass.simpleName}: ${it.message})")
                            failures += "${EpgSources.label(url)} nicht geladen (${de.ayutv.data.net.NetError.tell(it)})"
                            // Mittendrin abgebrochen: Was schon da ist, ergänzt unten das bisherige Programm.
                            part.forEach { (key, list) -> partial.getOrPut(key) { ArrayList() } += list }
                        }
                }
                eventProgrammes(channels.filter { it.key !in guide }, now, guide)
                if (failures.isNotEmpty()) {
                    for (c in channels) {
                        if (c.key in guide) continue
                        val kept = partial[c.key].orEmpty() + before[c.key].orEmpty().filter { it.stop > from }
                        if (kept.isNotEmpty()) guide[c.key] = kept.toMutableList()
                    }
                }
                guide.mapValues { (_, list) -> list.sortedBy { it.start }.distinctBy { it.start } }
            }
            store.setGuide(result)
            // Keine einzige Quelle erreichbar: in einer Stunde wieder, nicht erst in acht.
            val outage = loaded == 0 && failures.isNotEmpty()
            store.updateUser { it.copy(guideSyncedAt = System.currentTimeMillis() - if (outage) GUIDE_EVERY - GUIDE_RETRY else 0L) }
            if (outage && before.isNotEmpty()) throw IOException(failures.first() + " – bisheriges Programm bleibt")
        } finally {
            _status.value = null
        }
    }

    /** Alle Quellen des TV-Guides in der gewählten Reihenfolge: Eine spätere füllt nur, was noch fehlt. */
    internal fun guideSources(): List<String> {
        val provider = store.playlists.value.filter { it.enabled }.flatMap { p ->
            when (p.type) {
                PlaylistType.XTREAM -> EpgSources.forXtream(p.epgUrl, Xtream(p).guide())
                PlaylistType.M3U -> EpgSources.forM3u(p.epgUrl, p.url)
            }
        }
        return when (store.user.value.guideFrom) {
            GuideSource.OWN -> EpgSources.PUBLIC
            GuideSource.OWN_FIRST -> EpgSources.PUBLIC + provider
            GuideSource.PROVIDER_FIRST -> provider + EpgSources.PUBLIC
            GuideSource.PROVIDER -> provider
        }.distinct()
    }

    /** Womit sich DnA-TV beim Anbieter meldet. */
    val userAgent: String get() = store.user.value.userAgent.ifBlank { USER_AGENT }

    /** Adresse eines Senders im gewählten Format (HLS gibt es so nur bei Xtream), oder als HLS, wenn er nur so ganz verschlüsselt kommt. */
    fun liveUrl(channel: Channel): String =
        if (store.user.value.liveHls && "/live/" in channel.url && channel.url.endsWith(".ts")) channel.url.removeSuffix(".ts") + ".m3u8" else de.ayutv.data.net.ProviderTls.playable(channel.url)

    /**
     * Event-Sender (PPV) ohne TV-Guide: das Spiel aus dem Sendernamen („NEXT | HSV II VS HANNOVER 96 II | Sun 01 Nov 14:00 CET“),
     * 4K-/UHD-Fassungen („Sendername“) übernehmen es von ihrer Schwester. Wie auf dem Fire TV.
     */
    private fun eventProgrammes(open: List<Channel>, now: Long, guide: MutableMap<String, MutableList<Programme>>) {
        val named = HashMap<String, EventNames.Event>()
        for (c in open) {
            val event = EventNames.parse(c.name, now) ?: continue
            EventNames.baseKey(c.name)?.let { named.putIfAbsent(it, event) }
        }
        for (c in open) {
            val event = EventNames.parse(c.name, now)
                ?: EventNames.baseKey(c.name)?.takeIf { !EventNames.isIdle(c.name) }?.let(named::get)
                ?: continue
            if (event.stop < now) continue
            guide.getOrPut(c.key) { ArrayList() } += Programme(event.start, event.stop, event.title, category = "Sport", flags = 2)
        }
    }

    /** Passt der EPG-Sender zum Namen ([fits]) und zum Land ([home]) des Senders? */
    private class Link(val fits: Boolean, val home: Boolean)

    /** Quelle [url] einlesen; Programme landen in [guide]. [nameFirst]: Der Name zählt vor der Kennung (siehe [EpgMatcher.match]). */
    private fun readGuide(
        url: String, channels: List<Channel>, from: Long, until: Long, guide: MutableMap<String, MutableList<Programme>>, names: EpgMatcher.Names, nameFirst: Boolean = false,
    ): Map<String, Link> {
        val links = HashMap<String, Link>()
        reading(url) { input ->
            val parser = XmltvParser(org.kxml2.io.KXmlParser())
            // Die Sender stehen im XMLTV vor den Sendungen: Bei der ersten Sendung einmal zuordnen.
            var byGuideId: Map<String, List<String>>? = null
            // Zeitversatz-Sender ohne eigenes Programm („Sendername“): Hauptsender, verschoben.
            var shifted: Map<String, List<Pair<String, Long>>> = emptyMap()
            parser.parse(input, wanted = { id, start, stop ->
                val map = byGuideId ?: run {
                    val matcher = EpgMatcher(names = names)
                    parser.channels.forEach { (gid, titles) -> matcher.addGuideChannel(gid, titles) }
                    val shifts = ArrayList<Pair<String, Pair<String, Long>>>()
                    channels.mapNotNull { c ->
                        matcher.match(c.epgId, c.name, nameFirst)?.let {
                            links[c.key] = Link(c.epgId.isNullOrBlank() || matcher.fitsName(it, c.name), !matcher.foreign(it, c.name))
                            it to c.key
                        } ?: run {
                            EpgMatcher.timeShift(c.name)?.let { (hours, base) ->
                                matcher.match(null, base)?.let { shifts += it to (c.key to hours * 3_600_000L) }
                            }
                            null
                        }
                    }
                        .groupBy({ it.first }, { it.second })
                        .also { byGuideId = it; shifted = shifts.groupBy({ it.first }, { it.second }) }
                }
                (stop > from && start < until && id in map) ||
                    shifted[id]?.any { (_, offset) -> stop + offset > from && start + offset < until } == true
            }) { p ->
                val programme = Programme(p.start, p.stop, p.title, p.subtitle, p.description, p.category, p.flags)
                if (p.stop > from && p.start < until) for (key in byGuideId?.get(p.channelId).orEmpty()) guide.getOrPut(key) { ArrayList() } += programme
                shifted[p.channelId]?.forEach { (key, offset) ->
                    if (p.stop + offset > from && p.start + offset < until) {
                        guide.getOrPut(key) { ArrayList() } += programme.copy(start = p.start + offset, stop = p.stop + offset)
                    }
                }
            }
        }
        return links
    }

    private inline fun <T> reading(url: String, client: OkHttpClient = http, block: (InputStream) -> T): T = withinMemory { open(url, client).use { block(it.unpacked()) } }

    private fun open(url: String, client: OkHttpClient): InputStream {
        val response = client.newCall(Request.Builder().url(url).header("User-Agent", userAgent).build()).execute()
        if (!response.isSuccessful) {
            response.close()
            throw IOException("Server antwortet mit HTTP ${response.code}" +
                if (de.ayutv.player.dna.engine.VpnRefusal.code("HTTP ${response.code}", url) != null) de.ayutv.data.net.AppProxy.restHint else "")
        }
        return response.body.byteStream().upTo()
    }

    /** Xtream-Zugang: Adressen wie in der Fire-TV-App. */
    inner class Xtream(playlist: Playlist, private val client: OkHttpClient = http) {
        val base = playlist.url.trim().trimEnd('/').let { if ("://" in it) it else "http://$it" }
            .removeSuffix("/player_api.php").removeSuffix("/get.php")
        private val user = playlist.username.orEmpty()
        private val pass = playlist.password.orEmpty()

        fun action(action: String, vararg extra: Pair<String, String>): String {
            val builder = "$base/player_api.php".toHttpUrl().newBuilder()
                .addQueryParameter("username", user).addQueryParameter("password", pass)
                .addQueryParameter("action", action)
            extra.forEach { (k, v) -> builder.addQueryParameter(k, v) }
            return builder.build().toString()
        }

        /** Anmeldung und Server-Angaben (Zeitzone). */
        fun info(): String = "$base/player_api.php".toHttpUrl().newBuilder()
            .addQueryParameter("username", user).addQueryParameter("password", pass).build().toString()

        fun live(id: String) = "$base/live/${enc(user)}/${enc(pass)}/$id.ts"
        fun movie(id: String, extension: String) = "$base/movie/${enc(user)}/${enc(pass)}/$id.$extension"
        fun episode(id: String, extension: String) = "$base/series/${enc(user)}/${enc(pass)}/$id.$extension"
        fun guide() = "$base/xmltv.php?username=${enc(user)}&password=${enc(pass)}"

        fun <T> get(url: String, read: (InputStream) -> T): T = reading(url, client, read)

        private fun enc(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")
    }

    companion object {
        const val USER_AGENT = "DnA-TV/Windows"
        private const val DAY = 24 * 3_600_000L
        const val PLAYLIST_EVERY = 12 * 3_600_000L
        const val GUIDE_EVERY = 8 * 3_600_000L
        /** Nach einem Ausfall aller TV-Guide-Quellen. */
        const val GUIDE_RETRY = 3_600_000L
    }
}
