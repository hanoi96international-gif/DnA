package de.ayutv.player.dna.engine

import kotlin.math.pow

/**
 * Farben eines Bildes in Dolby Vision Profil 5: was der Dolby-Vision-Decoder sonst selbst macht, damit ein normaler HEVC-Decoder
 * reicht. Das Bild ist dort in IPT gespeichert (Helligkeit und zwei Farbachsen, voller Wertebereich); die Angaben zum Zurückrechnen
 * stehen bei jedem Bild im RPU. Weg: Bild → Kurven → Matrix [ycc] → PQ in Licht → Matrix [rgb] → Licht in BT.2020.
 * Gerechnet wird im Shader ([DvShader]), unter Windows ohne Grafikkarte auf dem Prozessor; [linear] ist dieselbe Rechnung zum Prüfen.
 */
class DvColor internal constructor(
    /** Helligkeit: acht Abschnitte zu je vier Werten (c0, c1, c2, Beginn); Wert = c0 + c1·x + c2·x². Unbenutzte beginnen bei 2. */
    val luma: FloatArray,
    /**
     * Die beiden Farbachsen: je acht Abschnitte zu je sechs Vierergruppen. Für jede Potenz (1–3) die Anteile von y, u, v und
     * yu, yv, uv, yuv. An den freien vierten Stellen: Festwert (Gruppe 0) und Beginn des Abschnitts (Gruppe 2).
     */
    val chroma: FloatArray,
    /** Erlaubter Bereich nach den Kurven, je Achse. */
    val low: FloatArray,
    val high: FloatArray,
    /** IPT → LMS (PQ), zeilenweise, und was vorher abzuziehen ist. */
    val ycc: FloatArray,
    val offset: FloatArray,
    /** LMS (Licht) → RGB BT.2020 (Licht, 1 = 10 000 Nits), zeilenweise. */
    val rgb: FloatArray,
    /** Hellste Stelle der Szene (Nits), sonst die des Bildschirms, auf dem der Film entstand. */
    val peakNits: Float,
) {
    /** Kurven: Bildwerte (0–1, Codewert ÷ Höchstwert) in die eigentlichen IPT-Werte. */
    fun reshape(y: Float, u: Float, v: Float): FloatArray {
        val s = floatArrayOf(y.coerceIn(0f, 1f), u.coerceIn(0f, 1f), v.coerceIn(0f, 1f))
        val out = FloatArray(3)
        val piece = (PIECES - 1 downTo 1).firstOrNull { s[0] >= luma[it * 4 + 3] } ?: 0
        out[0] = luma[piece * 4] + (luma[piece * 4 + 1] + luma[piece * 4 + 2] * s[0]) * s[0]
        val cross = floatArrayOf(s[0] * s[1], s[0] * s[2], s[1] * s[2], s[0] * s[1] * s[2])
        for (c in 0..1) {
            val at = chromaAt(c, s[c + 1])
            var sum = chroma[at + 3]
            for (order in 0..2) {
                for (k in 0..2) sum += chroma[at + order * 8 + k] * s[k].pow(order + 1)
                for (k in 0..3) sum += chroma[at + order * 8 + 4 + k] * cross[k].pow(order + 1)
            }
            out[c + 1] = sum
        }
        return FloatArray(3) { out[it].coerceIn(low[it], high[it]) }
    }

    /** Wo in [chroma] die Werte der Farbachse [axis] (0, 1) für den Bildwert [value] stehen. */
    fun chromaAt(axis: Int, value: Float): Int {
        val base = axis * PIECES * GROUPS * 4
        return base + ((PIECES - 1 downTo 1).firstOrNull { value >= chroma[base + it * GROUPS * 4 + PIVOT_AT] } ?: 0) * GROUPS * 4
    }

    /** Bildwerte (0–1) → Licht in BT.2020 (1 = 10 000 Nits). */
    fun linear(y: Float, u: Float, v: Float): FloatArray {
        val ipt = reshape(y, u, v)
        val lms = FloatArray(3) { row ->
            pqToLight((0..2).sumOf { (ycc[row * 3 + it] * (ipt[it] - offset[it])).toDouble() }.toFloat())
        }
        return FloatArray(3) { row -> (0..2).sumOf { (rgb[row * 3 + it] * lms[it]).toDouble() }.toFloat() }
    }

    companion object {
        const val PIECES = 8
        const val GROUPS = 6
        private const val PIVOT_AT = 11

        /** LMS (Hunt-Pointer-Estevez) → RGB in BT.2020, fest für Dolby Vision (wie libplacebo). */
        private val LMS_TO_RGB = doubleArrayOf(
            3.06441879, -2.16597676, 0.10155818,
            -0.65612108, 1.78554118, -0.12943749,
            0.01736321, -0.04725154, 1.03004253,
        )

        /** Übliche Matrizen in Profil 5 – für Bilder, deren RPU sie nicht nennt. */
        private val YCC_DEFAULT = doubleArrayOf(8192.0, 799.0, 1681.0, 8192.0, -933.0, 1091.0, 8192.0, 267.0, -5545.0).map { it / 8192 }.toDoubleArray()
        private val OFFSET_DEFAULT = doubleArrayOf(0.0, 0.5, 0.5)
        private val LMS_DEFAULT = doubleArrayOf(17081.0, -349.0, -349.0, -349.0, 17081.0, -349.0, -349.0, -349.0, 17081.0).map { it / 16384 }.toDoubleArray()

        /** Ohne Kurven, mit den üblichen Matrizen: gilt, bis das erste RPU gelesen ist. */
        val DEFAULT: DvColor = of(null, null, 1000f)

        internal class Mapping(val pivots: Array<FloatArray>, val curves: Array<Array<Curve>>)

        /** Ein Abschnitt: [mmr] = null heißt Polynom ([poly]). */
        internal class Curve(val poly: DoubleArray, val constant: Double = 0.0, val mmr: Array<DoubleArray>? = null)

        internal class Matrices(val ycc: DoubleArray, val offset: DoubleArray, val lms: DoubleArray)

        internal fun of(mapping: Mapping?, matrices: Matrices?, peakNits: Float): DvColor {
            val luma = FloatArray(PIECES * 4)
            val chroma = FloatArray(2 * PIECES * GROUPS * 4)
            val low = FloatArray(3)
            val high = FloatArray(3) { 1f }
            for (i in 1 until PIECES) {
                luma[i * 4 + 3] = UNUSED
                for (c in 0..1) chroma[(c * PIECES + i) * GROUPS * 4 + PIVOT_AT] = UNUSED
            }
            // Ohne Kurven bleibt alles, wie es ist.
            luma[1] = 1f
            for (c in 0..1) chroma[c * PIECES * GROUPS * 4 + c + 1] = 1f
            mapping?.let { m ->
                for (c in 0..2) {
                    low[c] = m.pivots[c].first()
                    high[c] = m.pivots[c].last()
                    m.curves[c].forEachIndexed { i, curve ->
                        val begin = if (i == 0) 0f else m.pivots[c][i]
                        if (c == 0) {
                            // Für die Helligkeit sieht Dolby nur Polynome vor; käme doch die andere Art, zählt ihr eigener Anteil.
                            val p = curve.mmr?.let { doubleArrayOf(curve.constant, it[0][0], it.getOrNull(1)?.get(0) ?: 0.0) } ?: curve.poly
                            for (k in 0..2) luma[i * 4 + k] = p[k].toFloat()
                            luma[i * 4 + 3] = begin
                        } else {
                            val at = ((c - 1) * PIECES + i) * GROUPS * 4
                            chroma.fill(0f, at, at + GROUPS * 4)
                            val mmr = curve.mmr
                            if (mmr == null) {
                                chroma[at + 3] = curve.poly[0].toFloat()
                                chroma[at + c] = curve.poly[1].toFloat()
                                chroma[at + 8 + c] = curve.poly[2].toFloat()
                            } else {
                                chroma[at + 3] = curve.constant.toFloat()
                                mmr.forEachIndexed { order, weights ->
                                    for (k in 0..2) chroma[at + order * 8 + k] = weights[k].toFloat()
                                    for (k in 0..3) chroma[at + order * 8 + 4 + k] = weights[3 + k].toFloat()
                                }
                            }
                            chroma[at + PIVOT_AT] = begin
                        }
                    }
                }
            }
            val ycc = matrices?.ycc ?: YCC_DEFAULT
            val offset = matrices?.offset ?: OFFSET_DEFAULT
            val lms = matrices?.lms ?: LMS_DEFAULT
            val rgb = FloatArray(9) { i -> (0..2).sumOf { LMS_TO_RGB[i / 3 * 3 + it] * lms[it * 3 + i % 3] }.toFloat() }
            return DvColor(luma, chroma, low, high, FloatArray(9) { ycc[it].toFloat() },
                // Die Mitte ist Codewert 512 von 1023, also etwas über 0,5.
                FloatArray(3) { (offset[it] * 1024 / 1023).toFloat() }, rgb, peakNits)
        }

        private const val UNUSED = 2f

        /** PQ (SMPTE ST 2084) → Licht, 1 = 10 000 Nits. */
        internal fun pqToLight(e: Float): Float {
            val p = e.coerceAtLeast(0f).toDouble().pow(1 / 78.84375)
            return ((p - 0.8359375).coerceAtLeast(0.0) / (18.8515625 - 18.6875 * p)).pow(1 / 0.1593017578125).toFloat()
        }
    }
}

