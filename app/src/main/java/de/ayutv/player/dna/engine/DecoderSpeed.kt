package de.ayutv.player.dna.engine

/**
 * Wie schnell der Decoder Bilder liefert, gemessen an ihren Zeitstempeln (1.0 = Echtzeit). Davon hängt ab, wie ein Rückstand aufgeholt
 * wird: Einem schnellen Decoder hilft ein kurzer Ton-Halt, bei einem langsamen fallen Bilder ohne Bezug weg.
 *
 * Gezählt wird nur, was er wirklich geliefert hat. Nach einem Sprung zum Schlüsselbild oder einer Lücke im Strom macht der Zeitstempel einen
 * Satz über Bilder, die der Decoder nie bekam. Bis 0.80.5 galt dieser Satz als seine Leistung: Rundgang 31.12., 34 von 50 Bildern je Sekunde,
 * gemessen 122 %, ein andermal 9 von 24 und gemessen 189 %. Die Engine hielt ihn für schnell und den Ton dreimal in fünf Sekunden an.
 *
 * Ein Sprung verwirft das bisher Gezählte nicht: Fällt ein sehr langsamer Decoder jede Sekunde wieder so weit zurück, dass gesprungen wird,
 * wäre sonst nie ein Fenster voll und sein Tempo bliebe unbekannt.
 *
 * Reine Logik ohne Android, damit sie sich ohne Gerät prüfen lässt.
 */
internal class DecoderSpeed(private val firstWindowMs: Long, private val windowMs: Long) {
    var speed = 1.0
        private set
    var measured = false
        private set

    private var lastMs = 0L
    private var lastUs = NONE
    private var countedMs = 0L
    private var countedUs = 0L

    /**
     * Ein Bild mit Zeitstempel [ptsUs] kam zur Zeit [nowMs] aus dem Decoder. [landedUs]: Schlüsselbild, bei dem es nach dem letzten Sprung
     * weitergeht. [interrupted]: siehe [interrupt]. true = neu gemessen.
     */
    fun note(nowMs: Long, ptsUs: Long, landedUs: Long, interrupted: Boolean): Boolean {
        if (interrupted) {
            interrupt()
            return false
        }
        val pauseMs = nowMs - lastMs
        val fromUs = lastUs
        lastMs = nowMs
        lastUs = ptsUs
        if (fromUs == NONE || pauseMs > MAX_PAUSE_MS) {
            startOver()
            return false
        }
        val stepUs = ptsUs - fromUs
        if (stepUs < 0 || stepUs > MAX_STEP_US || landedUs > fromUs && landedUs <= ptsUs) return false
        countedMs += pauseMs
        countedUs += stepUs
        if (countedMs < if (measured) windowMs else firstWindowMs) return false
        speed = countedUs / 1000.0 / countedMs
        measured = true
        startOver()
        return true
    }

    /** Die Zeit bis zum nächsten Bild ist keine Decoder-Zeit (angehalten, puffert, Bilder ausgelassen): danach von vorn. */
    fun interrupt() {
        startOver()
        lastUs = NONE
    }

    private fun startOver() {
        countedMs = 0L
        countedUs = 0L
    }

    private companion object {
        const val NONE = Long.MIN_VALUE
        /** Länger ohne ein Bild: Der Decoder hatte nichts zu tun. */
        const val MAX_PAUSE_MS = 500L
        /** Größer ist kein Bildabstand, sondern eine Lücke im Strom (neu verbunden). */
        const val MAX_STEP_US = 500_000L
    }
}
