package de.ayutv.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.offset
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.basicMarquee
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import de.ayutv.data.db.ChannelEntity
import de.ayutv.data.db.ProgrammeEntity
import de.ayutv.data.repo.SyncState
import de.ayutv.ui.theme.AyuColors
import de.ayutv.ui.theme.AyuFocus
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/** Zeile in Senderlisten (Live-TV-Ansicht und Senderliste im Player). */
@Composable
fun ChannelListItem(
    channel: ChannelEntity,
    now: ProgrammeEntity?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    favorite: Boolean = false,
    onLongClick: (() -> Unit)? = null,
    onFocused: (() -> Unit)? = null,
    /** „Jetzt läuft“ wird noch gelesen: Platz dafür freihalten, sonst wächst jede Zeile kurz darauf und die Liste springt. */
    awaitsNow: Boolean = false,
) {
    // Der Fokus wird nur beim Zeichnen gelesen: Beim Blättern ändert sich je Taste nur die Markierung, die Zeilen bauen sich nicht
    // neu auf (vorher setzte jede Taste die Texte zweier Zeilen neu).
    val focused = remember { mutableStateOf(false) }
    // Ausgewählt: zu lange Namen und Sendungstitel laufen durch, statt mit „…“ abgeschnitten zu bleiben. Im Fokus erst, wenn er
    // eine Weile auf der Zeile ruht.
    val rests = remember { mutableStateOf(false) }
    val scope = de.ayutv.ui.components.rememberTaskScope()
    val resting = remember { arrayOfNulls<kotlinx.coroutines.Job>(1) }
    val scroll = rests.value || selected
    val running = if (scroll) Modifier.marqueeWhenLong(initialDelayMs = if (rests.value) 300 else 1_000) else Modifier
    val overflow = if (scroll) TextOverflow.Clip else TextOverflow.Ellipsis
    val label = rememberLabel(now)
    Surface(
        onClick = onClick,
        onLongClick = onLongClick,
        modifier = modifier
            .fillMaxWidth()
            .onFocusChanged {
                if (focused.value != it.isFocused) {
                    focused.value = it.isFocused
                    resting[0]?.cancel()
                    if (it.isFocused) resting[0] = scope.launch { delay(REST_MS); rests.value = true } else rests.value = false
                }
                if (it.isFocused) onFocused?.invoke()
            },
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(8.dp)),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (selected) AyuColors.AccentSoft.copy(alpha = 0.45f) else Color.Transparent,
            focusedContainerColor = AyuColors.AccentSoft,
        ),
        border = AyuFocus.border,
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1f),
    ) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("${channel.number}", color = AyuColors.TextSecondary, fontSize = 14.sp, modifier = Modifier.width(48.dp))
            ChannelLogo(channel.logo, channel.name, Modifier.size(width = 56.dp, height = 36.dp))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        channel.name,
                        color = AyuColors.TextPrimary,
                        fontSize = 16.sp,
                        maxLines = 1,
                        overflow = overflow,
                        modifier = Modifier.weight(1f, fill = false).then(running),
                    )
                    if (favorite) {
                        val accent = AyuColors.Accent
                        androidx.compose.foundation.text.BasicText(
                            "  ★", style = androidx.tv.material3.LocalTextStyle.current.copy(fontSize = 14.sp),
                            color = { if (focused.value) Color.White else accent },
                        )
                    }
                }
                if (now != null) {
                    Text(label?.headline ?: now.title, color = AyuColors.TextSecondary, fontSize = 13.sp, maxLines = 1, overflow = overflow, modifier = running)
                    Spacer(Modifier.height(3.dp))
                    RunningProgress(now)
                } else if (awaitsNow) {
                    Text("", fontSize = 13.sp, maxLines = 1)
                    Spacer(Modifier.height(6.dp))
                }
            }
            // Läuft ein Spiel: die Wappen beider Vereine (wie in der Vorschau), soweit bekannt.
            val sides = label?.teams
            if (sides != null) {
                Spacer(Modifier.width(8.dp))
                TeamCrest(sides[0], 26.dp)
                Spacer(Modifier.width(4.dp))
                TeamCrest(sides[1], 26.dp)
            }
        }
    }
}

/** So lange ruht der Fokus auf einer Zeile, bevor lange Namen durchlaufen. */
private const val REST_MS = 700L

/** Text, der nicht in die Zeile passt, läuft langsam durch (nach einer Sekunde, dann in Schleife mit Pause). */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
fun Modifier.marqueeWhenLong(initialDelayMs: Int = 1_000): Modifier = basicMarquee(
    iterations = Int.MAX_VALUE,
    initialDelayMillis = initialDelayMs,
    repeatDelayMillis = 1_500,
    velocity = 40.dp,
)

