package de.ayutv.player.dna.engine

/**
 * Was Fernseher bzw. Receiver an Dolby/DTS annehmen – mit Verfallszeit.
 *
 * Bis 0.74.3 galt ein „geht nicht“ bis zum Neustart der App: auch wenn mitten im Umschalten von HDMI gefragt worden war (dann
 * meldet Android kurz gar keine Formate) und nach zwei Hängern, die nur vom Umschalten kamen. Der Receiver bekam dann den ganzen
 * Abend nur noch Stereo.
 *
 * Ohne Android-Klassen, Zeiten in ms (Echtzeit seit dem Einschalten). Threadsicher.
 */
class ReceiverMemory {
    private class Answer(val yes: Boolean, val untilMs: Long)
    private class Block(val untilMs: Long, val sinceMs: Long)

    private val answers = HashMap<Int, Answer>()
    private val stalls = HashMap<Int, ArrayList<Long>>()
    private val blocks = HashMap<Int, Block>()
    /** So oft wurde ein Format schon gesperrt (die Sperre wird jedes Mal länger). */
    private val levels = HashMap<Int, Int>()
    private var restlessUntilMs = Long.MIN_VALUE
    private var plugged = true

    /** Nimmt die Tonausgabe [encoding] an? [ask] fragt Android; die Antwort gilt eine Weile. */
    @Synchronized fun supported(encoding: Int, nowMs: Long, ask: () -> Boolean): Boolean {
        blocks[encoding]?.let { if (nowMs < it.untilMs) return false else blocks.remove(encoding) }
        answers[encoding]?.let { if (nowMs < it.untilMs) return it.yes }
        val yes = ask()
        answers[encoding] = Answer(yes, nowMs + if (yes) YES_MS else if (nowMs < restlessUntilMs) RESTLESS_NO_MS else NO_MS)
        return yes
    }

    /**
     * Durchreichen von [encoding] versagte. [hard] = echter Fehler, sonst nur „nimmt nichts an“. Hänger, während HDMI oder die
     * Bildrate umschaltet, zählen nicht; sonst sperren ein Fehler oder zwei Hänger in [STALL_WINDOW_MS]. Gibt an, ob gesperrt ist.
     */
    @Synchronized fun failed(encoding: Int, hard: Boolean, nowMs: Long): Boolean {
        if (nowMs < restlessUntilMs) {
            answers.remove(encoding)
            return false
        }
        if (!hard) {
            val list = stalls.getOrPut(encoding) { ArrayList() }
            list.removeAll { nowMs - it > STALL_WINDOW_MS }
            list += nowMs
            if (list.size < 2) return false
        }
        stalls.remove(encoding)
        val level = levels[encoding] ?: 0
        levels[encoding] = level + 1
        blocks[encoding] = Block(nowMs + (BLOCK_MS shl level.coerceAtMost(3)), nowMs)
        return true
    }

    /** Läuft: frühere Hänger sind verjährt. */
    @Synchronized fun works(encoding: Int) {
        stalls.remove(encoding)
        levels.remove(encoding)
    }

    /** Die Bildrate schaltet um (die Tonausgabe setzt dabei auf vielen Geräten kurz aus). */
    @Synchronized fun restless(nowMs: Long) {
        restlessUntilMs = maxOf(restlessUntilMs, nowMs + RESTLESS_MS)
    }

    /**
     * HDMI getrennt bzw. wieder da: neu fragen. Eine Sperre fällt nur, wenn sie nicht gerade erst entstand – manche Receiver melden
     * sich nach einem misslungenen Dolby-Versuch kurz ab, sonst begänne der Versuch bei jedem Sender von vorn.
     */
    @Synchronized fun hdmi(plugged: Boolean, nowMs: Long) {
        restless(nowMs)
        answers.clear()
        if (plugged && !this.plugged) {
            stalls.clear()
            blocks.values.removeAll { nowMs - it.sinceMs > SELF_MADE_MS }
        }
        this.plugged = plugged
    }

    @Synchronized fun forget() = answers.clear()

    companion object {
        const val YES_MS = 5 * 60_000L
        const val NO_MS = 60_000L
        const val RESTLESS_NO_MS = 3_000L
        const val RESTLESS_MS = 12_000L
        const val STALL_WINDOW_MS = 30 * 60_000L
        const val BLOCK_MS = 10 * 60_000L
        const val SELF_MADE_MS = 30_000L
    }
}
