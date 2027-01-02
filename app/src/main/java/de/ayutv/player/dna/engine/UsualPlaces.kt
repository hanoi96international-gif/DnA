package de.ayutv.player.dna.engine

import java.util.concurrent.ConcurrentHashMap

/**
 * Wie viele fertige Bilder eines Decoders auf der Bildfläche warten können, gemerkt bis zum nächsten Sender, solange die App läuft. Es zeigt sich erst, wenn er
 * einmal stillstand ([EarlyHandover]): Nach jedem Umschalten kostete das wieder bis zu einer Sekunde. Wie [UsualCosts] für das Tempo.
 */
internal object UsualPlaces {
    private val known = ConcurrentHashMap<String, EarlyHandover.Places>()

    /** Beim Öffnen. [what] = welcher Decoder, welcher Codec, welche Bildgröße. null = nicht bekannt. */
    operator fun get(what: String): EarlyHandover.Places? = known[what]

    /** Nach jedem fertigen Bild. */
    fun after(what: String, handover: EarlyHandover) {
        handover.places?.let { known[what] = it }
    }

    fun forget() = known.clear()
}
