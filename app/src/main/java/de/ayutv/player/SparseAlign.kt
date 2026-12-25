package de.ayutv.player

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * Geladene Untertitel an ganz wenigen Einblendungen des Films ausrichten: Viele Filme haben nur eine Spur für fremdsprachige Stellen
 * oder Schilder, oft keine zehn Zeilen. Zum Abstimmen wie in [SubtitleSync] sind das zu wenige; bis 0.74.8 zählte dann allein der Ton.
 *
 * Hier wird für jede mögliche Lage (Versatz und Bildrate) gerechnet, wie viel wahrscheinlicher die Einblendungen sind, wenn sie
 * stimmt, als wenn die Datei nur zufällig dort Zeilen hat. Beginn UND Dauer zählen: Dass eine Zeile zufällig auf 50 ms genau
 * passt, ist selten, dass sie dazu gleich lang steht, noch viel seltener. Der Ton ([SpeechSync.voiceScores]) zählt im selben Maß dazu –
 * reichen die Einblendungen allein nicht, genügt schon wenig Gespräch. Übernommen wird nur, was praktisch sicher ist.
 */
class SparseAlign(references: List<Shown>, cues: List<Pair<Long, Long>>) {
    /** Einblendung der Spur: Beginn und Dauer (0 = unbekannt), ms Filmzeit. */
    data class Shown(val start: Long, val duration: Long = 0L)

    /** [matched] von [references] Einblendungen haben in der Datei eine Zeile; [doubt]: Wahrscheinlichkeit, dass die Lage falsch ist. */
    class Fit(val timing: SubtitleTiming, val matched: Int, val references: Int, val doubt: Double)

    private val refs = references.sortedBy { it.start }.let { all ->
        // Viele Schilder: Gleichmäßig verteilte genügen, die Rechenzeit wächst mit jeder.
        if (all.size <= MAX_REFERENCES) all else List(MAX_REFERENCES) { all[(it.toLong() * all.size / MAX_REFERENCES).toInt()] }
    }
    private val cues = cues.filter { it.second > it.first }.sortedBy { it.first }

    /** Je Bildrate: um wie viel wahrscheinlicher (natürlicher Logarithmus) die Einblendungen mit dem Versatz sind als aus Zufall. */
    private val evidence: List<FloatArray> = if (refs.size < MIN_REFERENCES || this.cues.size < MIN_CUES) emptyList() else {
        // Wie dicht stehen die Zeilen rund um jede Zeile? In einem Gespräch trifft man leicht zufällig eine.
        val density = FloatArray(this.cues.size)
        val whole = this.cues.size.toFloat() / (this.cues.last().first - this.cues.first().first).coerceAtLeast(1)
        var from = 0
        var to = 0
        for (i in this.cues.indices) {
            while (this.cues[from].first < this.cues[i].first - AROUND_MS) from++
            while (to < this.cues.size && this.cues[to].first <= this.cues[i].first + AROUND_MS) to++
            density[i] = max(whole, (to - from).toFloat() / (2 * AROUND_MS))
        }
        SpeechSync.RATIOS.map { evidence(it, density) }
    }

