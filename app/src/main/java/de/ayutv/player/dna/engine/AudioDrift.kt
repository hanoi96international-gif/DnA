package de.ayutv.player.dna.engine

/**
 * Passt der geschriebene Ton noch zu seinen Zeiten im Strom? Die Uhr zählt die gespielten Proben ab dem ersten Block. Fehlt im
 * Strom ein Stück Ton, folgte das nächste nahtlos darauf: Ab da lief der Ton dem Bild um die Länge der Lücke voraus, bis zum
 * nächsten Zeitsprung oder Umschalten. Die Windows-App füllt solche Lücken schon mit Stille, hier fehlte das.
 *
 * Bis 0.80.2 geschah das erst ab einer Viertelsekunde: Kleinere Lücken und Zeiten, die langsam wegliefen, blieben als Versatz stehen
 * (Rückmeldung 30.12.: „die Synchronität geht zwischendurch verloren“). Jetzt gilt:
 * - Eine Lücke ab [HOLE_US] wird gleich gefüllt (wie in der Windows-App) – fehlen tut der Ton dort ohnehin.
 * - Was langsam zusammenkommt, gleicht [stretch] ab [START_US] unhörbar aus: Der Ton wird ein wenig länger oder kürzer.
 *
 * Nur für dekodierten Ton (beim Durchreichen lässt sich keine Stille schreiben). Ohne Android-Klassen, Zeiten in µs.
 */
class AudioDrift {
    private var firstUs = NONE
    private var rate = 0
    private var frames = 0L
    /** So viele Blöcke in Folge liegen schon daneben (ein einzelner mit falscher Zeit zählt nicht). */
    private var off = 0
    private var skipping = false
    /** Wann zuletzt eingegriffen wurde, weil die Zeiten stetig wegliefen: Kommt das oft vor, taugen sie nicht. */
    private val fixes = ArrayDeque<Long>()
    /** Dasselbe für Lücken auf einmal (Aussetzer beim Anbieter): Die sind echt, auch wenn viele kommen. */
    private val bigHoles = ArrayDeque<Long>()
    private var beforeUs = 0L
    private var suddenly = false
    /** Kleine Lücken ([HOLE_US] bis [LIMIT_US]), eigens gezählt: Zu viele davon übernimmt [stretch]. */
    private val holes = ArrayDeque<Long>()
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

    /** Neue Tonausgabe bzw. neue Stelle: Der erste Block beginnt bei [ptsUs]. */
    fun start(ptsUs: Long, rate: Int) {
        firstUs = ptsUs
        this.rate = rate
        frames = 0
        off = 0
        beforeUs = 0L
        skipping = false
        settle(0.0)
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
     * Vor einem Block mit der Zeit [ptsUs]: 0 = spielen, größer = erst so lange Stille schreiben, kleiner = Block auslassen (diese
     * Zeit ist schon vorbei). [nowMs] = Echtzeit, für die Grenze gegen ständiges Eingreifen.
     */
    fun check(ptsUs: Long, nowMs: Long): Long {
        if (firstUs == NONE || rate <= 0) return 0
        if (givenUp) {
            // Eine schlechte Minute darf den Ton nicht für den Rest des Abends danebenliegen lassen: später noch einmal versuchen.
            if (nowMs - givenUpAtMs < pauseMs) return 0
            givenUp = false
            pauseMs *= 2
            fixes.clear()
            bigHoles.clear()
            holes.clear()
        }
        val driftUs = ptsUs - (firstUs + frames * 1_000_000L / rate)
        // Größeres sind Zeitsprünge oder lange Lücken: Dafür sorgt die Ton-Schleife selbst.
        if (driftUs > MAX_US || driftUs < -MAX_US) {
            off = 0
            skipping = false
            return 0
        }
        if (skipping) {
            if (driftUs < 0) return driftUs
            skipping = false
            settle(driftUs.toDouble())
        }
        if (driftUs !in -LIMIT_US..LIMIT_US) {
            if (off == 0) suddenly = kotlin.math.abs(driftUs - beforeUs) >= HOLE_US
            if (++off < CONFIRM) return 0
            off = 0
            if (if (suddenly) many(bigHoles, nowMs, MANY_HOLES) else many(fixes, nowMs, MANY)) {
                givenUp = true
                givenUpAtMs = nowMs
                settle(0.0)
                return 0
            }
            return fix(driftUs)
        }
        off = 0
        beforeUs = driftUs
        return smallHole(driftUs, nowMs)
    }

    /** Sprang die Zeit auf einmal um [HOLE_US] oder mehr und bleibt dort, fehlt ein Stück Ton (oder kam doppelt). Sonst nur mitteln. */
    private fun smallHole(driftUs: Long, nowMs: Long): Long {
        val step = driftUs - mean
        if (step >= HOLE_US || step <= -HOLE_US) {
            val same = holeBlocks > 0 && (step > 0) == (holeUs - mean > 0)
            holeUs = if (!same || kotlin.math.abs(step) < kotlin.math.abs(holeUs - mean)) driftUs else holeUs
            holeBlocks = if (same) holeBlocks + 1 else 1
            if (holeBlocks < HOLE_CONFIRM) return 0
            val target = holeUs
            holeBlocks = 0
            // Von der alten Abweichung zurück an die richtige Stelle gesprungen: nichts zu tun.
            if (target in -START_US..START_US || many(holes, nowMs, MANY)) {
                settle(target.toDouble())
                return 0
            }
            return fix(target)
        }
        holeBlocks = 0
        mean += step / MEAN_BLOCKS
        meanUs = mean.toLong()
        if (meanBlocks < MEAN_BLOCKS * 2) meanBlocks++
        return 0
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
        if (givenUp || skipping || holeBlocks > 0 || meanBlocks < MEAN_BLOCKS * 2) return 1.0
        val away = kotlin.math.abs(mean)
        if (away >= START_US) stretching = true else if (away <= STOP_US) stretching = false
        return if (stretching) 1 + (mean / STRETCH_OVER_US).coerceIn(-MAX_STRETCH, MAX_STRETCH) else 1.0
    }

    companion object {
        private const val NONE = Long.MIN_VALUE
        /** Ab hier in jedem Fall eingreifen (Media3 ab 200 ms). */
        const val LIMIT_US = 250_000L
        const val MAX_US = 3_000_000L
        private const val CONFIRM = 3
        private const val MANY = 8
        private const val MANY_HOLES = 40
        private const val WINDOW_MS = 60_000L
        /** So lange nicht mehr eingreifen, beim nächsten Mal doppelt so lange. */
        private const val PAUSE_MS = 120_000L
        /** Eine Lücke auf einmal: ab so viel füllen, wenn [HOLE_CONFIRM] Blöcke in Folge (rund 0,2 s) dabei bleiben. */
        const val HOLE_US = 60_000L
        private const val HOLE_CONFIRM = 8
        /** Mittelwert über so viele Blöcke (rund 1 s); eingegriffen wird erst nach doppelt so vielen. */
        private const val MEAN_BLOCKS = 40
        /** Lippen passen für das Auge bis etwa 40 ms. */
        const val START_US = 40_000L
        private const val STOP_US = 5_000L
        /** In dieser Zeit (µs) soll die Abweichung weg sein, höchstens aber 2 % länger oder kürzer. */
        private const val STRETCH_OVER_US = 4_000_000.0
        private const val MAX_STRETCH = 0.02
    }
}
