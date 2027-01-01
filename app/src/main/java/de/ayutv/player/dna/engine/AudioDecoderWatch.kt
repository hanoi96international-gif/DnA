package de.ayutv.player.dna.engine

/**
 * Liefert der Ton-Decoder des Geräts weniger als Echtzeit? Androids eigener rechnet in einem anderen Prozess, und der kommt auf einem ausgelasteten Gerät nicht
 * oft genug an die Reihe. Die Uhr folgt dem Ton: Bild und Ton liefen dann in Zeitlupe oder standen.
 *
 * Bis 0.80.5 wurde 3 s lang gemessen und gewartet, bis die Tonausgabe leergelaufen war. Dann war es längst zu hören, und mit 88 % fiel es gar nicht auf
 * (Gerätetest 01.01.: 3,2 und 6,3 s, bis dahin standen Bild und Ton 1,4 bis 1,9 s). Jetzt zählt, ob der fertige Ton in der Tonausgabe abnimmt, während der
 * Ton-Faden auf den Decoder wartet. Solange noch etwas da ist, übernimmt der eigene Decoder, ohne Lücke.
 *
 * Nach jedem Paket [check], bei jeder Unterbrechung (angehalten, Puffern, neuer Tonweg) [reset]. Ohne Android-Klassen.
 */
internal class AudioDecoderWatch {
    private var startMs = 0L
    private var startFrames = 0L
    private var startWaitMs = 0L
    private var startFullMs = 0L

    fun reset() {
        startMs = 0L
    }

    private fun start(nowMs: Long, frames: Long, waitMs: Long, fullMs: Long) {
        startMs = nowMs.coerceAtLeast(1L)
        startFrames = frames
        startWaitMs = waitMs
        startFullMs = fullMs
    }

    /**
     * [frames]: bisher dekodierte Werte bei [rate] Hz, [speed]: Tempo der Wiedergabe, [waitMs]: so lange wartete der Ton-Faden bisher auf den Decoder,
     * [fullMs]: so lange auf die volle Tonausgabe, [leftMs]: fertiger Ton darin. Liefert das Tempo des Decoders (Anteil der Echtzeit), wenn er abgelöst
     * werden muss, sonst null.
     */
    fun check(nowMs: Long, frames: Long, rate: Int, speed: Float, waitMs: Long, fullMs: Long, leftMs: Long): Double? {
        if (rate <= 0 || speed <= 0f) return null
        // Die Tonausgabe war voll: Er ist voraus.
        if (startMs == 0L || fullMs != startFullMs) {
            start(nowMs, frames, waitMs, fullMs)
            return null
        }
        val elapsed = nowMs - startMs
        if (elapsed < WINDOW_MS) return null
        val done = (frames - startFrames) * 1000.0 / rate / speed
        val missing = elapsed - done
        if (missing <= 0) {
            start(nowMs, frames, waitMs, fullMs)
            return null
        }
        // Fehlt der Ton, weil keiner kam (Netz) oder der Ton-Faden selbst nicht an der Reihe war, hilft ein anderer Decoder nicht.
        if (waitMs - startWaitMs < missing * WAITED || leftMs >= RESERVE_MS) return null
        reset()
        return done / elapsed
    }

    companion object {
        /** So lange wird mindestens gemessen: ein Dutzend Pakete. */
        const val WINDOW_MS = 250L
        /** Bei so viel fertigem Ton hat er noch Zeit, sich zu erholen. */
        const val RESERVE_MS = 300L
        private const val WAITED = 0.7
    }
}
