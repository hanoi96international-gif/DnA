package de.ayutv.ui.sport

import de.ayutv.data.attempt
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import de.ayutv.ui.components.restoresFocus
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.ayutv.ui.components.ClickableSurfaceDefaults
import androidx.tv.material3.MaterialTheme
import de.ayutv.ui.components.Surface
import androidx.tv.material3.Text
import de.ayutv.data.parse.ProgrammeText
import de.ayutv.data.parse.SportKinds
import de.ayutv.data.parse.Teams
import de.ayutv.data.parse.pairing
import de.ayutv.data.repo.ContentRepository.SportEvent
import de.ayutv.data.sport.LiveScores
import de.ayutv.data.sport.LiveScores.Match
import de.ayutv.data.sport.MatchHints
import de.ayutv.player.PlayerActivity
import de.ayutv.ui.LocalContainer
import de.ayutv.ui.components.ChannelLogo
import de.ayutv.ui.components.EmptyHint
import de.ayutv.ui.components.NoticeBar
import de.ayutv.ui.components.formatTime
import de.ayutv.ui.components.rememberMinuteTicker
import de.ayutv.ui.live.MenuDialog
import de.ayutv.ui.live.MenuRow
import de.ayutv.ui.theme.AyuColors
import de.ayutv.ui.theme.AyuFocus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import java.util.Calendar

/** Filter: alles, eine Sportart, oder die Spiele der gefolgten Vereine. */
private sealed interface SportFilter {
    val label: String
    data object All : SportFilter { override val label = "Alles" }
    data object Teams : SportFilter { override val label = "Meine Vereine" }
    data class Of(val kind: SportKinds.Kind) : SportFilter { override val label = kind.label }
    /** Tabelle einer Liga statt der Spiele. */
    data class Table(val league: String, val name: String) : SportFilter { override val label = "📊 $name" }
}

/** Eine Zeile der Liste: die Sendung, ihr Spiel laut Spielplan ([match]) und alles, was die Zeile zeigt. */
private class SportRow(val event: SportEvent, val match: Match?) {
    private val p = event.programme
    /** Paarung aus dem EPG, sonst aus dem Spielplan. */
    val pairing: String? = p.pairing() ?: match?.pairing
    val kind = SportKinds.kind(p.title, p.subtitle, p.category, p.description, event.channel.name, match != null)

    // Hinter jedem dieser Texte stecken mehrere Suchmuster. Sie liefen bei jedem Zeichnen im Hauptthread, auch wenn nur die Auswahl
    // weiterging: jetzt einmal je Zeile, meist schon vorher im Hintergrund ([prepare]).
    /**
     * Überschrift, überall gleich aufgebaut: die Paarung („Mainz 05 – Bayern München“), sonst der Wettbewerb ausgeschrieben ohne „Live:“
     * („Live: BL“ → „Bundesliga“). Der Wettbewerb steht bei Spielen in der Zeile darüber.
     */
    val headline by lazy { ProgrammeText.eventTitle(p.title, p.subtitle, p.description, pairing) }
    /**
     * Beide Vereine für die Anzeigetafel, sonst leer. Nur aus einer echten Paarung (EPG oder Spielplan), nie aus dem Titel: „BL: Multiview –
     * 9. Spieltag“ ist kein Spiel.
     */
    val sides by lazy {
        if (match != null) listOf(match.team1, match.team2)
        else pairing?.let { Teams.ofPairing(it) }?.takeIf { it.size == 2 }?.map { ProgrammeText.niceCase(it) }.orEmpty()
    }
    val channel by lazy { ProgrammeText.channelLabel(event.channel.name) }
    /** Zeile über den Vereinen: Wettbewerb und Sender. */
    val competition by lazy { (competitionOf(p, match) + "  ·  " + channel).uppercase() }
    val alsoOn by lazy { event.alsoOn.joinToString(", ") { ProgrammeText.channelLabel(it.name) } }
    val description by lazy { ProgrammeText.description(p.description) }

    fun prepare() { headline; sides; competition; alsoOn; description }
}

