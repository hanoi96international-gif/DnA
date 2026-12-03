package de.ayutv.player.dna.engine

/**
 * Erkennt einen Ton-Decoder des Geräts, der dauerhaft weniger als Echtzeit liefert: Ton liegt im Vorrat, der Ton-Thread
 * wartet auf freie Eingänge des Decoders, die Tonausgabe ist nie voll und läuft leer. Die Uhr folgt dem Ton – das Bild lief
 * dann in Zeitlupe.
 *
 * Rundgang 03.12.: `c2.android.aac.decoder` lieferte neben 1080p50 nur 71 % Echtzeit (Ton-Thread wartete 2716 von 5034 ms
 * auf den Decoder, Tonausgabe 42-mal leergelaufen, nie voll, 9,9 s Ton im Vorrat) – die Uhr kam in 5 s nur 3,7 s weiter.
 * Im selben Lauf beim 4K-Sender: 99 % geliefert, Tonausgabe 2 s voll, nie leer.
 *
 * Gemessen wird in Fenstern von [windowMs], nur solange die Tonausgabe spielt (nicht angehalten, nicht puffernd, kein Halt):
 * jede Unterbrechung beginnt das Fenster neu ([reset]).
 */
internal class AudioDecoderWatch(private val windowMs: Long = WINDOW_MS) {
    private var startMs = 0L
    private var startWritten = 0L
    private var startWaitMs = 0L
    private var startFullMs = 0L
    private var startUnderruns = -1

    val measuring: Boolean get() = startMs != 0L

    /** Messung unterbrechen (Tonausgabe steht, neuer Tonweg); die nächste beginnt mit [start]. */
    fun reset() {
        startMs = 0L
    }

    fun start(nowMs: Long, writtenFrames: Long, decoderWaitMs: Long, sinkFullMs: Long, underruns: Int) {
        startMs = nowMs.coerceAtLeast(1L)
        startWritten = writtenFrames
        startWaitMs = decoderWaitMs
        startFullMs = sinkFullMs
        startUnderruns = underruns
    }

    /** Ist ein Fenster voll ([evaluate] fällig)? */
    fun due(nowMs: Long): Boolean = measuring && nowMs - startMs >= windowMs

    /**
     * Fenster auswerten und das nächste beginnen. Liefert das Tempo des Decoders (Anteil der Echtzeit), wenn er nicht
     * nachkommt, sonst null. [speed]: Tempo der Wiedergabe (die Tonausgabe braucht so viel mehr bzw. weniger),
     * [underruns]: Leerläufe der Tonausgabe bisher (-1 = unbekannt, vor Android 7), [inputAheadMs]: Ton im Vorrat.
     */
    fun evaluate(
        nowMs: Long, writtenFrames: Long, rate: Int, speed: Float, decoderWaitMs: Long, sinkFullMs: Long, underruns: Int,
        inputAheadMs: Long,
    ): Double? {
        if (!measuring) return null
        val elapsed = nowMs - startMs
        if (elapsed <= 0 || rate <= 0 || speed <= 0f) return null
        val pace = (writtenFrames - startWritten).toDouble() * 1000 / rate / elapsed / speed
        val waitShare = (decoderWaitMs - startWaitMs).toDouble() / elapsed
        val fullShare = (sinkFullMs - startFullMs).toDouble() / elapsed
        // Leerläufe bekannt: Es muss welche gegeben haben. Unbekannt (alte Geräte): nur bei deutlich zu wenig Ton.
        val ranDry = if (underruns >= 0 && startUnderruns >= 0) underruns > startUnderruns else pace < UNKNOWN_DRY_PACE
        start(nowMs, writtenFrames, decoderWaitMs, sinkFullMs, underruns)
        val slow = pace < SLOW_PACE && waitShare >= MIN_WAIT_SHARE && fullShare < MAX_FULL_SHARE && ranDry &&
            inputAheadMs >= MIN_INPUT_AHEAD_MS
        return if (slow) pace else null
    }

    companion object {
        const val WINDOW_MS = 3_000L
        /** Darunter liefert der Decoder zu wenig (Anteil der Echtzeit). */
        private const val SLOW_PACE = 0.9
        private const val UNKNOWN_DRY_PACE = 0.85
        /** So viel der Zeit wartete der Ton-Thread mindestens auf freie Eingänge des Decoders. */
        private const val MIN_WAIT_SHARE = 0.3
        /** Höchstens so viel der Zeit war die Tonausgabe voll (sonst bremst sie, nicht der Decoder). */
        private const val MAX_FULL_SHARE = 0.1
        /** So viel Ton muss im Vorrat liegen (sonst fehlen Daten, nicht Rechenzeit). */
        private const val MIN_INPUT_AHEAD_MS = 1_000L
    }
}
