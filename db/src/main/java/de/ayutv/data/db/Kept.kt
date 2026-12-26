package de.ayutv.data.db

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.AbstractFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Zählt mit, wie oft sich jede Tabelle der Datenbank geändert hat. So weiß [Kept], ob das Gelesene noch gilt. */
class TableChanges {
    /** null, solange die Beobachtung nicht steht: Bis dahin ginge eine Änderung unbemerkt vorbei. */
    private val counts = MutableStateFlow<Map<String, Int>?>(null)

    /** Zählt mit, bis die Aufgabe endet. [changed]: die Tabellen, an denen sich etwas geändert hat; zu Beginn einmal alle. */
    suspend fun watch(changed: Flow<Set<String>>) = changed.collect { tables -> counts.update { it.orEmpty().plusOne(tables) } }

    /**
     * Gerade selbst etwas geändert (nach dem Ende der Transaktion): sofort mitzählen. Die Datenbank meldet es erst einen Augenblick später –
     * wer gleich danach liest, bekäme sonst noch den Stand davor.
     */
    fun touch(vararg tables: String) = counts.update { it?.plusOne(tables.asList()) }

    internal fun stamp(tables: Array<out String>): Int? = counts.value?.sum(tables)

    internal fun stamps(tables: Array<out String>): Flow<Int> = counts.filterNotNull().map { it.sum(tables) }.distinctUntilChanged()

    private fun Map<String, Int>.plusOne(tables: Collection<String>) = this + tables.associateWith { (this[it] ?: 0) + 1 }
    private fun Map<String, Int>.sum(tables: Array<out String>) = tables.sumOf { this[it] ?: 0 }
}

/**
 * Eine Liste aus der Datenbank, die im Speicher bleibt, bis sich an ihren [tables] etwas ändert. Bis 0.75.0 las jede Seite bei jedem Öffnen
 * alles neu: So lange blieb sie leer, und das Entschlüsseln und Sortieren bremste daneben das Menü.
 *
 * Wer sammelt, bekommt sofort den gültigen Stand und danach jeden neuen.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Kept<T : Any>(private val changes: TableChanges, private vararg val tables: String, private val read: suspend () -> T) : AbstractFlow<T>() {
    private class Value<T>(val stamp: Int, val value: T, val readAt: Long)
    @Volatile private var last: Value<T>? = null
    private val reading = Mutex()

    /** Der Stand, wenn er schon gelesen ist und noch gilt (für das erste Bild einer Seite); sonst null. */
    val now: T? get() = last?.takeIf { it.stamp == changes.stamp(tables) }?.value

    /**
     * Der gültige Stand, frühestens zur Uhrzeit [time] gelesen – für Listen, die auch davon abhängen, wie spät es ist. Bis er da ist, bleibt
     * [now] der bisherige.
     */
    suspend fun since(time: Long): T = value(changes.stamps(tables).first(), time)

    /** Speicher freigeben: Beim nächsten Mal wird neu gelesen. */
    fun forget() { last = null }

    override suspend fun collectSafely(collector: FlowCollector<T>) = changes.stamps(tables).collect { stamp ->
        val began = System.nanoTime()
        collector.emit(value(stamp))
        // Trägt ein Abgleich Zeile um Zeile ein, ändert sich die Liste ständig. Dazwischen Pausen, je länger das Lesen dauert: Sonst liefe
        // auf dem Stick neben dem Menü ohne Unterlass dieselbe Abfrage.
        delay(((System.nanoTime() - began) / 1_000_000 * REST).coerceAtMost(LONGEST_REST_MS))
    }

    private suspend fun value(stamp: Int, since: Long? = null): T = valid(stamp, since) ?: reading.withLock {
        // Schließt sich die Seite währenddessen, wird trotzdem zu Ende gelesen: Beim nächsten Öffnen ist die Liste dann da.
        valid(stamp, since) ?: withContext(NonCancellable) {
            val at = maxOf(stamp, changes.stamp(tables) ?: stamp)
            val time = System.currentTimeMillis()
            read().also { last = Value(at, it, time) }
        }
    }

    // „Aus der Zukunft“ gelesen heißt: Die Uhr des Geräts wurde inzwischen gestellt.
    private fun valid(stamp: Int, since: Long?): T? =
        last?.takeIf { it.stamp >= stamp && (since == null || it.readAt in since..System.currentTimeMillis()) }?.value

    private companion object {
        const val REST = 4
        const val LONGEST_REST_MS = 2_000L
    }
}

/** Je Name eine Liste; die zuletzt gezeigten [max] bleiben im Speicher. */
class KeptGroups<T : Any>(private val max: Int, private val create: (String) -> Kept<T>) {
    private val groups = object : LinkedHashMap<String, Kept<T>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Kept<T>>) = size > max
    }

    @Synchronized operator fun get(name: String): Kept<T> = groups.getOrPut(name) { create(name) }

    @Synchronized fun forget() = groups.clear()
}