/** Was der Bereich zuletzt gezeigt hat: Beim nächsten Öffnen steht es im ersten Bild da. Nur im Speicher. */
private object SportCache {
    private class Last(val events: List<SportEvent>, val scores: List<Match>, val rows: List<SportRow>)
    @Volatile private var last: Last? = null

    /** Die Zeilen zu [events], wenn sie schon ausgerechnet sind (mit [scores] nur, wenn auch der Spielplan derselbe war). */
    fun rows(events: List<SportEvent>?, scores: List<Match>? = null): List<SportRow>? =
        last?.takeIf { it.events === events && (scores == null || it.scores == scores) }?.rows

    /**
     * Das Spiel zu jeder Sendung: über die Paarung, sonst über Stadion, Stadt oder Verein in der Beschreibung, sonst per Ausschluss (das
     * einzige übrige Spiel der Liga zu dieser Zeit). Dazu die Sportart.
     */
    fun compute(events: List<SportEvent>, scores: List<Match>, schedule: LiveScores): List<SportRow> {
        val shows = events.map { e -> e.programme.let { LiveScores.Show(it.title, it.subtitle, it.description, it.start, it.stop, it.pairing()) } }
        val found = schedule.assign(scores, shows)
        // Auch für Senderliste, TV-Guide und Vorschau: dort steht dann ebenfalls die Partie statt „Live: BL“.
        MatchHints.learn(shows)
        // Dasselbe Spiel nur einmal: „Live: BL“ auf dem einen Sender und „Mainz – Bayern“ auf dem anderen (anderer
        // Anbieter, leicht andere Anfangszeit) werden zu einem Eintrag mit beiden Sendern.
        // Wiederholungen schon gespielter Spiele (laut Spielplan) entfallen, auch ohne Kennzeichnung im TV-Guide.
        val merged = ProgrammeText.mergeSameMatch(
            events.indices.filterNot { found[it] == null && schedule.isReplay(scores, shows[it].pairing, shows[it].start) }
                .map { events[it] to found[it] },
            { it.first.programme.start },
            { (e, match) -> e.programme.pairing() ?: match?.pairing },
        ) { a, b -> a.first.mergedWith(b.first) to (a.second ?: b.second) }
        // Alle 5 Minuten kommt fast dieselbe Liste: Was schon fertig ist, bleibt.
        val known = last?.rows.orEmpty().associateBy { it.event }
        return merged.map { (e, match) -> known[e]?.takeIf { it.match == match } ?: SportRow(e, match) }
            .also { last = Last(events, scores, it) }
    }
}