    /**
     * Zwei Arten von Dateien: aus derselben Quelle wie die Spur des Films (Zeiten auf wenige Hundertstel gleich) oder von jemand anderem
     * getippt (einige Zehntel daneben, andere Dauer). Und nicht jede Einblendung muss in der Datei stehen – Schilder fehlen oft.
     */
    private fun evidence(ratio: Double, density: FloatArray): FloatArray {
        val same = Array(MISSING.size) { FloatArray(CELLS) }
        val other = Array(MISSING.size) { FloatArray(CELLS) }
        val nearSame = FloatArray(CELLS)
        val nearOther = FloatArray(CELLS)
        val lengths = FloatArray(cues.size) { ((cues[it].second - cues[it].first) * ratio).toFloat() }
        for (ref in refs) {
            nearSame.fill(0f)
            nearOther.fill(0f)
            // Wie oft kommt diese Dauer in der Datei überhaupt vor?
            val usual = if (ref.duration <= 0) 0f else {
                var sum = 0f
                for (length in lengths) sum += bell(length - ref.duration, 200f)
                sum / lengths.size + 1e-5f
            }
            var i = lowerBound(((ref.start - WINDOW_MS) / ratio).toLong())
            while (i < cues.size) {
                val offset = ref.start - (cues[i].first * ratio).toLong()
                if (offset < -WINDOW_MS) break
                val off = lengths[i] - ref.duration
                deposit(nearSame, offset, SAME_MS, (if (usual == 0f) 1f else (0.85f * bell(off, 60f) + 0.15f * usual) / usual) / density[i])
                deposit(nearOther, offset, OTHER_MS, (if (usual == 0f) 1f else (0.7f * bell(off, 500f) + 0.3f * usual) / usual) / density[i])
                i++
            }
            for (m in MISSING.indices) {
                val missing = MISSING[m]
                val base = ln(missing)
                val s = same[m]
                val o = other[m]
                for (c in 0 until CELLS) {
                    s[c] += if (nearSame[c] == 0f) base else ln(missing + (1 - missing) * nearSame[c])
                    o[c] += if (nearOther[c] == 0f) base else ln(missing + (1 - missing) * nearOther[c])
                }
            }
        }
        // Alle Annahmen gleich wahrscheinlich: Mittelwert.
        val sums = same.toList() + other.toList()
        return FloatArray(CELLS) { c ->
            val top = sums.maxOf { it[c] }
            var sum = 0f
            for (s in sums) sum += exp(s[c] - top)
            top + ln(sum / sums.size)
        }
    }

    /** false: zu wenige Einblendungen oder Zeilen, [fit] findet nie etwas. */
    val usable: Boolean get() = evidence.isNotEmpty()

    private fun deposit(cells: FloatArray, offset: Long, width: Float, weight: Float) {
        val center = (offset + WINDOW_MS).toFloat() / CELL_MS
        val reach = 3.5f * width / CELL_MS
        for (c in max(0, (center - reach).toInt())..min(CELLS - 1, (center + reach).toInt())) cells[c] += weight * bell((c - center) * CELL_MS, width)
    }

    /**
     * Die Lage, wenn sie praktisch sicher ist, sonst null. [voice]: Bewertung des bisher gehörten Tons ([SpeechSync.voiceScores]),
     * [positionMs]: Stelle im Film, an der sie vor allem stimmen muss.
     */
    fun fit(positionMs: Long, voice: Map<Double, FloatArray>? = null): Fit? {
        if (evidence.isEmpty()) return null
        val ratios = SpeechSync.RATIOS
        val sums = evidence.mapIndexed { r, cells ->
            val heard = voice?.get(ratios[r])
            FloatArray(CELLS) { c -> cells[c] + PRIOR[r][c] + (if (heard == null) 0f else heardEvidence(heard, c)) }
        }
        var ratio = 0
        var cell = 0
        for (r in sums.indices) for (c in 0 until CELLS) if (sums[r][c] > sums[ratio][cell]) { ratio = r; cell = c }
        val top = sums[ratio][cell]
        val timing = SubtitleTiming(ratios[ratio], offset(cell))
        // Dieselbe Lage heißt: im ganzen Bereich der Einblendungen und an der Stelle, die gerade läuft, praktisch gleich.
        val spots = longArrayOf(refs.first().start, refs.last().start, positionMs)
        var same = 0.0
        var all = exp((ln(NO_FIT) - top).toDouble())
        for (r in sums.indices) {
            val drift = LongArray(spots.size) { ((timing.toSubtitle(spots[it]) * ratios[r]) - spots[it]).toLong() }
            for (c in 0 until CELLS) {
                val share = exp((sums[r][c] - top).toDouble())
                if (share < 1e-12) continue
                all += share
                val o = offset(c)
                if (abs(drift[0] + o) <= SAME_PLACE_MS && abs(drift[1] + o) <= SAME_PLACE_MS && abs(drift[2] + o) <= SAME_HERE_MS) same += share
            }
        }
        val doubt = 1 - same / all
        if (doubt > MAX_DOUBT) return null
        return refine(timing, doubt)
    }

    /** Genauer: der mittlere Versatz der Einblendungen, die wirklich eine Zeile haben. */
    private fun refine(timing: SubtitleTiming, doubt: Double): Fit? {
        val offs = refs.mapNotNull { ref ->
            val want = timing.toSubtitle(ref.start)
            val i = lowerBound(want)
            listOfNotNull(cues.getOrNull(i - 1), cues.getOrNull(i)).map { ref.start - (it.first * timing.ratio).toLong() }
                .minByOrNull { abs(it - timing.offsetMs) }?.takeIf { abs(it - timing.offsetMs) <= MATCH_MS }
        }.sorted()
        if (offs.size < MIN_REFERENCES) return null
        return Fit(SubtitleTiming(timing.ratio, offs[offs.size / 2]), offs.size, refs.size, doubt)
    }

