package de.ayutv.player.dna.engine

/**
 * Hält das Bild beim Ton, wenn der Decoder zu langsam ist: Vor jedem Bild wird berechnet, ob es zu spät herauskäme. Wenn ja, fällt es weg,
 * bevor der Decoder Arbeit damit hat – sofern sich kein anderes Bild darauf bezieht.
 *
 * Bis 0.80.5 begann das Auslassen erst, wenn ein fertiges Bild 120 ms zu spät war. Zu dem Zeitpunkt lag im Decoder schon das nächste
 * Dutzend, das ebenfalls zu spät kam, und beendet wurde es 40 ms hinter dem Ton: Bei einem knappen Decoder pendelte das Bild dauernd zwischen
 * 40 und 240 ms zurück (Rundgang 31.12.). Hier wird ausgelassen, solange noch Vorlauf da ist, und zwar genau so viel, wie dem Decoder
 * fehlt: Jedes ausgelassene Bild verbessert die Vorhersage für das nächste, das verteilt sie von selbst gleichmäßig.
 *
 * Vorhergesagt wird aus dem Tempo des Decoders (Zeit je Bild), den Bildern, die er noch vor sich hat, und dem Fehler der letzten
 * Vorhersagen (Decoder halten Bilder zurück, bis die Reihenfolge stimmt).
 *
 * Reine Logik ohne Android, nicht synchronisiert, alle Zeiten in µs.
 */
