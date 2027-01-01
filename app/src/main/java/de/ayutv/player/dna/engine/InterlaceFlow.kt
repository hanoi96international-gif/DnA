package de.ayutv.player.dna.engine

/**
 * Was der Bild-Decoder aus einem Halbbild-Sender (1080i) macht. Manche Decoder geben je Bild ein Vollbild mit beiden Halbbildern
 * aus (25 je Sekunde, die Umrechnung auf 50 macht dann [GlDeinterlacer]), andere rechnen selbst um und liefern schon 50.
 *
 * Gemessen wird an allen Ausgaben des Decoders, nicht an den gezeigten Bildern: Fielen Bilder aus, lagen die gezeigten 40–100 ms
 * auseinander. Die Umrechnung hielt 50 Bilder/s dann für 25 und zeichnete jedes doppelt – 100 je Sekunde auf ein Display mit 50.
 * Sie kam nicht nach, der Decoder musste auf sie warten, noch mehr Bilder fielen aus (Kurzbericht 24.12.: Sportsender in 1080i,
 * mehr als die Hälfte der Bilder verloren).
 *
 * Reine Logik ohne Android, damit sie sich ohne Gerät prüfen lässt. Nur auf dem Bild-Thread benutzen.
 */
internal class InterlaceFlow {
    /** Abstand der Bilder aus dem Decoder (µs); bis genug da sind: Vollbilder mit 25 je Sekunde. */
    var intervalUs = DEFAULT_US
        private set

    /** Genug Ausgaben gesehen, um [intervalUs] zu glauben. */
    var measured = false
        private set

    /** Der Decoder gibt nachweislich zwei (oder drei) Bilder je Bild des Senders aus: Er rechnet die Halbbilder selbst um. */
    var decoderConverts = false
        private set

    /** Das Gegenteil, ebenso nachgewiesen: Es kommen Vollbilder heraus, die noch umgerechnet werden müssen. */
    var decoderConvertsNot = false
        private set

    /** Doppelte Ausgaben seit dem Start (siehe [output]). */
    var duplicates = 0L
        private set

    private val gaps = LongArray(WINDOW)
    private var gapCount = 0
    private var lastUs = Long.MIN_VALUE

    // Bilder des Senders in halben Bildern gezählt (ein Halbbild = 1, ein Vollbild = 2), Ausgaben des Decoders.
    private var halvesIn = 0
    private var out = 0
    private var fieldsSeen = 0L
    private var wholeSeen = 0L

    /** Schickt der Sender die Halbbilder einzeln (Mehrheit)? Fürs Protokoll. */
    val separateFields: Boolean get() = fieldsSeen > wholeSeen

    /** Ein Bild ging an den Decoder; [field]: nur ein Halbbild. */
    fun input(field: Boolean) {
        if (field) fieldsSeen++ else wholeSeen++
        if (out > 0) halvesIn += if (field) 1 else 2
    }

    /** Was im Decoder steckte, ist weggeworfen: Was hineinging und was herauskam, passt erst ab hier wieder zusammen. */
    fun emptied() {
        out = 0
        halvesIn = 0
    }

    /**
     * Ein Bild kam aus dem Decoder. false: dieselbe Stelle noch einmal (weniger als [DUPLICATE_US] neben dem letzten) – Halbbilder
     * kommen höchstens 60-mal je Sekunde, so dicht beieinander liegen nie zwei echte.
     */
    fun output(ptsUs: Long): Boolean {
        val last = lastUs
        if (last != Long.MIN_VALUE && kotlin.math.abs(ptsUs - last) < DUPLICATE_US) {
            duplicates++
            return false
        }
        lastUs = ptsUs
        if (last != Long.MIN_VALUE) {
            val gap = ptsUs - last
            // Zeitsprung oder zurück: sagt nichts über den Abstand.
            if (gap in DUPLICATE_US..MAX_GAP_US) {
                gaps[gapCount % WINDOW] = gap
                gapCount++
                if (gapCount >= MIN_GAPS) {
                    // Der Wert am unteren Viertel: Ausgelassene Bilder machen Abstände nur größer, doppelte sind schon aussortiert.
                    // Die Mitte reichte nicht – fehlt jedes dritte Bild, ist die Hälfte der Abstände doppelt so groß.
                    intervalUs = gaps.copyOf(minOf(gapCount, WINDOW)).apply { sort() }.let { it[it.size / 4] }
                    measured = true
                }
            }
        }
        out++
        if (halvesIn >= PROOF_HALVES) {
            // Ein Decoder, der nicht umrechnet, gibt je zwei Halbbilder ein Bild aus; 50 Vollbilder/s ergeben 50 Bilder/s.
            val perPicture = out * 2.0 / halvesIn
            // Manche geben je Bild sogar drei aus (Kurzbericht 24.12.: rund 73 je Sekunde aus 25 Bildern, also 3 × 25). Liegen zwei davon
            // auf derselben Stelle, hat [output] sie schon aussortiert; sonst sind es drei eigene Zeiten – umgerechnet ist beides.
            decoderConverts = measured && intervalUs < DOUBLE_BELOW_US && perPicture in 1.8..3.3
            decoderConvertsNot = measured && intervalUs >= DOUBLE_BELOW_US && perPicture < 1.2
            out = 1
            halvesIn = 0
        }
        return true
    }