/**
 * Sport auf einen Blick: was jetzt live läuft und was heute und morgen kommt, über alle Sender.
 * OK schaltet um, OK halten folgt einem Verein (Erinnerung an alle seine Spiele).
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun SportScreen() {
    val container = LocalContainer.current
    val context = LocalContext.current
    val scope = de.ayutv.ui.components.rememberTaskScope()
    val settings by container.settings.settings.collectAsStateWithLifecycle(initialValue = container.settings.latest)
    val minute by rememberMinuteTicker()
    val sportDays = container.content.sportDays
    var events by remember { mutableStateOf(sportDays.now) }
    var rows by remember { mutableStateOf(SportCache.rows(events)) }
    var filter by remember { mutableStateOf<SportFilter>(SportFilter.All) }
    var choosing by remember { mutableStateOf<SportRow?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    val teams = settings?.followedTeams.orEmpty()
    // Sport immer in der besten Fassung: 4K vor Full HD, auch wenn sonst Full HD bevorzugt wird.
    // Fällt der Sender (alle Fassungen) aus oder hängt immer wieder, geht es auf den anderen Sendern mit demselben Spiel
    // weiter („auch auf …“).
    fun watch(channel: de.ayutv.data.db.ChannelEntity, event: SportEvent? = null) {
        scope.launch {
            val best = runCatching { container.content.bestForSport(channel) }.getOrDefault(channel)
            val others = event?.let { listOf(it.channel) + it.alsoOn }.orEmpty().filter { it.key != channel.key }.map { it.key }
            PlayerActivity.startLive(context, best.key, best.groupTitle, alternatives = others)
        }
    }

    // Alle 5 Minuten neu, nicht jede Minute: Das Durchsuchen aller Sendungen kostet auf dem Stick mehrere Sekunden Rechenzeit.
    LaunchedEffect(minute / SPORT_REFRESH_MS) {
        attempt { events = sportDays.since(minute - minute % SPORT_REFRESH_MS) }.onFailure { if (events == null) events = emptyList() }
    }
    // Spielpläne (OpenLigaDB …), nur für die Paarung, wenn das EPG nur „Live: 2. BL“ nennt – Spielstände zeigt die App
    // nicht. Beim Öffnen und mit der Liste neu; geladen wird höchstens stündlich (siehe LiveScores.current).
    var scores by remember { mutableStateOf(MatchHints.matches) }
    LaunchedEffect(minute / SPORT_REFRESH_MS) {
        // Kein Netz: die bisherigen Paarungen behalten.
        scores = attempt { container.liveScores.current() }.getOrDefault(scores)
        MatchHints.update(scores)
    }
    // Abseits der Oberfläche (vorher in der Darstellung selbst: Das hielt die Bedienung bei vielen Sendungen spürbar an).
    LaunchedEffect(events, scores) {
        val list = events ?: return@LaunchedEffect
        withContext(Dispatchers.Default) {
            val found = SportCache.rows(list, scores) ?: SportCache.compute(list, scores, container.liveScores)
            rows = found
            for (row in found) { row.prepare(); yield() }
        }
    }
    LaunchedEffect(notice) {
        if (notice != null) {
            delay(5_000)
            notice = null
        }
    }

    fun follow(team: String) {
        scope.launch {
            container.settings.update { it.copy(followedTeams = it.followedTeams + team) }
            val added = container.reminders.ensure(container.content.teamReminders(setOf(team)))
            notice = "Du folgst $team. " + if (added.isEmpty()) "Sobald ein Spiel im TV-Guide steht, kommt eine Erinnerung." else "${added.size} Spiel(e) vorgemerkt."
        }
    }
    fun unfollow(team: String) {
        scope.launch {
            container.settings.update { it.copy(followedTeams = it.followedTeams - team) }
            notice = "$team: keine neuen Erinnerungen mehr (gesetzte bleiben im TV-Guide sichtbar)"
        }
    }

    val now = minute
    // Sportarten, die gerade vorkommen (Fußball zuerst, dann nach Anzahl): je ein Filter.
    val kindsPresent = remember(rows) {
        rows.orEmpty().groupingBy { it.kind }.eachCount().entries
            .sortedWith(compareBy({ it.key != SportKinds.Kind.FOOTBALL }, { it.key == SportKinds.Kind.OTHER }, { -it.value }))
            .map { it.key }
    }
    val filters: List<SportFilter> = listOf<SportFilter>(SportFilter.All) + kindsPresent.map { SportFilter.Of(it) } + SportFilter.Teams
    // Tabellen in eigener Zeile (vorher als letzte Filter hinter allen Sportarten – kaum zu finden).
    val tables: List<SportFilter.Table> = de.ayutv.data.sport.LeagueTable.LEAGUES.map { (league, name) -> SportFilter.Table(league, name) }
    var table by remember { mutableStateOf<List<de.ayutv.data.sport.LeagueTable.Row>?>(null) }
    LaunchedEffect(filter, minute / SPORT_REFRESH_MS) {
        val f = filter as? SportFilter.Table ?: return@LaunchedEffect
        table = de.ayutv.data.sport.LeagueTable.load(container.http, f.league)
    }
    val shown = remember(rows, filter, teams) {
        rows.orEmpty().filter { row ->
            when (val f = filter) {
                SportFilter.All -> true
                is SportFilter.Of -> row.kind == f.kind
                SportFilter.Teams -> row.pairing?.let { pairing -> teams.any { Teams.plays(it, pairing, row.event.programme.title) } } == true
                is SportFilter.Table -> false
            }
        }
    }
    val live = shown.filter { it.event.programme.start <= now && it.event.programme.stop > now }
    val later = shown.filter { it.event.programme.start > now }
    val tomorrow = Calendar.getInstance().apply {
        timeInMillis = now
        add(Calendar.DAY_OF_YEAR, 1)
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    // ▶ oder OK in der Seitenleiste: zuletzt gewähltes Spiel, sonst das oberste; gibt es keins, zu den Filtern.
    val eventsFocus = remember { FocusRequester() }
    val filtersFocus = remember { FocusRequester() }
    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxSize().padding(start = 32.dp, top = 24.dp, end = 32.dp)
                .restoresFocus(if (live.isEmpty() && later.isEmpty()) filtersFocus else eventsFocus).focusGroup(),
        ) {
            Text("Sport", style = MaterialTheme.typography.headlineMedium)
            Text(
                "Spiele und Live-Übertragungen aller Sender · OK: einschalten · OK halten: anderer Sender oder Verein folgen",
                color = AyuColors.TextSecondary, fontSize = 14.sp,
            )
            Spacer(Modifier.height(12.dp))
            LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.focusRequester(filtersFocus).restoresFocus()) {
                items(filters, key = { it.label }) { f -> Pill(f.label, selected = f == filter) { if (f != filter) table = null; filter = f } }
                items(teams.sorted()) { team -> Pill("★ $team  ✕", selected = false) { unfollow(team) } }
            }
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "📊  Tabellen",
                    color = AyuColors.Accent, fontSize = 16.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                    modifier = Modifier.padding(end = 14.dp),
                )
                LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.restoresFocus()) {
                    items(tables, key = { it.league }) { f ->
                        Pill(f.name, selected = f == filter, outlined = true) {
                            if (f != filter) table = null
                            // Erneut gewählt: zurück zu den Spielen.
                            filter = if (f == filter) SportFilter.All else f
                        }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            when {
                filter is SportFilter.Table -> {
                    Text(
                        (filter as SportFilter.Table).name + " – Tabelle",
                        style = MaterialTheme.typography.titleMedium, color = AyuColors.Accent,
                        modifier = Modifier.padding(bottom = 6.dp),
                    )
                    TableView(table, teams, (filter as SportFilter.Table).league)
                }
                rows == null -> Text("Spiele werden gesucht …", color = AyuColors.TextSecondary, fontSize = 16.sp, modifier = Modifier.padding(top = 12.dp))
                shown.isEmpty() -> EmptyHint(
                    if (filter == SportFilter.Teams && teams.isEmpty()) "Noch keinem Verein gefolgt" else "Gerade keine Spiele im TV-Guide",
                    if (filter == SportFilter.Teams && teams.isEmpty()) "Auf einem Spiel OK gedrückt halten und einen der beiden Vereine wählen."
                    else "Sport erscheint hier, sobald der TV-Guide ihn kennt (Einstellungen → Bedienung → TV-Guide).",
                )
                else -> LazyColumn(
                    modifier = Modifier.fillMaxSize().focusRequester(eventsFocus).restoresFocus(),
                    contentPadding = PaddingValues(bottom = 32.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    fun section(title: String, list: List<SportRow>) {
                        if (list.isEmpty()) return
                        item(key = "h-$title") {
                            Text(title, style = MaterialTheme.typography.titleMedium, color = AyuColors.Accent, modifier = Modifier.padding(top = 12.dp, bottom = 4.dp))
                        }
                        items(list, key = { "${it.event.programme.id}-${it.event.channel.key}" }) { row ->
                            EventRow(row, now, onClick = { watch(row.event.channel, row.event) }, onLongClick = { choosing = row })
                        }
                    }
                    section("● Jetzt live", live)
                    section("Heute", later.filter { it.event.programme.start < tomorrow })
                    section("Morgen", later.filter { it.event.programme.start in tomorrow until tomorrow + DAY })
                    section("Später", later.filter { it.event.programme.start >= tomorrow + DAY })
                }
            }
        }
        choosing?.let { row ->
            val e = row.event
            FollowDialog(
                title = row.headline,
                teams = row.pairing?.let { Teams.ofPairing(it) }.orEmpty(),
                followed = teams,
                channels = listOf(e.channel) + e.alsoOn,
                onPick = { team ->
                    choosing = null
                    if (team in teams) unfollow(team) else follow(team)
                },
                onWatch = { channel ->
                    choosing = null
                    watch(channel, e)
                },
                onDismiss = { choosing = null },
            )
        }
        notice?.let { NoticeBar(it) }
    }
}

private const val DAY = 24 * 3_600_000L
private const val SPORT_REFRESH_MS = 5 * 60_000L

/**
 * Eine Zeile pro Spiel. Markiert (Fokus) klappt sie auf: ganzer Titel, Beschreibung und alle Sender,
 * auf denen es läuft. Laufende Spiele zeigen, wie weit sie sind.
 */
