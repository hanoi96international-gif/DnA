package de.ayutv.player.dna.engine

/**
 * Was sagen die nächsten Ton-Pakete über die Zeit dieses Blocks? Fehlt im Strom ein Stück Ton, liegen alle folgenden Pakete um dieselbe Länge
 * später; hat nur eines eine falsche Zeit, liegen die folgenden da, wo sie hingehören. Wer erst abwartet, bis genug Blöcke geschrieben
 * sind, um das zu unterscheiden, hat sie an der falschen Stelle gespielt (bis 0.80.5: 0,2 s lang). Die Pakete liegen aber längst im Vorrat, ihre
 * Zeiten stehen fest: Hier wird nachgesehen, bevor der Block geschrieben wird.
 *
 * Reine Logik ohne Android, ein Thread, Zeiten in µs.
 */
internal class SoundAhead {
    // Pakete, die schon beim Decoder sind (der hält einige zurück) …
    private val tookUs = LongArray(TAKEN)
    private val tookDurUs = LongArray(TAKEN)
    private var took = 0
    // … und die nächsten im Vorrat.
    private val nextUs = LongArray(LOOK)
    private val nextDurUs = LongArray(LOOK)
    private var next = 0

    private val apart = LongArray(LOOK + 1)
    private val sorted = LongArray(LOOK + 1)

    /** So viel (µs) später gehört dieser Block, als seine eigene Zeit sagt. Nur gültig, wenn [look] true lieferte. */
    var offsetUs = 0L
        private set

    /** Dasselbe als Mitte aller nächsten Pakete, ohne Rücksicht darauf, wo dieser Block selbst liegt. */
    var middleUs = 0L
        private set

    /** So stark (µs) schwanken die Zeiten der nächsten Pakete. */
    var noiseUs = 0L
        private set

    /** So viel (µs) früher als sein Paket beginnt der Ton, den der Decoder liefert (HE-AAC). Sonst gälte leicht das Paket davor als seines. */
    var earlyUs = 0L

    private var track: Track? = null

    /** [taken] geht jetzt an den Decoder, [waiting] liegt dahinter im Vorrat. */
    fun take(taken: Sample, waiting: Iterable<Sample>) {
        // Andere Tonspur: Ihre Pakete liegen anders, die alten sagen nichts mehr.
        if (taken.track != track) {
            track = taken.track
            took = 0
        }
        take(taken.timeUs, durationOf(taken))
        for (s in waiting) if (s.track == taken.track && !coming(s.timeUs, durationOf(s))) break
    }

    private fun durationOf(s: Sample): Long {
        val a = s.audio
        return if (a != null && a.samplesPerFrame > 0 && a.sampleRate > 0) a.samplesPerFrame * 1_000_000L / a.sampleRate else s.durationUs
    }

    /** Dieses Paket geht jetzt an den Decoder; danach mit [coming] sagen, was hinter ihm im Vorrat liegt. */
    fun take(timeUs: Long, durUs: Long) {
        tookUs[took % TAKEN] = timeUs
        tookDurUs[took % TAKEN] = durUs
        took++
        next = 0
    }

    /** Das nächste Paket im Vorrat. false = mehr werden nicht gebraucht. */
    fun coming(timeUs: Long, durUs: Long): Boolean {
        if (next >= LOOK) return false
        nextUs[next] = timeUs
        nextDurUs[next] = durUs
        return ++next < LOOK
    }

    /** Sieht nach, was hinter dem Block mit der Zeit [ptsUs] kommt. false = zu wenig bekannt. */
    fun look(ptsUs: Long): Boolean {
        // Das Paket dieses Blocks: das mit seiner Zeit, bei gleichen das jüngste (nach einer Wiederholung gibt es sie zweimal). Nicht irgendeines
        // in der Nähe: Hat ein Paket eine falsche Zeit, liegt sie leicht neben der eines anderen.
        var own = -1
        var bestUs = Long.MAX_VALUE
        for (i in took - 1 downTo maxOf(0, took - TAKEN)) {
            val apartUs = kotlin.math.abs(tookUs[i % TAKEN] - earlyUs - ptsUs)
            if (apartUs > tookDurUs[i % TAKEN] / 2 + LENGTH_US || apartUs >= bestUs - SAME_US) continue
            own = i
            bestUs = apartUs
        }
        if (own < 0) return false
        val all = took + next
        fun time(i: Int) = if (i < took) tookUs[i % TAKEN] else nextUs[i - took]
        fun dur(i: Int) = if (i < took) tookDurUs[i % TAKEN] else nextDurUs[i - took]

        var count = 1
        var spanUs = 0L
        apart[0] = 0
        val from = time(own)
        while (own + count < all && count <= LOOK) {
            val before = dur(own + count - 1)
            if (before <= 0) return false
            spanUs += before
            apart[count] = time(own + count) - from - spanUs
            count++
            if (count > LEAST && spanUs >= SPAN_US) break
        }
        if (count <= LEAST || spanUs < LEAST_SPAN_US) return false
        // Stimmt die angegebene Länge der Pakete überhaupt? Sonst sähe jedes Paket wie eine Lücke aus.
        for (i in 0 until count - 1) sorted[i] = apart[i + 1] - apart[i]
        sorted.sort(0, count - 1)
        if (kotlin.math.abs(sorted[(count - 1) / 2]) > maxOf(LENGTH_US, dur(own) * 3 / 100)) return false

        // Schwanken von Paket zu Paket: Eine Lücke im Fenster zählt darin nur einmal.
        for (i in 0 until count - 1) sorted[i] = kotlin.math.abs(apart[i + 1] - apart[i])
        sorted.sort(0, count - 1)
        val shakeUs = sorted[(count - 1) / 2]

        for (i in 0 until count) sorted[i] = apart[i]
        sorted.sort(0, count)
        val middle = sorted[count / 2]
        for (i in 0 until count) sorted[i] = kotlin.math.abs(apart[i] - middle)
        sorted.sort(0, count)
        noiseUs = maxOf(sorted[count / 2], shakeUs)
        middleUs = middle
        // Liegen gleich nach diesem Block mehrere wie er, stimmt seine Zeit, auch wenn kurz danach schon das nächste Stück fehlt.
        val near = maxOf(NEAR_US, sorted[count / 2])
        var like = 0
        var sum = 0L
        for (i in 0 until count) if (kotlin.math.abs(apart[i]) <= near) {
            like++
            sum += apart[i]
        }
        offsetUs = if (like >= ENOUGH) sum / like else middle
        return true
    }

    private companion object {
        /** So viele Pakete hält ein Ton-Decoder höchstens zurück. */
        const val TAKEN = 48
        const val LOOK = 12
        /** Mindestens so viele weitere Pakete, und so lang zusammen. */
        const val LEAST = 5
        const val LEAST_SPAN_US = 60_000L
        const val SPAN_US = 160_000L
        /** So nah beieinander gelten zwei Zeiten als gleich. */
        const val SAME_US = 200L
        const val NEAR_US = 3_000L
        const val ENOUGH = 3
        const val LENGTH_US = 1_500L
    }
}
