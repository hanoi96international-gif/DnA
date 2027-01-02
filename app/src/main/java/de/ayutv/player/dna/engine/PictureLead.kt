package de.ayutv.player.dna.engine

/**
 * Vor dem ersten Ton: Liegt der Bild-Decoder weit genug voraus? Kommen die Bilder nach dem ersten erst zustande, wenn der Ton schon läuft, sind sie zu spät.
 *
 * Mit Warten allein ist es nicht getan. Mancher Decoder arbeitet erst weiter, wenn die App ihm das fertige Bild abnimmt, und solange der Ton nicht läuft, weiß sie
 * nicht, wann es zu sehen sein muss: Er liegt genau ein Bild voraus, egal wie lange sie wartet. Bis 0.80.5 lief der Ton dann trotzdem los. Das dritte Bild war 75 ms
 * nach seinem Ton fertig, und den Rückstand nahm jedes weitere mit: In der ersten Sekunde standen 47 von 50 Bildern (Gerätetest 01.01., Decoder 84 %).
 *
 * Dann beginnt die Tonausgabe mit Stille. Die Uhr läuft damit schon und geht genau, die App gibt die Bilder mit ihrer Anzeigezeit weiter, und der Decoder arbeitet
 * vor, bis der erste Ton zu hören ist.
 *
 * Wie lange er dafür braucht, steht vorher nicht fest: Die ersten drei, vier Bilder kosten ein Vielfaches der späteren. Mit fest 150 ms Stille begann er in allen
 * sechs nachgerechneten Läufen im Rückstand, nötig gewesen wären 177 bis 553 ms. Deshalb geht sie weiter, bis er [LEAD_US] vorausliegt, höchstens [MOST_US]. Jede Verlängerung
 * verschiebt alles, was noch kommt. Nur was schon auf der Bildfläche liegt, ist dann etwas vor seinem Ton zu sehen, und der ist ja noch gar nicht zu hören.
 *
 * Einem Decoder, der langsamer ist als der Strom, reicht das nicht: Die nächsten Bilder kosten noch einmal so viel wie die ersten, sobald die Bildfläche die ersten zeigt. Die
 * 80 ms sind dann gleich verbraucht, und der Rest der ersten Sekunde kommt zu spät (Gerätetest 01.01., Tempo 62 bis 68 %: 6 bis 10 statt 18 Bilder). Waren die letzten
 * Bilder langsamer fertig, als sie zu sehen sind, soll er [SLOW_LEAD_US] vorausliegen. Ein schneller, dem nur der Anfang schwerfiel, hat das nach zwei, drei Bildern
 * widerlegt. Der Vorsprung allein half nicht (140 ms, derselbe Tag: immer noch 8 bis 16), erst zusammen mit weniger Bildern, die er vorher schon annimmt
 * ([OpeningFeed]), und dem Weglassen vom zweiten Abstand an ([LeadKeeper]).
 *
 * Ein Sender ohne Ton hat dieselbe Schwierigkeit und keine Stille: Dort wartet die Uhr selbst.
 *
 * Reine Logik ohne Android. [fromUs] = Zeit des ersten Bildes, [sinceMs] = seitdem ist es zu sehen. Überall: receivedUs = Zeit des Bildes, das zuletzt vom Sender
 * kam. Weiter voraus kann kein Decoder sein (Radio mit einem Standbild je Sekunde), dann wartet niemand. Nicht synchronisiert: alles auf einem Thread.
 */
internal class PictureLead(val fromUs: Long, private val sinceMs: Long) {
    enum class Start { WAIT, SOUND, SILENCE }

    /** Die letzten fertigen Bilder: ihre Zeit im Strom und wann sie fertig waren. Nur die aus einem Stück: Solange er stand, hat er nicht gerechnet. */
    private val pictures = ArrayDeque<Pair<Long, Long>>()
    private var heardUs = Long.MIN_VALUE
    private var silent = false
    /** So viel der Stille war gespielt, als zuletzt ein Bild fertig wurde. */
    private var heardAtUs = 0L

    /** Womit beginnt die Tonausgabe, und schon jetzt? [newestUs] = das letzte fertige Bild, seit [newestMs]. */
    fun start(newestUs: Long, newestMs: Long, nowMs: Long, receivedUs: Long): Start = when {
        leads(newestUs, newestMs, receivedUs) -> Start.SOUND
        nowMs - sinceMs > WAIT_MS || nowMs - newestMs > IDLE_MS -> Start.SILENCE
        else -> Start.WAIT
    }