    /**
     * Wie viel sicherer macht der Ton den Versatz der Zelle [c]? Liegt eine Lage z-mal über dem Rauschen, ist das so viel wert wie
     * exp(μz − μ²/2), wenn die richtige im Mittel bei μ liegt; μ ist nicht bekannt (Musik, wenig Gespräch), also gemittelt.
     */
    private fun heardEvidence(scores: FloatArray, c: Int): Float {
        val k = scores.size / 2 + Math.round(offset(c).toFloat() / SpeechSync.STEP_MS)
        if (k < 1 || k >= scores.size - 1) return 0f
        val z = max(scores[k], max(scores[k - 1], scores[k + 1])).coerceIn(-4f, 9f)
        return HEARD[((z + 4f) * 10f).toInt()]
    }

    private fun lowerBound(value: Long): Int {
        var lo = 0
        var hi = cues.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (cues[mid].first < value) lo = mid + 1 else hi = mid
        }
        return lo
    }

    companion object {
        const val MIN_REFERENCES = 2
        private const val MIN_CUES = 20
        private const val MAX_REFERENCES = 60
        private const val WINDOW_MS = 180_000L
        private const val CELL_MS = 50L
        private const val CELLS = (2 * WINDOW_MS / CELL_MS).toInt() + 1
        private const val AROUND_MS = 15_000L
        private const val SAME_MS = 50f
        private const val OTHER_MS = 250f
        private const val MATCH_MS = 600L
        private val MISSING = floatArrayOf(0.1f, 0.35f, 0.75f)
        /** So wahrscheinlich gehört die Datei von vornherein nicht zum Film (oder liegt weiter weg). */
        private const val NO_FIT = 0.3f
        private const val MAX_DOUBT = 0.001
        private const val SAME_PLACE_MS = 600L
        private const val SAME_HERE_MS = 3_000L

        /** Näher beieinander zeigen zwei Spuren dieselbe Stelle des Films: Das ist nur ein Hinweis, nicht zwei. */
        private const val SAME_SPOT_MS = 1_500L

        /** Einblendungen mehrerer Spuren zusammen, die größte zuerst; jede Stelle des Films zählt nur einmal. */
        fun merge(tracks: List<List<Shown>>): List<Shown> {
            val spots = java.util.TreeMap<Long, Shown>()
            for (track in tracks.sortedByDescending { it.size }) {
                val taken = java.util.TreeSet(spots.keys)
                for (shown in track) {
                    val near = taken.floor(shown.start + SAME_SPOT_MS)
                    if (near == null || near < shown.start - SAME_SPOT_MS) spots[shown.start] = shown
                }
            }
            return spots.values.toList()
        }

        private fun offset(cell: Int): Long = cell * CELL_MS - WINDOW_MS

        /** Glockenkurve (Dichte) um 0. */
        private fun bell(x: Float, width: Float): Float = 0.39894f / width * exp(-0.5f * (x / width) * (x / width))

        /** Von vornherein: meist gleiche Bildrate und nur Sekunden daneben. Je Bildrate und Zelle (Logarithmus). */
        private val PRIOR: List<FloatArray> by lazy {
            val rates = floatArrayOf(0.80f, 0.05f, 0.07f, 0.02f, 0.02f, 0.02f, 0.02f)
            rates.map { rate ->
                FloatArray(CELLS) { c ->
                    val off = abs(offset(c)).toFloat()
                    val density = (if (off <= 1_000) 0.25f / 2_000 else 0f) + 0.5f * exp(-off / 8_000f) / 16_000f + 0.25f / (2 * WINDOW_MS)
                    ln(rate * density * CELL_MS)
                }
            }
        }

        /** [heardEvidence] für z = −4 … 9 in Zehnteln; gedämpft, denn echtes Rauschen hat höhere Spitzen als das gerechnete. */
        private val HEARD = FloatArray(131) { i ->
            val z = i / 10f - 4f
            var sum = 0.2
            for (m in 1..8) sum += 0.1 * exp((m * z - m * m / 2f).toDouble())
            0.7f * ln(sum).toFloat()
        }
    }
}
