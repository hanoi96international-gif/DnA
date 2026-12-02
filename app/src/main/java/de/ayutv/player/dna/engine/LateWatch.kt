package de.ayutv.player.dna.engine

/**
 * Kommt das Bild anhaltend zu spät? Davon hängt der kurze Ton-Halt zum Aufholen ab (siehe DnaEngineCore.startCatchUpHold).
 *
 * Die Frist beginnt, sobald ein Bild mehr als [lateUs] hinter der Uhr liegt, und läuft nach [sustainedNs] ab. Von vorn
 * beginnt sie erst, wenn ein Bild wieder höchstens [onTimeUs] zu spät kommt – nicht schon, wenn eines knapp unter
 * [lateUs] liegt. Früher setzte jedes solche Bild die Frist zurück: Liefert der Decoder knapp Echtzeit und hängt das Bild
 * dauerhaft 120–220 ms zurück, schwankt der Rückstand genau um die Grenze. Die Frist lief nie ab, der Halt kam nie, und
 * gut jedes zweite fertige Bild wurde als „zu spät“ verworfen (Rundgang 29./30.11.: 83 von 250 Bildern gezeigt bei 100 %
 * Decoder; Fire TV 22.11.: Bild dauerhaft ~180 ms hinter dem Ton).
 *
 * Reine Logik ohne Android, damit sie sich ohne Gerät prüfen lässt.
 */
internal class LateWatch(
    private val lateUs: Long,
    private val onTimeUs: Long,
    private val sustainedNs: Long,
) {
    init {
        require(onTimeUs in 0..lateUs) { "onTimeUs muss zwischen 0 und lateUs liegen" }
    }

    private var late = false
    private var sinceNs = 0L

    /**
     * Ein Bild liegt [earlyUs] vor (positiv) bzw. hinter (negativ) der Uhr, zur Zeit [nowNs] (System.nanoTime).
     * true = anhaltend zu spät: seit über [sustainedNs] kein Bild mehr pünktlich.
     */
    fun update(earlyUs: Long, nowNs: Long): Boolean {
        if (earlyUs < -lateUs) {
            if (!late) {
                late = true
                sinceNs = nowNs
            }
        } else if (earlyUs >= -onTimeUs) {
            late = false
        }
        // Dazwischen (etwas zu spät, aber nicht mehr pünktlich): Die Frist läuft weiter.
        return late && nowNs - sinceNs > sustainedNs
    }

    /** Frist neu beginnen (etwa nach einem Halt, der nicht ganz aufgeholt hat). */
    fun restart(nowNs: Long) {
        if (late) sinceNs = nowNs
    }
}
