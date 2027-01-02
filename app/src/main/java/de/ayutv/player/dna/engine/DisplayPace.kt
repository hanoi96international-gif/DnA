package de.ayutv.player.dna.engine

/**
 * Wie viele Bilder schafft die Anzeige, wenn die App selbst zeichnet – beim eigenen Decoder ([GlYuvRenderer]) und wo die Grafik Bilder des Geräte-Decoders
 * umrechnet ([GlDeinterlacer])? Gezeichnet wird auf der Grafikkarte, und die kann langsamer sein als der Decoder – oder der
 * Prozessor macht ihre Arbeit mit, und der Decoder nimmt ihr die Zeit weg (gebremstes Testgerät, 01.01.: Er schaffte doppeltes Tempo, die Anzeige brauchte aber
 * 200 ms bis 2,5 s je Bild. Zu sehen waren 2 bis 24 von 250).
 *
 * Dann wird dreierlei anders: Gezeichnet wird so viel früher, dass das Bild trotzdem zu seiner Zeit fertig ist ([aheadUs]). Dafür reicht der Vorrat an fertigen
 * Bildern weiter voraus ([room], [thin]). Und was die Anzeige nicht schafft, wird nicht erst dekodiert ([worth]): Das ist Arbeit für nichts und macht sie noch
 * langsamer.
 *
 * Reine Logik ohne Android, Zeiten in µs. [shown] kommt vom Anzeige-Thread, der Rest vom Dekodier-Thread.
 */
internal class DisplayPace {
    /** So lange dauert das Zeichnen, bis das Bild fertig ist. */
    private val painting = HandoverTime()
    /** So viel länger als gedacht dauerte es zuletzt. Klingt langsam ab. */
    @Volatile private var missUs = 0L
    /** So lange hält ein Bild die Anzeige im Mittel auf, mit dem Übergeben. */
    @Volatile private var busyUs = 0L
    /** So lange mindestens, wenn das nächste schon hochgeladen wird, während die Grafikkarte noch an diesem zeichnet. */
    @Volatile private var leastUs = 0L
    @Volatile private var count = 0
    /** Die letzten Bilder, die wohl gezeigt werden, nach ihrer Zeit. */
    private val planned = ArrayList<Long>()
    /** Mit allen davor ist die Anzeige dann fertig. */
    private var freeUs = Long.MIN_VALUE

    /** Nach dem Zeichnen steht fest, ob das Bild noch rechtzeitig kommt ([misses]). */
    @Volatile private var checks = true

    /**
     * Mit so viel Zeit fürs Zeichnen ist zu rechnen. Wird jedes fertige Bild noch geprüft ([misses]), genügt die übliche. Zuerst galt auch dann die drittlängste der letzten
     * sechzehn: Dauerten zwei Bilder 125 statt 30 ms, fielen die nächsten fünfzehn weg, wenn sie nicht 150 ms voraus waren (Gerätetest 01.01.: 10 statt 17 in der ersten Sekunde).
     */
    val paintUs: Long get() = if (checks) painting.usualUs else painting.us

    /**
     * Beim nächsten Bild warten, bis es fertig gezeichnet ist? Nur so ist zu messen, wie lange das dauert. Bei einer zu langsamen Anzeige immer, sonst stauen sich
     * angefangene Bilder, und jedes kommt zu spät. Kommt sie mit, nur ab und zu: Hochladen und Zeichnen dürfen sich überschneiden.
     */
    fun finish(intervalUs: Long, playSpeed: Float): Boolean {
        checks = count < FINISH_FIRST || tooSlow(intervalUs, playSpeed)
        return checks || count % FINISH_EVERY == 0
    }

    /**
     * Fertig gezeichnet, aber noch nicht übergeben, und zu sehen sein soll es in [leftUs]: Ist es dafür zu spät? Dann geht es nicht auf den Schirm, das nächste kommt rechtzeitig.
     * Ohne das kamen 3 bis 4 % der Bilder 10 bis 255 ms nach ihrem Ton (4118 Bilder vom 01.01.). Steht das vorige schon zu lange, ist ein spätes besser als keins.
     */
    fun misses(leftUs: Long, toScreenUs: Long, sinceShownUs: Long): Boolean = toScreenUs - leftUs > LateSkip.LATEST_US && sinceShownUs < standsUs