/**
 * Liest die RPUs eines Stroms (Profil 5) in der Reihenfolge, in der die Bilder in den Decoder gehen: Ein RPU darf auf die Kurven und
 * Matrizen eines früheren verweisen. Nicht threadsicher.
 */
class DvColorReader {
    private var header: Header? = null
    private val mappings = HashMap<Int, DvColor.Companion.Mapping>()
    private var lastMapping: DvColor.Companion.Mapping? = null
    private val matrices = HashMap<Int, DvColor.Companion.Matrices>()
    private var lastMatrices: DvColor.Companion.Matrices? = null
    private var sourcePeak = 1000f

    private class Header(val coefficientType: Int, val log2Denom: Int, val blBits: Int, val hasNlq: Boolean, val compressedDm: Boolean)

    /** Farben des Bildes [annexB]; null, wenn es kein lesbares RPU hat (dann gelten die des Bildes davor weiter). */
    fun read(annexB: ByteArray): DvColor? = runCatching { DolbyVision.rpuPayload(annexB)?.let(::readRpu) }.getOrNull()

    /** [rpu]: ohne NAL-Kopf und ohne Emulationsschutz, ab dem Präfix 0x19. */
    internal fun readRpu(rpu: ByteArray): DvColor? {
        val r = DolbyVision.Bits(rpu)
        if (r.u(8) != 0x19 || r.u(6) != 2) return null
        val format = r.u(11)
        r.u(8) // vdr_rpu_profile, vdr_rpu_level
        if (r.u(1) == 1) header = readHeader(r, format)
        val h = header ?: return null
        val hasDm = r.u(1) == 1
        val mapping = if (r.u(1) == 1) mappings[r.ue()] ?: lastMapping
        else {
            val id = r.ue()
            readMapping(r, h).also { if (it != null) mappings[id] = it }
        }
        // Unbekannte Art Kurve: Der Rest lässt sich dann auch nicht mehr lesen – mit den letzten Werten weiter.
        if (mapping == null) return null
        lastMapping = mapping
        var peak = sourcePeak
        if (hasDm) readDm(r, h)?.let { peak = it }
        return DvColor.of(mapping, lastMatrices, peak)
    }

