package de.ayutv.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.tv.material3.Text
import de.ayutv.ui.LocalContainer
import de.ayutv.ui.components.formatTime
import de.ayutv.ui.theme.AyuColors
import kotlinx.coroutines.delay

/** Letzte Bedienung (Fernbedienung) und ob der Ruhebildschirm gerade zu sehen ist. [waitMs]: so lange ohne Taste, bis er erscheint. */
class Idle(@Volatile var waitMs: Long = IDLE_MS) {
    /**
     * Zeit der letzten Taste. Bewusst kein Compose-Zustand: Jede Taste (gedrückt, losgelassen, gehalten) setzte ihn neu, der
     * Ruhebildschirm wurde neu aufgebaut und begann seine Wartezeit von vorn – bei jedem Fokuswechsel in den Menüs.
     * Die Wartezeit liest ihn stattdessen, wenn sie abläuft. Zeit seit dem Einschalten, nicht die Uhr: Die stellt sich nach
     * dem Start des Geräts oft erst noch, und der Ruhebildschirm käme sofort oder nie.
     */
    @Volatile var lastInput = android.os.SystemClock.elapsedRealtime()
        private set
    var showing by mutableStateOf(false)
    /** Die Taste, die den Ruhebildschirm beendet hat, soll auch beim Loslassen nichts auslösen. */
    var swallowUntilUp = false

    /** Taste gedrückt: merken. Liefert true, wenn damit der Ruhebildschirm endet (Taste nicht weitergeben). */
    fun touch(): Boolean {
        lastInput = android.os.SystemClock.elapsedRealtime()
        if (!showing) return false
        showing = false
        return true
    }

    internal companion object {
        /** Nur für Tests: Der Emulator meldet einen Touchscreen, dort gibt es sonst keinen Ruhebildschirm. */
        @Volatile var onTouchForTest = false
    }
}

/** Nach so langer Zeit ohne Taste erscheint der Ruhebildschirm. */
private const val IDLE_MS = 3 * 60_000L

/**
 * Ruhebildschirm im Menü: große Uhr mit Datum und dahinter langsam wechselnd Poster aus „Neue Filme“. Die Uhr wandert
 * jede Minute ein Stück (kein Einbrennen). Nur im Menü – der Player hält
 * den Bildschirm selbst an. Eine Taste beendet ihn.
 */
@Composable
fun AmbientScreen(idle: Idle) {
    val container = LocalContainer.current
    val settings by container.settings.settings.collectAsStateWithLifecycle(initialValue = container.settings.latest)
    val enabled = settings?.ambient == true
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(enabled, idle.showing, lifecycle) {
        if (!enabled) { idle.showing = false; return@LaunchedEffect }
        if (idle.showing) return@LaunchedEffect
        // Nur, solange die Menüs vorn sind: Hinter dem Player lief die Zeit weiter, und nach drei Minuten Film ging er dort unsichtbar an.
        // Mit Zurück sah man ihn dann, bis die Menüs vorn waren („kurz der Sperrbildschirm“, Meldung vom 25.12.), und der Stick baute
        // die Oberfläche zweimal auf.
        lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) {
            // Warten, bis [Idle.waitMs] lang keine Taste kam; jede Taste dazwischen schiebt das Ende hinaus.
            while (true) {
                val left = idle.lastInput + idle.waitMs - android.os.SystemClock.elapsedRealtime()
                if (left <= 0) break
                delay(left)
            }
            idle.showing = true
        }
    }
    if (!idle.showing) return

    val movies by container.content.recentMovies.collectAsStateWithLifecycle(container.content.recentMovies.now.orEmpty())
    val posters = remember(movies) { movies.mapNotNull { it.poster?.takeIf(String::isNotBlank) }.take(12) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    // Nur die Uhr: keine Abfragen im Netz, auch wenn der Ruhebildschirm stundenlang steht.
    LaunchedEffect(Unit) {
        while (true) {
            now = System.currentTimeMillis()
            delay(30_000)
        }
    }
    val minute = now / 60_000
    // Langsames Wandern über den Bildschirm (8 Stellen, je eine Minute).
    val spots = listOf(0 to 0, 60 to 30, 120 to 60, 60 to 90, 0 to 60, -60 to 30, -120 to 0, -60 to -30)
    val (dx, dy) = spots[(minute % spots.size).toInt()]
    val poster = posters.takeIf { it.isNotEmpty() }?.let { it[((now / 20_000) % it.size).toInt()] }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        poster?.let { url ->
            val context = coil3.compose.LocalPlatformContext.current
            val request = remember(url) { coil3.request.ImageRequest.Builder(context).data(url).size(640, 960).build() }
            coil3.compose.AsyncImage(
                model = request, contentDescription = null, contentScale = ContentScale.Crop,
                alpha = 0.35f,
                modifier = Modifier.align(Alignment.CenterEnd).width(520.dp).fillMaxSize(),
            )
            Box(
                Modifier.fillMaxSize().background(
                    Brush.horizontalGradient(0.35f to Color.Black, 1f to Color.Transparent),
                ),
            )
        }
        Column(
            Modifier.align(Alignment.CenterStart).padding(start = 120.dp).offset(dx.dp, dy.dp),
        ) {
            Text(formatTime(now), color = Color.White, fontSize = 120.sp, fontWeight = FontWeight.Light)
            Text(
                java.text.SimpleDateFormat("EEEE, d. MMMM", java.util.Locale.GERMAN).format(java.util.Date(now)),
                color = Color.White.copy(alpha = 0.7f), fontSize = 26.sp,
            )
        }
        Text(
            "Beliebige Taste: zurück",
            color = Color.White.copy(alpha = 0.35f), fontSize = 14.sp,
            modifier = Modifier.align(Alignment.BottomStart).padding(start = 120.dp, bottom = 40.dp),
        )
    }
}
