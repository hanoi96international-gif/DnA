package de.ayutv.player

/**
 * Warteschlange der Ton-Pakete für die Auswertung nebenbei ([AudioAhead]). Beim Einschalten kommt zuerst, was der Player schon geladen
 * hat ([catchUp]), danach das neu Gelesene ([offer]) – in Filmreihenfolge, sonst setzte der Decoder bei jedem Paket neu an.
 */
internal class SoundQueue<T>(private val capacity: Int, private val catchUpCapacity: Int, private val timeUs: (T) -> Long) {
    private val lock = Object()
    private val items = ArrayDeque<T>()
    /** Der geladene Vorrat wird noch abgearbeitet: So lange darf mehr warten, damit der Lade-Thread nicht aufgehalten wird. */
    private var catchingUp = false

    val size: Int get() = synchronized(lock) { items.size }

    /** Neu gelesenes Paket. Ist die Schlange voll, höchstens [waitMs] warten; false = kein Platz, verworfen. */
    fun offer(item: T, waitMs: Long): Boolean = synchronized(lock) {
        if (full()) lock.wait(waitMs)
        if (full()) return false
        items.addLast(item)
        lock.notifyAll()
        true
    }

    /** Schon geladene Pakete [loaded] vor allem anderen auswerten. Was seitdem dazukam, bleibt dahinter. */
    fun catchUp(loaded: List<T>) = synchronized(lock) {
        if (loaded.isEmpty()) return
        val end = timeUs(loaded.last())
        val newer = items.filter { timeUs(it) > end }
        items.clear()
        items.addAll(loaded.takeLast(catchUpCapacity))
        items.addAll(newer)
        catchingUp = true
        lock.notifyAll()
    }

    /** Nächstes Paket; null, wenn [waitMs] lang keins kommt. */
    fun take(waitMs: Long): T? = synchronized(lock) {
        val end = System.nanoTime() + waitMs * 1_000_000
        while (items.isEmpty()) {
            val left = (end - System.nanoTime()) / 1_000_000
            if (left <= 0) return null
            lock.wait(left)
        }
        val item = items.removeFirst()
        if (catchingUp && items.size < capacity) catchingUp = false
        lock.notifyAll()
        item
    }

    fun clear() = synchronized(lock) {
        items.clear()
        catchingUp = false
        lock.notifyAll()
    }

    private fun full() = items.size >= if (catchingUp) catchUpCapacity else capacity
}
