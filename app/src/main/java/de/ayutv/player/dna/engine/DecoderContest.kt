package de.ayutv.player.dna.engine

/**
 * Kommt der Decoder des Geräts dauernd nicht nach, steht das Bild immer wieder, bis es beim nächsten Schlüsselbild weitergeht, oder ein guter Teil der Bilder fehlt. Dann
 * darf der eigene zeigen, ob er mehr schafft: Wer mehr Bilder zeigt, bleibt.
 *
 * Gerätetests 01. und 02.01. (`bild3`): Der Decoder des Geräts zeigte 65 bis 111 von 250 Bildern, der eigene daneben gleichmäßig 107 bis 118. Ob das auch auf einem bestimmten
 * Stick so ist, sagt keine Liste, nur der Vergleich.
 *
 * Gerechnet wird in der Zeit des Films: Angehalten oder beim Puffern vergeht keine. Reine Logik. Der vorige Decoder kann noch einmal fragen, während der nächste schon läuft, daher synchronisiert.
 */
internal class DecoderContest {
    private class Mark(val filmUs: Long, val shown: Int, val gaps: Int)

    /** So viele Bilder je Sekunde zeigte der des Geräts, 0 = kein Vergleich. */
    @Volatile var deviceRate = 0.0
        private set
    /** Und der eigene, zuletzt gemessen. */
    var ownRate = 0.0
        private set
    /** Dabei zeigte er so gut wie alle Bilder: Mehr geht nicht, auch wenn der des Geräts sonst schneller ist. */
    var nearlyAll = false
        private set
    /** Der eigene hat schon gewonnen, jetzt oder früher. */
    private var proven = false
    /** So viele Messungen hintereinander zeigte er danach weniger als der des Geräts. */
    private var weak = 0
    /** So oft setzte der Ton dabei aus, je Sekunde. */
    private var deviceGaps = 0.0
    /** Wo der des Geräts zuletzt etwas auslassen musste, und wo zum Schlüsselbild gesprungen wurde. */
    private val skips = ArrayDeque<Mark>()
    private val jumps = ArrayDeque<Mark>()
    private var from: Mark? = null
    private var showingUs = NONE
    private var waitingUs = NONE
    /** Seit wann läuft der des Geräts, und wo war der Film zuletzt? */
    private var sinceUs = NONE
    private var lastUs = NONE
    /** Seit wann zeigt er etwas? Anders als [sinceUs] auch, wenn das Bild zwischendurch sekundenlang stand. */
    private var openedUs = NONE

    /** Neuer Strom. [deviceRate]: aus einem früheren Vergleich bekannt, gleich der eigene fängt an. */
    @Synchronized
    fun reset(deviceRate: Double = 0.0) {
        this.deviceRate = deviceRate
        ownRate = 0.0
        nearlyAll = false
        proven = deviceRate > 0
        weak = 0
        deviceGaps = 0.0
        interrupt()
    }

    /** Gespult, oder es kam nichts nach: Was bis hier gezählt ist, sagt nichts über den Decoder. */
    @Synchronized
    fun interrupt() {
        skips.clear()
        jumps.clear()
        from = null
        showingUs = NONE
        waitingUs = NONE
        sinceUs = NONE
        openedUs = NONE
    }

    /**
     * Von jedem Bild, das der Decoder des Geräts fertig hat. true = er läuft schon so lange, ohne dass [skipped] einen Grund für einen Vergleich sah: Diesmal kommt er nach.
     */
    @Synchronized
    fun keepsUp(filmUs: Long): Boolean {
        if (sinceUs == NONE || filmUs < lastUs || filmUs - lastUs > SEEK_US) sinceUs = filmUs
        lastUs = filmUs
        if (openedUs == NONE || filmUs < openedUs) openedUs = filmUs
        return filmUs - sinceUs >= KEEPS_UP_US
    }