    private fun readHeader(r: DolbyVision.Bits, format: Int): Header {
        r.u(1) // chroma_resampling_explicit_filter_flag
        val type = r.u(2)
        val denom = if (type == 0) r.ue() else 32
        require(type <= 1 && (type == 1 || denom in 1..31))
        r.u(3) // vdr_rpu_normalized_idc, bl_video_full_range_flag
        if (format and 0x700 != 0) return Header(type, denom, 10, hasNlq = false, compressedDm = false)
        val blBits = r.ue() + 8
        r.ue() // el_bit_depth_minus8
        r.ue() // vdr_bit_depth_minus8
        require(blBits in 8..16)
        r.u(1) // spatial_resampling_filter_flag
        val compressed = r.u(3) == 1 // reserved_zero_3bits: 1 = verkürzte Farbangaben
        r.u(1) // el_spatial_resampling_filter_flag
        val noResidual = r.u(1) == 1
        return Header(type, denom, blBits, hasNlq = !noResidual, compressedDm = compressed)
    }

    private fun readMapping(r: DolbyVision.Bits, h: Header): DvColor.Companion.Mapping? {
        r.ue() // mapping_color_space
        r.ue() // mapping_chroma_format_idc
        val top = ((1 shl h.blBits) - 1).toFloat()
        val pivots = Array(3) {
            val count = r.ue() + 2
            require(count <= DvColor.PIECES + 1)
            var pivot = 0
            FloatArray(count) {
                pivot += r.u(h.blBits)
                pivot / top
            }
        }
        if (h.hasNlq) {
            r.u(3)
            repeat(2) { r.u(h.blBits) }
        }
        r.ue() // num_x_partitions_minus1
        r.ue() // num_y_partitions_minus1
        val curves = Array(3) { c ->
            Array(pivots[c].size - 1) {
                when (r.ue()) {
                    0 -> {
                        val order = r.ue() + 1
                        require(order <= 2)
                        if (order == 1 && r.u(1) == 1) return null // linear_interp_flag: nirgends in Gebrauch
                        val poly = DoubleArray(3)
                        for (k in 0..order) poly[k] = coefficient(r, h)
                        DvColor.Companion.Curve(poly)
                    }
                    1 -> {
                        val order = r.u(2) + 1
                        require(order <= 3)
                        DvColor.Companion.Curve(DoubleArray(3), coefficient(r, h), Array(order) { DoubleArray(7) { coefficient(r, h) } })
                    }
                    else -> return null
                }
            }
        }
        return DvColor.Companion.Mapping(pivots, curves)
    }