internal class LeadKeeper(
    /** So viel Vorlauf soll bleiben, solange der Decoder nicht nachkommt. */
    private val targetUs: Long = TARGET_US,
    /** Darunter fällt auch bei einem Decoder, der sonst nachkommt, das nächste Bild ohne Bezug weg. */
    private val leastUs: Long = LEAST_US,
) {
    /** [dueUs] = wann es fertig sein müsste, ohne [biasUs]: Der stammt von Bildern, die vor diesem herauskamen. */
    private class Fed(val ptsUs: Long, val atUs: Long, var dueUs: Long, val direct: Boolean, val needed: Boolean, /** Als wievieltes es hineinging. */ val number: Long)

    /**
     * An so vielen Bildern arbeitet er zugleich, jedes auf einem eigenen Thread (eigener Decoder und Windows). Eins dauert dann so viel Mal länger, als
     * fertige auseinanderliegen: Mit vier Threads kommt nach dem Leeren 180 ms lang keins, dann vier auf einmal (gemessen, 4K mit 30 ms je Bild).
     */
    var parallel = 1
        set(value) {
            field = value.coerceIn(1, FEEDS / 2)
        }
    /** Die letzten Bilder in der Reihenfolge, in der sie hineingingen: wann, und ob sich ein anderes darauf bezieht. */
    private val fedAt = LongArray(FEEDS)
    private val fedNeeded = BooleanArray(FEEDS)
    /** [heldUs], [outHeldUs] und [outHeldUntilUs] zu dieser Zeit. */
    private val fedHeldUs = LongArray(FEEDS)
    private val fedOutHeldUs = LongArray(FEEDS)
    private val fedOutHeldUntilUs = LongArray(FEEDS)
    private var feeds = 0L
    /** Bis zu diesem ist er durch: Er arbeitet sie in der Reihenfolge ab, in der sie hineingingen. */
    private var through = -1L
    /** So lange wartete er insgesamt auf einen freien Platz, zuletzt bis dann ([held]). Und dasselbe, als das letzte Bild herauskam. */
    private var heldUs = 0L
    private var heldUntilUs = NONE
    private var outHeldUs = 0L
    private var outHeldUntilUs = NONE
    /** Ab diesem lässt sich messen, wie lange seine Arbeit dauerte. */
    private var countFrom = 0L

    private val inside = ArrayDeque<Fed>()
    private var newestUs = NONE
    private var reorders = false
    /** Auch Bezugsbilder gehen anders hinein, als sie zu sehen sind, meist paarweise: Dann kommt eins früher, das andere später, als vorhergesagt. */
    private var pairs = false
    private var newestNeededUs = NONE

    // Zeit je Bild: die letzten Abstände zwischen fertigen Bildern.
    private val gaps = LongArray(WINDOW)
    private var gapCount = 0L
    private var gapSumUs = 0L
    private var longest = 0L
    private var second = 0L
    private var lastOutUs = NONE
    /** Seitdem arbeitet er an dem, was noch nicht herauskam: Da kam zuletzt eins heraus, das er gerade erst fertig hatte. */
    private var workFromUs = NONE
    private var starved = true
    /** Die letzten Abstände zwischen fertigen Bildern, auch im Anlauf, in dem sonst nichts zählt ([startsSlowly]), und wann der letzte dazukam. */
    private val lately = ArrayDeque<Long>()
    private var latelyUs = NONE
    private var latelyOutUs = NONE
    private var latelyHeld = false
    /** So viele Bilder hat er herausgegeben, seit er neu ist, höchstens [WARM_UP]. */
    private var warmed = 0
    /** So viele muss er erst herausgeben, bis sein Tempo etwas sagt; 0 = er läuft ([interrupt]). */
    var warmUp = 0
        private set
    /** Beim letzten fertigen Bild lief die Uhr noch nicht. */
    private var untimed = false

    // Abstand der Bilder im Strom.
    private val seen = LongArray(WINDOW)
    private var seenCount = 0L

    /**
     * So viel später als gerechnet kommen die Bilder heraus, im Mittel. Gemessen an der Rechnung ohne ihn: Ein Fehler zeigt sich erst, wenn das Bild fertig
     * ist, bis zu 16 Bilder später. Steckte der Wert schon in der Vorhersage, schaukelte er sich auf (Decoder mit 16 Threads: bis −470 ms).
     */
    private var biasUs = 0.0
    private var droppedLast = false
    /** Dann sind die fertigen Bilder zu sehen, und so viele lagen bereit, als das letzte fertig wurde (es zählt mit). */
    private val heldUntil = ArrayDeque<Long>()
    private var ready = 0
    /** So weit vor seiner Zeit kam es. */
    private var lastEarlyUs = 0L

    /** So viele fertige liegen bereit, wenn alle Ausgabepuffer voll sind: Mehr kann dieser Decoder nicht vorlegen. 0 = nicht bekannt. */
    private var most = 0
    private var screenUs = 0L
    /** Dasselbe als Zeit, abzüglich des Wegs zum Bildschirm. */
    private val fullUs: Long get() = if (most <= 0 || intervalUs <= 0) 0L else maxOf(1L, (most * intervalUs / pace).toLong() - screenUs)
    private var outs = 0
    /** So viele fertige lagen zuletzt zugleich bereit. Gezählt, nicht aus dem Vorlauf gerechnet: Fielen welche weg, reichen dieselben paar weiter. */
    private val earlies = IntArray(MEASURE.toInt())
    private var pace = 1f
    /** Das letzte Bild kam noch mit fast vollem Vorlauf. */
    private var brimful = false
    private var brimfulRun = 0
    /** So viele kamen heraus, seit zuletzt eins weggelassen wurde. */
    private var sinceDrop = 0
    /** [most] steht fest: Der Vorlauf blieb eine Weile so (er kommt mit, mehr fasst er nur nicht), oder die Zahl der Plätze ist bekannt. */
    private var settled = false
    /** So viel Vorlauf ist gewünscht, solange der Decoder nicht nachkommt. Bei Filmen zählt ein Bild 40 ms: Dort muss er für gut zwei reichen. */
    private val goalUs: Long get() = maxOf(targetUs, intervalUs * 9 / 4)
    /** Mit seinen wenigen Ausgabepuffern liegt dieser Decoder nie weit vorn, auch wenn er mitkommt: Sind sie voll, bremst ihn der Bildschirm. */
    private val tight: Boolean get() = fullUs in 1 until goalUs * 2 && (bestSpeed ?: 9.0) >= HOPELESS && (settled || brimful && outs <= LEARN)

    // Wie schnell käme er voran, fiele alles Entbehrliche weg? Gezählt wird nur, solange er nicht auf uns wartet.
    private val busy = LongArray(WINDOW)
    private val busyNeeded = BooleanArray(WINDOW)
    private var busyCount = 0L
    private val offeredNeeded = BooleanArray(WINDOW)
    private var offeredCount = 0L
    /** [bestSpeed] ist mit Bezugsbildern allein gemessen, nicht nur geschätzt. */
    private var learned = false
    /** Mittlere Zeit je Bild über einen langen Zeitraum, solange er nicht auf uns wartete. */
    private var meanBusyUs = 0.0
    private var meanCount = 0
    private var easy = 0
    private var proven = false
    /** So oft wurde vorgesorgt, ohne dass er seither ohne Vorlauf war. */
    private var cared = 0
    private var waited = false
    /** So viele fertige hielt die App höchstens zugleich zurück, mehr gibt er nicht her. Liegen so viele da, steht er, bis das nächste weitergeht. */
    private var mostKept = 0
    private var mostReady = 0
    private var blocked = false
    /** Und zwar länger, als er an einem Bild arbeitet: Der Abstand zum nächsten sagt dann nichts über sein Tempo. */
    private var stands = false
    /** Zeit und Zahl seiner letzten Bilder, während er vielleicht stand ([stood]). */
    private var blockedUs = 0L
    private var blockedCount = 0L
    /** Bei so vielen Bildern waren zuletzt alle Plätze belegt ([tryMore]), so viele davon, als er schon alles bekam, und so viele entbehrliche fielen seitdem an. */
    private var spare = 0
    private var spareAll = 0
    private var trials = 0
    /** So lange wartete er seit dem vorigen Bild höchstens auf einen Platz. */
    private var placeUs = 0L
    /** Bis dahin steht er dann: Da ist eins der fertigen zu sehen, und sein Platz wird frei. */
    private var freeUs = NONE
    /** Was zuletzt auf einen Schlag fertig wurde: Zeit, Bilder, davon mit Bezug. */
    private var strokeUs = 0L
    private var strokeDone = 0
    private var strokeNeeded = 0
    /** Auch was danach hineinging, waren Bezugsbilder ([HOLDS]). */
    private var strokePure = true
    private var strokeWaited = false
    /** Er stand dabei ([held]), die Zeit ist zum Teil gerechnet. Und: Die Zeit davor war keine Arbeit, dann zählt keines davon. */
    private var strokeHeld = false
    private var strokeVoid = false
    /** Zeit der Bezugsbilder, während er auf uns wartete. */
    private var easyNeededUs = 0L
    private var easyNeededCount = 0L
    /** [waited] beim Schlag davor. */
    private var waitedBefore = false
    /** Seine letzten Bilder, jedes ohne das Warten ([newlyUs]). */
    private val works = LongArray(NEWLY)
    private var workCount = 0L
    /** Die App sagt, wie lange er auf einen Platz wartete ([held]). */
    private var exact = false
    /**
     * So lange dauerte jedes seiner letzten [NEWLY] Bilder mindestens, 0 = nicht genau bekannt. Im Mittel der letzten [WINDOW] steht eine schwere Szene erst, wenn der Vorlauf weg
     * ist, und einer oder zwei Hänger sagen nichts.
     */
    private val newlyUs: Long get() = if (parallel == 1 && exact && workCount >= NEWLY) works.min() else 0L
    /** So lange dauert es, den Decoder zu leeren. */
    private var emptyUs = 0L
    /** So weit lag die Vorhersage zuletzt daneben (quadratisches Mittel). */
    private var errorUs = 0.0

    // Bremse ([enough]): So viele Bilder darf ein Decoder, der nicht nachkommt, vor sich haben.
    private var mostInside = BRAKE
    /** So viele gab er schon heraus, während nicht mehr als [mostInside] in ihm steckten und keins nachkam. */
    private var enoughs = 0
    private var braking = false
    private var lastFedUs = NONE
    /** Dann ist das letzte fertige Bild zu sehen. */
    private var lastShownUs = NONE
    /** Da bekam er das erste Bild, seit er leer war, und so lange dauert es danach bis zum ersten fertigen. */
    private var startUs = NONE
    private var latencyUs = 0L
    /** Zeit je Bezugsbild, gemessen, wo nur solche herauskamen. */
    private var neededUs = 0.0
    private var neededCount = 0L
    /** Auf welche der letzten fertigen sich ein anderes bezieht. */
    private val finished = BooleanArray(WINDOW)
    private var finishedCount = 0L

    /** Zeit, die der Decoder zuletzt je Bild brauchte, 0 = noch nicht gemessen. */
    val costUs: Long get() {
        // Braucht er mehr als doppelt so lange, wie ein Bild dauert, genügt die halbe Messung: Bis zur ganzen vergingen sonst Sekunden. Mit Threads ist jede
        // viel genauer: Sie umfasst die ganze Arbeit an einem Bild, nicht den Abstand zum vorigen.
        if (gapCount < MEASURE && (parallel == 1 || gapCount < THREADS_MEASURE) && (gapCount < MEASURE / 2 || intervalUs <= 0 || gapSumUs / gapCount < intervalUs * 2)) return 0L
        val n = minOf(gapCount, WINDOW.toLong()).toInt()
        // Ein einzelner Hänger ist nicht das Tempo des Decoders.
        return withUsual(if (longest > second * 5 / 2) (gapSumUs - longest) / (n - 1) else gapSumUs / n, n)
    }

    /**
     * Nach wenigen Bildern zählt mit, wie lange derselbe Decoder sonst braucht ([usualCostUs]): Beim Umschalten stockt das ganze Gerät. Auf dem Testgerät hielten zwei Hänger den
     * eigenen Decoder auf, sonst schnell genug mit 17 ms je Bild. Nach sieben Bildern galten 47 ms, und das Bild sprang 0,6 s weit, während er die nächsten dreißig in 150 ms
     * lieferte (`bild1`, 02.01.: 7 Bilder in der ersten Sekunde).
     */
    private fun withUsual(meanUs: Long, pictures: Int): Long =
        if (usualCostUs <= 0 || pictures >= ENOUGH_ALONE) meanUs else (meanUs * pictures + usualCostUs * (ENOUGH_ALONE - pictures)) / ENOUGH_ALONE

    /** So viele Bilder stecken in ihm. */
    val pictures: Int get() = inside.size

    /** Abstand der Bilder im Strom, 0 = noch unbekannt. */
    var intervalUs = 0L
        private set

    /** Tempo des Decoders (1.0 = Echtzeit), null = noch nicht gemessen. Wartet er auf uns, ist es höchstens 1. */
    val speed: Double? get() = if (costUs <= 0 || intervalUs <= 0) null else intervalUs.toDouble() / costUs

    /**
     * Dasselbe, wenn jedes seiner Bilder auch zu sehen ist. Erscheint eins auf dem Schirm, hält das manchen auf ([showUs]). Im Mittel über gezeigte und ungezeigte galt der des
     * Testgeräts für 49 bis 62 % schnell, zeigen konnte er 43 bis 50 (Gerätetest 02.01., `bild2` und `bild3`).
     *
     * Auch wo er stockt, schafft er in der Zeit nichts. Was mehr als doppelt so lange dauerte, und die sechs Bilder danach zählten nicht mit: Gemeldet waren 54, 61 und 79 %, in
     * derselben Zeit geschafft hat er 49, 55 und 74 (Gerätetest 02.01., `bild3` bis `bild1`, 48 Abschnitte von 5 s).
     */
    val showingSpeed: Double? get() = speed?.let {
        if (shownCount < SHOWN_SURE) it else intervalUs / (everyUs + if (showingCosts) (1 - shownShare) * (shownUs - hiddenUs) else 0.0)
    }
    /** Zeit je Bild mit allem, was ihn aufhält, und wie viele davon nach einem kamen, das zu sehen war. */
    private var everyUs = 0.0
    private var shownShare = 0.0
    private var everyCount = 0L
    /** Zeit für ein Bild, wenn in den nächsten [SOON_US] eins auf dem Schirm erscheint, und wenn nicht; dazu, wie viele dabei wirklich erschienen. */
    private var busyUs = 0.0
    private var busyShows = 0.0
    private var shownCount = 0L
    private var quietUs = 0.0
    private var quietShows = 0.0
    private var hiddenCount = 0L
    /** Wann die erscheinen, die er zuletzt abgab. */
    private val appears = ArrayDeque<Long>()
    /** So viele Bilder wartete er zuletzt am Stück auf einen Platz. */
    private var stoodFor = 0

    /**
     * So lange hält ihn jedes Bild auf, das erscheint. Der Decoder des Testgeräts braucht 27 ms für ein Bild, solange keins erscheint, und 10 bis 17 ms mehr für jedes, das dabei
     * zu sehen wird – gleich, ob er das davor abgab oder wegwarf (Gerätetest 02.01., 5400 Bilder auf drei Geräten).
     *
     * Zugeordnet war es dem Bild, das er gerade abgegeben hatte. Nach einem Sprung gibt er aber lauter Bilder ab, ohne dass schon eins erscheint, und umgekehrt: Beide Zeiten
     * lagen nah beieinander, und mal galt das Zeigen als teuer, mal nicht.
     */
    private val showUs: Double get() = if (busyShows - quietShows < SHOWS_APART) 0.0 else ((busyUs - quietUs) / (busyShows - quietShows)).coerceIn(0.0, quietUs)
    /** Zeit für ein Bild, während dem keins erscheint, und für eins, während dem eins erscheint. */
    private val hiddenUs: Double get() = quietUs - showUs * quietShows
    private val shownUs: Double get() = hiddenUs + showUs
    /** Zeigen kostet ihn wirklich etwas. Ohne Luft galt auch Zufall dafür: einer von gut 160 Bildern weniger, wo es nichts kostet. */
    private val showingCosts: Boolean get() = shownCount >= SHOWN_SURE && hiddenCount >= SHOWN_SURE && hiddenUs < shownUs * SHOWING_COSTS

    /**
     * So schnell kommt er mit Bezugsbildern allein voran, wenn er keins davon zeigt (1.0 = Echtzeit); null = nicht bekannt, oder Zeigen kostet ihn nichts.
     *
     * Ist das Bild zurück, holt er damit auf: Was zu spät ist, wird ohnehin nicht gezeigt. Gerechnet wurde mit der mittleren Zeit. Das Testgerät galt danach für zu langsam zum
     * Aufholen (80 bis 90 %, ungezeigt aber 170), und das Bild sprang in fast jeder Sekunde zum nächsten Schlüsselbild: 71 statt 87 Bilder in 5 s (Gerätetest 02.01., `bild2`).
     */
    val hiddenSpeed: Double? get() = if (!showingCosts || intervalUs <= 0) null else intervalUs / (neededShare() * hiddenUs)

    /**
     * Und so schnell, wenn er jedes davon zeigt. Unter 1 reicht es nicht einmal für die Bezugsbilder, und was er auslässt, war schon weg: Im Mittel über gezeigte und ungezeigte
     * galt der des Testgeräts trotzdem für schnell genug (93 bis 128 %).
     */
    val shownSpeed: Double? get() = if (!showingCosts || intervalUs <= 0) null else intervalUs / (neededShare() * maxOf(shownUs, neededCostUs.toDouble()))

    /** Zeit je Bezugsbild ohne das Zeigen. Kostet es nichts: [neededCostUs]. */
    val hiddenCostUs: Long get() = if (showingCosts) minOf(hiddenUs.toLong(), neededCostUs) else neededCostUs

    /** Das vorige Bild ging auf die Bildfläche. */
    private var gaveLast = false

    /** Das Bild, das gerade herauskam, geht auf die Bildfläche. */
    fun given() {
        gaveLast = true
        // Wo niemand weiß, wann es zu sehen ist, ist es das gleich.
        appears.addLast(if (lastShownUs == NONE) latelyOutUs else lastShownUs)
        if (appears.size > MAX_INSIDE) appears.removeFirst()
    }

    /** Neuer Strom, Sprung oder frischer Decoder. Das gemessene Tempo bleibt, wenn [sameDecoder]. */
    fun reset(sameDecoder: Boolean) {
        inside.clear()
        through = feeds - 1
        newestUs = NONE
        newestNeededUs = NONE
        seenCount = 0
        lastOutUs = NONE
        workFromUs = NONE
        lastShownUs = NONE
        lastFedUs = NONE
        latelyOutUs = NONE
        starved = true
        biasUs = 0.0
        blocked = false
        blockedUs = 0
        blockedCount = 0
        spare = 0
        spareAll = 0
        untimed = false
        heldUntil.clear()
        ready = 0
        if (!sameDecoder) {
            lately.clear()
            warmed = 0
            warmUp = 0
            places = 0
            placesAtLeast = 0
            gapCount = 0
            gapSumUs = 0
            forgetShowing()
            appears.clear()
            everyCount = 0
            everyUs = 0.0
            shownShare = 0.0
            gaveLast = false
            intervalUs = 0
            reorders = false
            pairs = false
            forget()
            easy = 0
            offeredCount = 0
            errorUs = 0.0
            most = 0
            mostKept = 0
            mostReady = 0
            outs = 0
            brimful = false
            brimfulRun = 0
            sinceDrop = 0
            settled = false
            mostInside = BRAKE
            enoughs = 0
            braking = false
            latencyUs = 0
        }
    }

    /** Bezieht sich auf das zuletzt angebotene Bild ein anderes ([needed])? Fürs Tempo ohne alles Entbehrliche. */
    fun kind(needed: Boolean) {
        offeredNeeded[(offeredCount++ % WINDOW).toInt()] = needed
    }

    /**
     * So schnell kommt der Decoder voran, wenn alles Entbehrliche wegfällt (1.0 = Echtzeit), null = noch nicht zu sagen. Unter 1 hilft
     * Auslassen allein nicht mehr.
     *
     * Solange er noch entbehrliche Bilder bekommt, ist das eine Obergrenze: Bezugsbilder machen mindestens so viel Arbeit wie der
     * Durchschnitt. Bekam er zuletzt nur noch Bezugsbilder, stimmt der Wert und wird gemerkt – sonst fiele das Bild nach jedem Sprung erst
     * wieder zurück, bis es sich neu herausstellt.
     */
    var bestSpeed: Double? = null
        private set

    /**
     * Dasselbe als wahrscheinlichster Wert, über viele Bilder gemittelt: [bestSpeed] rechnet im Zweifel für den Decoder und hält einen
     * mit 93 % leicht für ausreichend. Zum Vorsorgen, wo ein Irrtum nur ein paar Bilder kostet.
     */
    val likelySpeed: Double? get() {
        if (offeredCount < KINDS || intervalUs <= 0) return null
        val share = neededShare()
        val needed = neededSpeed(share)
        return if (meanCount < WINDOW) needed else minOf(intervalUs / (share * meanBusyUs), needed ?: Double.MAX_VALUE)
    }

    /** Auf diesen Teil der letzten angebotenen Bilder bezieht sich ein anderes. */
    private fun neededShare(): Double {
        val offered = minOf(offeredCount, WINDOW.toLong()).toInt()
        return if (offered == 0) 1.0 else maxOf(1, (0 until offered).count { offeredNeeded[it] }).toDouble() / offered
    }

    /** Mit Bezugsbildern allein, gemessen an solchen. Sonst gälten sie als so schnell wie der Durchschnitt, und der hoffte ewig aufs Aufholen. */
    private fun neededSpeed(share: Double): Double? = if (neededCount < NEEDED_SURE) null else intervalUs / (share * neededUs)

    /** Zeit je Bezugsbild. Solange die nicht gemessen ist: je Bild. */
    val neededCostUs: Long get() = if (neededCount < NEEDED_SURE) costUs else neededUs.toLong()

    /** Was er langsam konnte, gilt nicht mehr. [all] = auch der lange Mittelwert nicht. */
    private fun forget(all: Boolean = true) {
        busyCount = 0
        learned = false
        bestSpeed = null
        neededUs = 0.0
        neededCount = 0
        if (!all) return
        meanBusyUs = 0.0
        meanCount = 0
        proven = false
        cared = 0
    }

    private fun judge() {
        val n = minOf(busyCount, WINDOW.toLong()).toInt()
        val offered = minOf(offeredCount, WINDOW.toLong()).toInt()
        if (n < MEASURE / 2 || offered < KINDS / 2 || intervalUs <= 0) return
        var sum = 0L
        var max = 0L
        var second = 0L
        var needed = 0
        for (i in 0 until n) {
            sum += busy[i]
            if (busy[i] > max) {
                second = max
                max = busy[i]
            } else second = maxOf(second, busy[i])
            if (busyNeeded[i]) needed++
        }
        // Ein einzelner Hänger ist nicht das Tempo des Decoders.
        val mean = withUsual(if (max > second * 5 / 2) (sum - max) / (n - 1) else sum / n, n)
        // Waren die letzten alle deutlich schneller als der lange Mittelwert, ist die schwere Szene vorbei, und er beginnt neu. Sonst sorgte ein Decoder mit 110 % noch zehn
        // Sekunden lang in jeder Bildgruppe vor und übersprang ihr Ende.
        if (n == WINDOW && meanCount > WINDOW) {
            var spread = 0.0
            for (i in 0 until n) spread += (busy[i] - sum.toDouble() / n).let { it * it }
            if (sum.toDouble() / n + CLEAR * kotlin.math.sqrt(spread) / n < meanBusyUs) {
                meanBusyUs = sum.toDouble() / n
                meanCount = WINDOW
            }
        }
        // Zugunsten des Decoders gerechnet: Aus wenigen ungleichen Bildern lässt sich sein Tempo nicht aufs Prozent genau sagen.
        val cost = mean - 2 * errorUs / kotlin.math.sqrt(n * (inside.size + 1.0))
        val share = neededShare()
        val most = intervalUs / (share * maxOf(1.0, cost))
        if (n < MEASURE || offered < KINDS) {
            // Bei einem Fünftel Tempo dauert es drei Sekunden, bis so viele gemessen sind. Dass es hoffnungslos ist, steht viel früher fest.
            if (most < CLEARLY) bestSpeed = most
            return
        }
        val pure = needed * 10 >= n * 9
        val known = bestSpeed.takeIf { learned }
        val best = if (pure || known == null || most < known) most else known
        learned = learned || pure
        bestSpeed = minOf(best, neededSpeed(share) ?: best)
    }

    /** Angehalten oder Puffern: Die Zeit bis zum nächsten Bild ist keine Decoder-Zeit. [starting] = er kommt gerade erst in Gang, und das sagt nichts über sein Tempo danach. */
    fun interrupt(starting: Boolean = false) {
        if (!starting) latelyOutUs = NONE else if (parallel == 1) warmUp = WARM_UP
        lastOutUs = NONE
        workFromUs = NONE
        countFrom = feeds
    }

    /** Ein Bild ist an der Reihe (jedes, auch eines, das danach wegfällt). */
    fun offer(ptsUs: Long) {
        val slot = (seenCount % WINDOW).toInt()
        if (seenCount > 0 && kotlin.math.abs(ptsUs - seen[((seenCount - 1) % WINDOW).toInt()]) > BREAK_US) {
            // Zeitsprung im Strom.
            seenCount = 0
            seen[0] = ptsUs
            seenCount = 1
            newestUs = NONE
            newestNeededUs = NONE
            return
        }
        seen[slot] = ptsUs
        seenCount++
        if (seenCount < MEASURE || seenCount % 8 != 0L) return
        intervalUs = spacingUs(minOf(seenCount, WINDOW.toLong()).toInt()).takeIf { it > 0 } ?: return
    }

    /**
     * Mittlerer Abstand der letzten [n] angebotenen Bilder. Sender schicken sie nicht in der Reihenfolge, in der sie zu sehen sind: Zwischen dem frühesten und dem spätesten von
     * ihnen fehlen am Rand ein paar. Gerechnet wurde mit diesen beiden, und 20 ms galten für 21,3: Jeder Decoder sah 6 % schneller aus, als er ist, und einer mit 95 % für schnell
     * genug (Gerätetest 02.01.).
     */
    private fun spacingUs(n: Int): Long {
        val times = seen.copyOf(n).apply { sort() }.distinct()
        if (times.size < 2) return 0
        val every = if (times.size >= ENDS * 3) {
            // Lücken in der Mitte gehören zum Strom und zählen mit, die am Rand sind Bilder, die noch kommen oder schon vorbei sind.
            (times[times.size - 1 - ENDS] - times[ENDS]).toDouble() / (times.size - 1 - 2 * ENDS)
        } else {
            // So wenige sind fast nur Rand. Dort ist eine Lücke mindestens doppelt so groß wie der übliche Abstand.
            val gaps = times.zipWithNext { one, next -> next - one }.sorted()
            gaps.filter { it * 4 <= gaps[gaps.size / 2] * 7 }.average()
        }
        // Zwei Halbbilder mit derselben Zeit zählen einzeln.
        return (every * times.size / n).toLong()
    }

    /** So viel vor seiner Zeit käme das Bild heraus, gäbe man es jetzt dem Decoder (negativ = zu spät); null = noch nicht zu sagen. */
    fun leadUs(ptsUs: Long, clockUs: Long, nowUs: Long, playSpeed: Float, needed: Boolean = false): Long? {
        val cost = costUs
        if (cost <= 0) return null
        return ((ptsUs - clockUs) / playSpeed).toLong() - (dueUs(nowUs, cost, needed) - nowUs)
    }

    /**
     * Dasselbe, käme erst heraus, was noch in ihm steckt und pünktlich ist, und der Rest fiele weg, wenn das schneller geht ([LateSkip.restLate]): So geht es
     * nach einem Sprung mit Threads weiter, sie fangen dann alle neu an.
     */
    fun leadAfterUs(ptsUs: Long, clockUs: Long, nowUs: Long, playSpeed: Float): Long {
        val cost = costUs
        var due = nowUs
        if (parallel == 1) due = dueUs(nowUs, cost, needed = true) else {
            var inTime = nowUs
            for (fed in inside) {
                due = maxOf(due, fed.atUs + costOf(fed.needed, cost) * parallel)
                if (due - nowUs <= (fed.ptsUs - clockUs) / playSpeed) inTime = due
            }
            due = minOf(due, inTime + emptyUs)
            due += costOf(true, cost) * parallel + biasUs.toLong()
        }
        return ((ptsUs - clockUs) / playSpeed).toLong() - (due - nowUs)
    }

    /** Dasselbe, würde der Decoder vorher geleert. */
    fun leadEmptyUs(ptsUs: Long, clockUs: Long, playSpeed: Float): Long = ((ptsUs - clockUs) / playSpeed).toLong() - costUs * parallel - emptyUs

    /**
     * Ist es besser, wegzuwerfen, was in ihm steckt? Wenn alles davon zu spät käme und das schneller geht, als es abzuarbeiten. Auch das letzte zählt: Nach
     * einem Sprung ist es ein Schlüsselbild, das noch Zeit hat.
     */
    fun worthless(clockUs: Long, nowUs: Long, playSpeed: Float, inOrder: Boolean = false): Boolean {
        val cost = costUs
        if (cost <= 0 || inside.isEmpty()) return false
        var due = nowUs
        val dues = LongArray(inside.size)
        for ((i, fed) in inside.withIndex()) {
            val own = costOf(fed.needed, cost)
            due = if (parallel > 1) maxOf(due, fed.atUs + own * parallel) else if (i > 0) due + own else if (lastOutUs == NONE) nowUs + own else maxOf(nowUs, lastOutUs + own)
            dues[i] = due
        }
        for (fed in inside) {
            // Heraus kommt es erst, wenn auch alles fertig ist, was vor ihm zu sehen ist: Bei Filmen geht das spätere Bezugsbild oft zuerst hinein.
            val outUs = inside.withIndex().maxOf { (i, other) -> if (other === fed || inOrder && other.ptsUs < fed.ptsUs) dues[i] else nowUs }
            if ((fed.ptsUs - clockUs) / playSpeed >= outUs - nowUs) return false
        }
        return due - nowUs > emptyUs
    }

    /** Was in ihm steckte, ist weggeworfen, und das dauerte [tookUs]. Ergibt, wie viele Bilder es waren. */
    fun emptied(tookUs: Long): Int {
        val gone = inside.size
        through = feeds - 1
        // Das längste zählt: Auf manchen Geräten dauert es spürbar.
        emptyUs = maxOf(emptyUs * 7 / 8, tookUs)
        inside.clear()
        newestUs = NONE
        newestNeededUs = NONE
        lastOutUs = NONE
        latelyOutUs = NONE
        workFromUs = NONE
        countFrom = feeds
        starved = true
        blocked = false
        biasUs = 0.0
        return gone
    }

    /** Sollte dieses Bild wegfallen? (Ob es darf, entscheidet, wer fragt: nur Bilder ohne Bezug.) */
    fun shouldDrop(ptsUs: Long, clockUs: Long, nowUs: Long, playSpeed: Float): Boolean {
        if (!drops(ptsUs, clockUs, nowUs, playSpeed)) return false
        // Seine Plätze sind schon länger voll: Dann bekommt er probeweise wieder mehr ([tryMore]), erst jedes achte, zuletzt alle.
        val stage = spare / SPARE
        return stage == 0 || trials++ % (1 shl STAGES shr stage) != 0
    }

    private fun drops(ptsUs: Long, clockUs: Long, nowUs: Long, playSpeed: Float): Boolean {
        if (kotlin.math.abs(playSpeed / pace - 1) > 0.1) {
            // Anderes Abspieltempo: Was eben noch Warten war, sähe jetzt aus wie ein langsamer Decoder.
            gapCount = 0
            gapSumUs = 0
        }
        pace = playSpeed
        fun leadWith(cost: Long) = ((ptsUs - clockUs) / playSpeed).toLong() - (dueUs(nowUs, cost, needed = false) - nowUs)
        val cost = costUs
        if (cost <= 0) return if (knownFast(playSpeed)) leadWith(usualCostUs).let { it < leastUs || it < keptAtStartUs(playSpeed) && startsSlowly(nowUs, playSpeed) }
            else knownSlow(playSpeed) || startsSlowly(nowUs, playSpeed)
        val newly = newlyUs
        val lead = leadWith(if (newly * playSpeed > intervalUs) maxOf(cost, newly) else cost)
        val slow = slow(playSpeed)
        // Sind gerade alle Plätze belegt, geht mehr Vorlauf gar nicht: Dann genügt es, dass es pünktlich ist. Kommt er nicht nach, schon: Auf denselben Plätzen reichen
        // Bezugsbilder allein doppelt so weit ([crowds]).
        val crammed = costUs * BRAKE_PART > intervalUs * 100 / playSpeed
        val blocked = blocked && !(crammed && places > 0)
        if (lead < if (blocked) minOf(leastUs, fullUs / 8) else if (tight) minOf(leastUs, if (slow) fullUs / 2 else fullUs / 8) else leastUs) return true
        if (crammed && crowds(ptsUs, clockUs, nowUs, playSpeed)) return true
        // Reicht es auch ohne alles Entbehrliche kaum: Jedes weitere brächte das Ende der Bildgruppe um ein Bild, auf das es ankommt.
        if ((bestSpeed ?: 9.0) < HOPELESS * playSpeed) return true
        // Der Decoder kommt nicht nach: früh und einzeln auslassen, solange noch Vorlauf da ist – nie zwei nacheinander, das ruckelt.
        // Mehr als voll werden seine Ausgabepuffer nicht: Was ein ausgelassenes Bild bringt, muss noch hineinpassen, sonst fiele es umsonst weg.
        val fitsUs = minOf(fullUs * 3 / 4, maxOf(fullUs / 2, fullUs - costUs))
        // Auch solange das nicht feststeht ([tight]), ist mehr als seine Plätze nicht zu holen. Mit vieren reichte es bei 60 Bildern/s nie für das Ziel, und einer mit 90 %
        // zeigte nur drei von vier Bildern.
        return lead < (if (tight) fitsUs else if (fullUs > 0 && mostReady >= READY) minOf(goalUs, fitsUs) else goalUs) && !droppedLast && slow && !blocked
    }

    /**
     * Gerade geöffnet, sein Tempo ist noch nicht gemessen, und die letzten Bilder kamen langsamer, als sie zu sehen sind. Bis 0.80.5 bekam er so lange alles: Nach einer Sekunde
     * stand sein Tempo fest, und da war das Bild so weit zurück, dass der Rest der Bildgruppe ausfiel (Gerätetest 01.01.: 11 statt 21 Bilder in der ersten Sekunde).
     *
     * Schon der erste Abstand zählt: Auf den zweiten zu warten kostete noch ein Bild von 100 bis 200 ms, und jeder fünfte Anlauf ging schief. Ein schneller, der nur einmal stockt,
     * verliert dadurch höchstens ein entbehrliches, und lag ein fertiges bereit, zählt der Abstand als null.
     *
     * Auch ein schneller kommt manchmal schwer in Gang, und ihm fehlten dann sechs bis acht Bilder umsonst. Kam derselbe Decoder schon einmal mit ([knownFast]), gilt gleich sein
     * bekanntes Tempo. Arbeitet er an mehreren zugleich, kommen die auch zugleich: Dann zählt eine ganze Runde.
     */
    private fun startsSlowly(nowUs: Long, playSpeed: Float): Boolean =
        nowUs - latelyUs < LATELY_US && behind(playSpeed * 2 / 3)

    /**
     * Gerade geöffnet, und derselbe Decoder kam beim Sender davor nicht nach: Dann bekommt er vom ersten Ton an nur, was nötig ist. Nach dem schweren Anfang kommen ein paar Bilder
     * schnell hintereinander, und er sah kurz aus wie einer, der mitkommt: Mit jedem entbehrlichen war der knappe Vorlauf wieder weg (Nachbau mit den Anlaufzeiten von bild3:
     * 40 von 390 Anläufen mit zu wenig Bildern in der ersten Sekunde, so ist es einer).
     */
    private fun knownSlow(playSpeed: Float): Boolean = intervalUs > 0 && usualCostUs * BRAKE_PART > intervalUs * 100 / playSpeed

    private fun knownFast(playSpeed: Float): Boolean = usualCostUs > 0 && usualCostUs * USUAL_PART <= intervalUs * 100 / playSpeed

    /**
     * Bei schwerem Anfang soll ein bekannter so viel Vorlauf behalten. Wer schneller ist als das Bild, holt jeden Rückstand selbst wieder auf und bekommt alles. Mit rund 100 % holt er
     * nie etwas auf: Bekam er auch dann alles, war der Vorlauf nach einem schweren Bild weg, und in 98 von 3000 Anläufen fehlte fast die halbe erste Sekunde (Nachbau).
     */
    private fun keptAtStartUs(playSpeed: Float): Long = when {
        usualCostUs * CATCHES_UP <= intervalUs * 100 / playSpeed -> leastUs
        // Zwei nacheinander ruckeln: erst, wenn es knapp wird.
        droppedLast -> targetUs
        else -> HARD_US
    }

    /** So viel Zeit brauchte derselbe Decoder zuletzt je Bild, bei einem Sender davor; 0 = nicht bekannt. */
    var usualCostUs = 0L

    /** Seine letzten Bilder kamen langsamer, als es bei Tempo [playSpeed] sein darf. */
    private fun behind(playSpeed: Float): Boolean = intervalUs > 0 && lately.isNotEmpty() && lately.sum() > lately.size * intervalUs / playSpeed

    /** So viele fertige Bilder können auf der Bildfläche warten ([EarlyHandover.most]); 0 = steht noch nicht fest. */
    var places = 0
    /** So viele warteten dort schon, vielleicht passen mehr; 0 = keine Bildfläche. */
    var placesAtLeast = 0

    /**
     * Ginge dieses entbehrliche Bild noch hinein, wären die Plätze auf der Bildfläche danach nicht mehr voll.
     *
     * Ein Decoder, der nicht nachkommt, lebt von den fertigen Bildern, die dort warten. Nach einem Sprung ist er weit voraus, und bis 0.80.5 bekam er dann alles: Die vier Plätze
     * deckten 80 ms statt 160, er stand, bis einer frei war, und vom Vorsprung blieb beim nächsten schweren Bild nichts. Die halbe Bildgruppe kam zu spät (Gerätetest 01.01.,
     * Tempo 55 %: er stand 850 von 5000 ms, 29 Bilder fertig, aber zu spät). Deshalb wird vorausgerechnet: er bekommt dieses und danach nur noch Bezugsbilder, und jedes wartet
     * auf einen Platz. Über [BRAKE_PART] Tempo fehlt ihm dafür zu wenig. Kommt das letzte, das die Plätze einmal neu füllt, mit weniger als [FILLED] Prozent des Vorlaufs, den volle Plätze geben, ist es eins zu viel.
     */
    private fun crowds(ptsUs: Long, clockUs: Long, nowUs: Long, playSpeed: Float): Boolean {
        val room = placesAtLeast
        if (room <= 0 || parallel > 1 || newestNeededUs == NONE) return false
        val everyUs = (intervalUs / neededShare()).toLong()
        val newest = maxOf(newestNeededUs, ptsUs)
        // Erst was in ihm steckt, dann dieses, dann die Bezugsbilder danach.
        val count = inside.size + 1 + room
        fun timeUs(i: Int) = if (i < inside.size) inside[i].ptsUs else if (i == inside.size) ptsUs else newest + everyUs * (i - inside.size)
        fun workUs(i: Int) = costOf(if (i < inside.size) inside[i].needed else i > inside.size, costUs)
        fun screenAt(timeUs: Long) = nowUs + ((timeUs - clockUs) / playSpeed).toLong()
        val shown = ArrayList<Long>()
        heldUntil.filterTo(shown) { it > nowUs }
        val finished = java.util.PriorityQueue<Long>()
        // Das erste hat er schon angefangen.
        var at = if (lastOutUs == NONE) nowUs else maxOf(nowUs - workUs(0), lastOutUs)
        for (i in 0 until count) {
            if (shown.size >= room) at = maxOf(at, shown[shown.size - room])
            at = maxOf(at + workUs(i), nowUs)
            finished += timeUs(i)
            // Heraus kommen sie der Reihe nach. Was zu spät ist, belegt keinen Platz.
            val next = (i + 1 until count).minOfOrNull { timeUs(it) } ?: Long.MAX_VALUE
            while (finished.isNotEmpty() && finished.peek()!! < next) screenAt(finished.poll()!!).let { if (it > at) shown += it }
        }
        return (screenAt(timeUs(count - 1)) - at - biasUs) * 100 * playSpeed < room * everyUs * FILLED
    }

    /**
     * Es geht erst beim nächsten Schlüsselbild weiter: Dass er dort weit voraus ist, heißt nicht, dass er mitkommt. [late] = er kam
     * nicht nach, sonst nur vorgesorgt.
     */
    fun jumped(late: Boolean) {
        brimfulRun = 0
        easy = 0
        if (late) {
            proven = true
            cared = 0
        } else cared++
    }

    /**
     * Lohnt es sich, für die nächste Bildgruppe vorzusorgen? Nur wenn er schon einmal nicht nachkam. Und blieb er lange weit voraus, zeigt
     * erst eine Gruppe ohne, ob das vom Vorsorgen kam oder er inzwischen schnell genug ist.
     */
    val precaution: Boolean get() = proven && cared < CARE

    /** Er kommt gemessen nicht nach. */
    fun tooSlow(playSpeed: Float): Boolean = costUs > 0 && slow(playSpeed)

    private fun slow(playSpeed: Float) = costUs * SLOW_PART > intervalUs * 100 / playSpeed

    /**
     * Steckt in einem Decoder, der nicht nachkommt, schon genug? Dann bekommt er das nächste Bild erst, wenn eines fertig ist.
     *
     * Ein Decoder nimmt 11, mancher 16 Bilder auf Vorrat an. Was einmal drin ist, kostet ihn Zeit, auch wenn es längst zu spät kommt: Bei halbem Tempo
     * ist das eine halbe Sekunde, und so weit voraus musste entschieden werden, was wegfällt. Beim Öffnen eines Senders war das nächste Schlüsselbild
     * dann schon nicht mehr zu schaffen, und das Bild stand zwei statt einer Sekunde (Gerätetest 31.12., Decoder 47 %: 2,8 s bis zum Bild).
     *
     * Gebremst wird nur unter [BRAKE_PART] Tempo und wenn die fertigen Bilder fast zu spät kommen: Wer mitkommt, bekommt alles wie bisher. Und nicht
     * jeder kommt mit so wenig aus: Mancher gibt erst etwas heraus, wenn mehr in ihm steckt ([stallUs]), mancher arbeitet an mehreren zugleich
     * ([enoughInside]). Dann bekommt er mehr.
     */
    fun enough(nowUs: Long, playSpeed: Float): Boolean {
        braking = intervalUs > 0 && costUs * BRAKE_PART > intervalUs * 100 / playSpeed &&
            (lastEarlyUs - screenUs < intervalUs || (bestSpeed ?: 9.0) < TIGHT * playSpeed)
        if (!braking || inside.size < enoughInside || lastOutUs == NONE) return false
        // Solange fertige Bilder auf ihre Zeit warten, fehlen ihm nur freie Ausgabepuffer.
        // Kam er damit schon voran, stockt er wohl nur, und dann geht es von selbst weiter. Bis 0.80.5 bekam er jedes Mal für immer eins mehr: Der Vorrat in ihm wuchs von
        // fünf auf neun Bilder, und bei jedem Sprung kamen die alle zu spät heraus (Gerätetest 01.01.). Steht er länger, braucht er wirklich mehr.
        val patienceUs = if (enoughs < ENOUGH) stallUs else maxOf(stallUs, STUMBLE_US)
        if (nowUs - maxOf(lastOutUs, lastShownUs, lastFedUs) <= patienceUs) return true
        mostInside = inside.size + 1
        enoughs = 0
        return false
    }

    /** So lange ohne fertiges Bild, und der Decoder wartet auf uns statt wir auf ihn. */
    val stallUs: Long get() {
        // Heraus kommt das früheste. Was vor ihm hineinging, muss er auch erst fertig haben: Kommen die Bilder paarweise, dauert es doppelt so lange.
        var until = 0
        for (i in inside.indices) if (inside[i].ptsUs < inside[until].ptsUs) until = i
        return costUs * (until + 1) * 3 / 2 + STALL_US
    }

    /**
     * So viele braucht er, um voranzukommen: [mostInside], und mehr, wenn das erste nach dem Leeren viel länger dauert, als fertige auseinanderliegen. Dann
     * arbeitet er an mehreren zugleich, und mit weniger Bildern stünde ein Teil von ihm still. Mit jedem weiteren Bild wird er schneller, bis es reicht.
     */
    private val enoughInside: Int get() = if (costUs <= 0) mostInside else maxOf(mostInside, (latencyUs / costUs).toInt() + 2)

    /** Das zuletzt angebotene Bild fiel wirklich weg. */
    fun dropped() {
        droppedLast = true
        sinceDrop = 0
    }

    /** Wann ein jetzt übergebenes Bild fertig wäre. */
    private fun dueUs(nowUs: Long, cost: Long, needed: Boolean): Long {
        var due = nowUs
        if (parallel > 1) {
            var start = nowUs
            inside.forEachIndexed { i, fed ->
                due = maxOf(due, fed.atUs + costOf(fed.needed, cost) * parallel)
                // Erst dann wird ein Thread frei.
                if (i <= inside.size - parallel) start = due
            }
            return maxOf(due, start + costOf(needed, cost) * parallel) + biasUs.toLong()
        }
        inside.forEachIndexed { i, fed ->
            val own = costOf(fed.needed, cost)
            due = if (i == 0) (if (lastOutUs == NONE) nowUs + own else maxOf(nowUs, lastOutUs + own)) else due + own
        }
        return due + costOf(needed, cost) + biasUs.toLong()
    }

    /**
     * Bezugsbilder machen mehr Arbeit als die anderen. Fallen die weg, ist der Durchschnitt zu günstig: Die Vorhersage versprach ein pünktliches Bild, das
     * nie kam, und der Sprung zum Schlüsselbild kam bis zu 1,5 s zu spät.
     */
    private fun costOf(needed: Boolean, cost: Long): Long {
        if (neededCount < MEASURE) return cost
        val dear = maxOf(cost.toDouble(), neededUs)
        // Zusammen kosten sie, was im Mittel gemessen ist. Wie lange ein Bezugsbild allein dauert, zeigt sich nur, wo nichts anderes dabei ist: Nach einer schweren Szene
        // blieb dieser Wert stehen, und ein Decoder mit 130 % ließ noch eine halbe Minute später jedes achte Bild weg.
        val n = minOf(finishedCount, WINDOW.toLong()).toInt()
        val part = if (n < MEASURE) 1.0 else (0 until n).count { finished[it] }.toDouble() / n
        return ((if (needed) dear else cost.toDouble()) * cost / maxOf(1.0, part * dear + (1 - part) * cost)).toLong()
    }

    /**
     * So lange stand er, weil für das nächste fertige Bild kein Platz war. Das ist keine Arbeit: Bis der Ton beim ersten Bild losläuft, vergeht leicht eine
     * halbe Sekunde, und damit sah ein schneller Decoder beim Öffnen zu langsam aus. Am Vorrat allein ist es nicht zu sehen, bis zum nächsten fertigen
     * kann er schon wieder kleiner sein.
     */
    fun held(us: Long, nowUs: Long) {
        if (us <= 0) return
        heldUs += us
        heldUntilUs = nowUs
        // Ein einzelner Thread stand solange. Mehrere rechneten weiter, nur nahm ihnen niemand etwas ab.
        for (fed in inside) if (fed.dueUs != NONE) fed.dueUs = if (parallel == 1) fed.dueUs + us else maxOf(fed.dueUs, nowUs)
    }

    /** Dieses Bild ging in den Decoder. [needed] = ein anderes bezieht sich darauf. */
    fun fed(ptsUs: Long, nowUs: Long, needed: Boolean = true) {
        droppedLast = false
        if (inside.isEmpty()) {
            starved = true
            startUs = nowUs
        }
        val reordered = newestUs != NONE && ptsUs < newestUs
        if (reordered) reorders = true
        if (needed) {
            if (newestNeededUs != NONE && ptsUs < newestNeededUs) pairs = true
            newestNeededUs = maxOf(newestNeededUs, ptsUs)
        }
        val cost = costUs
        // Bilder, die hinter einem späteren in den Decoder gehen, kommen ohne Umwege heraus; an ihnen wird die Vorhersage gemessen.
        lastFedUs = nowUs
        fedAt[(feeds % FEEDS).toInt()] = nowUs
        fedHeldUs[(feeds % FEEDS).toInt()] = heldUs
        fedOutHeldUs[(feeds % FEEDS).toInt()] = outHeldUs
        fedOutHeldUntilUs[(feeds % FEEDS).toInt()] = outHeldUntilUs
        fedNeeded[(feeds++ % FEEDS).toInt()] = needed
        inside.addLast(Fed(ptsUs, nowUs, if (cost > 0) dueUs(nowUs, cost, needed) - biasUs.toLong() else NONE, direct = reordered || !reorders, needed, feeds - 1))
        if (inside.size > MAX_INSIDE) inside.removeFirst()
        if (newestUs == NONE || ptsUs > newestUs) newestUs = ptsUs
    }

    /**
     * Dieses Bild kam aus dem Decoder. [waiting] = fertige Bilder warten auf ihre Zeit, der Decoder hatte also Luft. [earlyUs] = so weit
     * vor seiner Zeit ([Long.MIN_VALUE] = nicht bekannt), [screenUs] = so viel davon vergeht noch bis zum Bildschirm. [room] = so viele
     * fertige Bilder haben Platz, und [waiting] heißt, dass der (fast) voll ist; 0 = nicht bekannt, das regelt der Decoder des Geräts. [kept] = so viele
     * hält die App mit diesem gerade zurück, statt sie an die Bildfläche weiterzugeben. [passed] = es wird nicht gezeigt und belegt keinen Platz.
     */
    fun out(ptsUs: Long, nowUs: Long, waiting: Boolean, earlyUs: Long = NONE, screenUs: Long = 0, room: Int = 0, kept: Int = 0, passed: Boolean = false) {
        LateSkip.notes?.invoke("=${ptsUs / 1000} t${nowUs / 1000} f${if (earlyUs == NONE) "?" else (earlyUs / 1000).toString()} s${screenUs / 1000}${if (waiting) " w" else ""}${if (room > 0) " r$room" else ""} k${costUs / 1000}/${neededUs.toLong() / 1000} b${((bestSpeed ?: 0.0) * 100).toInt()}${if (passed) " x" else ""}")
        this.screenUs = screenUs
        if (latelyOutUs != NONE) {
            // Hielt die App das vorige noch zurück, stand er. Auch das sagt etwas: Er hatte Luft.
            lately += if (latelyHeld) 0 else nowUs - latelyOutUs
            latelyUs = nowUs
            while (lately.size > maxOf(STARTS, parallel)) lately.removeFirst()
        }
        latelyOutUs = nowUs
        latelyHeld = waiting
        if (passed) {
            while (heldUntil.isNotEmpty() && heldUntil.first() <= nowUs) heldUntil.removeFirst()
            ready = heldUntil.size
            lastEarlyUs = earlyUs
        } else lastShownUs = if (earlyUs == NONE) NONE else nowUs + earlyUs.coerceIn(0, MAX_HELD_US)
        if (earlyUs != NONE && !passed) {
            while (heldUntil.isNotEmpty() && heldUntil.first() <= nowUs) heldUntil.removeFirst()
            // Gezeigt werden sie der Reihe nach: Stand eines weiter vorn, wurde die Uhr neu gestellt.
            while (heldUntil.isNotEmpty() && heldUntil.last() > lastShownUs) heldUntil.removeLast()
            heldUntil.addLast(lastShownUs)
            ready = heldUntil.size
            lastEarlyUs = earlyUs
            if (heldUntil.size > MAX_INSIDE) heldUntil.removeFirst()
        }
        if (room > 0) {
            most = room
            settled = true
            exact = true
            done(ptsUs, nowUs, waiting, waiting)
            return
        }
        if (earlyUs != NONE && intervalUs > 0) {
            earlies[outs % earlies.size] = ready
            // Nicht das größte: Einzelne liegen weit daneben, wenn die Uhr neu gestellt wird.
            if (++outs >= earlies.size) most = maxOf(most, earlies.sortedArray()[earlies.size - 3])
            // Gleich bleibt der Vorlauf auch, weil immer wieder Bilder wegfallen: Solange zählt nur, wenn wirklich alle Plätze belegt sind, und nicht nur die ein, zwei,
            // die ein langsamer gerade schafft. Sonst gälte seine Arbeit als Warten, er sähe mit jedem Bild schneller aus, bekäme wieder Entbehrliches und fiele zurück.
            sinceDrop++
            brimful = most > 0 && if (sinceDrop > LEARN) ready * 4 >= most * 3 else ready >= most && (ready >= READY || earlyUs >= TARGET_US)
            brimfulRun = if (brimful) brimfulRun + 1 else 0
            if (brimfulRun > LEARN && !settled) {
                settled = true
                // Was bis hier wie Arbeitszeit aussah, war Warten auf den Bildschirm. Außer, er kam schon einmal wirklich nicht nach.
                if (!proven) forget()
            }
        }
        // Bis eben lief die Uhr noch nicht: Was fertig war, wartete auf ihren Start, und er mit. Bei zwei Plätzen waren das 176 ms für zwei Bilder.
        if (untimed && earlyUs != NONE) workFromUs = NONE
        untimed = earlyUs == NONE
        val full = earlyUs != NONE && settled && tight && brimful
        val before = through
        done(ptsUs, nowUs, waiting || full, full)
        gaveLast = false
        mostKept = maxOf(mostKept, kept)
        // Auch ohne dass die App etwas zurückhält, steht er, wenn die Bildfläche voll ist. Das zweite eines Paars sagt nicht, wie viel sie fasst: Es war schon fertig.
        if (through > before) mostReady = maxOf(mostReady, ready)
        val allKept = kept > 0 && kept >= mostKept
        // Ging es ungezeigt weg, hat er seinen Puffer gleich wieder. Sonst zählten nur noch die Abstände, die kürzer sind als gedacht, und er sähe immer schneller aus.
        blocked = !passed && (allKept || earlyUs != NONE && ready > 1 && ready >= mostReady)
        if (!passed && earlyUs != NONE) tryMore(earlyUs - screenUs)
        // Was die App zurückhält, gibt sie früher weiter, als es zu sehen ist. Wann, weiß hier niemand.
        freeUs = if (allKept) Long.MAX_VALUE else heldUntil.firstOrNull() ?: nowUs
        stands = blocked && costUs > 0 && freeUs > nowUs + costUs
        if (warmed < WARM_UP) warmed++
        if (warmed < warmUp) interrupt(starting = true)
    }

    /**
     * Sind alle Plätze belegt und fallen trotzdem Bilder weg, schafft er mehr, als er bekommt. Wie viel, zeigt kein Abstand: Er steht ja. Das zeigt sich nur, wenn er mehr
     * bekommt. Nach einer schweren Szene fiel sonst bis zum Ende jedes zweite Bild weg, auch wenn der Decoder längst wieder 130 % schaffte. Also bekommt er nach und
     * nach mehr, solange die Plätze voll bleiben. Kommt eins mit [leadUs] fast zu spät, ist das sofort vorbei.
     */
    private fun tryMore(leadUs: Long) {
        val closeUs = if (fullUs > 0) minOf(leastUs, fullUs / 4) else leastUs
        spare = if (blocked) spare + 1 else if (leadUs < closeUs) 0 else maxOf(0, spare - SPARE_BACK)
        if (spare < SPARE * STAGES) spareAll = 0
        // Was er langsam konnte, gilt dann nicht mehr. Bekommt er schon lange alles, muss auch niemand mehr vorsorgen.
        if (blocked && spare == SPARE * (STAGES - 1) && bestSpeed != null) forget(all = false)
        if (spare < SPARE * (STAGES + 1)) return
        spare = SPARE * STAGES
        spareAll += SPARE
        if (bestSpeed != null || spareAll >= WINDOW * 2) forget(all = spareAll >= WINDOW * 2)
    }

    private fun done(ptsUs: Long, nowUs: Long, waiting: Boolean, full: Boolean) {
        var due = NONE
        var done = 0
        // Herauskommen sie nach ihrer Zeit geordnet, hinein gingen sie anders: Damit dieses herauskam, war er mit allem fertig, was vor ihm zu sehen ist.
        var last = through
        var own = NONE
        val each = inside.iterator()
        while (each.hasNext()) {
            val fed = each.next()
            // Alles davor ist erledigt (oder kam nie).
            if (fed.ptsUs > ptsUs) continue
            if (fed.ptsUs == ptsUs) {
                own = fed.number
                if (fed.direct || parallel == 1 && !pairs) due = fed.dueUs
            }
            last = maxOf(last, fed.number)
            each.remove()
            done++
        }
        // Macht der Decoder aus einem Bild zwei (Halbbilder umgerechnet), gehört das zweite noch zum selben.
        if (done == 0) return
        if (braking && inside.size + done <= mostInside) enoughs++
        val first = through + 1
        // Ging eins nach ihm hinein, das vor ihm zu sehen ist, sagt es nichts über die Vorhersage. Kam es erst heraus, als das nächste fertig war, schon: Das ist bei diesem
        // Decoder immer so. Zählte es nicht, blieb ein alter Fehler stehen. Er kam dann mit jedem Bild 20 ms zu spät, keins war zu sehen, und niemand merkte es (1,2 s).
        val latest = own == last
        through = last
        val before = lastOutUs
        lastOutUs = nowUs
        // Mit diesem war er schon fertig, es wartete nur auf die Reihenfolge: Seit dem letzten Mal arbeitet er am nächsten, und dessen Zeit läuft weiter. Begann sie hier
        // neu, fehlte sie: Von 29 ms je Bild blieben 14, ein zu langsamer Decoder galt als doppelt so schnell wie nötig, und das Bild lief immer wieder zu spät
        // (Gerätetest 01.01.).
        if (parallel == 1 && last < first && workFromUs != NONE && !starved) {
            // Kam es gleich mit dem vorigen, ist das nächste noch in Arbeit. Kam es später, gibt er es erst heraus, wenn das nächste fertig ist.
            val usual = if (costUs > 0) costUs else (intervalUs / pace).toLong()
            if (nowUs - workFromUs < maxOf(usual / 4, 1_000) || inside.none { it.number == first }) return
            through = first
            last = first
        }
        val from = workFromUs
        placeUs = if (blocked) (minOf(nowUs, freeUs) - before).coerceAtLeast(0) else 0
        workFromUs = nowUs
        val held = heldUs - outHeldUs
        outHeldUs = heldUs
        outHeldUntilUs = heldUntilUs
        if (parallel > 1) {
            // Arbeitet er an mehreren zugleich, kommen die auch fast zugleich: Da sagt der Abstand nichts, aber wie lange jedes dauerte. Fertig ist immer
            // das älteste, das noch in Arbeit war, und dafür geht das nächste hinein.
            val latest = feeds - parallel
            // Die ersten nicht: Mit ihnen füllt er seine Threads, legt den Speicher an und kommt in Gang. Das dauert leicht dreimal so lange wie später,
            // und ein schneller Rechner sähe beim Öffnen zu langsam aus.
            countFrom = maxOf(countFrom, feeds - FEEDS, parallel.toLong())
            while (countFrom <= latest) {
                val next = ((countFrom + parallel) % FEEDS).toInt()
                val now = countFrom == latest
                val slot = (countFrom++ % FEEDS).toInt()
                // Stand er erst, als es schon heraus war, zählt das nicht mit. Stand er vorher, rechneten die Threads weiter: Dann zählt es nur, wenn das
                // Bild da schon fertig gewesen sein muss.
                val end = if (now) nowUs else fedAt[next] - (fedHeldUs[next] - fedOutHeldUs[next])
                val until = if (now) heldUntilUs else fedOutHeldUntilUs[next]
                val held = (if (now) heldUs else fedOutHeldUs[next]) - fedHeldUs[slot]
                val likely = if (costUs > 0) costUs else (intervalUs / pace).toLong()
                val inside = held > 0 && fedAt[slot] + likely * parallel < until
                measured((end - fedAt[slot]) / parallel, if (inside) held / parallel else 0, 1, if (fedNeeded[slot]) 1 else 0, waiting, full, fedAt[slot], nowUs)
            }
            starved = false
            learnError(due, nowUs, waiting)
            return
        }
        if (from == NONE || starved) {
            if (startUs != NONE) latencyUs = if (latencyUs == 0L) nowUs - startUs else (latencyUs * 3 + nowUs - startUs) / 4
            startUs = NONE
            starved = false
            strokeVoid = true
            return
        }
        // So viele wurden seit dem letzten Mal fertig. Bezieht sich auch auf das mittlere B-Bild ein anderes, kommen die Bilder paarweise heraus: Mit dem zweiten hat
        // er keine Arbeit mehr, und im Abstand zum nächsten stecken zwei. Nach den herauskommenden gerechnet blieben von 49 ms je Bezugsbild 12 übrig. Der
        // Decoder galt als schnell genug, und das Bild stand bis zu 1,8 s (Gerätetest 01.01.).
        val worked = minOf(last - first + 1, FEEDS.toLong()).toInt()
        val needed = (last downTo last - worked + 1).count { fedNeeded[(it % FEEDS).toInt()] }
        if (measured((nowUs - from) / worked, held / worked, worked, needed, waiting, full, from, nowUs) && (if (pairs) own == last else latest)) learnError(due, nowUs, waiting)
    }

    /**
     * So lange dauerte jedes der [done] Bilder, [held] davon stand er ([held]), auf [needed] davon bezieht sich ein anderes. false = das war keine Arbeit,
     * sondern Warten.
     */
    private fun measured(took: Long, held: Long, done: Int, needed: Int, ahead: Boolean, full: Boolean, fromUs: Long, nowUs: Long): Boolean {
        repeat(done) { finished[(finishedCount++ % WINDOW).toInt()] = it < needed }
        // Arbeitet er an mehreren zugleich, werden sie auf einen Schlag fertig: Die Zeit davor gehört zu allen, also zählen alle gleich oder gar nicht.
        val same = parallel == 1 && costUs > 0 && took < costUs / 4
        if (same && strokeVoid) return false
        val waiting = if (same) waited else ahead
        if (same) waited = waitedBefore else {
            noteNeeded()
            strokeVoid = false
            waitedBefore = waited
        }
        val frameUs = (intervalUs / pace).toLong()
        // Ein einzelner Thread stand solange, alles andere ist seine Arbeit. Zuerst zählte dann eine ganze Bilddauer: Einer mit 1 ms je Bild galt als gerade noch schnell genug,
        // und stockte er beim Öffnen ein paarmal kurz, fielen Bilder weg, obwohl er weit voraus war (Testlauf vom 02.01.).
        val gap = if (held <= 0 || parallel == 1) (took - held).coerceIn(0, MAX_GAP_US) else {
            // Mehrere Threads rechneten solange weiter: Ihre Arbeit liegt dazwischen, am ehesten dort, wo sie sonst liegt.
            val likely = if (costUs > 0) costUs else frameUs
            likely.coerceIn((took - held).coerceAtLeast(0), took.coerceAtLeast(0)).coerceAtMost(MAX_GAP_US)
        }
        works[(workCount++ % works.size).toInt()] = gap
        if ((waiting || waited) && costUs > 0 && gap > costUs * 3) {
            // Er stand vor einem Schlüsselbild und wartete auf dessen Zeit. Das ist keine Arbeit: Er sähe sonst viel langsamer aus, als er ist,
            // und an dem, was so lange in ihm steckte, lässt sich die Vorhersage nicht messen.
            for (fed in inside) fed.dueUs = NONE
            waited = waiting
            strokeVoid = true
            return false
        }
        if (waiting) {
            // Er ist weit voraus: Was er langsam konnte, gilt nicht mehr, wenn das so bleibt.
            if (++easy >= WINDOW * 2) forget(all = !proven || cared >= CARE)
        } else if (!waited && !stands) {
            easy = 0
            cared = 0
            if (!blocked) noteShowing(gap, done, fromUs, nowUs)
            repeat(done) {
                val slot = (busyCount++ % WINDOW).toInt()
                busy[slot] = gap
                busyNeeded[slot] = it < needed
                meanCount = minOf(meanCount + 1, LONG_WINDOW)
                meanBusyUs += ((if (meanCount > WINDOW) minOf(gap.toDouble(), meanBusyUs * 4) else gap.toDouble()) - meanBusyUs) / meanCount
            }
            judge()
        }
        if (!waiting && !waited && !stands && !blocked) stoodFor = 0 else {
            stoodFor += done
            if (stoodFor >= STOOD_LONG) forgetShowing()
        }
        strokeUs += gap * done
        strokeDone += done
        strokeNeeded += needed
        // Er gibt ein Bild erst heraus, wenn eins der nächsten fertig ist: Die Zeit davor ist dessen Arbeit. Liegt ein billiges ohne Bezug darunter, sagt sie nichts
        // über die Bezugsbilder. Sonst galten die für ein Drittel zu billig, und ein zu langsamer Decoder für schnell genug.
        if (parallel == 1 && inside.any { !it.needed && it.number <= through + HOLDS }) strokePure = false
        // Auch wenn alle Plätze belegt waren, hat er gewartet. Zählte das als Arbeit, galten Bezugsbilder nach jedem Sprung für doppelt so teuer, das Bild sprang viel zu
        // früh zum nächsten Schlüsselbild, lag dort wieder zu weit voraus, und er stand erneut: immer nur zehn Bilder je Sekunde, egal wie schnell er ist.
        // Ob er stand, zeigt sich erst mit ein paar Bildern ([stands]). Nach einer schweren Szene waren es nie genug am Stück: Der alte Preis galt weiter, ein Decoder mit 110 %
        // bekam noch 20 s lang nur jedes zweite Bild, und weil dadurch die Plätze immer wieder frei waren, blieb es dabei. Also gilt schon das einzelne, wenn mehr als die Hälfte
        // der Zeit kein Platz frei war.
        strokeWaited = waiting || waited || stands || placeUs * 2 > gap * done
        if (held > 0) strokeHeld = true
        waited = waiting
        // Er stand, das Warten steckt mit in der Zeit: Sie sagt nur etwas, wenn er im Mittel trotzdem schneller war als gedacht ([stood]). Zählte jeder kürzere Abstand
        // für sich und kein längerer, sank der Wert mit jedem Bild, denn mal geht es schneller, mal langsamer: Ein Decoder mit 106 % galt für 129 %, bekam alle
        // Bilder, kam immer weiter in Rückstand, und das Bild stand 1,8 s.
        if (blocked && parallel == 1 && costUs > 0) {
            // Um so viel verschiebt sich auch, was noch in ihm steckt. Das ist kein Fehler der Vorhersage.
            for (fed in inside) if (fed.dueUs != NONE) fed.dueUs += (gap - costUs) * done
            stood(gap, done)
            return waiting
        }
        if (blocked && parallel == 1 && intervalUs > 0) {
            // Sein Tempo ist noch nicht bekannt. Wer auf einen Platz wartet, ist mindestens so schnell wie der Film: Länger zählt nur, was sicher Arbeit war. Sonst galt ein
            // Decoder mit 115 % und zwei Plätzen gleich am Anfang für zu langsam. Dann fielen Bilder weg, die Abstände wurden größer, und dabei blieb es.
            spent(frameUs.coerceIn(((gap * done - placeUs) / done).coerceIn(0, gap), gap), done)
            return waiting
        }
        // Bremst ihn der Bildschirm, ist der Abstand zum vorigen Bild keine Arbeitszeit. Fielen Bilder weg, ist er doppelt so groß – der
        // Decoder sähe immer langsamer aus, und es fiele jedes zweite weg, ohne Not.
        spent(if (full && intervalUs > 0) minOf(gap, if (parallel == 1) frameUs / done else frameUs) else gap, done)
        return true
    }

    /**
     * Was das Zeigen kostet, gilt nicht mehr. Wartet er am Stück auf Plätze, gibt es nichts zu messen, und er schafft mehr, als er bekommt: Nach einer schweren Szene blieb ihr
     * Preis stehen, der Decoder galt mit 110 % weiter für zu langsam, um alles zu zeigen, und bis zum Ende fiel jedes zweite Bild weg (Testlauf vom 02.01.).
     */
    private fun forgetShowing() {
        shownCount = 0
        busyUs = 0.0
        busyShows = 0.0
        hiddenCount = 0
        quietUs = 0.0
        quietShows = 0.0
        stoodFor = 0
    }

    /** So lange brauchte er für [done] Bilder, jedes [gapUs], angefangen [fromUs]: Was hat ihn das gekostet, was dabei auf dem Schirm erschien ([showUs])? */
    private fun noteShowing(gapUs: Long, done: Int, fromUs: Long, nowUs: Long) {
        // Gefragt ist, was feststand, bevor er anfing. Wie viele am Ende erschienen, sagt allein nichts: Bei jedem langen sind es mehr, auch wenn sie ihn nichts kosten.
        val soon = appears.any { it + APPEARS_US - fromUs in 0..maxOf(SOON_US, costUs * 3 / 2) }
        val shows = appears.count { it + APPEARS_US in fromUs until nowUs }
        while (appears.isNotEmpty() && appears.first() + APPEARS_US < nowUs) appears.removeFirst()
        if (parallel > 1) return
        repeat(done) {
            everyCount = minOf(everyCount + 1, SHOWN_WINDOW)
            everyUs += (gapUs - everyUs) / everyCount
            shownShare += ((if (gaveLast) 1.0 else 0.0) - shownShare) / everyCount
        }
        // Ein Hänger zählt höchstens dreifach.
        val each = if (costUs > 0) minOf(gapUs, costUs * 3) else gapUs
        val seen = shows.toDouble() / done
        if (soon) {
            shownCount = minOf(shownCount + 1, SHOWN_WINDOW)
            busyUs += (each - busyUs) / shownCount
            busyShows += (seen - busyShows) / shownCount
        } else {
            hiddenCount = minOf(hiddenCount + 1, SHOWN_WINDOW)
            quietUs += (each - quietUs) / hiddenCount
            quietShows += (seen - quietShows) / hiddenCount
        }
    }

    /** Er stand zwischendurch, mit dem Warten dauerte jedes der [done] Bilder [eachUs]: Länger braucht er im Mittel nicht. */
    private fun stood(eachUs: Long, done: Int) {
        blockedUs += eachUs * done
        blockedCount += done
        if (blockedCount < MEASURE) return
        val mean = blockedUs / blockedCount
        blockedUs = 0
        blockedCount = 0
        if (mean < costUs) spent(mean, MEASURE.toInt())
    }

    /** So viele Bilder brauchten im Mittel so lange: Das zählt als Tempo des Decoders. */
    private fun spent(eachUs: Long, pictures: Int) {
        repeat(pictures) {
            val slot = (gapCount % WINDOW).toInt()
            if (gapCount >= WINDOW) gapSumUs -= gaps[slot]
            gaps[slot] = eachUs
            gapSumUs += eachUs
            gapCount++
        }
        longest = 0
        second = 0
        for (i in 0 until minOf(gapCount, WINDOW.toLong()).toInt()) {
            if (gaps[i] > longest) {
                second = longest
                longest = gaps[i]
            } else second = maxOf(second, gaps[i])
        }
        val fresh = slowerSince()
        if (fresh > 0) restart(fresh)
    }

    /**
     * Seit so vielen Bildern braucht er deutlich länger als vorher, 0 = nicht. Der Durchschnitt über [WINDOW] merkt den Anfang einer schweren Szene erst nach gut einer
     * Sekunde. Bis dahin gingen noch alle Bilder hinein, kamen zu spät, und das Bild stand im Mittel 1,6 s.
     *
     * Verglichen wird höchstens mit der älteren Hälfte. Genügten acht Bilder, lagen darunter ein- bis zweimal in 5 s gerade die schnellen nach einem Hänger, und auch bei
     * gleichmäßiger Arbeit sah alles danach langsamer aus. Mit einem Hänger am Ende galt er dann für doppelt so teuer: 66 statt 144 Bilder in 5 s (Nachbau mit den Zeiten von `bild1`).
     */
    private fun slowerSince(): Int {
        val n = minOf(gapCount, WINDOW.toLong()).toInt()
        if (parallel > 1 || n < MEASURE * 2 || finishedCount < n) return 0
        var allSquares = 0.0
        var allNeeded = 0
        for (i in 0 until n) {
            allSquares += gaps[i].toDouble() * gaps[i]
            if (finished[((finishedCount - 1 - i) % WINDOW).toInt()]) allNeeded++
        }
        var sum = 0L
        var squares = 0.0
        var needed = 0
        // Die zwei längsten Schläge zählen nicht mit: Einzelne Hänger sind nicht das Tempo des Decoders. Was auf einen Schlag fertig war, ist einer.
        var most = 0L
        var mostRun = 0
        var next = 0L
        var nextRun = 0
        var last = -1L
        var run = 0
        var slower = false
        var best = 0
        var bestBy = 0.0
        for (k in 1..n - maxOf(MEASURE.toInt(), n / 2)) {
            val gap = gaps[((gapCount - k) % WINDOW).toInt()]
            sum += gap
            squares += gap.toDouble() * gap
            if (finished[((finishedCount - k) % WINDOW).toInt()]) needed++
            run = if (gap == last) run + 1 else 1
            last = gap
            if (gap > most) {
                if (run == 1) {
                    next = most
                    nextRun = mostRun
                }
                most = gap
                mostRun = 1
            } else if (gap == most && run > 1) mostRun = run else if (gap > next || gap == next && run > 1) {
                next = gap
                nextRun = run
            }
            val mean = (gapSumUs - sum).toDouble() / (n - k)
            // Hier fing es am ehesten an. Nicht bei einem einzelnen Hänger.
            val hangs = mostRun < k && most > next * 5 / 2
            val by = ((if (hangs) (sum - most * mostRun).toDouble() / (k - mostRun) else sum.toDouble() / k) - mean) * kotlin.math.sqrt(k * (n - k).toDouble())
            if (k >= FEW && by > bestBy) {
                best = k
                bestBy = by
            }
            val counted = k - mostRun - nextRun
            if (counted < SUDDEN) continue
            val now = (sum - most * mostRun - next * nextRun).toDouble() / counted
            // Waren es zuletzt mehr Bezugsbilder, dauern sie im Schnitt auch ohne schwere Szene länger.
            val before = mean * (1 + DEARER * maxOf(0.0, needed.toDouble() / k - (allNeeded - needed).toDouble() / (n - k)))
            if (now < before * SLOWER) continue
            // Auch so kommt er noch leicht mit: Dann ist es gleich, und die paar Bilder danach sagen zu wenig. Ein Decoder mit 250 % galt so nach drei kurzen Hängern für
            // doppelt so langsam wie nötig, warf weg, was in ihm steckte, und das Bild stand über eine Sekunde.
            if (now * pace < intervalUs * EASILY) continue
            val spread = kotlin.math.sqrt(maxOf(0.0, (allSquares - squares) / (n - k) - mean * mean))
            // So ungleich kommen sie nur, wenn er an mehreren zugleich arbeitet: Dann sagt der Abstand wenig über das einzelne.
            if (spread > mean * UNEVEN) continue
            // In einer schweren Szene dauern die meisten länger, nicht nur ein paar: Stockt er zwei-, dreimal kurz hintereinander, kommen die dazwischen sogar schneller.
            if ((1..k).count { gaps[((gapCount - it) % WINDOW).toInt()] > before * MOSTLY } * 2 <= k) continue
            if (now - before > SURE * maxOf(1.0, spread * kotlin.math.sqrt(1.0 / counted + 1.0 / (n - k)))) slower = true
        }
        return if (slower) best else 0
    }

    /** Nur die letzten [fresh] Bilder zeigen noch sein Tempo. */
    private fun restart(fresh: Int) {
        val some = LongArray(fresh) { gaps[((gapCount - fresh + it) % WINDOW).toInt()] }
        // So viele müssen es sein, damit es als gemessen gilt. Ein einzelner Hänger darunter ist nicht sein Tempo.
        val sorted = some.sorted()
        val each = (if (fresh > 2 && sorted[fresh - 1] > sorted[fresh - 2] * 5 / 2) sorted.dropLast(1) else sorted).average().toLong()
        val last = if (fresh >= MEASURE) some else some + LongArray(MEASURE.toInt() - fresh) { each }
        val before = costUs
        // Die schwere Szene zählt, nicht das, was er sonst braucht.
        usualCostUs = 0
        gapSumUs = last.sum()
        gapCount = last.size.toLong()
        longest = 0
        second = 0
        for ((i, gap) in last.withIndex()) {
            gaps[i] = gap
            if (gap > longest) {
                second = longest
                longest = gap
            } else second = maxOf(second, gap)
        }
        val now = costUs
        if (before <= 0 || now <= 0) return
        neededUs = neededUs * now / before
        busyUs = busyUs * now / before
        quietUs = quietUs * now / before
        everyUs = everyUs * now / before
        val done = minOf(finishedCount, fresh.toLong()).toInt()
        val lastDone = BooleanArray(last.size) { finished[((finishedCount - done + it % maxOf(1, done)) % WINDOW).toInt()] }
        for (i in last.indices) {
            busy[i] = last[i]
            busyNeeded[i] = lastDone[i]
            finished[i] = lastDone[i]
        }
        busyCount = gapCount
        finishedCount = gapCount
        meanBusyUs = last.average()
        meanCount = last.size
        bestSpeed = null
        learned = false
        spare = 0
        // Was noch in ihm steckt, dauert auch länger. Das ist kein Fehler der Vorhersage.
        biasUs = 0.0
        var due = lastOutUs
        for (fed in inside) {
            due += costOf(fed.needed, now)
            if (fed.dueUs != NONE) fed.dueUs = due
        }
        judge()
    }

    /** Der letzte Schlag ist vorbei. Waren es nur Bezugsbilder, zeigt er, wie lange eins davon dauert. */
    private fun noteNeeded() {
        if (strokeDone > 0 && strokeNeeded == strokeDone && strokePure) repeat(strokeDone) {
            val each = strokeUs / strokeDone
            if (!strokeWaited) {
                neededCount = minOf(neededCount + 1, NEEDED_WINDOW)
                // Ein Hänger zählt höchstens dreifach.
                neededUs += (minOf(each, if (neededCount > MEASURE) costUs * 3 else each) - neededUs) / neededCount
                easyNeededCount = 0
                easyNeededUs = 0
            } else if (!strokeHeld) {
                // Wartete er auf uns, ist der Abstand höchstens zu lang, nie zu kurz. Ist er im Mittel trotzdem kürzer, galten Bezugsbilder für zu teuer: Dann
                // sprang das Bild immer ein Schlüsselbild zu weit, und weil er danach wieder wartete, fiel das nie auf.
                easyNeededUs += each
                if (++easyNeededCount >= MEASURE) {
                    if (neededCount > 0) neededUs = minOf(neededUs, easyNeededUs.toDouble() / easyNeededCount)
                    easyNeededCount = 0
                    easyNeededUs = 0
                }
            }
        }
        // Brauchen sie weniger als gedacht, ist er auch ohne alles Entbehrliche schneller. [judge] misst nur, wenn er nicht wartet: Wer nach einer schweren Szene ständig
        // wartete, galt mit 110 % weiter für halb so schnell wie nötig, und jedes dritte Bild fiel weg.
        bestSpeed = bestSpeed?.let { maxOf(it, neededSpeed(neededShare()) ?: it) }
        strokeUs = 0
        strokeDone = 0
        strokeNeeded = 0
        strokePure = true
        strokeHeld = false
    }

    private fun learnError(due: Long, nowUs: Long, waiting: Boolean) {
        if (waiting) {
            // Der Decoder wartet auf uns: Seine Fehler sagen jetzt nichts. Aber zu spät kommt offenbar nichts – was von einem Hänger noch
            // in der Vorhersage steckt, verschwindet, sonst fielen weiter Bilder weg.
            if (biasUs > 0) biasUs -= biasUs / 8
        } else if (due != NONE) {
            val error = (nowUs - due - biasUs).coerceIn(-MAX_ERROR_US.toDouble(), MAX_ERROR_US.toDouble())
            biasUs += error / 8
            errorUs = kotlin.math.sqrt(errorUs * errorUs * 15 / 16 + error * error / 16)
        }
    }

    companion object {
        const val TARGET_US = 70_000L
        const val LEAST_US = 25_000L
        private const val NONE = Long.MIN_VALUE
        private const val WINDOW = 48
        private const val LONG_WINDOW = 200
        private const val NEEDED_WINDOW = 24L
        /** Ab so vielen gilt das Tempo mit Bezugsbildern allein. */
        private const val NEEDED_SURE = 12L
        /** So viele Bilder mit und ohne eins, das dabei erscheint, zeigen, was das Zeigen kostet, und über so viele wird gemittelt. */
        private const val SHOWN_SURE = 12L
        private const val SHOWN_WINDOW = 48L
        /** So lange nach seiner Zeit hält ein Bild, das erscheint, den Decoder auf. Erscheint so bald keins, rechnet er ungestört. */
        private const val APPEARS_US = 10_000L
        private const val SOON_US = 60_000L
        /** Eine halbe Bildgruppe am Stück: Nach einem Sprung steht ein langsamer nur, bis die ersten erscheinen. */
        private const val STOOD_LONG = 16
        /** Erst wenn sich beides so weit unterscheidet, lässt sich sagen, was eins kostet. */
        private const val SHOWS_APART = 0.3
        /** Nur wenn es ohne deutlich schneller geht, sonst ist es Zufall. */
        private const val SHOWING_COSTS = 0.85
        /** Nach so vielen Bildern mit vollen Plätzen bekommt er eine Stufe mehr, bis zu [STAGES]. Eins ohne zählt [SPARE_BACK]-fach zurück. */
        private const val SPARE = 12
        private const val STAGES = 4
        private const val SPARE_BACK = 2
        /** So viele Bilder müssen mindestens länger dauern, ohne die zwei längsten Schläge, und so viele sind es vom Anfang der schweren Szene an. */
        private const val SUDDEN = 5
        private const val FEW = 3
        /** So viele mittlere Fehler über dem bisherigen, und mindestens das [SLOWER]-fache. */
        private const val SURE = 3.5
        private const val SLOWER = 1.2
        /** Um so viel länger dauern dann mehr als die Hälfte. */
        private const val MOSTLY = 1.1
        /** Braucht er höchstens so viel der Zeit, kommt er leicht mit. */
        private const val EASILY = 0.7
        /** So ungleich (mittlere Abweichung zu Mittelwert) sind die Abstände nur, wenn er an mehreren zugleich arbeitet. */
        private const val UNEVEN = 0.6
        /** Um so viel mehr Arbeit macht ein Bezugsbild als ein anderes, im Vergleich zum Durchschnitt. */
        private const val DEARER = 0.6
        /** So viele mittlere Fehler Abstand sind kein Zufall mehr. */
        private const val CLEAR = 3
        /** So viele Bilder zeigen, wie viele davon entbehrlich sind. */
        private const val KINDS = 16
        /** Ist er selbst ohne alles Entbehrliche nur so schnell, fällt es immer weg. */
        private const val HOPELESS = 1.03
        /** Ist er selbst ohne alles Entbehrliche nur so schnell, genügen schon halb so viele Bilder wie sonst für das Urteil. */
        private const val CLEARLY = 0.5
        /** Ab so vielen Bildern gilt die Messung, mit Threads ab [THREADS_MEASURE]. */
        private const val MEASURE = 8L
        /** So viele Bilder am Rand des Gesehenen sind umsortiert ([spacingUs]). */
        private const val ENDS = 8
        private const val THREADS_MEASURE = 2L
        /** Nach so vielen vorsorglichen Sprüngen einmal keiner. */
        private const val CARE = 20
        /** So viele Bilder zeigen, wie viel Vorlauf ein Decoder halten kann. */
        private const val LEARN = 24
        /** Nach so vielen gemessenen zählt nicht mehr, wie lange er sonst braucht. */
        private const val ENOUGH_ALONE = 24
        /** Höchstens so viele Abstände zwischen fertigen Bildern sagen im Anlauf, ob er langsam ist, und so lange gelten sie. */
        private const val STARTS = 2
        private const val LATELY_US = 1_000_000L
        /** So viele Bilder lang kommt ein neuer Decoder erst in Gang, danach gilt sein Tempo: Auf dem Testgerät kosteten die ersten vier ein Vielfaches, dann drei nicht, und nach
         * dem ersten Ton noch einmal drei bis vier (40 Anläufe vom 01.01.). Zählten die mit, galt er für halb so schnell, wie er ist, und das Bild sprang 0,6 s weit zum nächsten
         * Schlüsselbild, während er gerade aufholte. */
        private const val WARM_UP = 13
        /** So viele Bilder nacheinander, und er ist gerade langsamer als sonst ([newlyUs]). */
        private const val NEWLY = 3
        /** Ab diesem Tempo (Prozent) kam er mit, oder fast: Was ihm dann fehlt, fällt nach acht Bildern weg, ohne dass die erste Sekunde darunter leidet. Mit 85 % litt sie
         * nach einem schweren Anfang noch in jedem vierzehnten Anlauf. */
        private const val USUAL_PART = 88L
        /** Erst ab diesem Tempo (Prozent) holt er einen Rückstand in absehbarer Zeit selbst wieder auf. */
        private const val CATCHES_UP = 104L
        /** Ein schweres Bild beim Anlaufen hält 90 bis 180 ms auf (gemessen), und eins muss danach noch pünktlich sein. Mit 180 ms blieben im Nachbau noch zu knappe Anläufe, mit 260
         * fehlten auch nach einem leichten Anfang Bilder. */
        private const val HARD_US = 220_000L
        /** So voll (Prozent) sollen die Plätze auf der Bildfläche bei einem bleiben, der nicht nachkommt. Mit 70 sind es bei stark schwankender Rechenzeit noch ein paar Bilder mehr,
         * bei gleichmäßiger aber weniger als ohne diese Regel: Er steht dann wieder, weil alle Plätze belegt sind. */
        private const val FILLED = 50
        /** Langsamer als Echtzeit ab 3 % (Prozent). */
        private const val SLOW_PART = 97L
        /** Größer ist kein Bild, sondern eine Pause (Decoder ohne Daten, Gerät stand). */
        private const val MAX_GAP_US = 250_000L
        /** Mehr daneben lag kein Decoder, sondern das Gerät stand. */
        private const val MAX_ERROR_US = 100_000L
        private const val MAX_INSIDE = 64
        private const val FEEDS = 128
        /** Warten so viele fertige auf ihre Zeit, ist er nicht zu langsam. */
        private const val READY = 3
        /** So viele Bilder stecken höchstens in einem Decoder, der nicht nachkommt: Er hat immer das nächste, und die Reihenfolge lässt sich herstellen. */
        private const val BRAKE = 6
        /** So viele Bilder, in denen jede Lage einer Pyramide vorkam. */
        private const val ENOUGH = 12
        /** So lange stockt einer höchstens, ohne dass ihm etwas fehlt. */
        private const val STUMBLE_US = 300_000L
        private const val STALL_US = 10_000L
        /** So viele fertige hält ein Decoder zurück, bis die Reihenfolge stimmt. */
        private const val HOLDS = 2
        /** Und wer ohne alles Entbehrliche so schnell ist, wird nur gebremst, wenn die fertigen Bilder knapp kommen. */
        private const val TIGHT = 1.4
        /** Gebremst wird erst unter diesem Tempo (Prozent): Knapp unter Echtzeit ist der Vorrat im Decoder noch zu schaffen. */
        private const val BRAKE_PART = 80L
        /** Länger wartet kein fertiges Bild (Schutz vor einer verstellten Uhr). */
        private const val MAX_HELD_US = 3_000_000L
        private const val BREAK_US = 1_000_000L
    }
}