    /** So viele Bilder sind zur Probe gezeichnet ([rehearse]). */
    @Volatile private var rehearsals = 0

    /**
     * Noch ein Bild zur Probe zeichnen, ohne es zu zeigen? Nach dem ersten, während der Decoder vorarbeitet: Sonst stünde erst nach acht gezeigten Bildern fest, dass die Anzeige
     * nicht nachkommt. Ohne das lief der Ton solange schon, das achte Bild kam bis 142 ms nach ihm, und zum Aufholen stand es dann eine Viertelsekunde (Gerätetest 01.01.).
     * Eine schnelle zeigt es mit dem ersten, eine sehr langsame mit dem zweiten.
     */
    fun rehearses(intervalUs: Long, playSpeed: Float): Boolean =
        rehearsals < REHEARSALS && count <= REHEARSALS && intervalUs > 0 && !tooSlow(intervalUs, playSpeed) && (rehearsals == 0 || leastUs * playSpeed * 2 > intervalUs)

    /** Zur Probe gezeichnet, es dauerte [paintUs]. */
    fun rehearsed(uploadUs: Long, paintUs: Long) {
        rehearsals++
        shown(uploadUs, paintUs, paintUs)
    }

    /** So viel Zeit braucht eine zu langsame vor dem ersten Ton, damit schon das nächste Bild pünktlich ist. Eine schnelle braucht keine (0). */
    fun runUpUs(toScreenUs: Long, intervalUs: Long, playSpeed: Float): Long = if (tooSlow(intervalUs, playSpeed)) aheadUs(toScreenUs, intervalUs, playSpeed) else 0L

    /** So lange darf ein Bild stehen, wenn die nächsten alle zu spät kommen. */
    private val standsUs: Long get() = (busyUs * 4).coerceIn(500_000, KeyTarget.MAX_WAIT_US)

    /** So lange dauert das Übergeben, wenn es auf nichts wartet. */
    private var handUs = 0L

    /**
     * Ein Bild ist übergeben: nach [uploadUs] war es hochgeladen, nach [paintUs] fertig gezeichnet (0 = nicht darauf gewartet), nach [tookWithWaitUs] übergeben. [waitedUs] davon
     * wartete es nur auf das vorige ([HandoverWait]), das ist keine Arbeit.
     *
     * Zuerst zählte das mit. Eine langsame Anzeige zeichnet im Voraus, und je weiter voraus, desto länger wartet sie: Sie galt für noch langsamer, bekam noch weniger Bilder
     * und wartete noch länger. Auf dem gebremsten Testgerät war ein Bild nach 32 ms fertig und zählte 50, in einzelnen Anläufen 100 (4118 Bilder vom 01.01.).
     */
    fun shown(uploadUs: Long, paintUs: Long, tookWithWaitUs: Long, waitedUs: Long = 0) {
        // Das allererste legt auch dabei Speicher an. Länger, als es mit dem Warten dauerte, kann es nicht sein.
        if (paintUs > 0 && count > 0) handUs = (tookWithWaitUs - paintUs).let { if (waitedUs > 0) minOf(handUs, it) else if (handUs == 0L) it else (handUs * 7 + it) / 8 }
        val tookUs = tookWithWaitUs - maxOf(0L, waitedUs - handUs)
        if (paintUs > 0) {
            // Ein einzelner langer Hänger darf nicht alles Weitere bestimmen: höchstens das Doppelte.
            missUs = maxOf(missUs * 15 / 16, paintUs - painting.us).coerceIn(0, painting.us)
            painting.add(paintUs)
        }
        // Das allererste legt noch Speicher an.
        if (count++ == 0) return
        val least = if (paintUs > 0) maxOf(uploadUs, tookUs - uploadUs) else tookUs
        busyUs = if (count == 2) tookUs else (busyUs * 7 + tookUs) / 8
        leastUs = if (count == 2) least else (leastUs * 7 + least) / 8
    }

    /** Die Anzeige braucht je Bild deutlich länger, als eins zu sehen ist ([intervalUs]). Dass sie sonst auf einen freien Platz wartet, dauert nie so lange. */
    fun tooSlow(intervalUs: Long, playSpeed: Float): Boolean {
        if (count <= SOON || intervalUs <= 0) return false
        // Nach ein paar Bildern steht nur fest, was weit darüber liegt: Am Anfang stockt auch eine schnelle.
        return leastUs * playSpeed > if (count > MEASURE || rehearsals >= REHEARSALS) intervalUs * 5 / 4 else intervalUs * 4
    }