/** [action]: kein Gruppeneintrag, sondern ein Knopf (z. B. „Neue Gruppe“): Fokus wählt nichts aus, OK löst [onAction] aus. */
data class CategoryEntry(val id: String?, val label: String, val count: Int?, val removable: Boolean = true, val action: Boolean = false)

/**
 * Linke Kategorienspalte. Die Auswahl folgt dem Fokus (wie bei TiviMate), leicht verzögert,
 * damit schnelles Durchscrollen keine Datenbankabfragen für jede Zwischenstation auslöst.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun CategoryColumn(
    entries: List<CategoryEntry>,
    selected: String?,
    onSelect: (String?) -> Unit,
    modifier: Modifier = Modifier,
    width: Dp = if (isPortrait) 170.dp else 260.dp,
    /** Langes Drücken auf eine echte Gruppe (nicht "Alle"/"Favoriten"), z. B. zum Ausblenden. */
    onLongClick: ((String) -> Unit)? = null,
    onAction: ((String) -> Unit)? = null,
    /** OK und ▶ öffnen die Gruppe (Inhalt statt Gruppenspalte), nach Zurück liegt der Fokus wieder auf ihr. */
    drill: DrillDown,
    /** Rechts steht schon der Inhalt der gewählten Gruppe, nicht mehr der vorige. */
    ready: () -> Boolean,
) {
    val focusSelectedTick = drill.backTick
    val focusedId = remember { mutableStateOf<Any?>(Unset) }
    val listState = androidx.compose.foundation.lazy.rememberLazyListState(
        initialFirstVisibleItemIndex = if (focusSelectedTick > 0) (entries.indexOfFirst { it.id == selected } - 3).coerceAtLeast(0) else 0,
    )
    val selectedFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    LaunchedEffect(focusSelectedTick) {
        if (focusSelectedTick == 0) return@LaunchedEffect
        val index = entries.indexOfFirst { it.id == selected }
        if (index < 0) return@LaunchedEffect
        if (listState.layoutInfo.visibleItemsInfo.none { it.index == index }) listState.scrollToItem((index - 3).coerceAtLeast(0))
        repeat(10) {
            if (selectedFocus.focusNow()) return@LaunchedEffect
            delay(16)
        }
    }
    // Gelesen wird die Auswahl nur hier im Hintergrund, nicht beim Aufbau: Sonst entstünde die ganze Spalte je Taste neu.
    val select = androidx.compose.runtime.rememberUpdatedState(onSelect)
    LaunchedEffect(Unit) {
        androidx.compose.runtime.snapshotFlow { focusedId.value }.collectLatest { id ->
            if (id === Unset) return@collectLatest
            // Schwaches Gerät: etwas länger warten. Die neue Senderliste aufzubauen dauert dort spürbar, das soll nicht mitten in
            // den nächsten Tastendruck fallen.
            delay(if (de.ayutv.ui.UiPerformance.reduced) 350 else 250)
            select.value(id as String?)
        }
    }
    val chosen = androidx.compose.runtime.rememberUpdatedState(selected)
    LazyColumn(
        state = listState,
        modifier = modifier.width(width).fillMaxHeight()
            .onFocusChanged { if (!it.hasFocus) drill.stay() }
            .opensFocusedGroup {
                val id = focusedId.value
                val open = id !== Unset && (id != chosen.value || !ready())
                if (open) {
                    select.value(id as String?)
                    drill.enter()
                }
                open
            }
            // Aus der Seitenleiste zur gewählten Gruppe, nicht zu der auf gleicher Höhe (die sonst gleich gewählt wäre).
            .keepVerticalFocus().restoresFocus(selectedFocus),
        contentPadding = PaddingValues(vertical = 24.dp, horizontal = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        items(entries, key = { it.id ?: "\u0000all" }) { entry ->
            val id = entry.id
            var focused by remember { mutableStateOf(false) }
            Surface(
                onClick = {
                    if (entry.action && id != null) onAction?.invoke(id)
                    else {
                        onSelect(entry.id)
                        drill.enter()
                    }
                },
                onLongClick = if (onLongClick != null && id != null && entry.removable) ({ onLongClick(id) }) else null,
                modifier = Modifier.fillMaxWidth()
                    .then(if (entry.id == selected && !entry.action) Modifier.focusRequester(selectedFocus) else Modifier)
                    .onFocusChanged {
                        focused = it.isFocused
                        if (it.isFocused) drill.stay()
                        if (it.isFocused && !entry.action) focusedId.value = entry.id
                    },
                shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(8.dp)),
                colors = ClickableSurfaceDefaults.colors(
                    containerColor = if (entry.id == selected) AyuColors.SurfaceRaised else Color.Transparent,
                    focusedContainerColor = AyuColors.AccentSoft,
                ),
                border = AyuFocus.border,
                scale = ClickableSurfaceDefaults.scale(focusedScale = 1f),
            ) {
                Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        entry.label,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        // Gewählt und im Fokus: weiß. Die Akzentfarbe auf ihrer eigenen dunklen Stufe war kaum zu lesen (rot auf rot).
                        color = if (focused) Color.White else if (entry.id == selected) AyuColors.Accent else AyuColors.TextPrimary,
                        fontSize = 15.sp,
                    )
                    entry.count?.let { Text("$it", color = AyuColors.TextSecondary, fontSize = 13.sp) }
                }
            }
        }
    }
}

