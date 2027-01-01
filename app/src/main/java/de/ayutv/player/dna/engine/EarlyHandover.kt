package de.ayutv.player.dna.engine

/**
 * Kommt der Decoder des Geräts nicht nach, darf die App ihm keinen Ausgabepuffer wegnehmen: Fertige Bilder warten dann auf der Bildfläche statt hier. Sie
 * bekommen ihre Anzeigezeit mit, zu sehen sind sie also genauso pünktlich.
 *
 * Ein Bild, das noch mehr als 80 ms Zeit hat, hielt die App bisher zurück. Ein schneller Decoder merkt davon nichts. Nach einem Sprung ist das Schlüsselbild
 * aber bis zu 800 ms früher fertig, und mancher Decoder arbeitet erst weiter, wenn es weg ist: Gerade der langsame stand dann in jeder Sekunde 700 ms still
 * (Gerätetest 01.01.: 35 von 250 Bildern gezeigt, geschafft hätte er weit über 100).
 *
 * Wie viele Bilder die Bildfläche fasst, sagt Android nicht. Kommt eins aus dem Decoder, obwohl dort schon [most] warten, ist noch Platz, und es dürfen mehr
 * sein. Ist keiner, steht der Decoder so wie vorher auch, und es bleibt dabei.
 *
 * Reine Logik ohne Android, Zeiten in µs. Nicht synchronisiert: alles auf einem Thread.
 */
internal class EarlyHandover {
    /** Dann sind die weitergegebenen Bilder zu sehen. */
    private val waiting = ArrayDeque<Long>()
    /** So viele dürfen auf der Bildfläche warten. Mit 50 Bildern/s sind es mit 80 ms Vorlauf schon immer vier. */
    var most = START
        private set

    /** So viele warten dort gerade. */
    fun waiting(nowUs: Long): Int {
        while (waiting.isNotEmpty() && waiting.first() <= nowUs) waiting.removeFirst()
        return waiting.size
    }

    /** Dann ist das nächste davon zu sehen, und sein Platz wird frei. */
    val nextUs: Long get() = waiting.firstOrNull() ?: Long.MAX_VALUE

    /** Ein Bild kam gerade aus dem Decoder. */
    fun out(nowUs: Long) {
        if (waiting(nowUs) >= most && most < MOST) most++
    }

    /**
     * So lange muss das Bild noch zurückgehalten werden, das in [earlyUs] zu sehen sein soll; 0 = gleich weitergeben. [before] = so viele, die vorher dran
     * sind, hält die App noch zurück. [holdUs] = so kurz vorher geht es in jedem Fall weiter.
     */
    fun holdUs(nowUs: Long, earlyUs: Long, before: Int, holdUs: Long): Long {
        val latest = earlyUs - holdUs
        if (latest <= 0) return 0
        val tooMany = waiting(nowUs) + before - most
        val place = if (tooMany < 0) 0L else if (tooMany < waiting.size) waiting.elementAt(tooMany) - nowUs else latest
        return minOf(latest, maxOf(place, earlyUs - MAX_EARLY_US, 0))
    }

    /** Dieses Bild liegt jetzt auf der Bildfläche und ist um [shownUs] zu sehen. */
    fun given(shownUs: Long) {
        // Sie werden der Reihe nach gezeigt: Steht eins weiter hinten, wurde die Uhr neu gestellt.
        while (waiting.isNotEmpty() && waiting.last() > shownUs) waiting.removeLast()
        waiting.addLast(shownUs)
        if (waiting.size > MOST * 4) waiting.removeFirst()
    }

    companion object {
        private const val START = 4
        private const val MOST = 8
        /** Früher nicht: Was dort liegt, lässt sich nicht zurückholen. Nach „Pause“ liefe das Bild sonst sichtbar weiter. */
        const val MAX_EARLY_US = 500_000L
    }
}
