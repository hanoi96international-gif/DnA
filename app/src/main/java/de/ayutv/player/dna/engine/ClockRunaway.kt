package de.ayutv.player.dna.engine

/**
 * Uhr ohne Ton, die allem davonläuft.
 *
 * Meldet die Tonausgabe eine unglaubwürdige Stelle, zählt die Uhr nach der echten Zeit weiter. Gepuffert wird aber erst, wenn der
 * Ton-Vorrat leer ist. Nimmt die Tonausgabe kaum noch etwas an (umgeschaltetes HDMI, überlastetes Gerät), wird er nie leer: Das Bild
 * hatte längst nichts mehr zu zeigen, die Uhr lief weiter, und danach kam jedes Bild zu spät – im Fire-TV-Nachbau am Ende 75 s, ohne
 * dass es je wieder zusammenfand. Dann hilft nur, an der letzten geladenen Stelle neu anzusetzen (wie Spulen).
 *
 * Ohne Android-Klassen. Aufruf etwa jede Sekunde.
 */
class ClockRunaway {
    private var ticks = 0
    private var restarts = 0
    private var lastRestartMs = Long.MIN_VALUE

    /**
     * [running]: Die Uhr läuft ohne Ton, obwohl eine Tonausgabe da ist, und der Bild-Vorrat ist leer. [clockUs] liegt wie weit hinter
     * der letzten gelesenen Stelle [lastMediaUs]? true = jetzt neu ansetzen.
     */
    fun check(running: Boolean, clockUs: Long, lastMediaUs: Long, nowMs: Long): Boolean {
        if (!running || clockUs - lastMediaUs < OVERRUN_US) {
            ticks = 0
            return false
        }
        if (++ticks < TICKS) return false
        // Nicht endlos neu ansetzen: Schafft es das Gerät einfach nicht, bringt der nächste Versuch auch nichts.
        if (restarts >= MAX_RESTARTS || lastRestartMs != Long.MIN_VALUE && nowMs - lastRestartMs < PAUSE_MS) return false
        ticks = 0
        restarts++
        lastRestartMs = nowMs
        return true
    }

    /** Neuer Sender oder Film. */
    fun reset() {
        ticks = 0
        restarts = 0
        lastRestartMs = Long.MIN_VALUE
    }

    companion object {
        const val OVERRUN_US = 2_000_000L
        const val TICKS = 3
        const val MAX_RESTARTS = 3
        const val PAUSE_MS = 30_000L
    }
}
