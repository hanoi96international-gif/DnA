package de.ayutv.ui.components

import androidx.compose.foundation.focusGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import kotlinx.coroutines.delay

/**
 * ▲/▼ am Anfang oder Ende einer Liste bleiben in ihr. Ohne das sucht Compose den nächsten Eintrag schräg
 * daneben: am Ende der Einstellungen etwa einen Bereich der linken Spalte (der beim Fokussieren sofort
 * umschaltet) oder die Seitenleiste. Zur Seite (◀/▶) geht es wie gewohnt hinaus.
 */
@OptIn(ExperimentalComposeUiApi::class)
fun Modifier.keepVerticalFocus(): Modifier = this
    .focusProperties {
        onExit = {
            if (requestedFocusDirection == FocusDirection.Up || requestedFocusDirection == FocusDirection.Down) cancelFocusChange()
        }
    }
    // Eigene Gruppe außen herum, damit ein focusRestorer innen sein eigenes onExit behält.
    .focusGroup()

/**
 * In diese Liste hinein: zum zuletzt gewählten Eintrag, sonst zum ersten oben. Ohne Angabe nimmt Compose den, der zufällig auf der
 * Höhe des vorigen Knopfes liegt – von der achten Gruppe aus also einen Sender mitten in der Liste.
 */
@Composable
fun Modifier.entersAtTop(): Modifier {
    val list = remember { FocusRequester() }
    return this.restoresFocus(list).focusRequester(list)
}

/**
 * Fokus auf dieses Element setzen; true nur, wenn er danach wirklich dort liegt. `requestFocus()` meldet ein Ziel, das
 * noch nicht auf dem Bildschirm ist, inzwischen nur noch im Protokoll und wirft nichts mehr: Alle „versuche es, bis es
 * klappt“-Schleifen hielten deshalb schon den ersten Versuch für gelungen, und der Fokus blieb irgendwo anders.
 *
 * Genau dorthin: Listen mit [restoresFocus] lenken sonst auch diesen Weg zu ihrem ersten oder zuletzt gewählten Eintrag um. In 0.75.1
 * führte Zurück aus einem Film so an den Anfang der Liste statt zu seinem Poster.
 */
fun FocusRequester.focusNow(): Boolean = FocusRescue.exactly { runCatching { requestFocus(FocusDirection.Enter) }.getOrDefault(false) }

/**
 * Fokus setzen, sobald das Element da ist: erst im Takt der Bilder, danach noch einige Sekunden in größeren Abständen. Für Fenster
 * über dem laufenden Bild (Senderliste, Menü): Gehen sie auf, während der Player noch startet, kommt die Zeile später als nach
 * einer Drittelsekunde – ohne Fokus gingen alle Tasten ins Leere.
 */
suspend fun FocusRequester.focusSoon(): Boolean {
    repeat(20) {
        if (focusNow()) return true
        delay(16)
    }
    repeat(50) {
        if (focusNow()) return true
        delay(100)
    }
    return false
}
