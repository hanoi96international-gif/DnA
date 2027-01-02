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
    /** Der eigene Decoder zeichnet selbst: Was seine Anzeige nicht schafft, fällt auch weg. */
    var display: DisplayPace? = null
    /** Die letzte Probe fiel nur ihretwegen weg, der Decoder käme nach. */
    var forDisplay = false
        private set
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
    /**
     * So viele kamen zuletzt mehr pünktlich als zu spät. Am Anfang ein Vorschuss: Bei einem viel zu langsamen Decoder kommen nur zwei, drei
     * pünktlich, und die nächsten waren bis 240 ms hinter dem Ton zu sehen, bevor der Sprung zum Schlüsselbild feststand.
     */
    private var inTime = START_TRUST
    /** Wie schnell er wirklich aufholt (1.0 = gar nicht), gemessen am Rückstand selbst. null = kein Rückstand oder noch zu kurz. */
    private var catching: Double? = null
    private var markUs = NONE
    private var markLateUs = 0L
    private var lastLateUs = 0L
    /** Die letzten entbehrlichen Bilder, die hineingingen, und ob seit [markUs] so eins herauskam. */
    private val extras = ArrayDeque<Long>()
    private var mixed = false
    private var pace = 1f
    private var discard = false

    /** Die letzte Probe fiel weg, weil es erst beim nächsten Schlüsselbild weitergeht. */
    @Volatile var jumping = false
        private set

    /** Nach einem Sprung geht es beim ersten Schlüsselbild ab hier weiter. Liegt es schon im Vorrat, muss der Decoder nicht erst leerlaufen ([Splice]). */
    val resumeUs: Long get() = targetUs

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
        val log = notes ?: return decide(timeUs, data, keyframe, part, possible, clockUs, nowUs, playSpeed, nextKey)
        val jumped = jumping
        val lead = if (possible) keeper.leadUs(timeUs, clockUs, nowUs, playSpeed) else null
        val inside = keeper.pictures
        val gone = decide(timeUs, data, keyframe, part, possible, clockUs, nowUs, playSpeed, nextKey)
        val what = if (!gone) "+" else if (!jumping) "-" else if (jumped) "." else "J"
        val kind = if (keyframe) "K" else if (spare.spare(data)) "b" else "B"
        log("$what$kind${timeUs / 1000} t${nowUs / 1000}" + (if (possible) " u${clockUs / 1000} v${lead?.div(1000)} i$inside" else "") + if (what == "J") " z${targetUs / 1000}${if (discard) " leer" else ""} p$places" else "")
        return gone
    }

    private fun decide(
        timeUs: Long, data: ByteArray, keyframe: Boolean, part: FieldPairs.Part, possible: Boolean, clockUs: Long, nowUs: Long, playSpeed: Float, nextKey: (Long) -> Long,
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
        if (whole) forDisplay = (!late || needed) && display?.worth(timeUs, needed, keeper.intervalUs, playSpeed) == false && possible
        firstFieldSkipped = false
        // Schafft er nicht einmal die Bezugsbilder, wenn er sie zeigt, kostet jedes entbehrliche später eins davon. Nach jedem Sprung bekam er trotzdem wieder welche, solange der
        // Vorlauf da war, und der war nach drei Bildern wieder halb weg (Gerätetest 02.01., `bild2`: 73 statt 81 Bilder in 5 s im Nachbau).
        val dear = whole && possible && (keeper.shownSpeed ?: UNKNOWN) < playSpeed
        if ((late || forDisplay || dear) && !needed) {
            if (part == FieldPairs.Part.FIRST) firstFieldSkipped = true
            if (whole) keeper.dropped()
            inVain = 0
            return true
        }
        if (late && whole && ++inVain >= PROOF) useless = true
        if (whole && possible && needed && !keyframe && jump(timeUs, clockUs, nowUs, playSpeed, nextKey)) return true
        if (whole) keeper.fed(timeUs, nowUs, needed)
        if (whole && !needed) {
            extras.addLast(timeUs)
            if (extras.size > EXTRAS) extras.removeFirst()
        }
        return false
    }

    /**
     * Nach [skip] zu fragen, einmal je Sprung: Was noch im Decoder steckt, käme alles zu spät und ist wegzuwerfen ([emptied]). Sonst hält es das
     * Schlüsselbild auf: Beim Öffnen nimmt er bis zu 16 Bilder an, bevor sein Tempo bekannt ist, und rechnete daran bis zu 2 s.
     */
    fun discards(): Boolean = discard.also { discard = false }

    /**
     * Nach jedem fertigen Bild zu fragen: Kommt alles zu spät, was im Decoder steckt, und ist das Schlüsselbild zu schaffen, geht es gleich dorthin. [skip]
     * merkt es erst beim nächsten Bild, das er annimmt – ein voller Decoder nimmt sekundenlang keins, und bei Sendern kommt das Schlüsselbild in der
     * Zwischenzeit erst an. true = gesprungen.
     */
    fun recheck(clockUs: Long, nowUs: Long, playSpeed: Float, nextKey: (Long) -> Long): Boolean =
        (!jumping && !useless && lastUs != NONE && keeper.worthless(clockUs, nowUs, playSpeed) && jump(lastUs, clockUs, nowUs, playSpeed, nextKey)).also {
            if (it) notes?.invoke("N${lastUs / 1000} t${nowUs / 1000} u${clockUs / 1000} z${targetUs / 1000} p$places")
        }

    /**
     * Nach jedem Bild zu fragen, das nach einem Sprung noch herauskommt, bevor das Schlüsselbild hineingeht: Die ersten waren pünktlich, aber kommt ab
     * jetzt der Rest zu spät, hält er nur auf. Dann ist er wegzuwerfen ([discards]), und womöglich ist ein früheres Schlüsselbild zu schaffen.
     */
    fun restLate(clockUs: Long, nowUs: Long, playSpeed: Float): Boolean {
        if (!jumping || useless || lastUs == NONE || !keeper.worthless(clockUs, nowUs, playSpeed)) return false
        discard = true
        targetUs = minOf(targetUs, reachable(lastUs, keeper.leadEmptyUs(lastUs, clockUs, playSpeed), playSpeed))
        notes?.invoke("R t${nowUs / 1000} u${clockUs / 1000} z${targetUs / 1000}")
        return true
    }

    /** Der Decoder ist jetzt leer, das dauerte [tookUs]. Ergibt, wie viele Bilder weggeworfen wurden. */
    fun emptied(tookUs: Long = 0): Int = keeper.emptied(tookUs).also { notes?.invoke("L$it in ${tookUs / 1000}") }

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
        extras.clear()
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
            catching = null
            markUs = NONE
            return true
        }
        if (replaced(ptsUs)) return sinceShownUs > KeyTarget.MAX_WAIT_US
        lastLateUs = lateUs
        if (ptsUs in extras) mixed = true
        if (markUs == NONE) {
            markUs = nowUs
            mixed = false
            markLateUs = lateUs
        } else if (nowUs - markUs >= MARK_US) {
            // Was jetzt noch an Entbehrlichem herauskommt, ging hinein, bevor er zurücklag. Ab da bekommt er keins mehr und holt schneller auf: Zählte das mit, sprang das Bild
            // eine ganze Sekunde weit, obwohl der Rückstand in einer Viertelsekunde vorbei gewesen wäre.
            catching = if (mixed) null else 1 + (markLateUs - lateUs).toDouble() / (nowUs - markUs)
            mixed = false
            markUs = nowUs
            markLateUs = lateUs
        }
        if (!fed || outOfReach) return true
        // Hält es an, steht das Bild nicht ewig.
        if (sinceShownUs > KeyTarget.MAX_WAIT_US) return true
        // Kommt er mit den Bezugsbildern allein nicht nach, geht es gleich beim nächsten Schlüsselbild weiter.
        // Sonst holt er auf, oder [jump] nimmt das Schlüsselbild, wenn das früher da ist.
        if (speed() / pace < EASY || (keeper.speed ?: UNKNOWN) < pace) return false
        // Schnell genug wäre er, und trotzdem kommen mehr zu spät als pünktlich: Dann liegt es nicht an ihm, und Weglassen hilft nicht.
        // Mit Threads steht sein Tempo erst fest, wenn er sie zweimal gefüllt hat, und ein neuer kommt erst in Gang.
        if (inTime <= if (keeper.speed == null) -2 * (keeper.parallel - 1) - keeper.warmUp else 0) return true
        inTime--
        return false
    }

    /** So schnell ist er ohne alles Entbehrliche. Im Zweifel der kleinere Wert: Sonst hofft man bei einem knappen Decoder aufs Aufholen. */
    private fun speed(): Double = minOf(keeper.bestSpeed ?: UNKNOWN, keeper.likelySpeed ?: UNKNOWN)

    /** Und so schnell holt er auf: Was zu spät ist, zeigt er nicht, und das kann ihm viel Arbeit sparen ([LeadKeeper.hiddenSpeed]). */
    private fun catchUpSpeed(): Double = maxOf(speed(), keeper.hiddenSpeed ?: 0.0)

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
     * Reicht der Vorlauf [earlyUs] dieses fertigen Bilds bis zum Ende seiner Bildgruppe? Dann darf er ruhig stehen, bis ein Platz frei wird: Den Vorlauf für die
     * nächste holt der Sprung, und jedes Bild, das jetzt ungezeigt wegfiele ([EarlyHandover.passes]), fehlte umsonst.
     *
     * Ganz reichen muss er nicht: Ein Bild, das jetzt wegfällt, fehlt sicher. Die am Ende der Gruppe fehlen nur, wenn es bis dahin wirklich nicht reicht.
     */
    fun farAhead(ptsUs: Long, earlyUs: Long, playSpeed: Float): Boolean {
        val loses = (playSpeed / speed() - 1) / playSpeed
        if (loses <= 0) return earlyUs > RESERVE_US
        if (keyEveryUs <= 0 || lastKeyUs == NONE) return false
        val toKeyUs = keyEveryUs - Math.floorMod(ptsUs - lastKeyUs, keyEveryUs)
        return earlyUs > toKeyUs * loses - SHORT_US
    }

    /**
     * Dieses Bild wird gebraucht, aber die Bildgruppe soll hier enden: Es käme zu spät und das wird nicht mehr besser, oder der Vorlauf
     * reicht nicht mehr für die nächste.
     */
    private fun jump(timeUs: Long, clockUs: Long, nowUs: Long, playSpeed: Float, nextKey: (Long) -> Long): Boolean {
        // Kamen schon länger alle zu spät, zählt das mehr als die Vorhersage: Die ist bei ungleich schweren Bildern oft zu günstig.
        val likely = keeper.leadUs(timeUs, clockUs, nowUs, playSpeed, needed = true) ?: return false
        val lead = if (catching != null) minOf(likely, -lastLateUs) else likely
        val late = lead < JUMP_LEAD_US
        // Was er beim Aufholen zeigt, zählt mehr als jede Schätzung: Die fällt zu seinen Gunsten aus.
        // Und ob der Vorlauf für die nächste Gruppe reicht, sagt nur, wie schnell er ist, wenn er seine Bilder auch zeigt.
        val best = if (late) minOf(catchUpSpeed() / playSpeed, catching ?: UNKNOWN) else (keeper.shownSpeed ?: keeper.likelySpeed ?: return false) / playSpeed
        if (best >= UNKNOWN / 2) return false
        if (!late && (best >= 1 || !keeper.precaution)) return false
        // Kommt schon alles zu spät, was noch in ihm steckt, hält es nur das Schlüsselbild auf: weg damit ([discards]). Außer, er kommt ohne das Entbehrliche
        // gerade so mit: Dann ist manches davon nur knapp zu spät geschätzt, und es fehlte hinterher. Dann nur, wenn das nächste Schlüsselbild anders nicht zu schaffen ist:
        // Sonst stünde das Bild eine ganze Gruppe länger, für ein paar Bilder, die auch zu spät sind.
        val after = minOf(likely, keeper.leadAfterUs(timeUs, clockUs, nowUs, playSpeed))
        val empty = keeper.leadEmptyUs(timeUs, clockUs, playSpeed)
        val useless = late && (best < 1 && keeper.worthless(clockUs, nowUs, playSpeed) || keeper.worthless(clockUs, nowUs, playSpeed, inOrder = true) &&
            nextKey(reachable(timeUs, empty, playSpeed)).let { it != NONE && it < nextKey(reachable(timeUs, after, playSpeed)) })
        val fresh = if (useless) empty else after
        // Mit Threads fängt er nach dem Sprung neu an, auch ohne Not: Dann muss das Schlüsselbild weit genug weg sein.
        val from = if (!late && after == likely) timeUs + 1 else reachable(timeUs, fresh, playSpeed)
        var key = nextKey(from)
        if (key == NONE) {
            // Noch nicht im Vorrat (Live): Sie kommen in gleichem Abstand.
            if (keyEveryUs <= 0) {
                // Der Abstand ist noch unbekannt (gerade geöffnet): bis er sicher zu groß ist, mit dem nächsten rechnen.
                outOfReach = late && soonUs(best, lead) > KeyTarget.MAX_WAIT_US && (lastKeyUs == NONE || timeUs - lastKeyUs > KeyTarget.MAX_WAIT_US)
                return false
            }
            key = lastKeyUs
            while (key < from) key += keyEveryUs
        }
        // So lange stünde das Bild: gerechnet ab der Uhr, denn was schon zurückliegt, ist ohnehin nicht mehr zu retten.
        val standUs = ((key - maxOf(timeUs, clockUs)) / playSpeed).toLong()
        if (late) {
            val caughtUpUs = soonUs(best, lead)
            // Liegt das Schlüsselbild noch weit voraus, und aufgeholt ist es bis dahin auch nicht: lieber späte Bilder zeigen – aber nur, solange sie nicht
            // weiter zurückliegen, als das Bild stünde. Sonst liefe es dem Ton immer weiter davon.
            outOfReach = minOf(standUs, caughtUpUs) > maxOf(KeyTarget.MAX_WAIT_US, -lead)
            // Ist der Rückstand schneller aufgeholt, als das Schlüsselbild kommt, geht es ohne Sprung.
            if (outOfReach || caughtUpUs < standUs) return false
            if (hasTime(after + ((key - timeUs) / playSpeed).toLong())) return false
        } else {
            // So viel Vorlauf verliert er in der nächsten Bildgruppe. Den jetzt mit ein paar Bildern zu holen, erspart dort einen langen
            // Halt: Fiele er am Anfang der Gruppe zurück, stünde das Bild bis zu ihrem Ende.
            val losesUs = (keyEveryUs / playSpeed * (1 / best - 1)).toLong() + RESERVE_US
            // Der Vorlauf reicht auch für die nächste.
            if (lead > losesUs + JUMP_LEAD_US) return false
            // Mehr, als auf seine Plätze passt, wäre umsonst geholt: Dann stünde er hinter dem Schlüsselbild, bis es zu sehen ist. An einem arbeitet mancher auch ohne Platz.
            // Bis dahin erscheint keins, also füllt er sie ungestört ([LeadKeeper.hiddenCostUs]).
            val fitsUs = if (places > 0 && keeper.hiddenCostUs > 0) (places + if (worksOn) 1 else 0) * keeper.hiddenCostUs else AHEAD_US
            if (lead + standUs > minOf(losesUs, AHEAD_US, fitsUs) + keyLeadUs) return false
        }
        keeper.jumped(late)
        // Der Rückstand gehört zu dem, was noch kommt, nicht zu dem hinter dem Schlüsselbild.
        catching = null
        markUs = NONE
        discard = useless
        targetUs = from
        jumping = true
        return true
    }

    /**
     * So viele fertige Bilder des Geräte-Decoders können warten, mehr gibt er nicht heraus ([EarlyHandover.most]). 0 = nicht bekannt. So lange arbeitet er nach
     * einem Sprung weiter, ohne zu stehen.
     */
    var places by keeper::places
    /** Und an einem weiteren arbeitet er auch ohne freien Platz ([EarlyHandover.worksOn]). */
    var worksOn = false

    /**
     * Ein Sprung zum Schlüsselbild, das dann [earlyUs] vor seiner Zeit fertig wäre, drängt nicht: So viel Vorlauf nützt ihm nichts, wenn nur [places] Bilder warten
     * können. Danach steht er ohnehin, also kann er dieses Bild genauso gut noch fertig machen. Ist es wirklich zu spät, ist nichts verloren.
     *
     * Meist ist es das nicht: Stockt ein Decoder kurz und holt es gleich wieder auf, sieht für einen Augenblick alles zu spät aus. Das Testgerät sprang deshalb bis zu
     * 0,96 s weit, obwohl die Bilder davor noch 50 bis 120 ms vor ihrer Zeit kamen (Gerätetest 01.01.: 53 von 250 Bildern).
     */
    private fun hasTime(earlyUs: Long): Boolean {
        val eachUs = keeper.hiddenCostUs
        return places > 0 && eachUs > 0 && earlyUs - eachUs > (places + SPARE_PLACES) * eachUs + keyLeadUs
    }

    /** Ab hier ist ein Schlüsselbild zu schaffen, käme das Bild [timeUs] mit dem Vorlauf [lead] heraus. */
    private fun reachable(timeUs: Long, lead: Long, playSpeed: Float): Long =
        maxOf(timeUs + 1, timeUs + ((keyLeadUs + JUMP_LEAD_US - lead) * playSpeed).toLong())

    /** In so viel Zeit hat er mit dem Tempo [best] aufgeholt, was ihm an Vorlauf fehlt. */
    private fun soonUs(best: Double, lead: Long): Long = if (best <= 1) Long.MAX_VALUE else ((JUMP_LEAD_US - lead) / (best - 1)).toLong()

    companion object {
        /**
         * Mitschrift für die Gerätetests, null = keine. Je Bild: + hinein, - weggelassen, J Sprung, . übersprungen (K Schlüsselbild, B mit, b ohne Bezug), N Sprung
         * nach einem fertigen Bild, R Rest weggeworfen, L geleert; = heraus. A Ton in der Tonausgabe. Zeiten in ms: t jetzt, u Uhr, v Vorlauf, i Bilder im Decoder,
         * z Ziel, p Plätze ([places]); bei A: c Rechenzeit des Ton-Fadens, p die der ganzen App. T was die Tonausgabe
         * meldet: s Zeitstempel, a dessen Alter, h Abspielkopf, w geschrieben, r so oft leer.
         */
        @Volatile var notes: ((String) -> Unit)? = null
        private const val NONE = Long.MIN_VALUE
        /** Käme ein Bezugsbild knapper als so vor seiner Zeit heraus, hört die Bildgruppe hier auf. */
        private const val JUMP_LEAD_US = 5_000L
        /** So viel Vorlauf soll das Schlüsselbild haben (es macht mehr Arbeit als die anderen). */
        private const val KEY_LEAD_US = 60_000L
        private const val KEY_LEAD_MAX_US = 1_000_000L
        private const val KEY_SPARE_US = 20_000L
        /** Weiter soll kein Bild nach seinem Ton zu sehen sein. */
        const val LATEST_US = 8_000L
        /** So lange wartet der Ton nach dem ersten Bild höchstens, bis der eigene Decoder oder der von Windows vorgearbeitet hat. */
        const val START_WAIT_US = 400_000L
        /** Über so lange wird gemessen, ob der Rückstand kleiner wird. */
        private const val MARK_US = 400_000L
        /** Mit diesem Tempo liegt ein bleibender Rückstand nicht am Decoder. */
        private const val EASY = 1.5
        /** Mehr Vorlauf fasst ein Decoder nicht (seine paar Ausgabepuffer), wenn [places] nicht bekannt ist. */
        private const val AHEAD_US = 300_000L
        /** Im Schnitt reicht es dann; so viel dazu, weil nicht jedes Bild gleich viel Arbeit macht. */
        private const val RESERVE_US = 30_000L
        /** So viel Vorlauf darf am Ende der Bildgruppe rechnerisch fehlen. */
        private const val SHORT_US = 40_000L
        /** So viele entbehrliche Bilder merken: mehr, als ein Decoder auf einmal annimmt. */
        private const val EXTRAS = 32
        /** So weit arbeitet ein zu langsamer Decoder vor, wenn er selbst keine Grenze hat ([room]). */
        private const val ROOM_US = 1_500_000L
        /** So viele Bilder mehr, als Plätze da sind: Was er sich vor dem Sprung nimmt, darf der nächsten Gruppe nicht fehlen. */
        private const val SPARE_PLACES = 3
        private const val TRUST = 50
        private const val START_TRUST = 10
        private const val UNKNOWN = 9.0
        private const val LEAP_US = 1_000_000L
        /** So viele Bilder hintereinander müssten wegfallen und dürfen nicht: Es gibt keine entbehrlichen. */
        private const val PROOF = 25
    }
}
