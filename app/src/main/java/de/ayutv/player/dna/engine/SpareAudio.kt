package de.ayutv.player.dna.engine

/**
 * Live: die letzten Sekunden Ton der Spuren, die gerade nicht laufen. So geht der Wechsel der Tonspur sofort, ohne den Vorrat zu
 * verwerfen, und setzt die gewählte Spur aus, kann eine andere übernehmen ([takeOverDue]).
 *
 * Vorher warf die App den Ton anderer Spuren weg: Nach einem Wechsel fehlte der Ton für die Länge des Vorrats, und lieferte die
 * gewählte Spur nichts mehr, stand das Bild, obwohl daneben eine andere lief.
 *
 * Nicht threadsicher: nur unter der Sperre des Vorrats benutzen.
 */
class SpareAudio(private val maxBytes: Int = MAX_BYTES) {
    private val samples = ArrayDeque<Sample>()
    private var bytes = 0

    val size: Int get() = samples.size

    /** Ton einer nicht gewählten Spur; was vor [fromUs] endet, ist vorbei. */
    fun add(sample: Sample, fromUs: Long) {
        // Weit in der Zukunft: Reste von vor einem Zeitsprung.
        if (samples.isNotEmpty() && samples.last().timeUs > sample.timeUs + JUMP_US) clear()
        samples.addLast(sample)
        bytes += sample.data.size
        while (samples.isNotEmpty() && (bytes > maxBytes || samples.first().let { it.timeUs + it.durationUs < fromUs })) {
            bytes -= samples.removeFirst().data.size
        }
    }

    /** Alles von [track] ab [fromUs] herausnehmen; Älteres dieser Spur fällt weg. */
    fun take(track: Track, fromUs: Long): List<Sample> {
        val taken = samples.filter { it.track == track }
        samples.removeAll { it.track == track }
        bytes -= taken.sumOf { it.data.size }
        return taken.filter { it.timeUs >= fromUs }
    }

    fun firstUs(track: Track): Long? = samples.firstOrNull { it.track == track }?.timeUs
    fun lastUs(track: Track): Long? = samples.lastOrNull { it.track == track }?.timeUs

    fun clear() {
        samples.clear()
        bytes = 0
    }

    /**
     * Soll die Spur [other] übernehmen? Ja, wenn die gewählte seit [SILENT_US] (Zeit im Strom) nichts mehr liefert – zuletzt bis
     * [chosenEndUs] –, die andere aber weiterläuft.
     */
    fun takeOverDue(other: Track, chosenEndUs: Long): Boolean {
        val last = lastUs(other) ?: return false
        return last - chosenEndUs >= SILENT_US && samples.count { it.track == other && it.timeUs >= chosenEndUs } >= MIN_SAMPLES
    }

    /** Liefert die eigentlich gewählte Spur [original] wieder verlässlich (seit [BACK_US])? */
    fun backDue(original: Track): Boolean {
        val last = lastUs(original) ?: return false
        // Nur das zusammenhängende Ende zählt, nicht ein einzelnes altes Stück davor.
        var first = last
        for (s in samples.asReversed()) {
            if (s.track != original) continue
            if (first - s.timeUs > GAP_US) break
            first = s.timeUs
        }
        return last - first >= BACK_US
    }

    companion object {
        const val MAX_BYTES = 3 * 1024 * 1024
        const val SILENT_US = 3_000_000L
        const val BACK_US = 1_000_000L
        private const val MIN_SAMPLES = 10
        private const val GAP_US = 500_000L
        private const val JUMP_US = 60_000_000L
    }
}
