package de.ayutv.player

/**
 * Warteschlange der Ton-Pakete für die Auswertung nebenbei ([AudioAhead]). Beim Einschalten kommt zuerst, was der Player schon geladen
 * hat ([catchUp]), danach das neu Gelesene ([offer]) – in Filmreihenfolge, sonst setzte der Decoder bei jedem Paket neu an.
 *
 * Der Lade-Thread wartet hier nie: Früher hielt ihn eine volle Schlange bei jedem Ton-Paket bis zu 100 ms auf. Kam die Auswertung
 * nicht nach, lud der Film selbst kaum schneller, als er lief. Ist die Schlange voll ([maxBytes], [maxItems]), fällt ein ganzes
 * Stück aus, bis sie wieder halb leer ist: Einzelne Lücken wären zu kurz, um aufzufallen, und verschöben alles danach.
 */
internal class SoundQueue<T>(private val maxBytes: Long, private val maxItems: Int, private val timeUs: (T) -> Long, private val bytes: (T) -> Int) {
    private val lock = Object()
    private val items = ArrayDeque<T>()
    private var queuedBytes = 0L
    private var refusing = false

    val size: Int get() = synchronized(lock) { items.size }

    /** Neu gelesenes Paket; false = kein Platz, verworfen. */
    fun offer(item: T): Boolean = synchronized(lock) {
        if (refusing || items.size >= maxItems || queuedBytes >= maxBytes) {
            refusing = true
            return false
        }
        add(item)
        lock.notifyAll()
        true
    }

    /** Schon geladene Pakete [loaded] vor allem anderen auswerten. Was seitdem dazukam, bleibt dahinter. */
    fun catchUp(loaded: List<T>): Unit = synchronized(lock) {
        if (loaded.isEmpty()) return
        val end = timeUs(loaded.last())
        val newer = items.filter { timeUs(it) > end }
        clear()
        loaded.forEach(::add)
        newer.forEach(::add)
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
        queuedBytes -= bytes(item)
        if (refusing && items.size <= maxItems / 2 && queuedBytes <= maxBytes / 2) refusing = false
        item
    }

    fun clear() = synchronized(lock) {
        items.clear()
        queuedBytes = 0
        refusing = false
    }

    private fun add(item: T) {
        items.addLast(item)
        queuedBytes += bytes(item)
    }
}
