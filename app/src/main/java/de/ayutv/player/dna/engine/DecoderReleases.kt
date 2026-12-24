package de.ayutv.player.dna.engine

/**
 * Bild-Decoder, deren Freigabe noch läuft (voriger Stream, eben geschlossener Player) – über alle Engines, mit Beginn.
 *
 * Kurzbericht 23.12. 23:20: Der Decoder eines Films hing in der Freigabe, 28 s später legte der nächste Sender trotzdem
 * einen neuen daneben an. Der lieferte nur leere (grüne) Bilder, danach war die ganze Bildausgabe des Fire TV grün, bis zum
 * Neustart. Eine Freigabe, die so lange dauert, kommt nicht mehr zurück: [hung] sagt es, bevor der nächste angelegt wird.
 */
internal class DecoderReleases(private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private val lock = Object()
    /** Laufende Freigaben: Nummer → Beginn. */
    private val running = LinkedHashMap<Int, Long>()
    private var next = 0

    fun begin(): Int = synchronized(lock) {
        next++
        running[next] = nowMs()
        next
    }

    fun done(ticket: Int) = synchronized(lock) {
        if (running.remove(ticket) != null) lock.notifyAll()
    }

    /** So lange läuft die älteste offene Freigabe schon (ms), 0 = keine. */
    fun oldestMs(): Long = synchronized(lock) { running.values.firstOrNull()?.let { (nowMs() - it).coerceAtLeast(1) } ?: 0 }

    /** Hängt eine Freigabe? Dann ist der Decoder des Geräts blockiert. */
    val hung: Boolean get() = oldestMs() >= HUNG_MS

    /**
     * Warten, bis keine Freigabe mehr läuft, höchstens [maxMs] – und nie auf eine, die schon hängt. Gewartete Zeit in ms,
     * 0 = nichts lief.
     */
    fun await(maxMs: Long): Long = synchronized(lock) {
        if (running.isEmpty()) return 0
        val start = nowMs()
        while (running.isNotEmpty() && nowMs() - running.values.first() < HUNG_MS) {
            val left = maxMs - (nowMs() - start)
            if (left <= 0) break
            try {
                lock.wait(left)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        (nowMs() - start).coerceAtLeast(1)
    }

    companion object {
        /** Üblich sind 50–300 ms, unter Last bis gut 1 s. */
        const val HUNG_MS = 4_000L
    }
}
