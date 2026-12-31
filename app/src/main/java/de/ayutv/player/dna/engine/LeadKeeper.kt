package de.ayutv.player.dna.engine

/**
 * Hält das Bild beim Ton, wenn der Decoder zu langsam ist: Vor jedem Bild wird berechnet, ob es zu spät herauskäme. Wenn ja, fällt es weg,
 * bevor der Decoder Arbeit damit hat – sofern sich kein anderes Bild darauf bezieht.
 *
 * Bis 0.80.5 begann das Auslassen erst, wenn ein fertiges Bild 120 ms zu spät war. Zu dem Zeitpunkt lag im Decoder schon das nächste
 * Dutzend, das ebenfalls zu spät kam, und beendet wurde es 40 ms hinter dem Ton: Bei einem knappen Decoder pendelte das Bild dauernd zwischen
 * 40 und 240 ms zurück (Rundgang 31.12.). Hier wird ausgelassen, solange noch Vorlauf da ist, und zwar genau so viel, wie dem Decoder
 * fehlt: Jedes ausgelassene Bild verbessert die Vorhersage für das nächste, das verteilt sie von selbst gleichmäßig.
 *
 * Vorhergesagt wird aus dem Tempo des Decoders (Zeit je Bild), den Bildern, die er noch vor sich hat, und dem Fehler der letzten
 * Vorhersagen (Decoder halten Bilder zurück, bis die Reihenfolge stimmt).
 *
 * Reine Logik ohne Android, nicht synchronisiert, alle Zeiten in µs.
 */
