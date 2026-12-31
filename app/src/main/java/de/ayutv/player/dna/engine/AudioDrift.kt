package de.ayutv.player.dna.engine

/**
 * Passt der geschriebene Ton noch zu seinen Zeiten im Strom? Die Uhr zählt die gespielten Proben ab dem ersten Block. Fehlt im
 * Strom ein Stück Ton, folgte das nächste nahtlos darauf: Ab da lief der Ton dem Bild um die Länge der Lücke voraus, bis zum
 * nächsten Zeitsprung oder Umschalten.
 *
 * Bis 0.80.2 wurde erst ab einer Viertelsekunde eingegriffen, bis 0.80.5 ab 40 ms (Windows 60 ms), und beides zu spät: Eine Lücke fiel erst auf,
 * wenn acht Blöcke dahinter schon an der falschen Stelle geschrieben waren. Verlangt sind unter 10 ms, als Höchstwert. Deshalb:
 * - Eine Lücke ab [STEP_US] wird genau dort gefüllt, wo der Ton fehlt, doppelter Ton genau dort herausgeschnitten: Was hinter dem Block kommt,
 *   sagen die Pakete im Vorrat ([SoundAhead]). Liegen dort keine (Live an der Kante), entscheiden die nächsten [CONFIRM] Blöcke.
 * - Was langsam zusammenkommt, gleicht [stretch] ab [START_US] unhörbar aus: Der Ton wird um ein paar Tausendstel länger oder kürzer.
 *
 * Schwanken die Zeiten eines Stroms von sich aus, steigt die Grenze für eine Lücke mit ([noiseUs]); es zählt ihr Mittel.
 *
 * Nur für dekodierten Ton (Durchreichen: [SoundTimes]). Ohne Android-Klassen, Zeiten in µs.
 */
class AudioDrift {
    private var firstUs = NONE
    private var rate = 0
    private var frames = 0L
    /** So viele Blöcke in Folge liegen schon weit daneben (ein einzelner mit falscher Zeit zählt nicht). */
    private var off = 0
    private var skipping = false
    /** Wann zuletzt eingegriffen wurde, weil die Zeiten stetig wegliefen: Kommt das oft vor, taugen sie nicht. */
    private val fixes = ArrayDeque<Long>()
    /** Dasselbe für Lücken (Aussetzer beim Anbieter): Die sind echt, auch wenn viele kommen. */
    private val holes = ArrayDeque<Long>()
    /** Wann auf gefüllten Ton ein Schnitt folgte oder umgekehrt: Schwankt der Strom so in ganzen Stücken, fehlt dort nichts. */
    private val turns = ArrayDeque<Long>()
    private var lastStepUs = 0L
    private var suddenly = false
    private var beforeUs = 0L
    /** So viele Blöcke in Folge liegen auf einmal woanders als bisher, und der kleinste Abstand dabei. */
    private var holeBlocks = 0
    private var holeUs = 0L
    private var givenUpAtMs = 0L
    private var pauseMs = PAUSE_MS
    /** Die Zeiten dieses Stroms taugen nicht dafür: vorerst nicht mehr eingreifen. */
    var givenUp = false
        private set

    /** So weit (µs) ist der Ton seiner Zeit gerade voraus (−: hinterher), ruhig gemittelt: So weit sind Bild und Ton auseinander. */
    var meanUs = 0L
        private set
    private var mean = 0.0
    private var meanBlocks = 0
    private var stretching = false

    /** So stark schwanken die Zeiten der Blöcke um ihr Mittel. */
    private var noiseUs = 0.0
    private var noiseBlocks = 0

    /**
     * Neue Tonausgabe bzw. neue Stelle: Der erste Block hat die Zeit [ptsUs]. Liefert, wo der Ton wirklich beginnt: Schwanken die Zeiten, sagt
     * eine einzelne wenig, und alles danach läge um ihren Fehler daneben. Dann gilt das Mittel der nächsten Pakete ([ahead]).
     */
    internal fun start(ptsUs: Long, rate: Int, ahead: SoundAhead? = null): Long {
        val known = ahead != null && ahead.look(ptsUs) && ahead.noiseUs > SAME_US
        firstUs = if (known && kotlin.math.abs(ahead!!.middleUs) <= NOISES * ahead.noiseUs) ptsUs + ahead.middleUs else ptsUs
        noiseUs = if (known) ahead!!.noiseUs.toDouble() else 0.0
        noiseBlocks = 0
        this.rate = rate
        frames = 0
        off = 0
        beforeUs = 0L
        skipping = false
        settle(0.0)
        return firstUs
    }

    fun wrote(count: Int) {
        frames += count
    }

    /** Ab jetzt liegt der Ton bei [driftUs]: Der Mittelwert beginnt dort neu. */
    private fun settle(driftUs: Double) {
        mean = driftUs
        meanUs = driftUs.toLong()
        meanBlocks = 0
        holeBlocks = 0
        stretching = false
    }

