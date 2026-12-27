package de.ayutv.desktop.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

/** Letzte Bedienung und ob der Ruhebildschirm gerade zu sehen ist. [waitMs]: so lange ohne Taste und Maus, bis er erscheint. */
class Idle(private val waitMs: Long = 3 * 60_000L) {
    @Volatile private var last = System.nanoTime()
    var showing by mutableStateOf(false)
    /** Die Taste, die ihn beendet hat, soll auch beim Loslassen nichts auslösen. */
    private var swallow = false

    /** Taste, Klick oder Mausbewegung. true: Damit endet der Ruhebildschirm (nicht weitergeben). */
    fun touch(): Boolean {
        last = System.nanoTime()
        if (!showing) return false
        showing = false
        return true
    }

    fun leftMs(): Long = waitMs - (System.nanoTime() - last) / 1_000_000

    /** Ganz außen: sieht jede Eingabe zuerst. */
    fun watch(modifier: Modifier): Modifier = modifier
        .onPreviewKeyEvent { e ->
            when {
                e.type == KeyEventType.KeyDown && touch() -> { swallow = true; true }
                swallow -> { if (e.type == KeyEventType.KeyUp) swallow = false; true }
                else -> false
            }
        }
        .onPointerEvent(PointerEventType.Move, PointerEventPass.Initial) { touch() }
        .onPointerEvent(PointerEventType.Scroll, PointerEventPass.Initial) { touch() }
        .onPointerEvent(PointerEventType.Press, PointerEventPass.Initial) { e -> if (touch()) e.changes.forEach { it.consume() } }
}

/**
 * Ruhebildschirm im Menü, wie auf dem Fire TV: große Uhr mit Datum, dahinter langsam wechselnd Poster der neuen Filme. Die Uhr wandert
 * jede Minute ein Stück (kein Einbrennen). Nur in den Menüs, nie über einem Video.
 */
@Composable
fun AmbientScreen(app: AppState, idle: Idle, inMenus: Boolean) {
    val user by app.store.user.collectAsState()
    LaunchedEffect(user.ambient, inMenus, idle.showing) {
        if (!user.ambient || !inMenus) { idle.showing = false; return@LaunchedEffect }
        if (idle.showing) return@LaunchedEffect
        // Die Zeit vor einem Film zählt nicht mit.
        idle.touch()
        while (true) {
            val left = idle.leftMs()
            if (left <= 0) break
            delay(left)
        }
        idle.showing = true
    }
    if (!idle.showing) return
    val content by app.store.content.collectAsState()
    val posters = remember(content) { app.store.movies().sortedByDescending { it.added }.mapNotNull { it.poster?.takeIf(String::isNotBlank) }.take(12) }
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = System.currentTimeMillis()
            delay(20_000)
        }
    }
    val spots = listOf(0 to 0, 60 to 30, 120 to 60, 60 to 90, 0 to 60, -60 to 30, -120 to 0, -60 to -30)
    val (dx, dy) = spots[(now / 60_000 % spots.size).toInt()]
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        rememberImage(posters.takeIf { it.isNotEmpty() }?.let { it[(now / 20_000 % it.size).toInt()] })?.let { poster ->
            Image(poster, null, Modifier.align(Alignment.CenterEnd).width(520.dp).fillMaxHeight(), contentScale = ContentScale.Crop, alpha = 0.35f)
            Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(0.35f to Color.Black, 1f to Color.Transparent)))
        }
        Column(Modifier.align(Alignment.CenterStart).padding(start = 120.dp).offset(dx.dp, dy.dp)) {
            Label(clock(now), Type.display.copy(color = Color.White, fontSize = 120.sp, fontWeight = FontWeight.Normal))
            Label(longDate(now), Type.body.copy(color = Color.White.copy(alpha = 0.7f), fontSize = 26.sp))
        }
        Label("Beliebige Taste: zurück", Type.small.copy(color = Color.White.copy(alpha = 0.35f), fontSize = 14.sp), Modifier.align(Alignment.BottomStart).padding(start = 120.dp, bottom = 40.dp))
    }
}

/** „Samstag, 26. Dezember“. */
fun longDate(at: Long): String =
    java.time.format.DateTimeFormatter.ofPattern("EEEE, d. MMMM", java.util.Locale.GERMAN).format(java.time.Instant.ofEpochMilli(at).atZone(java.time.ZoneId.systemDefault()))
