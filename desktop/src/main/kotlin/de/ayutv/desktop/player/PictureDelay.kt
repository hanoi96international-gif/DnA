package de.ayutv.desktop.player

import kotlin.math.abs

/**
 * Wie lange ein Bild von der Engine bis auf den Bildschirm braucht. Die Oberfläche zeichnet es erst, wenn sie an der Reihe ist, und Windows
 * zeigt es beim nächsten Bildwechsel: Um so viel früher muss die Engine es abgeben, sonst kommt jedes Bild um diese Zeit nach seinem Ton.
 */
internal class PictureDelay {
    private var handed: Any? = null
    private var handedNs = 0L
    private var pictures = 0L
    private var framesBefore = 0L
    private var picturesBefore = 0L

    /** Bis das Bild gezeichnet (langer Weg) bzw. an Windows übergeben ist (kurzer Weg). */
    private val toDrawn = Middle(25)
    private val toWindows = Middle(25)

    /** Bildwechsel des Bildschirms je Sekunde (0 = unbekannt). */
    @Volatile var rate = 0
    private val refreshNs: Long get() = 1_000_000_000L / (if (rate in 23..500) rate else 60)

    /** Setzt Windows das Fenster mit den anderen zusammen, bevor es auf den Schirm geht? Sonst zeigt der Schirm es direkt. */
    @Volatile var composed = true
        private set

    /** Wann der Bildschirm das Bild wechselt. Null = nicht zu sagen, etwa auf einem zweiten Bildschirm. */
    @Volatile var beat: () -> ScreenClock.Beat? = { null }

    /** Für Messungen auf Rechnern ohne echten Bildschirm: so lange dauert es dort von der Übergabe, bis das Bild zu sehen ist. */
    @Volatile var fixedScreenUs: Long? = null

    /**
     * Von der Übergabe an Windows bis zu sehen: Direkt gezeigt wartet ein Bild auf den nächsten Bildwechsel, im Mittel einen halben lang.
     * Setzt Windows erst zusammen, kommt ein ganzer dazu.
     */
    private val screenNs: Long get() = fixedScreenUs?.times(1000) ?: if (composed) refreshNs * 3 / 2 else refreshNs / 2

    /** So viel früher abgeben, im Mittel. */
    val us: Long get() = when {
        toWindows.us > 0 -> toWindows.us + screenNs / 1000
        toDrawn.us > 0 -> toDrawn.us + refreshNs / 1000
        else -> 0
    }.coerceAtMost(MAX_US)

    /** Ist bekannt, wie lange der kurze Weg dauert? */
    val measured: Boolean get() = toWindows.us > 0

    /**
     * Misst den kurzen Weg am stehenden ersten Bild, das dafür noch ein paarmal gezeichnet wird. Vor jedem Zeichnen wartet die Oberfläche, bis Windows das vorige
     * Bild genommen hat (Direct3DRedrawer.getBufferIndex), bis zu einem Bildwechsel lang und nach dem Öffnen auch länger. Dieses Warten gehört nicht dazu: Auf dem
     * Prüfrechner waren es 19, 14, 9 und dann 4 ms (01.01.), und die ersten zwölf Bilder gingen bis 15 ms zu früh ab. Fest steht es, wenn zwei hintereinander
     * gleich lang brauchen, obwohl das zweite mehr Abstand hatte ([gapMs]): Ein Warten wäre dann kürzer geworden.
     */
    inner class Still {
        private val took = ArrayList<Long>()

        /**
         * So lange nach dem Ende des vorigen Zeichnens beginnt das nächste: länger als ein Bildwechsel, und jedes Mal etwas länger. Vom Anfang an gerechnet (alle
         * 20 ms) begann es nach 19 ms Warten gleich wieder und wartete noch einmal 19 ms: zweimal gleich lang, und trotzdem falsch (2 von 20 Filmen).
         */
        val gapMs: Int get() = maxOf(LEAST_GAP_MS, (refreshNs * 5 / 4 / 1_000_000).toInt() + 1) + took.size * LONGER_MS

        /** Einmal Zeichnen brauchte [us]. true = es steht fest und gilt, bis genug laufende gemessen sind. */
        fun add(us: Long): Boolean {
            took += us
            if (took.size < STILL_MOST && (took.size < 2 || abs(us - took[took.size - 2]) > STEADY_US)) return false
            synchronized(this@PictureDelay) { toWindows.expect(took.min()) }
            return true
        }
    }

    private var errorNs = 0L