    private fun coefficient(r: DolbyVision.Bits, h: Header): Double =
        if (h.coefficientType == 1) java.lang.Float.intBitsToFloat(r.u(32)).toDouble()
        else {
            val whole = r.se()
            whole + r.u(h.log2Denom).toDouble() / (1L shl h.log2Denom)
        }

    /** Matrizen und Helligkeit; Ergebnis: Spitzenhelligkeit der Szene in Nits, null = nicht genannt. */
    private fun readDm(r: DolbyVision.Bits, h: Header): Float? {
        r.ue() // affected_dm_metadata_id
        val id = r.ue()
        r.ue() // scene_refresh_flag
        if (h.compressedDm) lastMatrices = matrices[id] ?: lastMatrices
        else {
            val ycc = DoubleArray(9) { r.u(16).toShort() / 8192.0 }
            val offset = DoubleArray(3) { (r.u(32).toLong() and 0xFFFFFFFFL) / 268435456.0 }
            val lms = DoubleArray(9) { r.u(16).toShort() / 16384.0 }
            r.u(16); r.u(16); r.u(16); r.u(32) // signal_eotf und Zusätze
            r.u(11) // Bittiefe, Farbraum, Farbabtastung, Wertebereich
            r.u(12) // source_min_pq
            val max = r.u(12)
            r.u(10) // source_diagonal
            if (max > 0) sourcePeak = nits(max)
            lastMatrices = DvColor.Companion.Matrices(ycc, offset, lms).also { matrices[id] = it }
        }
        // Zusatzangaben: Block 1 nennt die hellste Stelle der Szene. Fehlt hier etwas, gilt die des Studio-Bildschirms.
        return runCatching {
            val blocks = r.ue()
            if (blocks > 0) r.align()
            repeat(blocks) {
                val length = r.ue()
                if (r.u(8) == 1) {
                    r.u(12)
                    return nits(r.u(12))
                }
                repeat(length) { r.u(8) }
            }
            null
        }.getOrNull()
    }

    private fun nits(pq12: Int) = (DvColor.pqToLight(pq12 / 4095f) * 10_000f).coerceIn(100f, 10_000f)
}

/**
 * Die Umrechnung als Shader-Text, gültig in GLSL ES 3.00 (Android) und in Skias SkSL (Windows): so ist auf beiden dasselbe geprüft.
 * `dvLight(vec3 yuv)`: Bildwerte → Licht in BT.2020 (1 = 10 000 Nits); `dvSdr(vec3 licht)`: → Licht in BT.709 für einen normalen
 * Bildschirm (1 = Weiß). Danach fehlt nur noch die Kennlinie des Bildschirms.
 */
