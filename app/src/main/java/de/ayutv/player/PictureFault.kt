package de.ayutv.player

/**
 * Entscheidet aus den Bild-Proben (siehe [FrameLook]), wann der Bild-Decoder ersetzt wird, wenn er zwar „Bilder“ liefert, in der
 * Bildfläche aber nur eine lila oder grüne Fläche liegt: einmal frisch anlegen. Bleiben es leere Puffer, der eigene
 * Software-Decoder. Je Strom ein neues Objekt.
 *
 * Leere Puffer (siehe [FrameLook.Look.empty]) zeigt kein Sender – da genügt gut eine Sekunde. Bisher galt für alles die Frist
 * von 9 s: Im Kurzbericht 23.12. 23:20 war der Nutzer nach 8 s Grün schon wieder weg. Andere Flächen können zum Programm
 * gehören (Standbild eines Senders): dort bleibt es bei der Frist und dem einen Versuch.
 */
class PictureFault {
    enum class Step { NONE, RESTART, SOFTWARE }

    private var sinceMs = -1L
    private var frames = 0
    private var last = Step.NONE

    /** Läuft gerade ein Verdacht, aus dem noch etwas folgen kann? Dann jede Sekunde nachsehen. */
    val suspicious: Boolean get() = sinceMs >= 0 && last != Step.SOFTWARE

    /** Seit wann (ms) und wie viele Bilder der Decoder seitdem lieferte – für das Protokoll. */
    var lastedMs = 0L
        private set
    var delivered = 0
        private set

    /** Neue Probe [look] zur Zeit [nowMs]; [rendered]: so viele Bilder hatte der Decoder vor der Probe insgesamt gezeigt. */
    fun onLook(look: FrameLook.Look, nowMs: Long, rendered: Int): Step {
        if (!look.colorFault) {
            sinceMs = -1L
            return Step.NONE
        }
        // Erster Verdacht, oder der Zähler begann neu.
        if (sinceMs < 0 || rendered < frames) {
            sinceMs = nowMs
            frames = rendered
            return Step.NONE
        }
        lastedMs = nowMs - sinceMs
        delivered = rendered - frames
        if (lastedMs < (if (look.empty) EMPTY_MS else FAULT_MS) || delivered < (if (look.empty) EMPTY_FRAMES else FAULT_FRAMES)) return Step.NONE
        val step = when {
            last == Step.NONE -> Step.RESTART
            last == Step.RESTART && look.empty -> Step.SOFTWARE
            else -> return Step.NONE
        }
        last = step
        // Der nächste Schritt bekommt dieselbe Zeit.
        sinceMs = -1L
        return step
    }

    companion object {
        const val FAULT_MS = 9_000L
        const val FAULT_FRAMES = 100
        const val EMPTY_MS = 1_000L
        const val EMPTY_FRAMES = 15
    }
}
