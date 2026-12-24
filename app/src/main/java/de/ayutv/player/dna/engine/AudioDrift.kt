package de.ayutv.player.dna.engine

/**
 * Passt der geschriebene Ton noch zu seinen Zeiten im Strom? Die Uhr zählt die gespielten Proben ab dem ersten Block. Fehlt im
 * Strom ein Stück Ton, folgte das nächste nahtlos darauf: Ab da lief der Ton dem Bild um die Länge der Lücke voraus, bis zum
 * nächsten Zeitsprung oder Umschalten. Die Windows-App füllt solche Lücken schon mit Stille, hier fehlte das.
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
    private val fixes = ArrayDeque<Long>()
    /** Die Zeiten dieses Stroms taugen nicht dafür: nicht mehr eingreifen. */
    var givenUp = false
        private set

    /** Neue Tonausgabe bzw. neue Stelle: Der erste Block beginnt bei [ptsUs]. */
    fun start(ptsUs: Long, rate: Int) {
        firstUs = ptsUs
        this.rate = rate
        frames = 0
        off = 0
        skipping = false
    }

    fun wrote(count: Int) {
        frames += count
    }

    /**
     * Vor einem Block mit der Zeit [ptsUs]: 0 = spielen, größer = erst so lange Stille schreiben, kleiner = Block auslassen (diese
     * Zeit ist schon vorbei). [nowMs] = Echtzeit, für die Grenze gegen ständiges Eingreifen.
     */
    fun check(ptsUs: Long, nowMs: Long): Long {
        if (firstUs == NONE || rate <= 0 || givenUp) return 0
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
        }
        if (driftUs in -LIMIT_US..LIMIT_US) {
            off = 0
            return 0
        }
        if (++off < CONFIRM) return 0
        off = 0
        while (fixes.isNotEmpty() && nowMs - fixes.first() > WINDOW_MS) fixes.removeFirst()
        if (fixes.size >= MANY) {
            givenUp = true
            return 0
        }
        fixes.addLast(nowMs)
        skipping = driftUs < 0
        return driftUs
    }

    companion object {
        private const val NONE = Long.MIN_VALUE
        /** Ab hier fällt es auf (Media3 greift ab 200 ms ein). */
        const val LIMIT_US = 250_000L
        const val MAX_US = 3_000_000L
        private const val CONFIRM = 3
        private const val MANY = 8
        private const val WINDOW_MS = 60_000L
    }
}
