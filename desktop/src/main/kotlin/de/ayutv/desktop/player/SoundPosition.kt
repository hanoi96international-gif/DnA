package de.ayutv.desktop.player

/**
 * Wo ist der Ton wirklich? Java Sound zählt seine Stelle unter Windows nur in Schritten von 10 ms und mehr: Zwischen zwei Schritten ist sie zu
 * alt, im Mittel um einen halben Schritt, und das Bild käme um so viel zu spät. Nur unmittelbar nach einem Schritt stimmt sie. Deshalb zählt
 * von je [BLOCK] Schritten der, der am weitesten vorn liegt, weitergerechnet mit der echten Zeit.
 *
 * Und von diesen Abschnitten einer der hintersten: Zeitweise meldet Windows die Stelle einen ganzen Schritt zu weit vorn, mal einen Schritt lang, mal
 * 1,5 s, und fällt dann zurück. Zu hören ist davon nichts (neben der Aufnahme gemessen am 01.01.2027, drei Prüfrechner, 13.500 Schritte, bis zu jeder
 * siebte). Bis dahin galt die vorderste Meldung der letzten Sekunde, und Bild und Ton lagen so lange 10 ms anders zueinander als sonst.
 *
 * Reine Logik, nicht synchronisiert, Zeiten in µs.
 */
internal class SoundPosition {
    private var reportedUs = NONE
    private var changedUs = 0L

    /** Je [BLOCK] Schritte der vorderste (gemeldete Stelle minus echte Zeit, als er erschien), der neueste Abschnitt zuletzt. */
    private val blocks = ArrayDeque<Block>()
    private class Block(val sinceUs: Long, var aheadUs: Long) { var steps = 1 }
    private var countedUs = 0L

    /** Der Ton steht (noch nicht angelaufen, Vorrat leer): Dann gilt die gemeldete Stelle, wie sie ist. */
    var standing = true
        private set

    /** Andere Tonausgabe, angehalten: Nichts davon gilt mehr. */
    fun reset() {
        reportedUs = NONE
        standing = true
        blocks.clear()
    }

    /** Der Ausgang meldet [atUs] zur echten Zeit [nowUs]. Liefert, wo der Ton gerade ist. */
    fun at(atUs: Long, nowUs: Long): Long {
        val moved = atUs != reportedUs
        if (moved) {
            // Die erste Meldung sagt noch nicht, dass er läuft; ein Rücksprung ist ein neuer Anfang.
            standing = reportedUs == NONE
            if (atUs < reportedUs) blocks.clear()
            reportedUs = atUs
            changedUs = nowUs
        } else if (nowUs - changedUs > STANDS_US) standing = true
        if (standing) {
            blocks.clear()
            return atUs
        }
        if (moved) count(atUs - nowUs, nowUs)
        return settled() + nowUs
    }

    private fun count(aheadUs: Long, nowUs: Long) {
        val block = blocks.lastOrNull()
        // Zählt der Ausgang fein, ist jede Meldung ein Schritt: Dann zählt höchstens einer je [APART_US].
        val same = block != null && nowUs - countedUs < APART_US
        if (block == null || block.steps >= BLOCK && !same) blocks.addLast(Block(nowUs, aheadUs))
        else {
            block.aheadUs = maxOf(block.aheadUs, aheadUs)
            if (!same) block.steps++
        }
        if (!same) countedUs = nowUs
        while (nowUs - blocks.first().sinceUs > WINDOW_US) blocks.removeFirst()
    }

    private fun settled(): Long {
        // Ein Abschnitt, der gerade erst beginnt, hat seinen vordersten Schritt noch vor sich.
        val whole = if (blocks.size == 1 || blocks.last().steps >= BLOCK / 2) blocks else blocks.subList(0, blocks.size - 1)
        return whole.map { it.aheadUs }.sorted()[(whole.size - 1) * LOW_PERCENT / 100]
    }

    private companion object {
        const val NONE = Long.MIN_VALUE
        const val WINDOW_US = 10_000_000L
        const val BLOCK = 20
        const val APART_US = 5_000L
        /** Kein Ausgang zählt in größeren Schritten. */
        const val STANDS_US = 80_000L
        /** So weit hinten: nicht der allerhinterste, in dem zufällig jeder Schritt spät gesehen wurde. */
        const val LOW_PERCENT = 15
    }
}
