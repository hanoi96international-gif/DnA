package de.ayutv.player.dna.engine

import kotlin.math.abs

/**
 * Läuft die Tonausgabe gerade im Takt? Nach ihr richtet sich die Uhr, und solange sie mal zu langsam und mal zu schnell spielt, kommt das Bild nicht mit, und der Ton
 * ist auch nicht heil.
 *
 * Auf einem überlasteten Gerät begann sie mit 30 bis 60 % der echten Zeit und holte danach mit 130 bis 180 % auf, wobei Android den Ton zum Teil wegwarf („pcm_write was late,
 * dropping 22131 us of audio“). Lief in dieser Zeit schon der erste Ton, musste der Decoder fast doppelt so schnell sein wie sonst: 10 statt 21 Bilder in der ersten Sekunde
 * (Gerätetest `bild2`, 02.01.). Jetzt bleibt es so lange still. Läuft sie von Anfang an im Takt, wartet niemand.
 *
 * Gesehen wird über zwei Zeiten. Über [WINDOW_US] allein fiel ein Aufholen mit 120 bis 145 % nicht auf: Der Ton begann trotzdem, und die Uhr lief in der ersten Sekunde bis zu
 * 1,4-mal so schnell (`bild3`, 02.01.). Über [LONG_US] ist es deutlich mehr, als die groben Stücke der Meldungen ausmachen. Zählen soll es nur, solange es anhält ([LATELY_US]):
 * Ist es vorbei, wartet niemand, bis es auch aus der langen Zeit heraus ist. An 25 aufgezeichneten Anläufen nachgerechnet.
 *
 * Reine Logik, nicht synchronisiert.
 */
internal class OutputPace {
    private val readings = ArrayDeque<Pair<Long, Long>>()
    private var firstUs = NONE
    private var firstPlayedUs = 0L
    private var unevenUs = NONE
    /** Seit wann ihr Anlaufen abgewartet wird. */
    private var startsUs = NONE

    /** Angehalten, oder die Uhr wurde neu gestellt: von vorn. */
    fun reset() {
        readings.clear()
        firstUs = NONE
        unevenUs = NONE
        startsUs = NONE
    }

    /** Um [nowUs] sind [playedUs] zu hören gewesen, seit sie läuft. false = sie ist noch nicht im Takt. */
    fun steady(nowUs: Long, playedUs: Long): Boolean {
        // Sie läuft noch nicht. Das dauert bei jeder einen Moment, mit Bluetooth etwas länger, und sagt nichts über ihren Takt.
        if (playedUs <= 0 && firstUs == NONE) {
            if (startsUs == NONE) startsUs = nowUs
            return nowUs - startsUs < WINDOW_US
        }
        if (firstUs == NONE) {
            firstUs = nowUs
            firstPlayedUs = playedUs
        }
        readings.addLast(nowUs to playedUs)
        while (readings.size > 2 && nowUs - readings[1].first >= LONG_US) readings.removeFirst()
        fun off(windowUs: Long, part: Double): Boolean {
            val (fromUs, fromPlayedUs) = readings.lastOrNull { nowUs - it.first >= windowUs } ?: return false
            val tookUs = nowUs - fromUs
            return abs(playedUs - fromPlayedUs - tookUs) > tookUs * part
        }
        if (off(WINDOW_US, OFF) || off(LONG_US, LONG_OFF) && off(LATELY_US, LONG_OFF)) unevenUs = nowUs
        if (unevenUs == NONE) return true
        // Fehlt noch etwas, holt sie es meist noch auf.
        val behindUs = (nowUs - firstUs) - (playedUs - firstPlayedUs)
        return nowUs - unevenUs >= if (behindUs > BEHIND_US) CALM_BEHIND_US else CALM_US
    }

    private companion object {
        const val NONE = Long.MIN_VALUE
        /** Gemeldet wird in Stücken von gut 20 ms: Kürzer wäre das Ergebnis Zufall. */
        const val WINDOW_US = 200_000L
        /** So weit neben dem Takt zählt. */
        const val OFF = 0.35
        const val LONG_US = 600_000L
        const val LATELY_US = 250_000L
        const val LONG_OFF = 0.1
        /** So lange muss es danach gut gehen. */
        const val CALM_US = 150_000L
        const val CALM_BEHIND_US = 300_000L
        const val BEHIND_US = 120_000L
    }
}
