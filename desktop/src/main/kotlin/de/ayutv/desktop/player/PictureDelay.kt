package de.ayutv.desktop.player

/**
 * Wie lange ein Bild von der Engine bis auf den Bildschirm braucht. Die Oberfläche zeichnet es erst, wenn sie an der Reihe ist, und Windows
 * zeigt es beim nächsten Bildwechsel: Um so viel früher muss die Engine es abgeben, sonst kommt jedes Bild um diese Zeit nach seinem Ton.
 */
internal class PictureDelay {
    private var handed: Any? = null
    private var handedNs = 0L
    private val last = LongArray(KEEP)
    private var count = 0L

    /** Bildwechsel des Bildschirms je Sekunde (0 = unbekannt). */
    @Volatile var rate = 0
    @Volatile private var drawUs = 0L

    /** So viel früher abgeben. */
    val us: Long get() = if (drawUs == 0L) 0 else (drawUs + 1_000_000L / (if (rate in 23..500) rate else 60)).coerceAtMost(MAX_US)

    /** Für Messungen: wann abgegeben, wann gezeichnet (ns). */
    @Volatile var trace: ((handedNs: Long, drawnNs: Long) -> Unit)? = null

    /** [picture] geht an die Oberfläche. */
    @Synchronized fun handed(picture: Any, ns: Long = System.nanoTime()) {
        handed = picture
        handedNs = ns
    }

    /** [picture] ist gezeichnet. Nur das erste Mal zählt: Bewegt sich die Maus, zeichnet die Oberfläche dasselbe Bild noch einmal. */
    @Synchronized fun drawn(picture: Any, ns: Long = System.nanoTime()) {
        if (picture !== handed) return
        handed = null
        trace?.invoke(handedNs, ns)
        last[(count++ % KEEP).toInt()] = (ns - handedNs) / 1000
        // Die mittlere: Einzelne Hänger verschieben nichts.
        if (count >= FEW) drawUs = last.copyOf(minOf(count, KEEP.toLong()).toInt()).apply { sort() }.let { it[it.size / 2] }.coerceAtLeast(1)
    }

    private companion object {
        const val KEEP = 25
        const val FEW = 5
        const val MAX_US = 60_000L
    }
}