@Composable
private fun EventRow(row: SportRow, now: Long, onClick: () -> Unit, onLongClick: () -> Unit) {
    val e = row.event
    val p = e.programme
    val match = row.match
    val running = p.start <= now && p.stop > now
    var focused by remember { mutableStateOf(false) }
    Surface(
        onClick = onClick,
        onLongClick = onLongClick,
        modifier = Modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused },
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(8.dp)),
        colors = ClickableSurfaceDefaults.colors(containerColor = AyuColors.Surface, focusedContainerColor = AyuColors.AccentSoft),
        border = AyuFocus.border,
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1f),
    ) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.width(110.dp)) {
                Text(
                    if (running) "● LIVE" else formatTime(p.start),
                    color = if (running) AyuColors.Live else AyuColors.TextPrimary,
                    fontSize = 16.sp,
                )
                Text("bis ${formatTime(p.stop)}", color = AyuColors.TextSecondary, fontSize = 12.sp)
            }
            Column(Modifier.weight(1f)) {
                // Fußball mit bekannter Partie: Anzeigetafel (Verein – Wappen – Anstoß – Wappen – Verein).
                val sides = row.sides
                if (sides.size == 2) {
                    Text(
                        row.competition,
                        color = if (focused) Color.White else AyuColors.Accent, fontSize = 11.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    )
                    Row(Modifier.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(sides[0], modifier = Modifier.weight(1f), fontSize = 18.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold, textAlign = androidx.compose.ui.text.style.TextAlign.End, maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = 21.sp)
                        Spacer(Modifier.width(10.dp))
                        Crest(rememberCrest(match?.icon1, sides[0]), sides[0], 40)
                        Box(Modifier.width(92.dp), contentAlignment = Alignment.Center) {
                            Text(
                                // Anstoß laut Spielplan (15:30), nicht Beginn der Übertragung (15:15).
                                formatTime(match?.kickoff ?: p.start),
                                color = AyuColors.TextPrimary,
                                fontSize = 18.sp,
                                fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                            )
                        }
                        Crest(rememberCrest(match?.icon2, sides[1]), sides[1], 40)
                        Spacer(Modifier.width(10.dp))
                        Text(sides[1], modifier = Modifier.weight(1f), fontSize = 18.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = 21.sp)
                    }
                } else {
                    Text(row.headline, fontSize = 16.sp, maxLines = if (focused) 3 else 2, overflow = TextOverflow.Ellipsis)
                }
                if (running) {
                    val done = ((now - p.start).toFloat() / (p.stop - p.start).coerceAtLeast(1)).coerceIn(0f, 1f)
                    Box(Modifier.padding(vertical = 4.dp).fillMaxWidth(0.5f).height(3.dp).background(AyuColors.TextSecondary.copy(alpha = 0.3f), RoundedCornerShape(2.dp))) {
                        Box(Modifier.fillMaxWidth(done).height(3.dp).background(AyuColors.Live, RoundedCornerShape(2.dp)))
                    }
                }
                if (focused) {
                    row.description?.let {
                        Text(it, color = AyuColors.TextSecondary, fontSize = 13.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    }
                    Text(
                        row.channel + if (e.alsoOn.isNotEmpty()) "  ·  auch auf: " + row.alsoOn else "",
                        color = AyuColors.TextSecondary, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    )
                } else {
                    Text(
                        row.channel + if (e.otherChannels > 0) "  ·  auch auf ${e.otherChannels} weiteren" else "",
                        color = AyuColors.TextSecondary, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            ChannelLogo(e.channel.logo, e.channel.name, Modifier.size(width = 64.dp, height = 40.dp))
        }
    }
}

/** Wettbewerb für die Anzeigetafel: Liga laut Spielplan, sonst der Titel ohne „Live:“ und Sportart davor. */
private fun competitionOf(p: de.ayutv.data.db.ProgrammeEntity, match: Match?): String = when (match?.league) {
    "bl1" -> "Bundesliga"
    "bl2" -> "2. Bundesliga"
    "bl3" -> "3. Liga"
    else -> match?.league?.let { de.ayutv.data.sport.IntlScores.NAMES[it] } ?: ProgrammeText.competition(p.title).substringBefore(" – ").substringBefore(" - ").trim()
        .ifEmpty { SportKinds.kind(p.title, p.subtitle, p.category, p.description, "", false).label }
}

/** Wappen: aus dem Spielplan, sonst gemerkt oder (einmal je Verein) nachgeschlagen. */
@Composable
private fun rememberCrest(fromSchedule: String?, team: String): String? {
    val container = LocalContainer.current
    // Erst das gemerkte bzw. nachgeschlagene Wappen (Dienst, aktuell), das aus dem Spielplan nur als Ersatz.
    val crest by androidx.compose.runtime.produceState(container.crests.cached(team) ?: fromSchedule, fromSchedule, team) {
        runCatching { container.crests.of(team) }.getOrNull()?.let { value = it }
    }
    return crest
}

/** Vereinswappen, klein und ohne Rahmen; ohne Bild bleibt der Platz leer. */
@Composable
private fun Crest(url: String?, team: String, size: Int = 26) {
    Box(Modifier.size(size.dp), contentAlignment = Alignment.Center) {
        if (url != null) {
            coil3.compose.AsyncImage(
                model = url, contentDescription = team, modifier = Modifier.size(size.dp),
                contentScale = androidx.compose.ui.layout.ContentScale.Fit,
            )
        }
    }
}

/** Tabelle: Platz, Wappen, Verein, Spiele, S/U/N, Tore, Differenz, Punkte. Gefolgte Vereine hervorgehoben. */
@Composable
private fun TableView(rows: List<de.ayutv.data.sport.LeagueTable.Row>?, followed: Set<String>, league: String) {
    when {
        rows == null -> Text("Tabelle wird geladen …", color = AyuColors.TextSecondary, fontSize = 16.sp, modifier = Modifier.padding(top = 12.dp))
        rows.isEmpty() -> EmptyHint("Keine Tabelle", "OpenLigaDB ist gerade nicht erreichbar. Gleich noch einmal versuchen.")
        else -> LazyColumn(
            modifier = Modifier.fillMaxSize().restoresFocus(),
            contentPadding = PaddingValues(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            item(key = "head") {
                Row(Modifier.padding(horizontal = 14.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    TableCell("#", 36); Spacer(Modifier.width(34.dp)); Text("Verein", color = AyuColors.TextSecondary, fontSize = 13.sp, modifier = Modifier.weight(1f))
                    TableCell("Sp", 44); TableCell("S", 36); TableCell("U", 36); TableCell("N", 36); TableCell("Tore", 76); TableCell("+/-", 52); TableCell("Pkt", 52)
                }
            }
            items(rows, key = { it.team }) { r ->
                val mine = followed.any { Teams.plays(it, r.team, r.short) }
                val zone = when (de.ayutv.data.sport.LeagueTable.zone(league, r.rank, rows.size)) {
                    de.ayutv.data.sport.LeagueTable.Zone.TOP -> Color(0xFF2ECC71)
                    de.ayutv.data.sport.LeagueTable.Zone.PLAYOFF -> Color(0xFFF39C12)
                    de.ayutv.data.sport.LeagueTable.Zone.DOWN -> Color(0xFFE74C3C)
                    null -> Color.Transparent
                }
                Surface(
                    onClick = {},
                    shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(10.dp)),
                    colors = ClickableSurfaceDefaults.colors(
                        containerColor = if (mine) AyuColors.AccentSoft else AyuColors.Surface,
                        focusedContainerColor = AyuColors.SurfaceRaised,
                    ),
                    scale = ClickableSurfaceDefaults.scale(focusedScale = 1.01f),
                ) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.width(4.dp).height(24.dp).background(zone, RoundedCornerShape(2.dp)))
                        Text("${r.rank}", color = Color.White, fontSize = 16.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold, modifier = Modifier.width(32.dp).padding(start = 8.dp))
                        // Erst das gepflegte Wappen (Dienst), das aus der Tabelle (OpenLigaDB) nur als Ersatz.
                        Crest(rememberCrest(null, r.team) ?: de.ayutv.data.sport.LiveScores.crest(r.icon.orEmpty()), r.team, 26)
                        Spacer(Modifier.width(8.dp))
                        Text((if (mine) "★ " else "") + r.team, color = Color.White, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        TableCell("${r.matches}", 44, Color.White); TableCell("${r.won}", 36, Color.White); TableCell("${r.draw}", 36, Color.White); TableCell("${r.lost}", 36, Color.White)
                        TableCell("${r.goals}:${r.against}", 76, Color.White)
                        TableCell(if (r.diff > 0) "+${r.diff}" else "${r.diff}", 52, Color.White)
                        Text("${r.points}", color = AyuColors.Accent, fontSize = 17.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.ExtraBold, modifier = Modifier.width(52.dp), textAlign = androidx.compose.ui.text.style.TextAlign.End)
                    }
                }
            }
        }
    }
}

