package de.ayutv.player.dna.engine

/**
 * Anzeigezeiten der Bilder: im festen Abstand ihrer Zeitstempel ab einem Bezugspunkt statt direkt aus der Uhr, deren kleine Schwankungen
 * sonst jedes Bild etwas verschieben. Erst danach wird auf den Bildwechsel des Displays gelegt ([VsyncSampler.adjust]). Bei 25 Bildern/s auf
 * 50 Hz steht so jedes Bild genau zwei Bildwechsel. Langsames Auseinanderlaufen von Uhr und Display wird nachgeführt; größere
 * Abweichungen (Sprung, Hänger) setzen den Bezugspunkt neu.
 *
 * Bis 0.80.5 galt das nur für den Bild-Decoder des Geräts. Der eigene (Handy ohne passenden Decoder, Fire TV als Ersatz) nahm die Uhr
 * direkt: Lag ein Bild nahe der Mitte zwischen zwei Bildwechseln, fiel es mal auf den einen, mal auf den anderen.
 *
 * Ohne Android-Klassen; ein Thread.
 */
internal class FrameGrid(private val smoothNs: Long = SMOOTH_NS, private val steps: Int = STEPS) {
    private var anchorPtsUs = NONE
    private var anchorNs = 0L

    /** Anzeigezeit (System.nanoTime) für das Bild [ptsUs], das laut Uhr um [wantedNs] dran ist; [speed] = Tempo der Wiedergabe. */
    fun at(ptsUs: Long, wantedNs: Long, speed: Float): Long {
        if (anchorPtsUs != NONE) {
            val regular = anchorNs + ((ptsUs - anchorPtsUs) * 1000 / speed).toLong()
            val drift = wantedNs - regular
            if (kotlin.math.abs(drift) < smoothNs) {
                anchorNs += drift / steps
                return regular + drift / steps
            }
        }
        anchorPtsUs = ptsUs
        anchorNs = wantedNs
        return wantedNs
    }

    private companion object {
        const val NONE = Long.MIN_VALUE
        /** Bis zu dieser Abweichung von der gleichmäßigen Folge wird geglättet, sonst neu ausgerichtet. */
        const val SMOOTH_NS = 20_000_000L
        const val STEPS = 32
    }
}