    /**
     * Es ist schon still: um so viel (µs) länger. null = jetzt der Ton, 0 = gleich noch einmal fragen. [leftUs] = Stille, die noch nicht gespielt ist, [silentUs] =
     * alle bisher, [steady]: Die Tonausgabe läuft im Takt ([OutputPace]).
     */
    fun moreUs(newestUs: Long, newestMs: Long, leftUs: Long, silentUs: Long, receivedUs: Long, steady: Boolean = true): Long? {
        if (!silent) {
            // Was schon da ist, lag bereit, während er stand.
            pictures.clear()
            heardUs = newestUs
        }
        if (!silent || newestUs > heardUs) heardAtUs = silentUs - leftUs
        silent = true
        val ready = leads(newestUs, newestMs, receivedUs) || silentUs >= MOST_US || silentUs - leftUs - heardAtUs > STUCK_US
        val keepUs = if (steady) KEEP_US else UNEVEN_KEEP_US
        return when {
            ready && (steady || silentUs >= UNEVEN_MOST_US) -> null
            leftUs < keepUs -> maxOf(keepUs - leftUs, PIECE_US)
            else -> 0L
        }
    }

    private fun leads(newestUs: Long, newestMs: Long, receivedUs: Long): Boolean {
        if (newestUs > heardUs) pictures += newestUs to newestMs
        heardUs = maxOf(heardUs, newestUs)
        if (pictures.size > RECENT) pictures.removeFirst()
        return newestUs - fromUs >= minOf(if (slow()) SLOW_LEAD_US else LEAD_US, receivedUs - fromUs)
    }

    /** Für die letzten Bilder brauchte er länger, als sie zu sehen sind. Kommen zwei kurz nacheinander heraus, zählen sie zusammen. */
    private fun slow(): Boolean = pictures.size > 2 && (pictures.last().second - pictures.first().second) * 1_000 > pictures.last().first - pictures.first().first

    companion object {
        /** So viel Vorlauf soll das Bild haben, bevor der erste Ton spielt. Arbeitet er von selbst weiter, wird darauf höchstens so lange gewartet. */
        const val LEAD_US = 80_000L
        /** Und so viel einer, der langsamer ist als der Strom. */
        const val SLOW_LEAD_US = 170_000L
        /** Aus so vielen Bildern steht das fest. */
        private const val RECENT = 4
        const val WAIT_MS = 250L
        /** Kommt so lange kein weiteres Bild, hat der Decoder alles vorgelegt, was er kann. */
        const val IDLE_MS = 90L
        /** So viel Stille mindestens: In dieser Zeit macht ein Decoder, der schon in Gang ist, die Bilder für [LEAD_US] fertig. */
        const val RUN_UP_US = 150_000L
        /** Länger bleibt es nicht still, auch wenn er bis dahin nicht vorausliegt. Der langsamste gemessene brauchte 1,2 bis 1,4 s (fünf Bilder zu je 200 bis 400 ms). */
        const val MOST_US = 1_500_000L
        /** Und so lange, wenn die Tonausgabe noch nicht im Takt läuft: Das längste gemessene Aufholen war nach 2,9 s vorbei (`bild3`, 02.01.). */
        const val UNEVEN_MOST_US = 3_000_000L
        /** Kommt so lange gar keins mehr, steht er, und darauf wartet niemand. Ein einzelnes der ersten dauerte bis zu 441 ms. */
        const val STUCK_US = 600_000L
        /** So viel Stille liegt immer bereit, damit die Tonausgabe nicht leer läuft; nachgelegt wird in kleinen Stücken. */
        const val KEEP_US = 100_000L
        /**
         * Und so viel, solange die Tonausgabe nicht im Takt läuft: Dann ist das Gerät überlastet, und auch der Ton-Faden der App kam bis zu 200 ms nicht dran. Mit 100 ms lief sie
         * dabei leer und hatte danach noch mehr aufzuholen (`bild3`, 02.01.).
         */
        const val UNEVEN_KEEP_US = 260_000L
        private const val PIECE_US = 20_000L
    }
}
