package de.ayutv.player.dna.engine

/**
 * Vor dem ersten Ton: Liegt der Bild-Decoder weit genug voraus? Kommen die Bilder nach dem ersten erst zustande, wenn der Ton schon läuft, sind sie zu spät.
 *
 * Mit Warten allein ist es nicht getan. Mancher Decoder arbeitet erst weiter, wenn die App ihm das fertige Bild abnimmt, und solange der Ton nicht läuft, weiß sie
 * nicht, wann es zu sehen sein muss: Er liegt genau ein Bild voraus, egal wie lange sie wartet. Bis 0.80.5 lief der Ton dann trotzdem los. Das dritte Bild war 75 ms
 * nach seinem Ton fertig, und den Rückstand nahm jedes weitere mit: In der ersten Sekunde standen 47 von 50 Bildern (Gerätetest 01.01., Decoder 84 %).
 *
 * Dann beginnt die Tonausgabe mit [RUN_UP_US] Stille. Die Uhr läuft damit schon und geht genau, die App gibt die Bilder mit ihrer Anzeigezeit weiter, und der
 * Decoder arbeitet vor, bis der erste Ton zu hören ist.
 *
 * Reine Logik ohne Android. [fromUs] = Zeit des ersten Bildes, [newestUs] = des letzten, das schon fertig ist.
 */
internal class PictureLead(private val fromUs: Long, private var newestUs: Long, private val sinceMs: Long) {
    private var newestMs = sinceMs

    /** null = noch warten; sonst kann der Ton beginnen, mit so viel Stille (µs) davor. */
    fun runUpUs(newestOutUs: Long, nowMs: Long): Long? {
        if (newestOutUs > newestUs) {
            newestUs = newestOutUs
            newestMs = nowMs
        }
        return when {
            newestUs - fromUs >= LEAD_US -> 0L
            nowMs - sinceMs > WAIT_MS || nowMs - newestMs > IDLE_MS -> RUN_UP_US
            else -> null
        }
    }

    companion object {
        /** So viel Vorlauf soll das Bild haben, bevor der erste Ton spielt; darauf wird höchstens so lange gewartet. */
        const val LEAD_US = 80_000L
        const val WAIT_MS = 250L
        /** Kommt so lange kein weiteres Bild, hat der Decoder alles vorgelegt, was er kann. */
        const val IDLE_MS = 90L
        /** In dieser Zeit macht ein Decoder, der mitkommt, die Bilder für [LEAD_US] fertig, auch wenn das erste davon gerade erst beginnt. */
        const val RUN_UP_US = 150_000L
    }
}