    companion object {
        const val DEFAULT_US = 40_000L
        /** Darunter liefert der Decoder schon 50 oder 60 Bilder/s. */
        const val DOUBLE_BELOW_US = 30_000L
        const val DUPLICATE_US = 12_000L
        private const val MAX_GAP_US = 1_000_000L
        private const val WINDOW = 15
        private const val MIN_GAPS = 5
        /** Nachweis über so viele halbe Bilder (4 s). */
        private const val PROOF_HALVES = 200

        /**
         * Soll das zweite Halbbild eines Vollbilds gezeichnet werden? Nur, wenn der Decoder Vollbilder liefert – und nur, solange sein
         * Zeitpunkt [secondAtNs] noch nicht vorbei ist: Hängt die Umrechnung zurück, holt sie so auf, statt den Decoder aufzuhalten.
         */
        fun drawSecondField(intervalUs: Long, secondAtNs: Long, nowNs: Long): Boolean =
            intervalUs >= DOUBLE_BELOW_US && secondAtNs > nowNs

        /** Wann das zweite Halbbild zu sehen sein soll: einen halben Bildabstand nach dem ersten, bei anderem Tempo entsprechend früher oder später. */
        fun secondAtNs(firstAtNs: Long, intervalUs: Long, playSpeed: Float): Long = firstAtNs + (intervalUs * 500 / playSpeed).toLong()
    }
}

/**
 * Wann die Halbbilder zu sehen sind, die ein Entflechter aus ganzen Bildern macht: das erste zur Zeit seines Bildes, das zweite einen halben Bildabstand
 * später. Der Entflechter selbst legt es in die Mitte bis zum nächsten Bild, das er bekommt. Ist davor eins ausgefallen, wäre das 20 ms nach seinem Ton.
 */
internal class FieldTimes {
    private val flow = InterlaceFlow()
    private val pictures = ArrayDeque<Long>()
    private var firstUs = NONE

    /** Dieses Bild geht in den Entflechter. */
    fun picture(timeUs: Long) {
        flow.output(timeUs)
        pictures.addLast(timeUs)
        if (pictures.size > 4) pictures.removeFirst()
    }

    /** Dieses Halbbild kommt heraus, mit der Zeit, die ihm der Entflechter gab ([NONE] = keine). */
    fun timeUs(ptsUs: Long): Long {
        if (ptsUs != NONE && (firstUs == NONE || ptsUs in pictures)) {
            firstUs = ptsUs
            return ptsUs
        }
        if (firstUs == NONE) return pictures.lastOrNull() ?: 0L
        val half = flow.intervalUs / 2
        val after = ptsUs - firstUs
        return firstUs + if (ptsUs == NONE || after !in 1..half * 5 / 4) half else after
    }

    /** Der Entflechter ist leer und beginnt neu. */
    fun emptied() {
        pictures.clear()
        firstUs = NONE
    }

    companion object {
        const val NONE = Long.MIN_VALUE
    }
}

/**
 * Halbbild-Paare im Strom: Wird ein Halbbild ausgelassen, muss das zweite desselben Bildes mit. Eines allein bringt manche Decoder
 * durcheinander, und auf dem Bildschirm fehlt jede zweite Zeile.
 */
internal class FieldPairs {
    enum class Part { WHOLE, FIRST, SECOND }

    private var open: Int? = null

    /** [parity]: null = Vollbild, 0 = oberes, 1 = unteres Halbbild. */
    fun next(parity: Int?): Part {
        val first = open
        return when {
            parity == null -> {
                open = null
                Part.WHOLE
            }
            first != null && first != parity -> {
                open = null
                Part.SECOND
            }
            else -> {
                open = parity
                Part.FIRST
            }
        }
    }
}

/**
 * Springt das Bild immer wieder zum nächsten Schlüsselbild, obwohl genug Vorrat da ist, kommt der Decoder nicht mehr von allein in
 * Tritt: Dann hilft ein frisch angelegter. Selten genug, dass daraus kein neuer Kreislauf wird.
 */
internal class JumpLoop {
    private val jumps = ArrayDeque<Long>()
    private var restarts = 0
    private var lastRestartMs = Long.MIN_VALUE

    /** Ein Sprung zum Schlüsselbild, [reserveUs]: so viel Bild liegt im Vorrat. true: Decoder jetzt frisch anlegen. */
    @Synchronized fun jumped(nowMs: Long, reserveUs: Long): Boolean {
        jumps.addLast(nowMs)
        while (jumps.isNotEmpty() && nowMs - jumps.first() > WINDOW_MS) jumps.removeFirst()
        if (jumps.size < JUMPS || reserveUs < MIN_RESERVE_US || restarts >= MAX_RESTARTS) return false
        if (lastRestartMs != Long.MIN_VALUE && nowMs - lastRestartMs < PAUSE_MS) return false
        restarts++
        lastRestartMs = nowMs
        jumps.clear()
        return true
    }

    /** Anderer Sender oder Film. */
    @Synchronized fun reset() {
        jumps.clear()
        restarts = 0
        lastRestartMs = Long.MIN_VALUE
    }

    companion object {
        const val JUMPS = 3
        const val WINDOW_MS = 20_000L
        const val PAUSE_MS = 30_000L
        const val MAX_RESTARTS = 3
        const val MIN_RESERVE_US = 2_000_000L
    }
}