    /** So viel Luft braucht eine langsame: Dekodiert der Prozessor daneben, dauert das Zeichnen verschieden lang. */
    private val spareUs: Long get() = maxOf(painting.us / 8, missUs)

    /** Tempo der Anzeige in Prozent, höchstens 100. */
    fun percent(intervalUs: Long, playSpeed: Float): Int =
        if (!tooSlow(intervalUs, playSpeed)) 100 else (intervalUs * 100 / (busyUs * playSpeed)).toInt().coerceIn(1, 100)

    /**
     * So lange vor seiner Zeit beginnt das Zeichnen: Es muss fertig sein, wenn Android den Bildwechsel vorbereitet ([toScreenUs]). Fest 24 ms (eigener Decoder) und
     * 8 ms (Grafik) reichten nicht: Bei 50 Hz war der passende Bildwechsel oft schon vorbei, bei 24 Hz immer, und das Bild kam einen später. Eine langsame Anzeige
     * fängt noch etwas früher an: Ihr nächstes Bild darf schon bereitliegen, während das davor zu sehen ist, sonst vergeht jede Lücke ungenutzt.
     */
    fun aheadUs(toScreenUs: Long, intervalUs: Long, playSpeed: Float): Long =
        toScreenUs + maxOf(painting.us, USUAL_PAINT_US) + if (tooSlow(intervalUs, playSpeed)) spareUs + EARLIER * (intervalUs / playSpeed).toLong() else 0

    /**
     * Wäre ein Bild, das [lateUs] zu spät fertig würde, schon zu spät zum Zeichnen? Ist sie zu langsam, liegt das nächste schon bereit, und jede ms Verspätung
     * nähme sie in alle folgenden mit.
     */
    fun tooLate(lateUs: Long, intervalUs: Long, playSpeed: Float): Boolean =
        lateUs > if (tooSlow(intervalUs, playSpeed)) -(if (checks) painting.usualUs / 8 else spareUs) else LateSkip.LATEST_US

    /** So weit voraus müssen fertige Bilder liegen, damit immer eins dabei ist, das noch rechtzeitig gezeichnet werden kann. */
    private fun reachUs(intervalUs: Long, toScreenUs: Long, playSpeed: Float): Long =
        painting.us + spareUs + busyUs * 9 / 8 + toScreenUs + (EARLIER + SPARE) * (intervalUs / playSpeed).toLong()

    /**
     * Dieses Bild auslassen? Es käme [lateUs] zu spät, und sie ist zu langsam, oder das nächste liegt schon bereit ([next]). Steht das vorige dafür schon zu lange
     * ([sinceShownUs]), ist ein spätes Bild besser als keins: Dann liefert der Decoder gerade gar nichts Pünktliches.
     *
     * Zuerst ließ nur eine deutlich zu langsame etwas aus. Brauchte sie 22 statt 20 ms je Bild, fiel sie mit jedem weiter zurück, und nach einem einzelnen Hänger kamen noch
     * viele Bilder hinter ihrem Ton. Fällt dann ab und zu eins weg, ist jedes andere pünktlich.
     */
    fun skips(lateUs: Long, sinceShownUs: Long, intervalUs: Long, playSpeed: Float, next: Boolean): Boolean =
        (next || tooSlow(intervalUs, playSpeed)) && tooLate(lateUs, intervalUs, playSpeed) && sinceShownUs < standsUs

    /** So viele Bilder sind das: [normal], höchstens [most] (Speicher). */
    fun room(normal: Int, most: Int, intervalUs: Long, toScreenUs: Long, playSpeed: Float): Int {
        if (!tooSlow(intervalUs, playSpeed)) return normal
        return maxOf(normal, minOf(most, (reachUs(intervalUs, toScreenUs, playSpeed) * playSpeed / intervalUs).toInt() + 1))
    }

