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
 * sein. Kam lange keins, und dann eins, sobald dort ein Platz frei wurde, fasst sie genau so viele, wie solange dort lagen.
 *
 * Frei wird ein Platz schon, kurz bevor das Bild zu sehen ist (auf dem Testgerät 25 bis 30 ms). Kam genau dann das nächste, galten vier Plätze als fünf, und
 * danach sah die Fläche nie wieder voll aus, während der Decoder bis 440 ms am Stück stand (Gerätetest 01.01.).
 *
 * [known] = so viele fasste sie beim letzten Mal bei diesem Decoder ([UsualPlaces]). Ohne das steht es erst fest, wenn er schon einmal stillstand: Nach dem Öffnen sprang das
 * Bild zu weit, und er stand zweimal eine halbe Sekunde (Rundgang 02.01.). Stimmt es nicht mehr, zeigt sich das wie sonst auch.
 *
 * Reine Logik ohne Android, Zeiten in µs. Nicht synchronisiert: alles auf einem Thread.
 */
internal class EarlyHandover(known: Places? = null) {
    /** So viele Bilder fasst die Bildfläche, und am nächsten arbeitet er auch ohne Platz ([worksOn]). */
    data class Places(val most: Int, val worksOn: Boolean)

    /** Dann sind die weitergegebenen Bilder zu sehen. */
    private val waiting = ArrayDeque<Long>()
    /** So viele dürfen auf der Bildfläche warten. Mit 50 Bildern/s sind es mit 80 ms Vorlauf schon immer vier. */
    var most = known?.most ?: START
        private set

    /** Mehr fasst sie wirklich nicht: Waren alle Plätze belegt, kam lange kein Bild mehr aus dem Decoder. */
    var sure = known != null
        private set
    /** Seit dem letzten weitergegebenen: wann, wie viele lagen dann dort, und wann wird der erste Platz frei? */
    private var sinceUs = NONE
    private var sinceWaiting = 0
    private var freeUs = NONE
    /** Auch ohne freien Platz macht er das nächste Bild noch fertig: Es kam, sobald einer frei war. */
    var worksOn = known?.worksOn == true
        private set
    /** Was über die Plätze feststeht, null = noch nichts. */
    val places: Places? get() = if (sure) Places(most, worksOn) else null

    /** So viele fielen weg, seit das letzte weitergegeben wurde ([passes]). */
    private var passed = 0

    /** So viele warten dort gerade. */
    fun waiting(nowUs: Long): Int {
        while (waiting.isNotEmpty() && waiting.first() <= nowUs) waiting.removeFirst()
        return waiting.size
    }

    /** In so viel Zeit ist das nächste davon zu sehen, und sein Platz wird frei; 0 = dort wartet keins. */
    fun nextInUs(nowUs: Long): Long = if (waiting(nowUs) == 0) 0 else waiting.first() - nowUs

    /** Ein Bild kam gerade aus dem Decoder. An einem arbeitet er [costUs] lang (0 = nicht bekannt). */
    fun out(nowUs: Long, costUs: Long = 0) {
        if (waiting.count { it > nowUs + LATCH_US } >= most) {
            sure = false
            if (most < MOST) most++
        } else if (costUs > 0 && sinceUs != NONE && sinceWaiting in LEAST..most && freeUs - LATCH_US - sinceUs > costUs * 2 && nowUs >= freeUs - LATCH_US) {
            most = sinceWaiting
            sure = true
            worksOn = nowUs < freeUs - LATCH_US + costUs
        }
        sinceUs = NONE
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
        // So viele macht er noch fertig, bis der nächste Platz frei wird. Eins davon auch ohne Platz: Solange er daran arbeitet, steht er nicht.
        val more = (waiting.first() - nowUs - if (worksOn) FREES_US + costUs else 0) / costUs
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
        if (nowUs != NONE) {
            sinceUs = nowUs
            sinceWaiting = waiting(nowUs)
            freeUs = waiting.firstOrNull() ?: nowUs
        }
    }

    companion object {
        private const val NONE = Long.MIN_VALUE
        private const val START = 4
        private const val MOST = 8
        private const val LEAST = 2
        /** So früh vor seiner Zeit wird der Platz eines Bildes wirklich frei (gemessen 25 bis 30 ms). */
        private const val FREES_US = 30_000L
        /** So früh gilt er als frei, wo es darum geht, wie viele hineinpassen: mit etwas Luft. */
        private const val LATCH_US = 50_000L
        /** Früher nicht: Was dort liegt, lässt sich nicht zurückholen. Nach „Pause“ liefe das Bild sonst sichtbar weiter. */
        const val MAX_EARLY_US = 500_000L
    }
}