internal class LeadKeeper(
    /** So viel Vorlauf soll bleiben, solange der Decoder nicht nachkommt. */
    private val targetUs: Long = TARGET_US,
    /** Darunter fällt auch bei einem Decoder, der sonst nachkommt, das nächste Bild ohne Bezug weg. */
    private val leastUs: Long = LEAST_US,
) {
    private class Fed(val ptsUs: Long, val dueUs: Long, val direct: Boolean)

    private val inside = ArrayDeque<Fed>()
    private var newestUs = NONE
    private var reorders = false

    // Zeit je Bild: die letzten Abstände zwischen fertigen Bildern.
    private val gaps = LongArray(WINDOW)
    private var gapCount = 0L
    private var gapSumUs = 0L
    private var lastOutUs = NONE
    private var starved = true

    // Abstand der Bilder im Strom.
    private val seen = LongArray(WINDOW)
    private var seenCount = 0L

    private var biasUs = 0.0
    private var droppedLast = false

    /** Zeit, die der Decoder zuletzt je Bild brauchte, 0 = noch nicht gemessen. */
    val costUs: Long get() = if (gapCount < MEASURE) 0L else gapSumUs / minOf(gapCount, WINDOW.toLong())

    /** Abstand der Bilder im Strom, 0 = noch unbekannt. */
    var intervalUs = 0L
        private set

    /** Tempo des Decoders (1.0 = Echtzeit), null = noch nicht gemessen. Wartet er auf uns, ist es höchstens 1. */
    val speed: Double? get() = if (costUs <= 0 || intervalUs <= 0) null else intervalUs.toDouble() / costUs

    /** Neuer Strom, Sprung oder frischer Decoder. Das gemessene Tempo bleibt, wenn [sameDecoder]. */
    fun reset(sameDecoder: Boolean) {
        inside.clear()
        newestUs = NONE
        seenCount = 0
        lastOutUs = NONE
        starved = true
        biasUs = 0.0
        if (!sameDecoder) {
            gapCount = 0
            gapSumUs = 0
            intervalUs = 0
            reorders = false
        }
    }

    /** Angehalten oder Puffern: Die Zeit bis zum nächsten Bild ist keine Decoder-Zeit. */
    fun interrupt() {
        lastOutUs = NONE
    }

    /** Ein Bild ist an der Reihe (jedes, auch eines, das danach wegfällt). */
    fun offer(ptsUs: Long) {
        val slot = (seenCount % WINDOW).toInt()
        if (seenCount > 0 && kotlin.math.abs(ptsUs - seen[((seenCount - 1) % WINDOW).toInt()]) > BREAK_US) {
            // Zeitsprung im Strom.
            seenCount = 0
            seen[0] = ptsUs
            seenCount = 1
            newestUs = NONE
            return
        }
        seen[slot] = ptsUs
        seenCount++
        if (seenCount < MEASURE || seenCount % 8 != 0L) return
        val n = minOf(seenCount, WINDOW.toLong()).toInt()
        var min = Long.MAX_VALUE
        var max = Long.MIN_VALUE
        for (i in 0 until n) {
            min = minOf(min, seen[i])
            max = maxOf(max, seen[i])
        }
        // Zwei Halbbilder mit derselben Zeit oder Lücken: Das Mittel zählt.
        if (max > min) intervalUs = (max - min) / (n - 1)
    }

    /** So viel vor seiner Zeit käme das Bild heraus, gäbe man es jetzt dem Decoder (negativ = zu spät); null = noch nicht zu sagen. */
    fun leadUs(ptsUs: Long, clockUs: Long, nowUs: Long, playSpeed: Float): Long? {
        val cost = costUs
        if (cost <= 0) return null
        return ((ptsUs - clockUs) / playSpeed).toLong() - (dueUs(nowUs, cost) - nowUs)
    }

    /** Sollte dieses Bild wegfallen? (Ob es darf, entscheidet, wer fragt: nur Bilder ohne Bezug.) */
    fun shouldDrop(ptsUs: Long, clockUs: Long, nowUs: Long, playSpeed: Float): Boolean {
        val lead = leadUs(ptsUs, clockUs, nowUs, playSpeed) ?: return false
        if (lead < leastUs) return true
        // Der Decoder kommt nicht nach: früh und einzeln auslassen, solange noch Vorlauf da ist – nie zwei nacheinander, das ruckelt.
        // Bei Filmen zählt ein Bild 40 ms: Dort muss der Vorlauf für gut zwei Bilder reichen.
        return lead < maxOf(targetUs, intervalUs * 9 / 4) && !droppedLast && costUs * SLOW_PART > intervalUs * 100 / playSpeed
    }

    /** Das zuletzt angebotene Bild fiel wirklich weg. */
    fun dropped() {
        droppedLast = true
    }

    /** Wann ein jetzt übergebenes Bild fertig wäre. */
    private fun dueUs(nowUs: Long, cost: Long): Long {
        val next = if (lastOutUs == NONE || inside.isEmpty()) nowUs + cost else maxOf(nowUs, lastOutUs + cost)
        return next + inside.size * cost + biasUs.toLong()
    }

    /** Dieses Bild ging in den Decoder. */
    fun fed(ptsUs: Long, nowUs: Long) {
        droppedLast = false
        if (inside.isEmpty()) starved = true
        val reordered = newestUs != NONE && ptsUs < newestUs
        if (reordered) reorders = true
        val cost = costUs
        // Bilder, die hinter einem späteren in den Decoder gehen, kommen ohne Umwege heraus; an ihnen wird die Vorhersage gemessen.
        inside.addLast(Fed(ptsUs, if (cost > 0) dueUs(nowUs, cost) else NONE, direct = reordered || !reorders))
        if (inside.size > MAX_INSIDE) inside.removeFirst()
        if (newestUs == NONE || ptsUs > newestUs) newestUs = ptsUs
    }

    /** Dieses Bild kam aus dem Decoder. [waiting] = fertige Bilder warten auf ihre Zeit, der Decoder hatte also Luft. */
    fun out(ptsUs: Long, nowUs: Long, waiting: Boolean) {
        var due = NONE
        var done = 0
        val each = inside.iterator()
        while (each.hasNext()) {
            val fed = each.next()
            // Herauskommen sie nach ihrer Zeit geordnet: Alles davor ist erledigt (oder kam nie).
            if (fed.ptsUs > ptsUs) continue
            if (fed.ptsUs == ptsUs && fed.direct) due = fed.dueUs
            each.remove()
            done++
        }
        // Macht der Decoder aus einem Bild zwei (Halbbilder umgerechnet), gehört das zweite noch zum selben.
        if (done == 0) return
        val from = lastOutUs
        lastOutUs = nowUs
        if (from == NONE || starved) {
            starved = false
            return
        }
        // Kamen welche davor nie heraus (beschädigt, vor der Spulstelle), stecken sie in derselben Zeit.
        val gap = (nowUs - from).coerceIn(0, MAX_GAP_US) / done
        repeat(done) {
            val slot = (gapCount % WINDOW).toInt()
            if (gapCount >= WINDOW) gapSumUs -= gaps[slot]
            gaps[slot] = gap
            gapSumUs += gap
            gapCount++
        }
        if (waiting) {
            // Der Decoder wartet auf uns: Seine Fehler sagen jetzt nichts. Aber zu spät kommt offenbar nichts – was von einem Hänger noch
            // in der Vorhersage steckt, verschwindet, sonst fielen weiter Bilder weg.
            if (biasUs > 0) biasUs -= biasUs / 8
        } else if (due != NONE) biasUs += ((nowUs - due).coerceIn(-MAX_ERROR_US, MAX_ERROR_US)) / 8.0
    }

    companion object {
        const val TARGET_US = 70_000L
        const val LEAST_US = 25_000L
        private const val NONE = Long.MIN_VALUE
        private const val WINDOW = 48
        /** Ab so vielen Bildern gilt die Messung. */
        private const val MEASURE = 8L
        /** Langsamer als Echtzeit ab 3 % (Prozent). */
        private const val SLOW_PART = 97L
        /** Größer ist kein Bild, sondern eine Pause (Decoder ohne Daten, Gerät stand). */
        private const val MAX_GAP_US = 250_000L
        /** Mehr daneben lag kein Decoder, sondern das Gerät stand. */
        private const val MAX_ERROR_US = 100_000L
        private const val MAX_INSIDE = 64
        private const val BREAK_US = 1_000_000L
    }
}
