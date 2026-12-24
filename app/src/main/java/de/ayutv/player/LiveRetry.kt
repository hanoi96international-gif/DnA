package de.ayutv.player

/**
 * Ein Live-Sender liefert nichts, und keine andere Fassung läuft: Wann es der Player von selbst wieder versucht. Der Sender
 * fällt beim Anbieter oder auf dem Proxy-Weg oft nur ein paar Minuten aus – danach soll das Bild ohne Tastendruck zurück sein.
 */
internal object LiveRetry {
    /** Erst dicht, dann jede Minute. Umschalten geht jederzeit. */
    private val SECONDS = intArrayOf(10, 20, 30, 45)
    private const val LAST_SECONDS = 60

    /**
     * Sekunden bis zum nächsten Versuch nach [tries] langsamen Versuchen, null: aufgeben. Bei Netzfehlern ([errorCode] 2001–2999
     * von PlaybackException: keine Verbindung, Anbieter lehnt ab) nie – die gehen von selbst vorbei. Alles andere (Decoder,
     * Format, 2000: Daten da, aber kein Bild) nur [SECONDS]-mal: Warten macht das nicht besser, und jeder Versuch legt einen
     * neuen Decoder an.
     */
    fun waitSeconds(tries: Int, errorCode: Int): Int? = when {
        tries < SECONDS.size -> SECONDS[tries.coerceAtLeast(0)]
        errorCode in 2_001..2_999 -> LAST_SECONDS
        else -> null
    }
}

/**
 * Welcher Sender ist wirklich gestört? Bei einem Ausfall der Leitung, des Proxys oder des Anbieters scheitern alle Sender –
 * bisher galt dann jeder einzelne als defekt, nach zweimal rutschte er nach hinten oder verschwand aus der Liste. Darum zählt
 * ein Ausfall erst, wenn kurz danach ein anderer Sender (oder eine andere Fassung) läuft.
 */
internal class FailedChannels {
    private val suspects = LinkedHashMap<String, Long>()

    /** [key] lief um [nowMs] nicht an. */
    fun failed(key: String, nowMs: Long) {
        suspects[key] = nowMs
    }

    /** [key] läuft: die Sender, die kurz vorher scheiterten und damit wirklich gestört sind. */
    fun works(key: String, nowMs: Long): List<String> {
        val broken = suspects.filter { (other, at) -> other != key && nowMs - at <= PROOF_MS }.keys.toList()
        suspects.clear()
        return broken
    }

    private companion object {
        const val PROOF_MS = 90_000L
    }
}
