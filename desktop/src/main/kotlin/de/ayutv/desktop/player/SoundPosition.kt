package de.ayutv.desktop.player

/**
 * Wo ist der Ton wirklich? Java Sound zählt seine Stelle unter Windows nur in Schritten von 10 ms und mehr: Zwischen zwei Schritten ist sie zu
 * alt, im Mittel um einen halben Schritt, und das Bild käme um so viel zu spät. Nur unmittelbar nach einem Schritt stimmt sie. Deshalb zählen
 * von den Meldungen der letzten Zeit die, die am weitesten vorn liegen, weitergerechnet mit der echten Zeit.
 *
 * Nicht die vorderste: Etwa jeden hundertsten Schritt meldet Windows um einen ganzen Schritt zu früh (gemessen am 01.01., zwei Prüfrechner, 9600
 * Schritte). Bis dahin galt so einer bis zu einer Sekunde lang, und Bild und Ton lagen so lange 10 ms anders zueinander als sonst.
 *
 * Reine Logik, nicht synchronisiert, Zeiten in µs.
 */
internal class SoundPosition {
    private var reportedUs = NONE
    private var changedUs = 0L

    /** Jeder Schritt, als er erschien (gemeldete Stelle minus echte Zeit), der neueste zuletzt. Zählt der Ausgang feiner, höchstens einer je [APART_US]. */
    private val steps = ArrayDeque<Step>()
    private class Step(val seenUs: Long, var aheadUs: Long)

    /** Der Ton steht (noch nicht angelaufen, Vorrat leer): Dann gilt die gemeldete Stelle, wie sie ist. */
    var standing = true
        private set

    /** Andere Tonausgabe, angehalten: Nichts davon gilt mehr. */
    fun reset() {
        reportedUs = NONE
        standing = true
        steps.clear()
    }

    /** Der Ausgang meldet [atUs] zur echten Zeit [nowUs]. Liefert, wo der Ton gerade ist. */
    fun at(atUs: Long, nowUs: Long): Long {
        val moved = atUs != reportedUs
        if (moved) {
            // Die erste Meldung sagt noch nicht, dass er läuft; ein Rücksprung ist ein neuer Anfang.
            standing = reportedUs == NONE
            if (atUs < reportedUs) steps.clear()
            reportedUs = atUs
            changedUs = nowUs
        } else if (nowUs - changedUs > STANDS_US) standing = true
        if (standing) {
            steps.clear()
            return atUs
        }
        if (moved) {
            val last = steps.lastOrNull()
            if (last != null && nowUs - last.seenUs < APART_US) last.aheadUs = maxOf(last.aheadUs, atUs - nowUs)
            else steps.addLast(Step(nowUs, atUs - nowUs))
            while (nowUs - steps.first().seenUs > WINDOW_US) steps.removeFirst()
        }
        return foremost() + nowUs
    }

    /** Die vorderste, ohne die zu frühen. */
    private fun foremost(): Long {
        val early = if (steps.size < FEW) 0 else (steps.size * EARLY_PERCENT + 99) / 100
        return steps.map { it.aheadUs }.sortedDescending()[early]
    }

    private companion object {
        const val NONE = Long.MIN_VALUE
        const val WINDOW_US = 1_500_000L
        const val APART_US = 5_000L
        /** Kein Ausgang zählt in größeren Schritten. */
        const val STANDS_US = 80_000L
        /** So viele dürfen zu früh sein: Im Mittel ist es einer von hundert, gemessen sind bis zu sieben in diesem Fenster. */
        const val EARLY_PERCENT = 8
        const val FEW = 4
    }
}
