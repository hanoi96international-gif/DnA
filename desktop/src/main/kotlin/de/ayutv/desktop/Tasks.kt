package de.ayutv.desktop

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob

/**
 * Scheitert eine Aufgabe neben der Oberfläche, endet nur sie, und das Protokoll nennt den Grund. Vorher riss sie alle anderen mit
 * (Aktualisieren, Aufnahmen, Erinnerungen, Abgleich), und das Fenster blieb stehen. Endet mit dem ursprünglichen Bereich.
 */
fun CoroutineScope.guarded(): CoroutineScope = CoroutineScope(
    coroutineContext + SupervisorJob(coroutineContext[Job]) +
        CoroutineExceptionHandler { _, error -> Log.error("Aufgabe im Hintergrund fehlgeschlagen", error) },
)