    /**
     * Der Vorrat [ready] (Bildzeiten, aufsteigend) ist voll, und das letzte Bild darin liegt [lastEarlyUs] voraus: Welches kann weg? Reicht er weit genug voraus,
     * keins (-1), der Decoder wartet. Sonst das, dessen Nachbarn am engsten beieinander liegen: Zeigen kann die Anzeige ohnehin nur wenige, und so bleibt zu jeder
     * Zeit eins in der Nähe. Das erste nicht, daran ist sie als Nächstes.
     */
    fun thin(ready: List<Long>, lastEarlyUs: Long, intervalUs: Long, toScreenUs: Long, playSpeed: Float): Int {
        if (ready.size < 3 || !tooSlow(intervalUs, playSpeed) || lastEarlyUs >= reachUs(intervalUs, toScreenUs, playSpeed)) return -1
        return (1..ready.size - 2).minBy { ready[it + 1] - ready[it - 1] }
    }

    /**
     * Lohnt es sich, dieses Bild zu dekodieren? Nur, wenn die Anzeige bis dahin mit denen davor fertig ist. [needed] = ein anderes bezieht sich darauf, dann muss
     * es sein. Jedes einmal, der Reihe nach.
     */
    fun worth(ptsUs: Long, needed: Boolean, intervalUs: Long, playSpeed: Float): Boolean {
        if (!tooSlow(intervalUs, playSpeed)) {
            forget()
            return true
        }
        // Ein Sprung in den Bildzeiten: Was davor war, sagt nichts mehr.
        if (planned.isNotEmpty() && kotlin.math.abs(ptsUs - planned.last()) > FAR_US) forget()
        val each = (busyUs * playSpeed).toLong()
        val at = planned.indexOfFirst { it > ptsUs }.let { if (it < 0) planned.size else it }
        planned.add(at, ptsUs)
        // Sie zeichnet eins nach dem anderen, jedes höchstens etwas im Voraus: Werden mit diesem noch alle rechtzeitig fertig?
        var free = freeUs
        val fits = planned.all {
            free = after(free, it, each, intervalUs)
            free <= it
        }
        if (!fits) planned.removeAt(at) else if (planned.size > KEPT) freeUs = after(freeUs, planned.removeAt(0), each, intervalUs)
        return fits || needed
    }

    /** Dann wäre das Bild bei [ptsUs] fertig, wenn die Anzeige ab [free] Zeit dafür hat. */
    private fun after(free: Long, ptsUs: Long, each: Long, intervalUs: Long): Long = maxOf(free, ptsUs - each - EARLIER * intervalUs) + each

    private fun forget() {
        planned.clear()
        freeUs = Long.MIN_VALUE
    }

    private companion object {
        const val SOON = 2
        const val MEASURE = 8
        /** So viele Probebilder genügen: Auf dem Schirm wartet noch nichts, und die App hat sonst wenig zu tun. */
        const val REHEARSALS = 3
        const val FINISH_FIRST = 24
        const val FINISH_EVERY = 8
        const val KEPT = 16
        const val FAR_US = 2_000_000L
        /** So viele Bilder darf sie vorarbeiten. */
        const val EARLIER = 2
        /** So lange dauert das Zeichnen mindestens, auch solange es noch nicht gemessen ist. */
        const val USUAL_PAINT_US = 5_000L
        /** So viele mehr, damit auch bei ungleich langem Zeichnen eins bereitliegt. */
        const val SPARE = 3
    }
}

/**
 * Wie lange wartet das Übergeben eines Bildes nur darauf, dass das vorige zu sehen ist? Die Bildfläche hat drei Plätze: Eins ist zu sehen, eins wartet auf seine Zeit, und mit dem
 * nächsten ist keiner mehr frei. Auf dem Testgerät dauerte es dann genau bis dahin, sonst rund 10 ms (4118 Bilder vom 01.01.). Alles auf dem Faden, der zeichnet.
 */
internal class HandoverWait {
    private var dueNs = Long.MIN_VALUE
    /** So lange (µs), seit [begin]. */
    var waitedUs = 0L
        private set

    /** Ein neues Bild. */
    fun begin() {
        waitedUs = 0
    }

    /** Übergeben von [fromNs] bis [toNs]; zu sehen ist es bei [atNs]. */
    fun handed(fromNs: Long, toNs: Long, atNs: Long) {
        if (dueNs > fromNs) waitedUs += (minOf(toNs, dueNs) - fromNs).coerceAtLeast(0) / 1_000
        dueNs = atNs
    }
}