    /**
     * Vor einem Block mit der Zeit [ptsUs]: 0 = spielen, größer = erst so lange Stille schreiben, kleiner = so viel vom Anfang des Blocks
     * weglassen (ist er kürzer, ganz). [nowMs] = Echtzeit, für die Grenze gegen ständiges Eingreifen. [ahead] = die nächsten Pakete.
     */
    internal fun check(ptsUs: Long, nowMs: Long, ahead: SoundAhead? = null): Long {
        if (firstUs == NONE || rate <= 0) return 0
        if (givenUp) {
            // Eine schlechte Minute darf den Ton nicht für den Rest des Abends danebenliegen lassen: später noch einmal versuchen.
            if (nowMs - givenUpAtMs < pauseMs) return 0
            givenUp = false
            pauseMs *= 2
            fixes.clear()
            holes.clear()
            turns.clear()
        }
        val driftUs = ptsUs - (firstUs + frames * 1_000_000L / rate)
        // Größeres sind Zeitsprünge oder lange Lücken: Dafür sorgt die Ton-Schleife selbst.
        if (driftUs > MAX_US || driftUs < -MAX_US) {
            off = 0
            skipping = false
            return 0
        }
        if (skipping) {
            if (driftUs < -SAME_US) return driftUs
            skipping = false
            settle(driftUs.toDouble())
        }
        // Eine Lücke, und die Pakete dahinter bestätigen sie: genau hier füllen.
        val known = ahead != null && kotlin.math.abs(driftUs - mean) >= stepUs(0L) && ahead.look(ptsUs)
        if (known) {
            val limit = stepUs(ahead!!.noiseUs)
            val away = driftUs - mean
            // Fehlt gleich danach noch ein Stück (in dieselbe Richtung), ist hier erst das eigene dran.
            val stairs = kotlin.math.abs(ahead.offsetUs) >= limit && (ahead.offsetUs > 0) == (away > 0)
            val target = if (stairs) driftUs else driftUs + ahead.offsetUs
            val step = target - mean
            if (kotlin.math.abs(driftUs - mean) >= limit) {
                // Nur dieser Block hat eine falsche Zeit: Er sagt auch über das Mittel nichts.
                if (kotlin.math.abs(step) < limit || (step > 0) != (driftUs > mean)) {
                    holeBlocks = 0
                    off = 0
                    return 0
                }
                off = 0
                if (kotlin.math.abs(target) <= MAX_US) return hole(target.toLong(), nowMs, known = true)
            }
        }
        if (driftUs !in -LIMIT_US..LIMIT_US) {
            if (off == 0) suddenly = kotlin.math.abs(driftUs - beforeUs) >= SUDDEN_US
            if (++off < FAR_CONFIRM) return 0
            off = 0
            if (if (suddenly) many(holes, nowMs, MANY_HOLES) else many(fixes, nowMs, MANY)) {
                giveUp(nowMs)
                return 0
            }
            return fix(driftUs)
        }
        off = 0
        beforeUs = driftUs
        return near(driftUs, nowMs, known)
    }

    /** Ab hier ist es eine Lücke und kein Schwanken. */
    private fun stepUs(aheadNoiseUs: Long): Double =
        maxOf(STEP_US, (if (noiseBlocks < NOISE_BLOCKS) FIRST_NOISES else NOISES) * maxOf(noiseUs, aheadNoiseUs.toDouble()))

    /**
     * Ohne Blick in den Vorrat: Sprang die Zeit auf einmal und bleibt dort, fehlt ein Stück Ton (oder kam doppelt). Sonst nur mitteln.
     * [known]: Der Vorrat sagt, es ist keine Lücke.
     */
    private fun near(driftUs: Long, nowMs: Long, known: Boolean): Long {
        val step = driftUs - mean
        if (!known && kotlin.math.abs(step) >= maxOf(stepUs(0L), BLIND_US)) {
            val same = holeBlocks > 0 && (step > 0) == (holeUs - mean > 0)
            holeUs = if (!same || kotlin.math.abs(step) < kotlin.math.abs(holeUs - mean)) driftUs else holeUs
            holeBlocks = if (same) holeBlocks + 1 else 1
            if (holeBlocks < CONFIRM) return 0
            return hole(holeUs, nowMs, known = false)
        }
        holeBlocks = 0
        // Am Anfang schnell, dann ruhig.
        if (meanBlocks < MEAN_BLOCKS) meanBlocks++
        mean += step / meanBlocks.coerceIn(8, MEAN_BLOCKS)
        if (noiseBlocks < NOISE_BLOCKS) noiseBlocks++
        noiseUs += (kotlin.math.abs(step).coerceAtMost(MOST_NOISE_US) - noiseUs) / NOISE_BLOCKS
        meanUs = mean.toLong()
        return 0
    }

