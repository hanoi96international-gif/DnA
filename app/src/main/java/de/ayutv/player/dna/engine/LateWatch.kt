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
    /** Fällt das Bild so bald nach dem Aufholen wieder zurück, schafft der Decoder den Strom nicht (siehe [relapsed]). */
    private val relapseNs: Long = 10_000_000_000L,
) {
    init {
        require(onTimeUs in 0..lateUs) { "onTimeUs muss zwischen 0 und lateUs liegen" }
    }

    private var late = false
    private var sinceNs = 0L
    private var caughtUpNs = Long.MIN_VALUE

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

    /**
     * Zu spät, aber noch innerhalb der Frist: Gleich kommt der Halt oder das Auslassen und bringt es in Ordnung. Bis dahin gehört jedes
     * fertige Bild auf den Bildschirm. Es wegzuwerfen spart dem Decoder nichts, zu sehen waren dann nur noch 10 Bilder je Sekunde
     * (Rundgang 31.12.: 212 fertig, 95 gezeigt). Dauerhaft so spät darf das Bild nicht laufen (0.61.26: ständig 0,3 s hinter dem Ton),
     * deshalb nur bis zum Ende der Frist.
     */
    fun brief(nowNs: Long): Boolean = late && nowNs - sinceNs <= sustainedNs

    /** Der Rückstand ist aufgeholt (durch einen Ton-Halt oder das Auslassen von Bildern). */
    fun caughtUp(nowNs: Long) {
        caughtUpNs = nowNs
    }

    /** Eben erst aufgeholt und schon wieder zurück: Ein weiterer Ton-Halt hilft nicht, der Decoder schafft den Strom auf Dauer nicht. */
    fun relapsed(nowNs: Long): Boolean = caughtUpNs != Long.MIN_VALUE && nowNs - caughtUpNs < relapseNs
}
