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
    private var longest = 0L
    private var second = 0L
    private var lastOutUs = NONE
    private var starved = true

    // Abstand der Bilder im Strom.
    private val seen = LongArray(WINDOW)
    private var seenCount = 0L

    private var biasUs = 0.0
    private var droppedLast = false

    /** So viele Bilder weit liegt ein fertiges vorn, wenn alle Ausgabepuffer voll sind: Mehr kann dieser Decoder nicht vorlegen. 0 = nicht bekannt. */
    private var most = 0.0
    private var screenUs = 0L
    /** Dasselbe als Zeit, abzüglich des Wegs zum Bildschirm. */
    private val fullUs: Long get() = if (most <= 0 || intervalUs <= 0) 0L else maxOf(1L, (most * intervalUs / pace).toLong() - screenUs)
    private var outs = 0
    /** Abstände und Vorlauf der letzten fertigen Bilder: Fielen welche weg, reichen dieselben paar Bilder weiter. */
    private val steps = LongArray(MEASURE.toInt())
    private val earlies = DoubleArray(MEASURE.toInt())
    private var outPtsUs = NONE
    private var pace = 1f
    /** Das letzte Bild kam noch mit fast vollem Vorlauf. */
    private var brimful = false
    private var brimfulRun = 0
    /** [most] steht fest: Der Vorlauf blieb eine Weile so (er kommt mit, mehr fasst er nur nicht), oder die Zahl der Plätze ist bekannt. */
    private var settled = false
    /** So viel Vorlauf ist gewünscht, solange der Decoder nicht nachkommt. Bei Filmen zählt ein Bild 40 ms: Dort muss er für gut zwei reichen. */
    private val goalUs: Long get() = maxOf(targetUs, intervalUs * 9 / 4)
    /** Mit seinen wenigen Ausgabepuffern liegt dieser Decoder nie weit vorn, auch wenn er mitkommt: Sind sie voll, bremst ihn der Bildschirm. */
    private val tight: Boolean get() = fullUs in 1 until goalUs * 2 && (bestSpeed ?: 9.0) >= HOPELESS && (settled || brimful && outs <= LEARN)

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
    private var proven = false
    /** So oft wurde vorgesorgt, ohne dass er seither ohne Vorlauf war. */
    private var cared = 0
    private var waited = false
    /** So weit lag die Vorhersage zuletzt daneben (quadratisches Mittel). */
    private var errorUs = 0.0

    // Bremse ([enough]): So viele Bilder darf ein Decoder, der nicht nachkommt, vor sich haben.
    private var mostInside = BRAKE
    private var braking = false
    private var lastFedUs = NONE
    /** Dann ist das letzte fertige Bild zu sehen. */
    private var lastShownUs = NONE
    /** So weit vor seiner Zeit kam es. */
    private var lastLeadUs = 0L
    // Probe, ob er mit mehr Bildern schneller wäre: gezählte Bilder, ihre Zeit, und was mit wenigen herauskam.
    private var trial = Trial.FEW
    private var trialCount = 0
    private var trialSumUs = 0L
    private var fewCostUs = 0L

    private enum class Trial { FEW, MORE, DONE }

    /** Zeit, die der Decoder zuletzt je Bild brauchte, 0 = noch nicht gemessen. */
    val costUs: Long get() {
        if (gapCount < MEASURE) return 0L
        val n = minOf(gapCount, WINDOW.toLong()).toInt()
        // Ein einzelner Hänger ist nicht das Tempo des Decoders.
        return if (longest > second * 5 / 2) (gapSumUs - longest) / (n - 1) else gapSumUs / n
    }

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
        lastShownUs = NONE
        lastFedUs = NONE
        starved = true
        biasUs = 0.0
        if (!sameDecoder) {
            gapCount = 0
            gapSumUs = 0
            intervalUs = 0
            reorders = false
            forget()
            easy = 0
            offeredCount = 0
            errorUs = 0.0
            most = 0.0
            outs = 0
            brimful = false
            brimfulRun = 0
            settled = false
            mostInside = BRAKE
            braking = false
            trial = Trial.FEW
            trialCount = 0
            trialSumUs = 0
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

    /** Was er langsam konnte, gilt nicht mehr. [all] = auch der lange Mittelwert nicht. */
    private fun forget(all: Boolean = true) {
        busyCount = 0
        learned = false
        bestSpeed = null
        if (!all) return
        meanBusyUs = 0.0
        meanCount = 0
        proven = false
        cared = 0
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
        if (kotlin.math.abs(playSpeed / pace - 1) > 0.1) {
            // Anderes Abspieltempo: Was eben noch Warten war, sähe jetzt aus wie ein langsamer Decoder.
            gapCount = 0
            gapSumUs = 0
        }
        pace = playSpeed
        val lead = leadUs(ptsUs, clockUs, nowUs, playSpeed) ?: return false
        val slow = slow(playSpeed)
        if (lead < if (tight) minOf(leastUs, if (slow) fullUs / 2 else fullUs / 8) else leastUs) return true
        // Reicht es auch ohne alles Entbehrliche kaum: Jedes weitere brächte das Ende der Bildgruppe um ein Bild, auf das es ankommt.
        if ((bestSpeed ?: 9.0) < HOPELESS * playSpeed) return true
        // Der Decoder kommt nicht nach: früh und einzeln auslassen, solange noch Vorlauf da ist – nie zwei nacheinander, das ruckelt.
        return lead < (if (tight) fullUs * 3 / 4 else goalUs) && !droppedLast && slow
    }

    /**
     * Es geht erst beim nächsten Schlüsselbild weiter: Dass er dort weit voraus ist, heißt nicht, dass er mitkommt. [late] = er kam
     * nicht nach, sonst nur vorgesorgt.
     */
    fun jumped(late: Boolean) {
        brimfulRun = 0
        easy = 0
        if (late) {
            proven = true
            cared = 0
        } else cared++
    }

    /**
     * Lohnt es sich, für die nächste Bildgruppe vorzusorgen? Nur wenn er schon einmal nicht nachkam. Und blieb er lange weit voraus, zeigt
     * erst eine Gruppe ohne, ob das vom Vorsorgen kam oder er inzwischen schnell genug ist.
     */
    val precaution: Boolean get() = proven && cared < CARE

    private fun slow(playSpeed: Float) = costUs * SLOW_PART > intervalUs * 100 / playSpeed

    /**
     * Steckt in einem Decoder, der nicht nachkommt, schon genug? Dann bekommt er das nächste Bild erst, wenn eines fertig ist.
     *
     * Ein Decoder nimmt 11, mancher 16 Bilder auf Vorrat an. Was einmal drin ist, kostet ihn Zeit, auch wenn es längst zu spät kommt: Bei halbem Tempo
     * ist das eine halbe Sekunde, und so weit voraus musste entschieden werden, was wegfällt. Beim Öffnen eines Senders war das nächste Schlüsselbild
     * dann schon nicht mehr zu schaffen, und das Bild stand zwei statt einer Sekunde (Gerätetest 31.12., Decoder 47 %: 2,8 s bis zum Bild).
     *
     * Gebremst wird nur unter [BRAKE_PART] Tempo und wenn die fertigen Bilder fast zu spät kommen: Wer mitkommt, bekommt alles wie bisher. Und nicht
     * jeder kommt mit so wenig aus: Mancher gibt erst etwas heraus, wenn mehr in ihm steckt ([stallUs]), mancher arbeitet an mehreren zugleich
     * ([compare]). Dann bekommt er mehr.
     */
    fun enough(nowUs: Long, playSpeed: Float): Boolean {
        braking = intervalUs > 0 && costUs * BRAKE_PART > intervalUs * 100 / playSpeed && lastLeadUs < intervalUs
        if (!braking || inside.size < mostInside || lastOutUs == NONE) return false
        // Solange fertige Bilder auf ihre Zeit warten, fehlen ihm nur freie Ausgabepuffer.
        if (nowUs - maxOf(lastOutUs, lastShownUs, lastFedUs) <= stallUs) return true
        mostInside = inside.size + 1
        return false
    }

    /** So lange ohne fertiges Bild, und der Decoder wartet auf uns statt wir auf ihn. */
    val stallUs: Long get() = costUs * 3 / 2 + STALL_US

    /** Ein Bild mit Bremse brauchte [gapUs]. Ab und zu darf er eine Weile mehr haben: Ist er damit schneller, war die Bremse schuld, und sie fällt weg. */
    private fun compare(gapUs: Long) {
        if (++trialCount <= 0) return
        trialSumUs += gapUs
        if (trialCount < if (trial == Trial.DONE) TRIAL_EVERY else TRIAL) return
        val cost = trialSumUs / trialCount
        trialCount = 0
        trialSumUs = 0
        when (trial) {
            Trial.FEW -> {
                fewCostUs = cost
                mostInside += MORE
                trial = Trial.MORE
                trialCount = -MORE
            }
            Trial.MORE -> {
                mostInside = if (cost * 10 < fewCostUs * 9) MAX_INSIDE else mostInside - MORE
                trial = Trial.DONE
            }
            Trial.DONE -> {
                // Wartete er nur wegen eines Hängers vergeblich, genügt wieder weniger.
                if (mostInside in BRAKE + 1 until MAX_INSIDE) mostInside--
                trial = Trial.FEW
            }
        }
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
        lastFedUs = nowUs
        inside.addLast(Fed(ptsUs, if (cost > 0) dueUs(nowUs, cost) else NONE, direct = reordered || !reorders, needed))
        if (inside.size > MAX_INSIDE) inside.removeFirst()
        if (newestUs == NONE || ptsUs > newestUs) newestUs = ptsUs
    }

    /**
     * Dieses Bild kam aus dem Decoder. [waiting] = fertige Bilder warten auf ihre Zeit, der Decoder hatte also Luft. [earlyUs] = so weit
     * vor seiner Zeit ([Long.MIN_VALUE] = nicht bekannt), [screenUs] = so viel davon vergeht noch bis zum Bildschirm. [room] = so viele
     * fertige Bilder haben Platz, und [waiting] heißt, dass der (fast) voll ist; 0 = nicht bekannt, das regelt der Decoder des Geräts.
     */
    fun out(ptsUs: Long, nowUs: Long, waiting: Boolean, earlyUs: Long = NONE, screenUs: Long = 0, room: Int = 0) {
        this.screenUs = screenUs
        lastShownUs = if (earlyUs == NONE) NONE else nowUs + earlyUs.coerceIn(0, MAX_HELD_US)
        if (earlyUs != NONE) lastLeadUs = earlyUs - screenUs
        if (room > 0) {
            most = room.toDouble()
            settled = true
            done(ptsUs, nowUs, waiting, waiting)
            return
        }
        if (earlyUs != NONE && intervalUs > 0) {
            steps[outs % steps.size] = if (outPtsUs == NONE) 0 else ptsUs - outPtsUs
            outPtsUs = ptsUs
            earlies[outs % steps.size] = earlyUs * pace / maxOf(intervalUs, steps.max()).toDouble()
            // Nicht das größte: Einzelne liegen weit daneben, wenn die Uhr neu gestellt wird.
            if (++outs >= steps.size * 2) most = maxOf(most, earlies.sortedArray()[steps.size / 2])
            brimful = fullUs > 0 && earlyUs - screenUs >= fullUs * 3 / 4
            brimfulRun = if (brimful) brimfulRun + 1 else 0
            if (brimfulRun > LEARN && !settled) {
                settled = true
                // Was bis hier wie Arbeitszeit aussah, war Warten auf den Bildschirm.
                forget()
            }
        }
        val full = earlyUs != NONE && settled && tight && brimful
        done(ptsUs, nowUs, waiting || full, full)
    }

    private fun done(ptsUs: Long, nowUs: Long, waiting: Boolean, full: Boolean) {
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
            if (++easy >= WINDOW * 2) forget(all = !proven || cared >= CARE)
        } else if (!waited) {
            if (braking && mostInside < MAX_INSIDE) repeat(done) { compare(gap) }
            easy = 0
            cared = 0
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
        // Bremst ihn der Bildschirm, ist der Abstand zum vorigen Bild keine Arbeitszeit. Fielen Bilder weg, ist er doppelt so groß – der
        // Decoder sähe immer langsamer aus, und es fiele jedes zweite weg, ohne Not.
        val spent = if (full && intervalUs > 0) minOf(gap, (intervalUs / pace).toLong()) else gap
        repeat(done) {
            val slot = (gapCount % WINDOW).toInt()
            if (gapCount >= WINDOW) gapSumUs -= gaps[slot]
            gaps[slot] = spent
            gapSumUs += spent
            gapCount++
        }
        longest = 0
        second = 0
        for (i in 0 until minOf(gapCount, WINDOW.toLong()).toInt()) {
            if (gaps[i] > longest) {
                second = longest
                longest = gaps[i]
            } else second = maxOf(second, gaps[i])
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
        /** Nach so vielen vorsorglichen Sprüngen einmal keiner. */
        private const val CARE = 20
        /** So viele Bilder zeigen, wie viel Vorlauf ein Decoder halten kann. */
        private const val LEARN = 24
        /** Langsamer als Echtzeit ab 3 % (Prozent). */
        private const val SLOW_PART = 97L
        /** Größer ist kein Bild, sondern eine Pause (Decoder ohne Daten, Gerät stand). */
        private const val MAX_GAP_US = 250_000L
        /** Mehr daneben lag kein Decoder, sondern das Gerät stand. */
        private const val MAX_ERROR_US = 100_000L
        private const val MAX_INSIDE = 64
        /** So viele Bilder stecken höchstens in einem Decoder, der nicht nachkommt: Er hat immer das nächste, und die Reihenfolge lässt sich herstellen. */
        private const val BRAKE = 6
        /** So viele mehr zur Probe ([compare]), über so viele Bilder gemessen, und nach so vielen wieder. */
        private const val MORE = 6
        private const val TRIAL = 32
        private const val TRIAL_EVERY = 1_000
        private const val STALL_US = 10_000L
        /** Gebremst wird erst unter diesem Tempo (Prozent): Knapp unter Echtzeit ist der Vorrat im Decoder noch zu schaffen. */
        private const val BRAKE_PART = 80L
        /** Länger wartet kein fertiges Bild (Schutz vor einer verstellten Uhr). */
        private const val MAX_HELD_US = 3_000_000L
        private const val BREAK_US = 1_000_000L
    }
}
