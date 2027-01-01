package de.ayutv.player.dna.engine

import java.util.concurrent.ConcurrentHashMap

/**
 * Wie lange ein Decoder zuletzt je Bild brauchte, gemerkt bis zum nächsten Sender, solange die App läuft: Gleich nach dem Öffnen ist sein Tempo noch nicht zu messen
 * ([LeadKeeper.usualCostUs]).
 */
internal object UsualCosts {
    private val known = ConcurrentHashMap<String, Long>()

    /** Nach jedem fertigen Bild. [what] = welcher Decoder, welcher Codec, welche Bildgröße. */
    fun after(what: String, keeper: LeadKeeper) {
        if (keeper.costUs > 0) known[what] = keeper.costUs else keeper.usualCostUs = known[what] ?: 0L
    }

    fun forget() = known.clear()
}
