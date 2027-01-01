package de.ayutv.player.dna.engine

/**
 * Entscheidet vor dem Dekodieren, ob eine Probe wegfällt: Sie käme zu spät heraus ([LeadKeeper]), und kein anderes Bild bezieht sich auf sie
 * ([SparePictures]). Halbbilder fallen nur als Paar weg. Dieselbe Regel für den Decoder des Geräts, den eigenen und Windows.
 *
 * Reicht das nicht, weil der Decoder schon mit den Bezugsbildern allein nicht nachkommt, fällt der Rest der Bildgruppe weg: Auf das, was
 * hinter dem letzten rechtzeitigen Bild liegt, bezieht sich danach nichts mehr, und beim nächsten Schlüsselbild geht es pünktlich weiter.
 * Bis 0.80.5 wurde alles weiter dekodiert, bis das Bild über eine Sekunde zurücklag, und erst dann gesprungen.
 *
 * Reine Logik ohne Android, Zeiten in µs. Nicht synchronisiert: alles auf einem Thread, nur [jumping] und [replaced] darf jeder fragen.
 */
internal class LateSkip(mime: String) {
    val keeper = LeadKeeper()
    private val spare = SparePictures(mime)
    private var firstFieldSkipped = false
    private var inVain = 0
    private var lastUs = NONE
    /** Bis zu diesem Schlüsselbild fällt alles weg. */
    private var targetUs = NONE
    /** Nach dem Sprung: Bilder, die vor dem Schlüsselbild zu sehen wären, beziehen sich auf Ausgelassenes. */
    private var landedUs = NONE
    private var lastKeyUs = NONE
    private var keyEveryUs = 0L
    /** Schlüsselbild, bei dem es nach dem letzten Sprung weiterging. */
    @Volatile private var keyUs = NONE
    /** So viel Vorlauf bekommt es: Es macht mehr Arbeit als die anderen. Kam das letzte zu spät, mehr. */
    private var keyLeadUs = KEY_LEAD_US
    /** Zu spät, aber das nächste Schlüsselbild ist noch weit weg. */
    private var outOfReach = false
    /** So viele kamen zuletzt mehr pünktlich als zu spät. */
    private var inTime = 0
    private var pace = 1f

    /** Die letzte Probe fiel weg, weil es erst beim nächsten Schlüsselbild weitergeht. */
    @Volatile var jumping = false
        private set

    /** Der Strom hat nichts zum Auslassen (etwa nur I- und P-Bilder): Hier hilft nur, den Ton kurz anzuhalten. */
    var useless = !SparePictures.knows(mime)
        private set
    private val known = !useless

    /**
     * Jede Probe, der Reihe nach. [possible] = es läuft, und im Vorrat liegen noch welche (sonst ist nicht der Decoder schuld). true = die
     * Probe fällt weg; sonst geht sie in den Decoder. [nextKey] liefert das früheste Schlüsselbild im Vorrat ab der genannten Zeit
     * ([Long.MIN_VALUE] = keins).
     */
    fun skip(
        timeUs: Long, data: ByteArray, keyframe: Boolean, part: FieldPairs.Part, possible: Boolean, clockUs: Long, nowUs: Long, playSpeed: Float,
        nextKey: (Long) -> Long = { NONE },
    ): Boolean {
        pace = playSpeed
        val whole = part != FieldPairs.Part.SECOND
        if (whole) keeper.offer(timeUs)
        spare.note(data, keyframe)
        val needed = keyframe || !spare.spare(data)
        // Kennt das Format keine entbehrlichen Bilder, wird jedes gebraucht.
        if (whole && (spare.sure || !known)) keeper.kind(needed || !known)
        // Zeitsprung im Strom: Das Ziel gilt nicht mehr.
        val leap = lastUs != NONE && kotlin.math.abs(timeUs - lastUs) > LEAP_US
        if (leap) reset()
        lastUs = timeUs
        if (keyframe && whole) {
            // Ein Stück zurück: Was vor dem alten Sprungziel liegt, ist jetzt wieder dran.
            if (keyUs != NONE && timeUs < keyUs) keyUs = NONE
            if (lastKeyUs != NONE) keyEveryUs = timeUs - lastKeyUs
            lastKeyUs = timeUs
            outOfReach = false
        }
        if (jumping) {
            if (!keyframe || timeUs < targetUs) return true
            jumping = false
            landedUs = timeUs
            keyUs = timeUs
        } else if (landedUs != NONE && !keyframe) {
            if (timeUs < landedUs) return true
            if (timeUs > landedUs) landedUs = NONE
        }
        val late = if (whole) possible && !useless && !keyframe && keeper.shouldDrop(timeUs, clockUs, nowUs, playSpeed) else firstFieldSkipped
        firstFieldSkipped = false
        if (late && !needed) {
            if (part == FieldPairs.Part.FIRST) firstFieldSkipped = true
            if (whole) keeper.dropped()
            inVain = 0
            return true
        }
        if (late && whole && ++inVain >= PROOF) useless = true
        if (whole && possible && needed && !keyframe && jump(timeUs, clockUs, nowUs, playSpeed, nextKey)) return true
        if (whole) keeper.fed(timeUs, nowUs, needed)
        return false
    }

