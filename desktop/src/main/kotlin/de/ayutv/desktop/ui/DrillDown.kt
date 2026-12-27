package de.ayutv.desktop.ui

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import kotlinx.coroutines.delay

/**
 * Zwei Ebenen, Bereiche → Inhalt, wie in der Android-App: Geht man mit Tastatur oder Fernbedienung in den Inhalt, verschwindet die linke
 * Spalte. Zurück (oder ◀ am linken Rand) holt sie wieder, mit dem Fokus auf dem geöffneten Bereich. Mit der Maus bleibt sie stehen.
 */
@Stable
class DrillDown {
    var isOpen by mutableStateOf(false)
        private set
    /** Zählt jedes Zurück: Die Spalte setzt dann den Fokus auf den gewählten Bereich. */
    var backTick by mutableIntStateOf(0)
        private set
    internal var enterTick by mutableIntStateOf(0)
        private set
    /** Bis wann ein OK noch in den Inhalt führt. */
    internal var enterUntil = 0L

    fun close() {
        if (!isOpen) return
        isOpen = false
        backTick++
    }

    /** OK oder ▶ auf einem Bereich: in den Inhalt wechseln. Mit der Maus steht er schon da. */
    fun enter() {
        if (Pointing.mouse) return
        enterUntil = System.currentTimeMillis() + 2_000
        enterTick++
    }

    /** Der Fokus ist inzwischen woanders: Das frühere OK gilt nicht mehr. */
    fun stay() { enterUntil = 0L }

    internal fun opened() { isOpen = true }
}

@Composable
fun rememberDrillDown(): DrillDown = remember { DrillDown() }

/** Für den Inhalt: Bekommt er über Tasten den Fokus, gilt er als geöffnet. ◀ hinaus führt zurück zur linken Spalte statt in die Seitenleiste. */
@Composable
fun Modifier.drillContent(app: AppState, state: DrillDown): Modifier {
    BackHandler(app, enabled = state.isOpen) { state.close() }
    val focus = LocalFocusManager.current
    LaunchedEffect(state.enterTick) {
        while (System.currentTimeMillis() < state.enterUntil && !state.isOpen) {
            // Ein Bild abwarten: Erst mit ihm stehen die neuen Zeilen da.
            withFrameNanos {}
            if (state.isOpen || focus.moveFocus(FocusDirection.Right)) break
            delay(50)
        }
        state.enterUntil = 0L
    }
    return this
        .onFocusChanged { if (it.hasFocus && !Pointing.mouse) state.opened() }
        .focusProperties {
            onExit = {
                if (requestedFocusDirection == FocusDirection.Left && state.isOpen) {
                    cancelFocusChange()
                    state.close()
                }
            }
        }
        .focusGroup()
}

/** Für die linke Spalte: ▶ öffnet den Bereich, auf dem der Fokus steht, auch bevor er nach kurzem Verweilen gewählt ist. */
fun Modifier.opensFocusedGroup(openFocused: () -> Boolean): Modifier =
    onKeyEvent { it.type == KeyEventType.KeyDown && it.key == Key.DirectionRight && openFocused() }

/** ▲/▼ am Anfang oder Ende einer Liste bleiben in ihr, statt schräg daneben weiterzugehen. */
fun Modifier.keepVerticalFocus(): Modifier = this
    .focusProperties {
        onExit = { if (requestedFocusDirection == FocusDirection.Up || requestedFocusDirection == FocusDirection.Down) cancelFocusChange() }
    }
    .focusGroup()

/** Klick auf eine Überschrift mit „‹“ führt zurück. */
fun Modifier.tapToGoBack(onBack: (() -> Unit)?): Modifier =
    if (onBack == null) this
    else this.pointerHoverIcon(PointerIcon.Hand).pointerInput(onBack) { detectTapGestures { onBack() } }