private object Unset

@Composable
fun SyncBanner(state: SyncState, modifier: Modifier = Modifier) {
    val (text, color) = when (state) {
        SyncState.Idle -> return
        is SyncState.Running -> state.message to AyuColors.Accent
        is SyncState.Failed -> state.message to AyuColors.Live
    }
    Text(text, color = color, style = MaterialTheme.typography.bodySmall, modifier = modifier, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

/** Aktualisiert sich jede Minute, damit Fortschrittsbalken und "Jetzt läuft" aktuell bleiben. */
@Composable
fun rememberMinuteTicker(): State<Long> = produceState(System.currentTimeMillis()) {
    while (true) {
        delay(60_000 - System.currentTimeMillis() % 60_000)
        value = System.currentTimeMillis()
    }
}

/** Kurzer Hinweis am unteren Bildrand, z. B. nach dem Ausblenden einer Gruppe. */
private val ROW_EDGE = 16.dp

/** Innenabstand für Reihen mit Bildern, immer zusammen mit [rowEdge]. */
val RowPadding = PaddingValues(horizontal = 4.dp + ROW_EDGE, vertical = 6.dp)

/**
 * Reihe mit Bildern und [RowPadding]: Sie ragt links und rechts etwas über ihren Platz hinaus. So steht das erste Bild unter der Überschrift
 * wie bisher, und sein Rand wird nicht mehr abgeschnitten, wenn es gewählt und damit ein Zehntel größer ist.
 */
fun Modifier.rowEdge(): Modifier = layout { measurable, constraints ->
    val edge = ROW_EDGE.roundToPx()
    val row = measurable.measure(constraints.offset(horizontal = 2 * edge))
    layout((row.width - 2 * edge).coerceAtLeast(0), row.height) { row.place(-edge, 0) }
}

@Composable
fun NoticeBar(text: String) {
    Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.BottomCenter) {
        Text(
            text,
            color = AyuColors.TextPrimary,
            fontSize = 14.sp,
            modifier = Modifier
                .background(AyuColors.SurfaceRaised, RoundedCornerShape(10.dp))
                .padding(horizontal = 20.dp, vertical = 12.dp),
        )
    }
}

/**
 * Fertige Texte einer Sendung ([de.ayutv.data.parse.ProgrammeLabels]). Fast immer sind sie schon vorbereitet; sonst entstehen sie im
 * Hintergrund (null, bis sie da sind) – nie hier im Hauptthread.
 */
@Composable
fun rememberLabel(p: ProgrammeEntity?): de.ayutv.data.parse.ProgrammeLabel? {
    val label = remember(p) { mutableStateOf(p?.let { de.ayutv.data.parse.ProgrammeLabels.cached(it) }) }
    if (p != null && label.value == null) LaunchedEffect(p) {
        label.value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { de.ayutv.data.parse.ProgrammeLabels.of(p) }
    }
    return label.value
}

/** Vereinswappen: gemerkt oder (einmal je Verein) nachgeschlagen; ohne Bild bleibt der Platz leer. */
@Composable
fun TeamCrest(team: String, size: Dp) {
    val container = de.ayutv.ui.LocalContainer.current
    var url by remember(team) { mutableStateOf(container.crests.cached(team)) }
    if (url == null) LaunchedEffect(team) { url = runCatching { container.crests.of(team) }.getOrNull() }
    androidx.compose.foundation.layout.Box(Modifier.size(size), contentAlignment = Alignment.Center) {
        url?.let {
            coil3.compose.AsyncImage(
                model = it, contentDescription = team, modifier = Modifier.size(size),
                contentScale = androidx.compose.ui.layout.ContentScale.Fit,
            )
        }
    }
}
