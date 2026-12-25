package de.ayutv.desktop.player

import de.ayutv.player.ElasticTiming
import de.ayutv.player.SparseAlign
import de.ayutv.player.SubtitleAlign
import de.ayutv.player.SubtitleSync
import de.ayutv.player.SubtitleTiming
import de.ayutv.player.dna.engine.TextIndex
import de.ayutv.player.dna.engine.Track

/**
 * Untertitel aus dem Internet an den eigenen Untertiteln des Films ausrichten: Das Verzeichnis der Datei nennt schon beim Öffnen die
 * Zeiten aller Einblendungen ([TextIndex]). Wie auf dem Fire TV zählen nur die Zeiten, die Sprache der Spur ist egal.
 */
object TrackAlign {
    /** [timing] null: kein gemeinsamer Takt. [global]: Gesamtversatz, falls es einen gibt. */
    class Fit(val percent: Int, val timing: ElasticTiming?, val global: SubtitleTiming?, private val references: Int) {
        /** Die Datei gehört sicher zu diesem Film. Am ganzen Film gemessen genügt weniger: Der Rest ist nur anders aufgeteilt. */
        val sure: Boolean get() = timing != null && percent >= if (references >= WHOLE_FILM) 75 else 90
        /** Gut genug zum Zeigen, wenn es nichts Besseres gibt. */
        val usable: Boolean get() = timing != null && percent >= 50
    }

    private const val WHOLE_FILM = 100

    /**
     * Passt eine Datei mit den Zeilen [starts] (ms) zum Film? null: Der Film hat keine Spur, an der sich das messen ließe – gar keine,
     * eine ohne Verzeichnis oder eine, die nur Schilder und Lieder zeigt.
     */
    fun fit(texts: List<TextIndex>, starts: List<Long>): Fit? {
        val best = texts.filter { it.sure && !it.track.forced }.maxByOrNull { it.startsUs.size * if (it.track.describesSounds()) 1 else 2 } ?: return null
        val references = best.startsUs.map { it / 1000 }
        if (references.size < SubtitleAlign.MIN_REFERENCES || starts.size < SubtitleAlign.MIN_REFERENCES || references.size * 3 < starts.size) return null
        val global = SubtitleSync.estimate(references, starts)?.timing
        val result = SubtitleAlign.align(references, starts, global?.ratio ?: 1.0, global?.offsetMs ?: 0L)
        return Fit(result?.percent ?: 0, result?.timing, global, references.size)
    }

    /**
     * Der Film hat nur Einblendungen für fremdsprachige Stellen, Schilder oder Lieder ([fit] ist null): Schon wenige genügen für den Versatz
     * der ganzen Datei, notfalls zusammen mit etwas Ton. null: auch dafür zu wenige.
     */
    fun sparse(texts: List<TextIndex>, cues: List<Pair<Long, Long>>): SparseAlign? {
        val shown = SparseAlign.merge(texts.map { text -> text.startsUs.indices.map { SparseAlign.Shown(text.startsUs[it] / 1000, text.shownUs[it] / 1000) } })
        return SparseAlign(shown, cues).takeIf { it.usable }
    }

    /** Spur für Hörgeschädigte: Sie blendet auch Geräusche ein, zu denen die geladene Datei keine Zeile hat. */
    private fun Track.describesSounds() = label?.contains("SDH", ignoreCase = true) == true
}
