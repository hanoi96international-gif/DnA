package de.ayutv.ui.components

import android.graphics.Rect
import android.os.SystemClock
import android.view.View
import androidx.compose.foundation.focusGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.getAllSemanticsNodes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.hypot

/**
 * Hält den Fokus auf der Seite, wenn das gewählte Element verschwindet: gelöscht, ausgeblendet, Sendung zu Ende, Liste neu geladen. Compose
 * nimmt ihn dann ganz weg, und Android setzt ihn auf das erste Element des Fensters: „Start“ in der Seitenleiste oder die oberste Gruppe,
 * die damit auch gleich gewählt wäre. Hier geht es mit dem weiter, was jetzt an seiner Stelle steht, sonst mit dem nächstgelegenen.
 */
@Stable
class FocusRescue internal constructor(
    private val view: View,
    private val scope: CoroutineScope,
    /** Auf der Seite gibt es nichts mehr zu wählen. */
    private val toSideBar: () -> Unit,
) {
    /** Welche Seite gerade zu sehen ist. */
    internal var page: Any? = null
    private var pageHasFocus = false

    /** Zuletzt lag der Fokus auf der Seite, nicht in der Leiste. */
    private var onPage = false

    /** Wo das gewählte Element lag und auf welcher Seite, gemessen bei jeder Taste: Ist es erst weg, ist es dafür zu spät. */
    private val seen = Rect()
    private var seenOn: Any? = null
    private var search: Job? = null

    /** Um Seite und Leiste herum. */
    @OptIn(ExperimentalComposeUiApi::class)
    val window: Modifier = Modifier
        .onPreviewKeyEvent {
            if (pageHasFocus) {
                view.getFocusedRect(seen)
                seenOn = page
            }
            false
        }
        // Nach unten sucht nur Android, wenn nichts mehr gewählt ist. Setzt die App selbst einen Fokus, ist es ein anderer Weg.
        .focusProperties { onEnter = { if (requestedFocusDirection == FocusDirection.Down && !searching && isLost()) cancelFocusChange() } }
        .focusGroup()

    /** Um die Seite allein. */
    val content: Modifier = Modifier.onFocusChanged {
        pageHasFocus = it.hasFocus
        if (it.hasFocus) onPage = true
    }

    /** Der Fokus kam in die Leiste. */
    internal fun left() { onPage = false }

    private fun isLost(): Boolean {
        if (search?.isActive == true) return true
        if (!onPage || seenOn == null || seenOn != page) return false
        search = scope.launch {
            val until = SystemClock.uptimeMillis() + LONGEST_MS
            do {
                // Die Seite muss erst neu angeordnet sein. Setzt sie den Fokus selbst (nach „Zurück“, auf einer Unterseite), bleibt es dabei.
                repeat(3) {
                    withFrameNanos {}
                    if (pageHasFocus) return@launch
                }
                if (toNearest()) return@launch
                delay(50)
            } while (SystemClock.uptimeMillis() < until)
            toSideBar()
        }
        return true
    }

    /** Die Leiste lehnt in dieser Zeit ab, dann kommt das nächste an die Reihe. */
    private fun toNearest(): Boolean {
        val root = view as? RootForTest ?: return false
        searching = true
        try {
            return root.semanticsOwner.getAllSemanticsNodes(mergingEnabled = true)
                .filter { SemanticsActions.RequestFocus in it.config && !it.boundsInRoot.isEmpty }
                .sortedBy(::distance)
                .any { it.config[SemanticsActions.RequestFocus].action?.invoke() == true }
        } finally {
            searching = false
        }
    }

    /** Vor allem zählt die Lücke zwischen den Rändern: Der Nachbar in der Reihe ist näher als die Kachel darunter. */
    private fun distance(node: SemanticsNode): Float {
        val it = node.boundsInRoot
        val gap = hypot(maxOf(seen.left - it.right, it.left - seen.right, 0f), maxOf(seen.top - it.bottom, it.top - seen.bottom, 0f))
        return gap * 100 + hypot(it.center.x - seen.exactCenterX(), it.center.y - seen.exactCenterY())
    }

    internal companion object {
        /** Gerade wird der nächstgelegene Platz gesucht (nur Hauptthread). */
        var searching = false
            private set

        /** Der Fokus soll genau auf ein bestimmtes Element ([focusNow], nur Hauptthread). */
        private var exact = false

        /** Beim Betreten einer Liste darf [restoresFocus] woandershin führen. */
        val mayRedirect get() = !searching && !exact

        fun exactly(request: () -> Boolean): Boolean {
            exact = true
            try {
                return request()
            } finally {
                exact = false
            }
        }

        const val LONGEST_MS = 800L
    }
}

@Composable
fun rememberFocusRescue(page: Any, toSideBar: () -> Unit): FocusRescue {
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val empty by rememberUpdatedState(toSideBar)
    val rescue = remember(view) { FocusRescue(view, scope) { empty() } }
    SideEffect { rescue.page = page }
    return rescue
}

/**
 * Wie [focusRestorer]: beim Betreten zum zuletzt gewählten Eintrag, sonst zu [fallback]. Nur wer genau einen Eintrag meint ([focusNow]
 * und die Suche von [FocusRescue]), kommt bei diesem an.
 */
@OptIn(ExperimentalComposeUiApi::class)
fun Modifier.restoresFocus(fallback: FocusRequester = FocusRequester.Default): Modifier = this
    .focusProperties {
        val restore = onEnter
        onEnter = { if (FocusRescue.mayRedirect) restore() }
    }
    .focusRestorer(fallback)
