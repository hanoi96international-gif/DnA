package de.ayutv.player

/** Abbrüche der Verbindung zum Anbieter beim laufenden Sender: wann und warum. */
class ConnectionDrops {
    class Drop(val at: Long, val reason: String)

    private val list = ArrayDeque<Drop>()

    /** Steigt bei jedem Abbruch; der Player merkt daran, dass es einen neuen gibt. */
    @Volatile var count = 0
        private set

    @Synchronized fun add(reason: String) {
        val now = android.os.SystemClock.elapsedRealtime()
        list.addLast(Drop(now, reason))
        // Reicht für Stunden: Mit 50 stand im Kurzbericht „neu verbunden 50“, wo es 168-mal war.
        while (list.size > 2_000) list.removeFirst()
        count++
    }

    @Synchronized fun recent(windowMs: Long): List<Drop> {
        val since = android.os.SystemClock.elapsedRealtime() - windowMs
        return list.filter { it.at >= since }
    }

    /**
     * Beendet der Anbieter die Verbindung immer gleich wieder? Der Sender selbst kommt dann nicht (oft läuft nur ein kurzer
     * Ersatzfilm), auch wenn der Vorrat das Bild noch am Laufen hält. Verbindungen, die einige Sekunden liefern, zählen nicht:
     * Manche Anbieter beenden sie nach jedem Block, und der Sender läuft trotzdem.
     */
    fun endedByProvider(windowMs: Long = ENDED_WINDOW_MS): Boolean = recent(windowMs).count { it.reason == de.ayutv.player.dna.engine.LiveTimeshift.ENDED_AT_ONCE } >= ENDED_MANY

    companion object {
        private const val ENDED_WINDOW_MS = 60_000L
        private const val ENDED_MANY = 4
    }

    @Synchronized fun clear() {
        list.clear()
        count = 0
    }
}