@Composable
private fun TableCell(text: String, width: Int, color: Color = AyuColors.TextSecondary) {
    Text(text, color = color, fontSize = if (color == Color.White) 15.sp else 13.sp, maxLines = 1, modifier = Modifier.width(width.dp), textAlign = androidx.compose.ui.text.style.TextAlign.End)
}

@Composable
private fun Pill(label: String, selected: Boolean, modifier: Modifier = Modifier, outlined: Boolean = false, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(20.dp)),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (selected) AyuColors.AccentSoft else AyuColors.Surface,
            focusedContainerColor = AyuColors.Accent,
        ),
        // Hervorgehoben (Tabellen): Rahmen in der Akzentfarbe, damit sie neben den Filtern auffallen.
        border = if (outlined) ClickableSurfaceDefaults.border(
            border = androidx.tv.material3.Border(androidx.compose.foundation.BorderStroke(1.5.dp, AyuColors.Accent)),
        ) else ClickableSurfaceDefaults.border(),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.05f),
    ) {
        Text(label, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp), color = Color.White, fontSize = 15.sp, maxLines = 1)
    }
}

/**
 * Auf welchem Sender schauen, welchem der beiden Vereine folgen? (Oder nicht mehr folgen, wenn schon gefolgt.) Eigenes Fenster wie in
 * Live TV: Die Liste dahinter behält ihre Stelle, und das Loslassen der gehaltenen Taste wählt nicht gleich den ersten Punkt.
 */