    /** Der Strom geht woanders weiter (Zeitsprung, neu verbunden): Alte Sprungziele gelten nicht mehr, das Gelernte schon. */
    fun reset() {
        // Mitten in einem Sprung: weiter erst beim nächsten Schlüsselbild, egal bei welchem.
        targetUs = NONE
        landedUs = NONE
        keyUs = NONE
        lastUs = NONE
        lastKeyUs = NONE
        keyEveryUs = 0
        outOfReach = false
        firstFieldSkipped = false
    }

    /** Dieses Bild kam aus dem Decoder und wäre [lateUs] nach seinem Ton zu sehen. Für jedes einmal, vor [show]. */
    fun out(ptsUs: Long, lateUs: Long) {
        if (ptsUs != keyUs) return
        keyLeadUs = (keyLeadUs + if (lateUs > 0) lateUs + KEY_SPARE_US else -KEY_LEAD_US / 8).coerceIn(KEY_LEAD_US, KEY_LEAD_MAX_US)
    }

    /** Das Bild gehört vor das Schlüsselbild, bei dem es nach dem Sprung weitergeht: Käme es zu spät, ist das nächste pünktliche schon unterwegs. */
    fun replaced(ptsUs: Long): Boolean = jumping || keyUs != NONE && ptsUs < keyUs && keyUs - ptsUs < KeyTarget.MAX_WAIT_US

    /**
     * Ein fertiges Bild wäre [lateUs] nach seinem Ton zu sehen. false = nicht zeigen, ein pünktliches kommt bald. Seit [sinceShownUs] war
     * kein neues zu sehen: Dauert es doch länger, ist ein spätes Bild besser als ein stehendes. [fed] = im Vorrat liegen noch welche; sonst
     * kommt das Bild vom Netz zu spät, und Weglassen brächte nichts.
     */
    fun show(ptsUs: Long, lateUs: Long, sinceShownUs: Long, nowUs: Long, fed: Boolean): Boolean {
        if (lateUs <= LATEST_US) {
            inTime = minOf(inTime + 1, TRUST)
            return true
        }
        if (replaced(ptsUs)) return sinceShownUs > KeyTarget.MAX_WAIT_US
        if (!fed || outOfReach) return true
        // Kommt er mit den Bezugsbildern allein nicht nach, geht es gleich beim nächsten Schlüsselbild weiter.
        val best = speed() / pace
        if (best < 1) return sinceShownUs > KeyTarget.MAX_WAIT_US
        // Erst wenige Bilder gemessen: Das Tempo ist dann zugunsten des Decoders geschätzt (1,01 bei einem mit 90 %), und aufs Aufholen zu hoffen
        // brachte kurz nach dem Start einzelne Bilder bis 32 ms hinter dem Ton. Kommt er nicht nach, steht der Sprung gleich fest.
        if (inTime > 0 && keeper.likelySpeed == null && sinceShownUs <= HICCUP_US) {
            inTime--
            return false
        }
        // Ein Hänger oder ein einzelnes, gleich aufgeholt. Hält es an oder kommen mehr zu spät als pünktlich, liegt es an etwas anderem: Dann
        // hilft Weglassen nicht.
        if (inTime <= 0 || lateUs / (best - 1) > HICCUP_US || sinceShownUs > STAND_US) return true
        inTime--
        return false
    }

    /** So schnell ist er ohne alles Entbehrliche. Im Zweifel der kleinere Wert: Sonst hofft man bei einem knappen Decoder aufs Aufholen. */
    private fun speed(): Double = minOf(keeper.bestSpeed ?: UNKNOWN, keeper.likelySpeed ?: UNKNOWN)

    /**
     * So viele fertige Bilder dürfen auf ihre Zeit warten: [normal], höchstens [most] (Speicher). Muss der Decoder springen, soll er danach
     * vorarbeiten – mit einer Handvoll Plätzen stünde er still, kaum dass er beim Schlüsselbild ist, und das Bild bliebe öfter stehen.
     */
    fun room(normal: Int, most: Int, playSpeed: Float): Int {
        val speed = speed()
        if (speed >= playSpeed || keeper.intervalUs <= 0) return normal
        return minOf((ROOM_US * playSpeed / keeper.intervalUs).toInt(), most).coerceAtLeast(normal)
    }

