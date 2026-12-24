package de.ayutv.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import de.ayutv.guarded
import kotlinx.coroutines.CoroutineScope

/** Für alles, was ein Knopfdruck auslöst: Scheitert es (Speicher voll, Datenbank belegt), bleibt die Seite stehen, statt dass die App endet. */
@Composable
fun rememberTaskScope(): CoroutineScope {
    val scope = rememberCoroutineScope()
    return remember(scope) { scope.guarded() }
}