    /**
     * Der Decoder des Geräts kam nicht nach: Ein Bild fiel weg, oder ([jump]) es geht erst beim nächsten Schlüsselbild weiter. [shown]: bis hier gezeigte Bilder, [gaps]: so
     * oft setzte der Ton aus, [intervalUs]: Abstand der Bilder im Strom. true = das geht dauernd so, jetzt ist der eigene dran.
     */
    @Synchronized
    fun skipped(filmUs: Long, shown: Int, gaps: Int, intervalUs: Long, jump: Boolean): Boolean {
        // Gerade geöffnet: Die ersten Bilder dauern auch bei ihm ein Vielfaches, wie beim eigenen ([own]). Ohne das zählte nur sein
        // schlechtester Moment: abgelöst mit 11 Bildern je Sekunde, und mit der Zahl verglich sich dann der eigene (Rundgang 02.01., 3,7 s nach dem Öffnen).
        if (openedUs == NONE || filmUs - openedUs < SETTLE_US) return false
        val now = Mark(filmUs, shown, gaps)
        for (marks in listOf(skips, jumps)) {
            // Gespult, oder ein neuer Zähler.
            if (marks.isNotEmpty() && marks.last().let { filmUs < it.filmUs || shown < it.shown }) marks.clear()
            while (marks.isNotEmpty() && filmUs - marks.first().filmUs > WITHIN_US) marks.removeFirst()
        }
        skips.noteApart(now)
        val often = jump && jumps.noteApart(now) && jumps.size >= JUMPS
        val first = if (often) jumps.first() else skips.first()
        val tookUs = filmUs - first.filmUs
        if (!often && tookUs < LONG_US) return false
        val rate = (shown - first.shown).coerceAtLeast(1) * 1e6 / tookUs
        if (!often && (intervalUs <= 0 || rate > ENOUGH * 1e6 / intervalUs)) return false
        deviceRate = rate
        deviceGaps = (gaps - first.gaps).coerceAtLeast(0) * 1e6 / tookUs
        interrupt()
        return true
    }

    /** Mehrere kurz nacheinander sind derselbe Hänger. */
    private fun ArrayDeque<Mark>.noteApart(now: Mark): Boolean = (isEmpty() || now.filmUs - last().filmUs >= APART_US).also { if (it) addLast(now) }

    /**
     * Der eigene läuft. [intervalUs]: Abstand der Bilder im Strom, soweit bekannt, [showing]: Sein erstes ist schon zu sehen.
     * true = er zeigt mehr, false = der des Geräts war besser, null = noch nicht zu sagen.
     *
     * Hat er einmal gewonnen, bleibt er, solange er nicht weniger zeigt als der des Geräts: Auch der Weg zurück kostet ein Stocken. Bis zum 02.01. musste er in jeder Messung um ein
     * Fünftel besser sein und wurde mit 17 statt 15 Bildern je Sekunde abgelöst (`bild3`, c2be843). Eine einzelne schwache Messung ist meist eine schwere Szene.
     */
    @Synchronized
    fun own(filmUs: Long, shown: Int, gaps: Int, intervalUs: Long, showing: Boolean): Boolean? {
        if (deviceRate <= 0) return null
        if (!showing) {
            if (waitingUs == NONE || filmUs < waitingUs) waitingUs = filmUs
            return if (filmUs - waitingUs > FIRST_US) false else null
        }
        if (showingUs == NONE || filmUs < showingUs) {
            showingUs = filmUs
            from = null
        }
        // Gerade geöffnet braucht er für die ersten Bilder ein Vielfaches seiner Zeit.
        if (filmUs - showingUs < SETTLE_US) return null
        val start = from ?: Mark(filmUs, shown, gaps).also { from = it }
        val tookUs = filmUs - start.filmUs
        if (tookUs < MEASURE_US) return null
        from = Mark(filmUs, shown, gaps)
        ownRate = (shown - start.shown) * 1e6 / tookUs
        // Ein stockender Ton ist schlimmer als ein paar Bilder weniger.
        if ((gaps - start.gaps) * 1e6 / tookUs > deviceGaps + GAPS) return false
        nearlyAll = intervalUs > 0 && ownRate >= NEARLY_ALL * 1e6 / intervalUs
        if (nearlyAll || ownRate >= deviceRate * if (proven) 1.0 else BETTER) {
            proven = true
            weak = 0
            return true
        }
        return if (proven && ++weak < WEAK) null else false
    }

    internal companion object {
        private const val NONE = Long.MIN_VALUE
        /** So viele Sprünge in so kurzer Zeit: Er kommt nicht nur einmal kurz nicht nach. */
        const val JUMPS = 4
        const val WITHIN_US = 8_000_000L
        const val APART_US = 250_000L
        /** Oder so lange weniger als dieser Teil der Bilder. */
        const val LONG_US = 6_000_000L
        const val ENOUGH = 0.75
        /** So lange hat der eigene für sein erstes Bild. */
        const val FIRST_US = 5_000_000L
        const val SETTLE_US = 1_000_000L
        const val MEASURE_US = 4_000_000L
        /** Um so viel besser muss er sein, damit sich der Wechsel lohnt. */
        const val BETTER = 1.2
        const val NEARLY_ALL = 0.9
        const val WEAK = 2
        /** So viele Aussetzer je Sekunde mehr sind noch Zufall. */
        private const val GAPS = 0.3
        /** Länger als jeder Anlass für einen Vergleich braucht. */
        const val KEEPS_UP_US = 20_000_000L
        private const val SEEK_US = 2_000_000L
    }
}