object DvShader {
    const val LUMA = "uDvLuma"
    const val CHROMA = "uDvChroma"
    const val LOW = "uDvLow"
    const val HIGH = "uDvHigh"
    const val YCC = "uDvYcc"
    const val OFFSET = "uDvOffset"
    const val RGB = "uDvRgb"
    const val PEAK = "uDvPeak"

    /** Vierergruppen in [CHROMA]. */
    const val CHROMA_VECTORS = 2 * DvColor.PIECES * DvColor.GROUPS

    private fun chromaAxis(axis: Int): String {
        val base = axis * DvColor.PIECES * DvColor.GROUPS
        val s = if (axis == 0) "sig.y" else "sig.z"
        val groups = 0 until DvColor.GROUPS
        // Felder nur mit Zählvariablen ansprechen: Mehr erlaubt SkSL nicht, und alte Grafikchips mögen es auch lieber.
        return """
    {
${groups.joinToString("\n") { "        vec4 g$it = $CHROMA[${base + it}];" }}
        for (int i = 1; i < ${DvColor.PIECES}; i++) {
            if ($s >= $CHROMA[i * ${DvColor.GROUPS} + ${base + 2}].w) {
${groups.joinToString("\n") { "                g$it = $CHROMA[i * ${DvColor.GROUPS} + ${base + it}];" }}
            }
        }
        ipt.${if (axis == 0) "y" else "z"} = g0.w + dot(g0.xyz, sig) + dot(g1, x1) + dot(g2.xyz, sig2) + dot(g3, x2)
            + dot(g4.xyz, sig2 * sig) + dot(g5, x2 * x1);
    }"""
    }

    val SOURCE: String = """
uniform vec4 $LUMA[${DvColor.PIECES}];
uniform vec4 $CHROMA[$CHROMA_VECTORS];
uniform vec3 $LOW;
uniform vec3 $HIGH;
uniform vec3 $YCC[3];
uniform vec3 $OFFSET;
uniform vec3 $RGB[3];
uniform float $PEAK;

vec3 dvLight(vec3 yuv) {
    vec3 sig = clamp(yuv, 0.0, 1.0);
    vec3 sig2 = sig * sig;
    vec4 x1 = vec4(sig.x * sig.y, sig.x * sig.z, sig.y * sig.z, sig.x * sig.y * sig.z);
    vec4 x2 = x1 * x1;
    vec3 ipt;
    vec4 k = $LUMA[0];
    for (int i = 1; i < ${DvColor.PIECES}; i++) {
        if (sig.x >= $LUMA[i].w) k = $LUMA[i];
    }
    ipt.x = (k.z * sig.x + k.y) * sig.x + k.x;${chromaAxis(0)}${chromaAxis(1)}
    ipt = clamp(ipt, $LOW, $HIGH) - $OFFSET;
    vec3 lms = max(vec3(dot($YCC[0], ipt), dot($YCC[1], ipt), dot($YCC[2], ipt)), vec3(0.0));
    vec3 p = pow(lms, vec3(1.0 / 78.84375));
    lms = pow(max(p - 0.8359375, vec3(0.0)) / (18.8515625 - 18.6875 * p), vec3(1.0 / 0.1593017578125));
    return vec3(dot($RGB[0], lms), dot($RGB[1], lms), dot($RGB[2], lms));
}

vec3 dvSdr(vec3 light) {
    // Weiß eines normalen Bildschirms = 203 Nits; BT.2020 → BT.709.
    vec3 l = light * (10000.0 / 203.0);
    l = max(vec3(dot(vec3(1.6605, -0.5876, -0.0728), l), dot(vec3(-0.1246, 1.1329, -0.0083), l), dot(vec3(-0.0182, -0.1006, 1.1187), l)), vec3(0.0));
    float y = dot(l, vec3(0.2126, 0.7152, 0.0722));
    // Bis 80 % wie im Studio; Helleres bis zur hellsten Stelle der Szene weich in den Rest, statt es abzuschneiden.
    float w = max((max($PEAK / 203.0, 1.0) - 0.8) / 0.2, 1.0001);
    float x = max((y - 0.8) / 0.2, 0.0);
    float mapped = 0.8 + 0.2 * min(x * (1.0 + x / (w * w)) / (1.0 + x), 1.0);
    return clamp(y > 0.8 ? l * (mapped / y) : l, 0.0, 1.0);
}
"""
}
