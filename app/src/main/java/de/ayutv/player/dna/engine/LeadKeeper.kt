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
    private class Fed(val ptsUs: Long, var dueUs: Long, val direct: Boolean, val needed: Boolean)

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

    // Wie schnell käme er voran, fiele alles Entbehrliche weg? Gezählt wird nur, solange er nicht auf uns wartet.
    private val busy = LongArray(WINDOW)
    private val busyNeeded = BooleanArray(WINDOW)
    private var busyCount = 0L
    private val offeredNeeded = BooleanArray(WINDOW)
    private var offeredCount = 0L
    /** [bestSpeed] ist mit Bezugsbildern allein gemessen, nicht nur geschätzt. */
    private var learned = false
    /** Mittlere Zeit je Bild über einen langen Zeitraum, solange er nicht auf uns wartete. */
    private var meanBusyUs = 0.0
    private var meanCount = 0
    private var easy = 0
    private var waited = false
    /** So weit lag die Vorhersage zuletzt daneben (quadratisches Mittel). */
    private var errorUs = 0.0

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
            busyCount = 0
            offeredCount = 0
            learned = false
            bestSpeed = null
            meanBusyUs = 0.0
            meanCount = 0
            errorUs = 0.0
        }
    }

    /** Bezieht sich auf das zuletzt angebotene Bild ein anderes ([needed])? Fürs Tempo ohne alles Entbehrliche. */
    fun kind(needed: Boolean) {
        offeredNeeded[(offeredCount++ % WINDOW).toInt()] = needed
    }

    /**
     * So schnell kommt der Decoder voran, wenn alles Entbehrliche wegfällt (1.0 = Echtzeit), null = noch nicht zu sagen. Unter 1 hilft
     * Auslassen allein nicht mehr.
     *
     * Solange er noch entbehrliche Bilder bekommt, ist das eine Obergrenze: Bezugsbilder machen mindestens so viel Arbeit wie der
     * Durchschnitt. Bekam er zuletzt nur noch Bezugsbilder, stimmt der Wert und wird gemerkt – sonst fiele das Bild nach jedem Sprung erst
     * wieder zurück, bis es sich neu herausstellt.
     */
    var bestSpeed: Double? = null
        private set

    /**
     * Dasselbe als wahrscheinlichster Wert, über viele Bilder gemittelt: [bestSpeed] rechnet im Zweifel für den Decoder und hält einen
     * mit 93 % leicht für ausreichend. Zum Vorsorgen, wo ein Irrtum nur ein paar Bilder kostet.
     */
    val likelySpeed: Double? get() {
        val offered = minOf(offeredCount, WINDOW.toLong()).toInt()
        if (meanCount < WINDOW || offered < KINDS || intervalUs <= 0) return null
        return intervalUs / (maxOf(1, (0 until offered).count { offeredNeeded[it] }).toDouble() / offered * meanBusyUs)
    }

    private fun judge() {
        val n = minOf(busyCount, WINDOW.toLong()).toInt()
        val offered = minOf(offeredCount, WINDOW.toLong()).toInt()
        if (n < MEASURE) return
        var sum = 0L
        var max = 0L
        var second = 0L
        var needed = 0
        for (i in 0 until n) {
            sum += busy[i]
            if (busy[i] > max) {
                second = max
                max = busy[i]
            } else second = maxOf(second, busy[i])
            if (busyNeeded[i]) needed++
        }
        // Ein einzelner Hänger ist nicht das Tempo des Decoders.
        val mean = if (max > second * 5 / 2) (sum - max) / (n - 1) else sum / n
        if (offered < KINDS || intervalUs <= 0) return
        // Zugunsten des Decoders gerechnet: Aus wenigen ungleichen Bildern lässt sich sein Tempo nicht aufs Prozent genau sagen.
        val cost = mean - 2 * errorUs / kotlin.math.sqrt(n * (inside.size + 1.0))
        val share = maxOf(1, (0 until offered).count { offeredNeeded[it] }).toDouble() / offered
        val most = intervalUs / (share * maxOf(1.0, cost))
        val pure = needed * 10 >= n * 9
        val known = bestSpeed.takeIf { learned }
        bestSpeed = if (pure || known == null || most < known) most else known
        learned = learned || pure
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
        // Reicht es auch ohne alles Entbehrliche kaum: Jedes weitere brächte das Ende der Bildgruppe um ein Bild, auf das es ankommt.
        if ((bestSpeed ?: 9.0) < HOPELESS * playSpeed) return true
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
        val start = if (lastOutUs == NONE || inside.isEmpty()) nowUs + cost else maxOf(nowUs, lastOutUs + cost)
        return start + inside.size * cost + biasUs.toLong()
    }

    /** Dieses Bild ging in den Decoder. [needed] = ein anderes bezieht sich darauf. */
    fun fed(ptsUs: Long, nowUs: Long, needed: Boolean = true) {
        droppedLast = false
        if (inside.isEmpty()) starved = true
        val reordered = newestUs != NONE && ptsUs < newestUs
        if (reordered) reorders = true
        val cost = costUs
        // Bilder, die hinter einem späteren in den Decoder gehen, kommen ohne Umwege heraus; an ihnen wird die Vorhersage gemessen.
        inside.addLast(Fed(ptsUs, if (cost > 0) dueUs(nowUs, cost) else NONE, direct = reordered || !reorders, needed))
        if (inside.size > MAX_INSIDE) inside.removeFirst()
        if (newestUs == NONE || ptsUs > newestUs) newestUs = ptsUs
    }

    /** Dieses Bild kam aus dem Decoder. [waiting] = fertige Bilder warten auf ihre Zeit, der Decoder hatte also Luft. */
    fun out(ptsUs: Long, nowUs: Long, waiting: Boolean) {
        var due = NONE
        var done = 0
        var needed = 0
        val each = inside.iterator()
        while (each.hasNext()) {
            val fed = each.next()
            // Herauskommen sie nach ihrer Zeit geordnet: Alles davor ist erledigt (oder kam nie).
            if (fed.ptsUs > ptsUs) continue
            if (fed.ptsUs == ptsUs && fed.direct) due = fed.dueUs
            each.remove()
            done++
            if (fed.needed) needed++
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
        if ((waiting || waited) && costUs > 0 && gap > costUs * 3) {
            // Er stand vor einem Schlüsselbild und wartete auf dessen Zeit. Das ist keine Arbeit: Er sähe sonst viel langsamer aus, als er ist,
            // und an dem, was so lange in ihm steckte, lässt sich die Vorhersage nicht messen.
            for (fed in inside) fed.dueUs = NONE
            waited = waiting
            return
        }
        if (waiting) {
            // Er ist weit voraus: Was er langsam konnte, gilt nicht mehr, wenn das so bleibt.
            if (++easy >= WINDOW * 2) {
                busyCount = 0
                learned = false
                bestSpeed = null
            }
        } else if (!waited) {
            easy = 0
            repeat(done) {
                val slot = (busyCount++ % WINDOW).toInt()
                busy[slot] = gap
                busyNeeded[slot] = it < needed
                meanCount = minOf(meanCount + 1, LONG_WINDOW)
                meanBusyUs += ((if (meanCount > WINDOW) minOf(gap.toDouble(), meanBusyUs * 4) else gap.toDouble()) - meanBusyUs) / meanCount
            }
            judge()
        }
        waited = waiting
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
        } else if (due != NONE) {
            val error = (nowUs - due).coerceIn(-MAX_ERROR_US, MAX_ERROR_US).toDouble()
            biasUs += error / 8
            errorUs = kotlin.math.sqrt(errorUs * errorUs * 15 / 16 + error * error / 16)
        }
    }

    companion object {
        const val TARGET_US = 70_000L
        const val LEAST_US = 25_000L
        private const val NONE = Long.MIN_VALUE
        private const val WINDOW = 48
        private const val LONG_WINDOW = 200
        /** So viele Bilder zeigen, wie viele davon entbehrlich sind. */
        private const val KINDS = 16
        /** Ist er selbst ohne alles Entbehrliche nur so schnell, fällt es immer weg. */
        private const val HOPELESS = 1.03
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
