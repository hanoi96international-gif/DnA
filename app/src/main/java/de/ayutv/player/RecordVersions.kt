package de.ayutv.player

/**
 * Welche Fassung eines Senders eine Aufnahme schreibt. Der Player nimmt eine andere, wenn der Video-Server hinter der gewählten schweigt. Aufnahmen
 * fragten bis 0.80.5 bis zum Ende der Sendung immer dieselbe Adresse, und niemand sah dabei zu: Am nächsten Tag war die Datei leer.
 *
 * [others]: die anderen Fassungen, beste zuerst; gefragt wird erst, wenn eine gebraucht wird.
 */
class RecordVersions(private val first: Version, private val others: () -> List<Version>) {
    class Version(val name: String, val url: String, val userAgent: String)

    var current = first
        private set
    private val failed = HashSet<String>()

    /** Es kommt etwas an: Fällt es später aus, kommen wieder alle infrage. */
    fun works() = failed.clear()

    /**
     * [times]-mal nacheinander kam nichts, zuletzt nach [tookMs]. [empty]: Es ist noch gar nichts aufgenommen. true: gleich weiter mit [current], einer
     * anderen Fassung. false: dieselbe noch einmal, oder es waren schon alle dran, dann beginnt es nach einer Pause wieder mit der gewählten.
     */
    fun next(times: Int, tookMs: Long, empty: Boolean): Boolean {
        // Mitten in der Sendung wechselt sie später: Ein kurzer Aussetzer ist schneller vorbei, und die Datei bliebe sonst aus einem Guss.
        if (times < (if (!empty) LATER else if (tookMs >= SILENT_MS) 1 else 2)) return false
        failed += current.url
        val next = runCatching(others).getOrDefault(emptyList()).firstOrNull { it.url !in failed && it.url != first.url }
        if (next == null) failed.clear()
        current = next ?: first
        return next != null
    }

    private companion object {
        /** So lange ohne Antwort: Der Server schweigt, noch ein Versuch bringt nichts. */
        const val SILENT_MS = 5_000L
        const val LATER = 4
    }
}
