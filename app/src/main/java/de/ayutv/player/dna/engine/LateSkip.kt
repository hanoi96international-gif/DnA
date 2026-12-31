package de.ayutv.player.dna.engine

/**
 * Entscheidet vor dem Dekodieren, ob eine Probe wegfällt: Sie käme zu spät heraus ([LeadKeeper]), und kein anderes Bild bezieht sich auf sie
 * ([SparePictures]). Halbbilder fallen nur als Paar weg. Dieselbe Regel für den Decoder des Geräts, den eigenen und Windows.
 *
 * Reine Logik ohne Android, nicht synchronisiert, Zeiten in µs.
 */
internal class LateSkip(mime: String) {
    val keeper = LeadKeeper()
    private val spare = SparePictures(mime)
    private var firstFieldSkipped = false
    private var inVain = 0

    /** Der Strom hat nichts zum Auslassen (etwa nur I- und P-Bilder): Hier hilft nur, den Ton kurz anzuhalten. */
    var useless = !SparePictures.knows(mime)
        private set

    /**
     * Jede Probe, der Reihe nach. [possible] = es läuft, und im Vorrat liegen noch welche (sonst ist nicht der Decoder schuld). true = die
     * Probe fällt weg; sonst geht sie in den Decoder.
     */
    fun skip(
        timeUs: Long, data: ByteArray, keyframe: Boolean, part: FieldPairs.Part, possible: Boolean, clockUs: Long, nowUs: Long, playSpeed: Float,
    ): Boolean {
        val whole = part != FieldPairs.Part.SECOND
        if (whole) keeper.offer(timeUs)
        spare.note(data, keyframe)
        val late = if (whole) possible && !useless && !keyframe && keeper.shouldDrop(timeUs, clockUs, nowUs, playSpeed) else firstFieldSkipped
        firstFieldSkipped = false
        if (late && !keyframe && spare.spare(data)) {
            if (part == FieldPairs.Part.FIRST) firstFieldSkipped = true
            if (whole) keeper.dropped()
            inVain = 0
            return true
        }
        if (late && whole && ++inVain >= PROOF) useless = true
        if (whole) keeper.fed(timeUs, nowUs)
        return false
    }

    private companion object {
        /** So viele Bilder hintereinander müssten wegfallen und dürfen nicht: Es gibt keine entbehrlichen. */
        const val PROOF = 25
    }
}
