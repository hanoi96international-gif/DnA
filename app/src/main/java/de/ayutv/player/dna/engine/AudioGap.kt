package de.ayutv.player.dna.engine

/**
 * Der Ton setzt aus, das Bild kommt weiter an: Wann läuft das Bild allein weiter?
 *
 * Der Ton treibt die Uhr, und nur er beendete das Puffern. Kam keiner mehr, stand das Bild – mit 22 s Vorrat (Kurzbericht 24.12.,
 * 02:33: „Hängt seit 6268 ms im Puffern: Bild 666 (22660–44505 ms), Ton 0“), bis der Player den Sender neu startete.
 *
 * Ohne Android-Klassen, Zeiten im Strom in µs.
 */
object AudioGap {
    /**
     * Der Ton-Vorrat ist leer, das Bild reicht noch [videoLeadUs] über die Uhr hinaus: Fehlt der Ton wirklich, oder kommt er nur
     * etwas später? [bufferingMs] = so lange steht die Wiedergabe deshalb schon, [limitUs] = größter Vorrat, den der Player anlegt,
     * [full] = der Speicher dafür ist voll, es kommt also nichts mehr nach.
     */
    fun missing(live: Boolean, videoLeadUs: Long, limitUs: Long, bufferingMs: Long, full: Boolean): Boolean = when {
        // Live kommen Bild und Ton höchstens 1–2 s versetzt an.
        live -> videoLeadUs >= minOf(LIVE_LEAD_US, limitUs * 3 / 4) || full && videoLeadUs > 0
        // Film: In manchen Dateien liegt der Ton weit hinter dem Bild (Kurzbericht 22.12.); so lange noch gelesen wird, abwarten.
        else -> videoLeadUs >= FILM_LEAD_US && bufferingMs >= FILM_WAIT_MS || full && bufferingMs >= FULL_WAIT_MS
    }

    /**
     * Ton-Probe bei [timeUs] nach einer Lücke (vorher endete er bei [endUs]): nur eine Lücke, wenn das Bild dazwischen weiterläuft
     * ([videoTimes], in der Reihenfolge des Vorrats) – sonst ein Zeitsprung im ganzen Strom.
     */
    fun coveredByVideo(videoTimes: Sequence<Long>, endUs: Long, timeUs: Long): Boolean {
        var before = Long.MIN_VALUE
        var reached = false
        for (t in videoTimes) {
            if (before == Long.MIN_VALUE) {
                if (t > endUs + HOLE_US) return false
            } else if (t - before > HOLE_US || before - t > HOLE_US) return reached
            before = t
            if (t >= timeUs - HOLE_US) reached = true
        }
        return reached
    }

    const val LIVE_LEAD_US = 4_000_000L
    const val FILM_LEAD_US = 15_000_000L
    const val FILM_WAIT_MS = 6_000L
    const val FULL_WAIT_MS = 2_000L
    private const val HOLE_US = 1_500_000L
}
