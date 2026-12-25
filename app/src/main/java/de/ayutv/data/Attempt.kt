package de.ayutv.data

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Wie [runCatching], nur für Aufgaben, die abgebrochen werden können (andere Sprache gewählt, Seite verlassen): Ein Abbruch
 * ist kein Fehlschlag. [runCatching] fängt ihn mit – die abgebrochene Aufgabe lief danach weiter, meldete „Suche
 * fehlgeschlagen“ und überschrieb, was die neue schon zeigte. Eine abgelaufene Wartezeit ([kotlinx.coroutines.withTimeout])
 * im Inneren bleibt ein gewöhnlicher Fehlschlag.
 */
suspend inline fun <T> attempt(block: () -> T): Result<T> {
    val result = runCatching(block)
    currentCoroutineContext().ensureActive()
    return result
}

/**
 * Für alles, was der Nutzer ändert (Favorit, Gruppe, Einstellung, Löschen): Einmal begonnen, wird es zu Ende geschrieben, auch wenn
 * er die Seite gleich danach verlässt. Mit ihr endete sonst auch die Aufgabe: War die Datenbank gerade beschäftigt (Abgleich der
 * Filme), ging der Favorit verloren, und eine halb gespeicherte Reihenfolge blieb halb.
 */
suspend fun <T> toTheEnd(block: suspend () -> T): T = withContext(NonCancellable) { block() }
