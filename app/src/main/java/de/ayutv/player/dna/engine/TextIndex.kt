package de.ayutv.player.dna.engine

/**
 * Wann im ganzen Film die Einblendungen einer Untertitelspur beginnen – aus dem Verzeichnis der Datei, ohne die Spur zu lesen.
 *
 * MKV (mkvmerge und ffmpeg schreiben für jede Einblendung einen Eintrag) und MP4 (Probentabelle) liefern das schon beim Öffnen.
 * Geladene Untertitel lassen sich damit sofort am ganzen Film ausrichten, statt auf die nächsten Einblendungen zu warten.
 */
class TextIndex private constructor(
    val track: Track,
    val startsUs: LongArray,
    /** Jede Zeit ist sicher eine Einblendung. false = bei Bild-Untertiteln aus den Pausen erschlossen. */
    val sure: Boolean,
    /** So lange steht jede Einblendung (0 = steht nicht im Verzeichnis), gleich lang wie [startsUs]. */
    val shownUs: LongArray,
) {
    companion object {
        /** Darunter lohnt es nicht (so viele braucht die Ausrichtung mindestens) … */
        private const val MIN_STARTS = 6
        /** … bei fremdsprachigen Stellen zählt jede ([de.ayutv.player.SparseAlign]). */
        private const val MIN_FORCED_STARTS = 2
        /** So lange steht keine Einblendung: Kommt nach einem Eintrag länger nichts, war er ein Ausblenden. */
        private const val MAX_SHOWN_US = 8_000_000L

        /** Kürzer ist es kein Film und keine Folge: Dort sagt die Zahl der Einblendungen nichts. */
        private const val MIN_FILM_US = 20 * 60_000_000L

        /**
         * Nur Schilder und fremdsprachige Stellen? Erkannt an der Zahl der Einblendungen im ganzen Film: Gesprochen wird selbst in ruhigen
         * Filmen mehr. Viele Dateien kennzeichnen diese Spur nicht – sie galt dann als vollständige Untertitel, zeigte fast nichts, und
         * geladene Dateien wurden vergeblich an ihr gemessen.
         */
        fun signsOnly(count: Int, durationUs: Long): Boolean = durationUs >= MIN_FILM_US && count * 60_000_000L * 10 < durationUs * 7

        /** Mehr Einträge, als gesprochen werden kann (animierte Schrift in Anime): als Takt unbrauchbar. */
        private fun effects(count: Int, durationUs: Long): Boolean = durationUs >= MIN_FILM_US && count * 60_000_000L > durationUs * 40

        /** [timesUs] und [durationsUs] (≤ 0 = unbekannt) aller Einträge der Spur [track]; [filmUs]: Länge des Films (≤ 0 = unbekannt). */
        fun of(track: Track, timesUs: LongArray, durationsUs: LongArray, filmUs: Long = 0L): TextIndex? {
            if (effects(timesUs.size, filmUs)) return null
            val order = timesUs.indices.sortedBy { timesUs[it] }
            val times = LongArray(order.size) { timesUs[order[it]] }
            val withHiding = track.codec == Codec.PGS || track.codec == Codec.DVBSUB
            val timed = order.filter { durationsUs[it] > 0 }
            return when {
                !withHiding -> of(track, times, LongArray(order.size) { durationsUs[order[it]] }, sure = true)
                // Nur Einblendungen haben eine Dauer.
                timed.size * 3 >= times.size -> of(track, LongArray(timed.size) { timesUs[timed[it]] }, LongArray(timed.size) { durationsUs[timed[it]] }, sure = true)
                else -> shown(times).let { starts -> of(track, starts, untilNext(starts, times), sure = false) }
            }
        }

        private fun of(track: Track, sorted: LongArray, shown: LongArray, sure: Boolean): TextIndex? {
            val keep = sorted.indices.filter { it == 0 || sorted[it] != sorted[it - 1] }
            if (keep.size < if (track.forced) MIN_FORCED_STARTS else MIN_STARTS) return null
            return TextIndex(track, LongArray(keep.size) { sorted[keep[it]] }, sure, LongArray(keep.size) { shown[keep[it]].coerceAtLeast(0) })
        }

        /** Bis zum nächsten Eintrag der Spur: Dort wird ausgeblendet (oder die nächste Einblendung löst ab). */
        private fun untilNext(starts: LongArray, times: LongArray) = LongArray(starts.size) { i ->
            val at = times.binarySearch(starts[i])
            var next = at
            while (next in times.indices && times[next] == starts[i]) next++
            if (next in times.indices) (times[next] - starts[i]).takeIf { it <= MAX_SHOWN_US } ?: 0L else 0L
        }

        /**
         * Bild-Untertitel haben zwei Einträge je Einblendung (zeigen, löschen), und welcher welcher ist, steht nicht dabei. Nach einer
         * langen Pause ist der nächste Eintrag aber sicher ein Zeigen und der letzte davor ein Löschen. Dazwischen wechseln sie sich ab –
         * außer eine Einblendung löst die vorige direkt ab. Geht die Zahl nicht auf, zählt darum nur der erste Eintrag des Abschnitts.
         */
        internal fun shown(times: LongArray): LongArray {
            val out = ArrayList<Long>(times.size / 2 + 1)
            var from = 0
            while (from < times.size) {
                var to = from
                while (to + 1 < times.size && times[to + 1] - times[to] <= MAX_SHOWN_US) to++
                val count = to - from + 1
                if (count % 2 == 0) for (i in from..to step 2) out += times[i] else if (count > 1) out += times[from]
                from = to + 1
            }
            return out.toLongArray()
        }
    }
}
