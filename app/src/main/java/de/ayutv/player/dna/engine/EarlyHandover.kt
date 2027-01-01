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

    /** Mehr fasst sie wirklich nicht: Waren alle Plätze belegt, kam lange kein Bild mehr aus dem Decoder. */
    var sure = false
        private set
    /** Seitdem sind alle Plätze belegt, und bis dahin. */
    private var fullFromUs = NONE
    private var fullToUs = NONE
    /** So viele fielen weg, seit das letzte weitergegeben wurde ([passes]). */
    private var passed = 0

    /** So viele warten dort gerade. */
    fun waiting(nowUs: Long): Int {
        while (waiting.isNotEmpty() && waiting.first() <= nowUs) waiting.removeFirst()
        return waiting.size
    }

    /** Dann ist das nächste davon zu sehen, und sein Platz wird frei. */
    val nextUs: Long get() = waiting.firstOrNull() ?: Long.MAX_VALUE

    /** Ein Bild kam gerade aus dem Decoder. An einem arbeitet er [costUs] lang (0 = nicht bekannt). */
    fun out(nowUs: Long, costUs: Long = 0) {
        if (waiting(nowUs) >= most) {
            sure = false
            if (most < MOST) most++
        } else if (costUs > 0 && fullFromUs != NONE && fullToUs - fullFromUs > costUs * 3) sure = true
        fullFromUs = NONE
    }

    /**
     * Soll das Bild, das gerade herauskam und in [earlyUs] zu sehen wäre, ungezeigt weg, damit der Decoder weiterarbeitet? Nur für einen, der nicht nachkommt.
     *
     * Nach einem Sprung liegt er eine halbe Sekunde voraus. Gab die App ihm die ersten Bilder alle weiter, waren die Plätze sofort belegt, und er stand bis zum
     * ersten davon still, fast die Hälfte der Zeit. Diese Zeit fehlte am Ende der Bildgruppe (Gerätetest 01.01.: 37 von 250 Bildern). Jetzt verteilen sich die
     * Plätze auf das, was er bis dahin schafft.
     */
    fun passes(nowUs: Long, earlyUs: Long, costUs: Long, holdUs: Long): Boolean {
        val waits = waiting(nowUs)
        if (!sure || costUs <= 0 || waits == 0 || earlyUs <= holdUs) return false
        // So viele macht er noch fertig, bis der nächste Platz frei wird.
        val more = (waiting.first() - nowUs) / costUs
        if ((most - waits) * (passed + 1) > more) return false
        passed++
        return true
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
    fun given(shownUs: Long, nowUs: Long = NONE) {
        // Sie werden der Reihe nach gezeigt: Steht eins weiter hinten, wurde die Uhr neu gestellt.
        while (waiting.isNotEmpty() && waiting.last() > shownUs) waiting.removeLast()
        waiting.addLast(shownUs)
        if (waiting.size > MOST * 4) waiting.removeFirst()
        passed = 0
        if (nowUs != NONE && waiting(nowUs) >= most) {
            fullFromUs = nowUs
            fullToUs = waiting.first()
        }
    }

    companion object {
        private const val NONE = Long.MIN_VALUE
        private const val START = 4
        private const val MOST = 8
        /** Früher nicht: Was dort liegt, lässt sich nicht zurückholen. Nach „Pause“ liefe das Bild sonst sichtbar weiter. */
        const val MAX_EARLY_US = 500_000L
    }
}
