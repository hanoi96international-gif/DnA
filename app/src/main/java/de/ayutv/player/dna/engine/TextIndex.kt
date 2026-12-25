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
) {
    companion object {
        /** Darunter lohnt es nicht (so viele braucht die Ausrichtung mindestens). */
        private const val MIN_STARTS = 6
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
            val timed = LongArray(order.count { durationsUs[it] > 0 }).also { out ->
                var n = 0
                for (i in order) if (durationsUs[i] > 0) out[n++] = timesUs[i]
            }
            return when {
                !withHiding -> of(track, times, sure = true)
                // Nur Einblendungen haben eine Dauer.
                timed.size * 3 >= times.size -> of(track, timed, sure = true)
                else -> of(track, shown(times), sure = false)
            }
        }

        private fun of(track: Track, sorted: LongArray, sure: Boolean): TextIndex? {
            val starts = sorted.distinct().toLongArray()
            return if (starts.size < MIN_STARTS) null else TextIndex(track, starts, sure)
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
