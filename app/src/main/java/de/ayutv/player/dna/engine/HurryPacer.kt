package de.ayutv.player.dna.engine

/**
 * Wie viele H.264-Bilder ohne Bezug beim Auslassen wegfallen (siehe DnaEngineCore.VideoDecoder: hurryInput). Reine Logik,
 * ohne Gerät prüfbar.
 *
 * Rundgang 03.12. (0.61.50, knapp grün): Decoder 90 % Echtzeit – beim Auslassen fiel jedes Bild ohne Bezug weg, 61 in drei
 * Sekunden (rund 20 von 50 je Sekunde), in Schüben: Bis das Auslassen am Bildschirm ankommt, vergehen die Bilder im Decoder,
 * so lange fiel weiter alles weg; dann lag das Bild vorn, das Auslassen endete, das Bild fiel wieder zurück. Bei 90 % fehlen
 * aber nur 10 % der Bilder.
 *
 * Jetzt fällt ein Anteil [share] ALLER Bilder weg, gleichmäßig verteilt (je Bild wächst ein Guthaben um [share]; ab einem
 * ganzen Bild fällt das nächste Bild ohne Bezug weg): das, was dem Decoder fehlt, plus [margin] zum Aufholen, plus mehr, je
 * weiter das Bild zurückliegt (bei [farUs] alle).
 */
internal class HurryPacer(
    private val margin: Double = MARGIN,
    private val minShare: Double = MIN_SHARE,
) {
    /** Anteil aller Bilder, die wegfallen sollen (1.0 = jedes Bild ohne Bezug). */
    @Volatile var share = 1.0
        private set
    private var credit = 0.0

    /** Auslassen beginnt: ohne Guthaben von früher. */
    fun start() {
        credit = 0.0
    }

    /**
     * Anteil festlegen. [decodeSpeed]: gemessenes Tempo des Decoders (Anteil der Echtzeit; null = noch nicht gemessen, dann
     * alle), [behindUs]: Rückstand des Bildes hinter der Uhr, [farUs]: ab diesem Rückstand fallen alle weg.
     */
    fun update(decodeSpeed: Double?, behindUs: Long, farUs: Long) {
        share = if (decodeSpeed == null || farUs <= 0) 1.0
        else (1.0 - decodeSpeed + margin + behindUs.coerceAtLeast(0).toDouble() / farUs).coerceIn(minShare, 1.0)
    }

    /** Ein Bild kommt (jedes, auch eins mit Bezug). Liefert, ob jetzt ein Bild ohne Bezug wegfallen soll (dann [take]). */
    fun next(): Boolean {
        credit = (credit + share).coerceAtMost(MAX_CREDIT)
        return credit >= 1.0 - EPSILON
    }

    /** Bilder ohne Bezug fielen weg; [count] = 2 bei einem Halbbild-Paar (das zweite zählt mit, bevor es kommt). */
    fun take(count: Int = 1) {
        credit = (credit - count).coerceAtLeast(1.0 - count)
    }

    companion object {
        /** Zum Aufholen: so viel mehr als dem Decoder fehlt (Anteil aller Bilder). */
        const val MARGIN = 0.1
        const val MIN_SHARE = 0.1
        /** Höchstens so viele Bilder auf einmal nachholen, wenn lange keins ohne Bezug kam. */
        private const val MAX_CREDIT = 2.0
        private const val EPSILON = 1e-9
    }
}
