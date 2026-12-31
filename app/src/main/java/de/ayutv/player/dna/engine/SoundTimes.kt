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
 * diese Probe zu hören ist. Kommt Ton doppelt, wird er ausgelassen.
 *
 * Ohne Android-Klassen, Zeiten in µs. Schreiben und Fragen aus verschiedenen Threads.
 */
internal class SoundTimes(private val firstUs: Long, private val rate: Int) {
    /** Ab der Probe [frame] gilt die Verschiebung [shiftUs]. */
    private class Step(val frame: Long, val shiftUs: Long)

    private val steps = ArrayDeque<Step>()
    private var frames = 0L
    private var shiftUs = 0L
    private var offBlocks = 0
    private var offFrame = 0L
    private var lastOffUs = 0L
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
        val limit = maxOf(MIN_US, count * 1_000_000L / rate / 2)
        if (skipping) {
            if (off < -limit && off > -MAX_US) return false
            skipping = false
        }
        // Größeres sind Zeitsprünge: Dafür sorgt die Ton-Schleife selbst.
        if (off in -limit..limit || off > MAX_US || off < -MAX_US) offBlocks = 0
        else {
            // Erst wenn mehrere Blöcke in Folge dieselbe neue Lage haben: Ein einzelner mit falscher Zeit zählt nicht.
            if (offBlocks == 0 || kotlin.math.abs(off - lastOffUs) > limit) {
                offBlocks = 0
                offFrame = frames
            }
            lastOffUs = off
            if (++offBlocks >= CONFIRM) {
                offBlocks = 0
                if (!many(nowMs)) {
                    if (off < 0) {
                        // Die Blöcke bis hierher sind schon doppelt geschrieben, so weit geht die Uhr zurück; den Rest auslassen.
                        val writtenTwiceUs = (frames - offFrame) * 1_000_000L / rate
                        move(offFrame, maxOf(off, -writtenTwiceUs))
                        if (off < -writtenTwiceUs - limit) {
                            skipping = true
                            return false
                        }
                    } else move(offFrame, off)
                }
            }
        }
        frames += count
        return true
    }

    private fun move(frame: Long, byUs: Long) {
        shiftUs += byUs
        steps.addLast(Step(frame, shiftUs))
        while (steps.size > KEEP) steps.removeFirst()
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
        return 0L
    }

    private companion object {
        /** Kleineres ist Rundung der Zeiten im Strom. */
        const val MIN_US = 10_000L
        const val MAX_US = 3_000_000L
        const val CONFIRM = 3
        const val KEEP = 64
        const val MANY = 30
        const val WINDOW_MS = 60_000L
    }
}
