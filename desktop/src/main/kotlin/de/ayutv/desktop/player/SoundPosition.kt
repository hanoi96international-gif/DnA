package de.ayutv.desktop.player

/**
 * Wo ist der Ton wirklich? Java Sound zählt seine Stelle unter Windows nur in Schritten von 10 ms und mehr: Zwischen zwei Schritten ist sie zu
 * alt, im Mittel um einen halben Schritt, und das Bild käme um so viel zu spät. Nur unmittelbar nach einem Schritt stimmt sie. Deshalb zählt
 * von den Meldungen der letzten Sekunde die, die am weitesten vorn liegt, weitergerechnet mit der echten Zeit.
 *
 * Reine Logik, nicht synchronisiert, Zeiten in µs.
 */
internal class SoundPosition {
    private var reportedUs = NONE
    private var changedUs = 0L
    private var windowUs = 0L
    private var newest = NONE
    private var before = NONE

    /** Der Ton steht (noch nicht angelaufen, Vorrat leer): Dann gilt die gemeldete Stelle, wie sie ist. */
    var standing = true
        private set

    /** Andere Tonausgabe, angehalten: Nichts davon gilt mehr. */
    fun reset() {
        reportedUs = NONE
        standing = true
        newest = NONE
        before = NONE
    }

    /** Der Ausgang meldet [atUs] zur echten Zeit [nowUs]. Liefert, wo der Ton gerade ist. */
    fun at(atUs: Long, nowUs: Long): Long {
        if (atUs != reportedUs) {
            // Die erste Meldung sagt noch nicht, dass er läuft; ein Rücksprung ist ein neuer Anfang.
            standing = reportedUs == NONE
            if (atUs < reportedUs) {
                newest = NONE
                before = NONE
            }
            reportedUs = atUs
            changedUs = nowUs
        } else if (nowUs - changedUs > STANDS_US) standing = true
        if (standing) {
            newest = NONE
            before = NONE
            return atUs
        }
        if (newest == NONE || nowUs - windowUs > WINDOW_US) {
            before = newest
            newest = atUs - nowUs
            windowUs = nowUs
        } else newest = maxOf(newest, atUs - nowUs)
        return maxOf(newest, before) + nowUs
    }

    private companion object {
        const val NONE = Long.MIN_VALUE
        const val WINDOW_US = 500_000L
        /** Kein Ausgang zählt in größeren Schritten. */
        const val STANDS_US = 80_000L
    }
}