    /**
     * Dieses Bild wird gebraucht, aber die Bildgruppe soll hier enden: Es käme zu spät und das wird nicht mehr besser, oder der Vorlauf
     * reicht nicht mehr für die nächste.
     */
    private fun jump(timeUs: Long, clockUs: Long, nowUs: Long, playSpeed: Float, nextKey: (Long) -> Long): Boolean {
        val lead = keeper.leadUs(timeUs, clockUs, nowUs, playSpeed) ?: return false
        val late = lead < JUMP_LEAD_US
        val best = (if (late) speed() else keeper.likelySpeed ?: return false) / playSpeed
        if (best >= UNKNOWN / 2) return false
        if (!late && (best >= 1 || !keeper.precaution)) return false
        val from = if (late) maxOf(timeUs + 1, timeUs + ((keyLeadUs + JUMP_LEAD_US - lead) * playSpeed).toLong()) else timeUs + 1
        var key = nextKey(from)
        if (key == NONE) {
            // Noch nicht im Vorrat (Live): Sie kommen in gleichem Abstand.
            if (keyEveryUs <= 0) {
                outOfReach = late
                return false
            }
            key = lastKeyUs
            while (key < from) key += keyEveryUs
        }
        // So lange stünde das Bild: gerechnet ab der Uhr, denn was schon zurückliegt, ist ohnehin nicht mehr zu retten.
        val standUs = ((key - maxOf(timeUs, clockUs)) / playSpeed).toLong()
        if (late) {
            // Liegt das Schlüsselbild noch weit voraus: lieber späte Bilder zeigen.
            outOfReach = standUs > KeyTarget.MAX_WAIT_US
            if (outOfReach) return false
            // Ist der Rückstand schneller aufgeholt, als das Schlüsselbild kommt, geht es ohne Sprung.
            if (best > 1 && (standUs > STAND_US || (JUMP_LEAD_US - lead) / (best - 1) < standUs)) return false
        } else {
            // So viel Vorlauf verliert er in der nächsten Bildgruppe. Den jetzt mit ein paar Bildern zu holen, erspart dort einen langen
            // Halt: Fiele er am Anfang der Gruppe zurück, stünde das Bild bis zu ihrem Ende.
            val losesUs = (keyEveryUs / playSpeed * (1 / best - 1)).toLong() + RESERVE_US
            // Der Vorlauf reicht auch für die nächste.
            if (lead > losesUs + JUMP_LEAD_US) return false
            if (lead + standUs > minOf(losesUs, AHEAD_US) + keyLeadUs) return false
        }
        keeper.jumped(late)
        targetUs = from
        jumping = true
        return true
    }

    companion object {
        private const val NONE = Long.MIN_VALUE
        /** Käme ein Bezugsbild knapper als so vor seiner Zeit heraus, hört die Bildgruppe hier auf. */
        private const val JUMP_LEAD_US = 5_000L
        /** So viel Vorlauf soll das Schlüsselbild haben (es macht mehr Arbeit als die anderen). */
        private const val KEY_LEAD_US = 60_000L
        private const val KEY_LEAD_MAX_US = 1_000_000L
        private const val KEY_SPARE_US = 20_000L
        /** Weiter soll kein Bild nach seinem Ton zu sehen sein. */
        const val LATEST_US = 8_000L
        /** Kommt der Decoder an sich nach, steht das Bild für ein sauberes Aufholen höchstens so lange. */
        private const val STAND_US = 1_000_000L
        /** Ist der Rückstand voraussichtlich so schnell aufgeholt, bleiben die späten Bilder solange weg. */
        private const val HICCUP_US = 500_000L
        /** Mehr Vorlauf fasst ein Decoder nicht (seine paar Ausgabepuffer). */
        private const val AHEAD_US = 300_000L
        /** Im Schnitt reicht es dann; so viel dazu, weil nicht jedes Bild gleich viel Arbeit macht. */
        private const val RESERVE_US = 30_000L
        /** So weit arbeitet ein zu langsamer Decoder vor, wenn er selbst keine Grenze hat ([room]). */
        private const val ROOM_US = 1_500_000L
        private const val TRUST = 50
        private const val UNKNOWN = 9.0
        private const val LEAP_US = 1_000_000L
        /** So viele Bilder hintereinander müssten wegfallen und dürfen nicht: Es gibt keine entbehrlichen. */
        private const val PROOF = 25
    }
}