    /**
     * So viel früher abgeben, wenn das Bild in [untilUs] zu sehen sein soll (µs). Zu sehen ist es erst bei einem Bildwechsel: Also der, der
     * seiner Zeit am nächsten liegt, und so abgegeben, dass es Windows mitten zwischen zwei Wechseln erreicht – dann ändert es nichts, wenn
     * das Zeichnen einmal einige Millisekunden länger oder kürzer dauert.
     */
    fun leadUs(untilUs: Long, nowNs: Long = System.nanoTime()): Long {
        if (toWindows.us == 0L || fixedScreenUs != null) return us
        val beat = beat()?.takeIf { abs(it.periodNs - refreshNs) < refreshNs / 20 } ?: return us
        val period = beat.periodNs
        val wanted = nowNs + untilUs * 1000
        // So weit läge der Bildwechsel davor nach der Zeit des Bildes (negativ = davor).
        val before = -Math.floorMod(wanted - beat.atNs, period)
        var error = if (-before <= period / 2) before else before + period
        // Fast genau dazwischen: bei der Seite des vorigen Bildes bleiben, sonst spränge es hin und her und Bilder fielen aus.
        val other = if (error > 0) error - period else error + period
        if (abs(other) <= period / 2 + KEEP_SIDE_NS && abs(other - errorNs) < abs(error - errorNs)) error = other
        errorNs = error
        return (toWindows.us + (screenNs - error) / 1000).coerceIn(0, MAX_US)
    }

    /** Für Messungen: wann abgegeben, wann gezeichnet (ns). */
    @Volatile var trace: ((handedNs: Long, drawnNs: Long) -> Unit)? = null

    /** [picture] geht an die Oberfläche. */
    @Synchronized fun handed(picture: Any, ns: Long = System.nanoTime()) {
        handed = picture
        handedNs = ns
        pictures++
    }

    /** Soll dieses Bild die Zeit bis zur Übergabe messen? Am Anfang oft, dann alle [EVERY] Bilder. */
    @Synchronized fun wanted(): Boolean = pictures % (if (toWindows.full) EVERY else 2) == 0L

    /** [picture] ist gezeichnet. Nur das erste Mal zählt: Bewegt sich die Maus, zeichnet die Oberfläche dasselbe Bild noch einmal. */
    @Synchronized fun drawn(picture: Any, ns: Long = System.nanoTime()) {
        if (picture !== handed) return
        handed = null
        trace?.invoke(handedNs, ns)
        toDrawn.add((ns - handedNs) / 1000)
    }

    /** Das Bild, das um [handedNs] abging, ist an Windows übergeben. [frames] = so viele Bilder setzte Windows bisher zusammen, null = nicht zu sagen. */
    @Synchronized fun given(handedNs: Long, ns: Long = System.nanoTime(), frames: Long? = null) {
        toWindows.add((ns - handedNs) / 1000)
        if (frames == null || frames == 0L) return
        // Zeigt der Schirm das Fenster direkt, setzt Windows währenddessen nichts zusammen.
        val shown = pictures - picturesBefore
        if (framesBefore > 0 && shown >= EVERY / 2) composed = (frames - framesBefore) * 2 >= shown
        framesBefore = frames
        picturesBefore = pictures
    }

    @Synchronized fun handedAt(picture: Any): Long? = if (picture === handed) handedNs else null

    /** Der Durchschnitt der mittleren von den letzten [keep] Werten: Einzelne Hänger verschieben nichts. */
    private class Middle(keep: Int) {
        private val last = LongArray(keep)
        private var count = 0L
        @Volatile var us = 0L
            private set
        val full: Boolean get() = count >= last.size

        fun expect(value: Long) {
            if (us == 0L) us = value.coerceAtLeast(1)
        }

        fun add(value: Long) {
            last[(count++ % last.size).toInt()] = value
            if (count < FEW) return
            val sorted = last.copyOf(minOf(count, last.size.toLong()).toInt()).apply { sort() }
            val edge = sorted.size / 4
            us = sorted.slice(edge until sorted.size - edge).average().toLong().coerceAtLeast(1)
        }
    }

    private companion object {
        const val FEW = 5
        /** So weit liegen zwei Bilder eines Films mit 50 Bildern/s auseinander. */
        const val LEAST_GAP_MS = 20
        /** Um so viel wächst der Abstand, deutlich mehr als [STEADY_US]. */
        const val LONGER_MS = 5
        /** Gleich lang, und so oft höchstens. */
        const val STEADY_US = 1_500L
        const val STILL_MOST = 8
        const val EVERY = 25L
        const val MAX_US = 60_000L
        const val KEEP_SIDE_NS = 500_000L
    }
}
