package de.ayutv.ui

/**
 * Schafft das Gerät es, Listen gleiten zu lassen? Gezählt werden die Bilder während des Gleitens und die, die der Bildschirm dabei
 * ausließ, weil das nächste nicht fertig war. Fehlt über die letzten [window] Bilder mehr als [limit] davon, ist das Gleiten ein
 * sichtbares Ruckeln: Dann springen die Listen besser gleich an ihren Platz (ein Bild je Taste – das kann nicht ruckeln).
 */
internal class GlideJudge(private val window: Int = 90, private val limit: Float = 0.25f) {
    private val missed = ArrayDeque<Int>()
    private var sum = 0

    /** Ein Bild während des Gleitens, davor [skipped] ausgelassene. Liefert true, wenn es sich nicht lohnt. */
    @Synchronized fun frame(skipped: Int): Boolean {
        // Eine einzelne lange Pause (Speicherbereinigung, Bild lädt) sagt nichts über das Gleiten: höchstens vier je Bild zählen.
        val n = skipped.coerceIn(0, MOST)
        missed.addLast(n)
        sum += n
        while (missed.size > window) sum -= missed.removeFirst()
        return missed.size == window && sum > limit * (window + sum)
    }

    private companion object {
        const val MOST = 4
    }
}