    /** Der Ton gehört [targetUs] weiter hinten hin (−: vorn), und zwar ab diesem Block. */
    private fun hole(targetUs: Long, nowMs: Long, known: Boolean): Long {
        holeBlocks = 0
        // Von der alten Abweichung zurück an die richtige Stelle gesprungen: nichts zu tun.
        if (targetUs in -SAME_US..SAME_US) {
            settle(targetUs.toDouble())
            return 0
        }
        // Was der Vorrat bestätigt, fehlt wirklich, auch wenn es bei schlechtem Empfang im Sekundentakt geschieht. Nur wenn es ständig hin und
        // her geht (oder ohne Vorrat: zu oft kommt), sind es keine Lücken, die Zeiten taugen nicht. Kleines gleicht dann das Strecken aus.
        val turned = lastStepUs != 0L && (lastStepUs > 0) != (targetUs > 0)
        lastStepUs = targetUs
        if (if (known) turned && many(turns, nowMs, MANY_TURNS) else many(holes, nowMs, MANY_HOLES)) {
            if (targetUs !in -LIMIT_US..LIMIT_US) giveUp(nowMs) else {
                settle(targetUs.toDouble())
                meanBlocks = MEAN_BLOCKS
            }
            return 0
        }
        return fix(targetUs)
    }

    private fun giveUp(nowMs: Long) {
        givenUp = true
        givenUpAtMs = nowMs
        settle(0.0)
    }

    private fun fix(driftUs: Long): Long {
        settle(0.0)
        beforeUs = 0L
        skipping = driftUs < 0
        return driftUs
    }

    /** Griff schon [most]-mal in der letzten Minute ein? Sonst mitzählen. */
    private fun many(list: ArrayDeque<Long>, nowMs: Long, most: Int): Boolean {
        while (list.isNotEmpty() && nowMs - list.first() > WINDOW_MS) list.removeFirst()
        if (list.size >= most) return true
        list.addLast(nowMs)
        return false
    }

    /** So viel länger (>1) oder kürzer (<1) soll der nächste Block gespielt werden, damit der Ton an seine Zeit zurückkommt; 1 = unverändert. */
    fun stretch(): Double {
        if (givenUp || skipping || holeBlocks > 0 || meanBlocks < MEAN_BLOCKS) return 1.0
        val away = kotlin.math.abs(mean)
        if (away >= maxOf(START_US.toDouble(), noiseUs * 4 / 5)) stretching = true else if (away <= STOP_US) stretching = false
        return if (stretching) 1 + (mean / STRETCH_OVER_US).coerceIn(-MAX_STRETCH, MAX_STRETCH) else 1.0
    }

    companion object {
        private const val NONE = Long.MIN_VALUE
        /** Ab hier in jedem Fall eingreifen (Media3 ab 200 ms). */
        const val LIMIT_US = 250_000L
        const val MAX_US = 3_000_000L
        private const val FAR_CONFIRM = 3
        private const val MANY = 8
        private const val MANY_HOLES = 40
        private const val MANY_TURNS = 8
        private const val WINDOW_MS = 60_000L
        /** So lange nicht mehr eingreifen, beim nächsten Mal doppelt so lange. */
        private const val PAUSE_MS = 120_000L
        /** Eine Lücke auf einmal, die der Vorrat bestätigt: ab so viel füllen. Der kürzeste Rahmen, der verloren gehen kann, dauert länger. */
        private const val STEP_US = 5_000.0
        /** Schwanken die Zeiten im Mittel um so viel, beginnt eine Lücke erst beim Dreifachen. */
        private const val NOISES = 3
        /** Solange das Schwanken nur aus wenigen Paketen geschätzt ist. */
        private const val FIRST_NOISES = 6
        private const val NOISE_BLOCKS = 40
        private const val MOST_NOISE_US = 30_000.0
        /** Ohne Blick in den Vorrat: ab so viel, wenn [CONFIRM] Blöcke in Folge dabei bleiben. */
        private const val BLIND_US = 12_000.0
        private const val CONFIRM = 5
        /** So viel neben der letzten Abweichung kommt eine große nicht von allmählich. */
        private const val SUDDEN_US = 60_000L
        /** Was darunter bleibt, ist an seiner Stelle. */
        private const val SAME_US = 1_000L
        /** Mittelwert über so viele Blöcke (rund eine halbe Sekunde). */
        private const val MEAN_BLOCKS = 24
        /** Die Grenze sind 10 ms: Bis eingegriffen wird und es wirkt, kommt noch etwas dazu. */
        const val START_US = 5_000L
        private const val STOP_US = 1_000L
        /** In dieser Zeit (µs) soll die Abweichung weg sein, höchstens aber 2 % länger oder kürzer. */
        private const val STRETCH_OVER_US = 1_000_000.0
        private const val MAX_STRETCH = 0.02
    }
}