/**
 * Die Ergebnisse von [DecoderContest] je Art Bild ([kind]): So viele Bilder je Sekunde zeigte der des Geräts, wenn der eigene mehr schaffte, 0 = der des Geräts blieb. Sie gelten
 * eine Woche: Jeder neue Vergleich kostet ein paar Sekunden schlechtes Bild, aber vielleicht war das Gerät damals nur beschäftigt.
 *
 * Zeigte auch der eigene nicht alle Bilder, zählt erst, wenn er zweimal hintereinander gewinnt. Beide werden nacheinander gemessen: War das Gerät nur beim ersten gerade
 * beschäftigt, gewann der eigene mit 23 zu 16 Bildern je Sekunde, und danach fing bei jedem Sender er an, mit 21 statt 30 (Gerätetest 02.01., Rundgang).
 */
internal class ContestResults(private val load: () -> Collection<String>?, private val save: (Set<String>) -> Unit, private val now: () -> Long = System::currentTimeMillis) {
    private class Result(val rate: Double, val at: Long, val sure: Boolean)

    private val known: MutableMap<String, Result> by lazy {
        java.util.concurrent.ConcurrentHashMap<String, Result>().also { map ->
            runCatching { load() }.getOrNull()?.forEach { entry ->
                val (kind, rate, at, sure) = entry.split('@').takeIf { it.size == 4 } ?: return@forEach
                map[kind] = Result(rate.toDoubleOrNull() ?: return@forEach, at.toLongOrNull() ?: return@forEach, sure == SURE)
            }
        }
    }

    private fun valid(kind: String): Result? = known[kind]?.takeIf { now() - it.at in 0 until VALID_MS }

    /** null = noch nicht verglichen, noch nicht sicher, oder es ist zu lange her. */
    operator fun get(kind: String): Double? = valid(kind)?.takeIf { it.sure }?.rate

    /** Der eigene gewann bisher nur einmal: Der des Geräts fängt noch einmal an. */
    fun inDoubt(kind: String): Boolean = valid(kind)?.sure == false

    /** Der des Geräts blieb mit [rate] Bildern je Sekunde hinter dem eigenen, 0 = der eigene war nicht besser. [nearlyAll]: Der eigene zeigte so gut wie alle. */
    fun note(kind: String, rate: Double, nearlyAll: Boolean) {
        val before = valid(kind)?.takeIf { !it.sure && rate > 0 }
        known[kind] = Result(maxOf(rate, before?.rate ?: 0.0), now(), rate <= 0 || nearlyAll || before != null)
        keep()
    }

    /** Was von dieser Art bekannt ist, stimmt nicht (mehr): Der des Geräts kam ohne Vergleich nach, oder der eigene schaffte weniger als er. */
    fun forget(kind: String) {
        if (known.remove(kind) != null) keep()
    }

    fun clear() {
        known.clear()
        keep()
    }

    private fun keep() {
        runCatching { save(known.entries.mapTo(HashSet()) { "${it.key}@${it.value.rate}@${it.value.at}@${if (it.value.sure) SURE else "?"}" }) }
    }

    companion object {
        const val VALID_MS = 7L * 24 * 3_600_000
        private const val SURE = "!"

        /** Art Bild, für die ein Vergleich gilt. [timesUs]: die Zeiten der ersten Bilder in beliebiger Reihenfolge, daraus ergibt sich, wie viele es je Sekunde sind. */
        fun kind(cfg: VideoConfig, timesUs: List<Long>): String {
            val betweenUs = timesUs.sorted().zipWithNext { a, b -> b - a }.filter { it > 1_000 }.minOrNull() ?: 0L
            return "${cfg.mime}/${cfg.width}x${cfg.height}${if (cfg.interlaced) "i" else ""}/${if (betweenUs in 1 until InterlaceFlow.DOUBLE_BELOW_US) "schnell" else "normal"}"
        }
    }
}
