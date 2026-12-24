package de.ayutv.player.dna.engine

/**
 * Bild-Decoder des Geräts, die gerade angelegt oder freigegeben werden – über alle Engines, mit Beginn.
 *
 * Kurzbericht 23.12. 23:20: Der Decoder eines Films hing in der Freigabe, 28 s später legte der nächste Sender trotzdem
 * einen neuen daneben an. Der lieferte nur leere (grüne) Bilder, danach war die ganze Bildausgabe des Fire TV grün, bis zum
 * Neustart. Eine Freigabe, die so lange dauert, kommt nicht mehr zurück: [hung] sagt es, bevor der nächste angelegt wird.
 * Auch das Anlegen selbst und eine Freigabe mitten im Stream zählen: Beides kann genauso hängen, nur merkte es bisher niemand.
 */
internal class DecoderReleases(private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private class Step(val sinceMs: Long, val limitMs: Long)

    private val lock = Object()
    /** Laufende Vorgänge: Nummer → Beginn und Frist. */
    private val running = LinkedHashMap<Int, Step>()
    private var next = 0

    /** [limitMs]: So lange darf der Vorgang dauern, danach gilt der Decoder als hängend. */
    fun begin(limitMs: Long = HUNG_MS): Int = synchronized(lock) {
        next++
        running[next] = Step(nowMs(), limitMs)
        next
    }

    fun done(ticket: Int) = synchronized(lock) {
        if (running.remove(ticket) != null) lock.notifyAll()
    }

    /** [block] als Vorgang zählen. */
    inline fun <T> track(limitMs: Long = HUNG_MS, block: () -> T): T {
        val ticket = begin(limitMs)
        try {
            return block()
        } finally {
            done(ticket)
        }
    }

    /** So lange läuft der älteste offene Vorgang schon (ms), 0 = keiner. */
    fun oldestMs(): Long = synchronized(lock) { running.values.firstOrNull()?.let { (nowMs() - it.sinceMs).coerceAtLeast(1) } ?: 0 }

    /** Hängt ein Vorgang? Dann ist der Decoder des Geräts blockiert. */
    val hung: Boolean get() = synchronized(lock) { hungLocked() }

    private fun hungLocked(): Boolean {
        val now = nowMs()
        return running.values.any { now - it.sinceMs >= it.limitMs }
    }

    /**
     * Warten, bis kein Vorgang mehr läuft, höchstens [maxMs] – und nie auf einen, der schon hängt. Gewartete Zeit in ms,
     * 0 = nichts lief.
     */
    fun await(maxMs: Long): Long = synchronized(lock) {
        if (running.isEmpty()) return 0
        val start = nowMs()
        while (running.isNotEmpty() && !hungLocked()) {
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
        /** Freigeben: üblich sind 50–300 ms, unter Last bis gut 1 s. */
        const val HUNG_MS = 4_000L
        /** Anlegen und Einrichten: in 4K unter Last auch mal 2–3 s. */
        const val START_HUNG_MS = 8_000L
    }
}
