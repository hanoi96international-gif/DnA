package de.ayutv.data

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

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
