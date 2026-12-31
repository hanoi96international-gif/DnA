package de.ayutv.player.dna.engine

/**
 * Durchreichen von Dolby/DTS: Welche Zeit im Strom hat der Ton, den Soundbar oder Receiver gerade spielen?
 *
 * Die Uhr zählt die gespielten Proben ab dem ersten Block. Fehlt im Strom ein Stück Ton (verlorene Pakete, neu verbunden), folgt das nächste
 * nahtlos darauf: Ab da ist der Ton der Uhr um die Länge der Lücke voraus. Dekodierter Ton bekommt dafür Stille ([AudioDrift]); beim
 * Durchreichen geht das nicht. Bis 0.80.5 geschah dort nichts, solange die einzelne Lücke unter 500 ms blieb: Jeder verlorene Dolby-Rahmen
 * schob den Ton um 32 ms vor das Bild, und das summierte sich bis zum nächsten Umschalten.
 *
 * Jetzt merkt sich diese Klasse, ab welcher Probe der Ton zu einer anderen Zeit gehört, und die Uhr (damit das Bild) geht genau dann mit, wenn
 * diese Probe zu hören ist. Kommt Ton doppelt, wird er ausgelassen. Laufen die Zeiten langsam weg, rückt die Uhr in Schritten nach, die niemand
 * sieht ([NUDGE_US] je Rahmen): Strecken lässt sich fertiges Dolby nicht.
 *
 * Ohne Android-Klassen, Zeiten in µs. Schreiben und Fragen aus verschiedenen Threads.
 */
internal class SoundTimes(private val firstUs: Long, private val rate: Int) {
    /** Ab der Probe [frame] gilt die Verschiebung [shiftUs]. */
    private class Step(val frame: Long, val shiftUs: Long)

    private val steps = ArrayDeque<Step>()
    /** Was vor dem ältesten gemerkten Schritt galt. */
    private var beforeStepsUs = 0L
    private var frames = 0L
    private var shiftUs = 0L
    private var offBlocks = 0
    private var offFrame = 0L
    private var lastOffUs = 0L
    private var offSumUs = 0L
    /** Abweichung und Schwanken der Zeiten im Mittel; beides unter der Grenze für einen Schritt. */
    private var meanUs = 0.0
    private var noiseUs = FIRST_NOISE_US
    private var meanBlocks = 0
    private var nudging = false
    private var skipping = false
    private val changes = ArrayDeque<Long>()

    /** Insgesamt fehlender (+) Ton in diesem Strom (µs), fürs Protokoll. */
    val totalUs: Long @Synchronized get() = shiftUs

    /**
     * Vor dem Schreiben eines Blocks mit der Zeit [ptsUs] und [count] Proben; [nowMs] = echte Zeit. false = nicht schreiben, dieser Ton war
     * schon da.
     */
    @Synchronized fun next(ptsUs: Long, count: Int, nowMs: Long): Boolean {
        if (rate <= 0 || count <= 0) return true
        val off = ptsUs - (firstUs + frames * 1_000_000L / rate + shiftUs)
        // Der kürzeste Rahmen, der verloren gehen kann, dauert länger. Schwanken die Zeiten von sich aus, gilt mehr.
        val limit = maxOf(MIN_US, (NOISES * noiseUs).toLong())
        if (skipping) {
            if (off < -limit && off > -MAX_US) return false
            skipping = false
        }
        // Größeres sind Zeitsprünge: Dafür sorgt die Ton-Schleife selbst.
        if (off > MAX_US || off < -MAX_US) offBlocks = 0
        else if (off in -limit..limit) {
            offBlocks = 0
            follow(off)
        } else {
            // Erst wenn mehrere Blöcke in Folge dieselbe neue Lage haben: Ein einzelner mit falscher Zeit zählt nicht.
            if (offBlocks == 0 || kotlin.math.abs(off - lastOffUs) > limit) {
                offBlocks = 0
                offSumUs = 0L
                offFrame = frames
            }
            lastOffUs = off
            offSumUs += off
            if (++offBlocks >= CONFIRM) {
                val byUs = offSumUs / offBlocks
                offBlocks = 0
                if (!many(nowMs)) {
                    meanUs = 0.0
                    if (off < 0) {
                        // Die Blöcke bis hierher sind schon doppelt geschrieben, so weit geht die Uhr zurück; den Rest auslassen.
                        val writtenTwiceUs = (frames - offFrame) * 1_000_000L / rate
                        move(offFrame, maxOf(byUs, -writtenTwiceUs))
                        if (off < -writtenTwiceUs - limit) {
                            skipping = true
                            return false
                        }
                    } else move(offFrame, byUs)
                }
            }
        }
        frames += count
        return true
    }

    /** Kleine Abweichung: mitteln, und wächst das Mittel, die Uhr unmerklich nachrücken. */
    private fun follow(off: Long) {
        if (meanBlocks < MEAN_BLOCKS) meanBlocks++
        meanUs += (off - meanUs) / meanBlocks.coerceIn(8, MEAN_BLOCKS)
        noiseUs += (kotlin.math.abs(off - meanUs) - noiseUs) / MEAN_BLOCKS
        if (meanBlocks < MEAN_BLOCKS) return
        val away = kotlin.math.abs(meanUs)
        if (away >= maxOf(START_US, noiseUs * 4 / 5)) nudging = true else if (away <= STOP_US) nudging = false
        if (!nudging) return
        val by = (meanUs / 8).toLong().coerceIn(-NUDGE_US, NUDGE_US)
        if (by == 0L) return
        meanUs -= by
        move(frames, by)
    }

    private fun move(frame: Long, byUs: Long) {
        shiftUs += byUs
        steps.addLast(Step(frame, shiftUs))
        while (steps.size > KEEP) beforeStepsUs = steps.removeFirst().shiftUs
    }

    /** Kommt das ständig vor, taugen die Zeiten im Strom nicht: dann bleibt es, wie es ist. */
    private fun many(nowMs: Long): Boolean {
        while (changes.isNotEmpty() && nowMs - changes.first() > WINDOW_MS) changes.removeFirst()
        if (changes.size >= MANY) return true
        changes.addLast(nowMs)
        return false
    }

    /** So viel (µs) gehört die Probe [frame] (gezählt ab dem ersten Block) später in den Strom, als die Zahl der Proben sagt. */
    @Synchronized fun shiftAt(frame: Long): Long {
        for (i in steps.indices.reversed()) if (steps[i].frame <= frame) return steps[i].shiftUs
        return beforeStepsUs
    }

    private companion object {
        const val MIN_US = 6_000L
        const val NOISES = 3
        /** Bis das Schwanken gemessen ist. */
        const val FIRST_NOISE_US = 4_000.0
        const val MEAN_BLOCKS = 24
        /** Ab so viel im Mittel rückt die Uhr nach, bis nur noch [STOP_US] bleibt. */
        const val START_US = 3_000.0
        const val STOP_US = 500.0
        const val NUDGE_US = 500L
        const val MAX_US = 3_000_000L
        const val CONFIRM = 3
        /** So viele Schritte zurück fragt die Uhr höchstens: mehr Rahmen fasst keine Tonausgabe. */
        const val KEEP = 512
        const val MANY = 30
        const val WINDOW_MS = 60_000L
    }
}
