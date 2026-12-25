package de.ayutv.player.dna.engine

/** Wohin springen, wenn das Bild weit hinter der Uhr liegt? */
internal object KeyTarget {
    /** Liegt das nächste Schlüsselbild weiter voraus, bleibt es beim zurückliegenden: Bis dahin stünde das Bild. */
    const val MAX_WAIT_US = 3_000_000L

    /**
     * Aus den Schlüsselbildern im Vorrat ([keys], aufsteigend) das letzte bis kurz nach der Uhr ([aheadUs]: so lange braucht der Decoder
     * bis zum ersten Bild), sonst das nächste. Liegt jenes selbst schon so weit zurück, dass sein erstes Bild gleich wieder einen Sprung
     * auslöst ([lateUs]), gleich das nächste: Auf einem langsamen Gerät (Prüflauf 25.12.2026, Decoder 90 % Echtzeit) landete Sprung auf
     * Sprung über eine Sekunde hinter der Uhr, 208 Bilder wurden verworfen und nur 33 von 250 gezeigt, obwohl Hunderte im Vorrat lagen.
     */
    fun pick(keys: Sequence<Long>, nowUs: Long, aheadUs: Long, lateUs: Long): Long {
        var target = Long.MIN_VALUE
        for (key in keys) {
            if (target == Long.MIN_VALUE || key <= nowUs + aheadUs) {
                target = key
                if (key > nowUs + aheadUs) break
            } else {
                if (target < nowUs - lateUs && key - nowUs <= MAX_WAIT_US) target = key
                break
            }
        }
        return target
    }
}