@Composable
private fun FollowDialog(
    title: String,
    teams: List<String>,
    followed: Set<String>,
    channels: List<de.ayutv.data.db.ChannelEntity>,
    onPick: (String) -> Unit,
    onWatch: (de.ayutv.data.db.ChannelEntity) -> Unit,
    onDismiss: () -> Unit,
) {
    MenuDialog(title, onDismiss) { first ->
        val choice = channels.size > 1
        if (choice) {
            Text("Schauen auf", color = AyuColors.TextSecondary, fontSize = 13.sp)
            channels.forEachIndexed { index, channel ->
                MenuRow("▶ ${channel.name}", if (index == 0) Modifier.focusRequester(first) else Modifier) { onWatch(channel) }
            }
        }
        Text("Verein folgen", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 6.dp))
        Text(
            if (teams.isEmpty()) "Hier ist keine Paarung erkennbar." else "Vor jedem Spiel des Vereins kommt eine Erinnerung, auf welchem Sender es läuft.",
            color = AyuColors.TextSecondary, fontSize = 13.sp,
        )
        teams.forEachIndexed { index, team ->
            MenuRow(
                if (team in followed) "★ $team – nicht mehr folgen" else "☆ $team folgen",
                if (index == 0 && !choice) Modifier.focusRequester(first) else Modifier,
            ) { onPick(team) }
        }
        MenuRow("Abbrechen", if (teams.isEmpty() && !choice) Modifier.focusRequester(first) else Modifier) { onDismiss() }
    }
}
