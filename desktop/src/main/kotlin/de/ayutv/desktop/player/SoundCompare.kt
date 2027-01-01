package de.ayutv.desktop.player

import de.ayutv.player.SpeechSignal
import de.ayutv.player.SpeechSync
import de.ayutv.player.SubtitleTiming

/**
 * Passt die geladene Untertitel-Datei am Ton zu keiner Stelle oder nur knapp, kommen die nächsten Treffer der Suche dazu, und die beste gewinnt. Wie auf
 * dem Fire TV (PlayerActivity.tryAlternative). Bis 0.80.5 hörte Windows immer nur auf die eine Datei: War sie die eines anderen Films, blieb sie, bis
 * man von Hand eine andere holte.
 *
 * [limit]: so viele weitere höchstens. [load] holt den n-ten weiteren Treffer (ab 1), null = es gibt keinen.
 */
class SoundCompare<F>(
    private val mine: List<Pair<Long, Long>>, private val limit: Int, private val cues: (F) -> List<Pair<Long, Long>>, private val load: suspend (Int) -> F?,
) {
    /** Die beste Datei ([file], null = die geladene), der wievielte weitere Treffer sie ist, und wo sie liegt. */
    class Pick<F>(val file: F?, val number: Int, val timing: SubtitleTiming)

    private val others = ArrayList<F>()
    private var rounds = 0
    private var exhausted = false

    /** Ist nach [heard] Sekunden Ton die nächste Runde dran? */
    fun due(heard: Int): Boolean = rounds < ROUNDS.size && heard >= ROUNDS[rounds]

    /** Eine Runde mit dem bisher gehörten Ton. null = noch keine klar vorn, in der nächsten mit mehr Ton noch einmal. */
    suspend fun round(heard: Int, signal: SpeechSignal): Pick<F>? {
        while (due(heard)) rounds++
        pick(signal)?.let { return it }
        while (others.size < limit && !exhausted) {
            val file = load(others.size + 1)
            if (file == null) exhausted = true else others += file
        }
        return pick(signal)
    }

    private fun pick(signal: SpeechSignal): Pick<F>? {
        if (others.isEmpty()) return null
        val files = listOf(mine) + others.map(cues)
        val all = files.map { SpeechSync.evaluate(signal, it) }
        SpeechSync.pickBest(signal, files, all)?.let { best -> return Pick(others.getOrNull(best - 1), best, all[best]!!.timing) }
        // Keine vor allen anderen: Passt eine der weiteren für sich eindeutig, sie nehmen (zwei gleich gute Dateien desselben Films).
        return SpeechSync.pickFitting(signal, files.drop(1), all.drop(1))?.let { (i, fit) -> Pick(others[i], i + 1, fit.timing) }
    }

    private companion object {
        /** Nach so vielen Sekunden Ton wird verglichen. */
        val ROUNDS = listOf(45, 90, 180, 300)
    }
}
