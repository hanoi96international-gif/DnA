package de.ayutv.desktop.player

import de.ayutv.player.dna.engine.DvColor
import kotlin.math.exp
import kotlin.math.pow

/**
 * HDR (PQ, HLG) und Dolby Vision Profil 5 auf dem Prozessor: dieselbe Rechnung wie im Shader ([YuvVideo.sksl], `DvShader`), Bildpunkt für Bildpunkt. Nur die
 * Kurven (Potenzen) stehen in Tabellen, denn sie sind dem Prozessor zu viel. Eine fertige Tabelle aller Farben ginge auch, läge aber am Rand des Farbraums
 * daneben: bis 100 von 255 Stufen bei sehr satten Farben.
 *
 * [top]: der höchste Codewert des Bildes, bei 8 Bit 1020, denn auf 10 Bit werden sie nur mit 4 malgenommen.
 */
internal class ScreenColours(
    private val transfer: YuvVideo.Transfer,
    matrix: YuvVideo.Matrix,
    fullRange: Boolean,
    private val dolbyVision: DvColor?,
    peakNits: Float = 1000f,
    private val top: Float = 1023f,
) {
    /** Codewert → Helligkeit und Farbe, wie sie in die Matrix gehen. */
    private val light = FloatArray(CODES) { if (fullRange) it / top else (it - 64) / 876f }
    private val colour = FloatArray(CODES) { (it - 512) / if (fullRange) top else 896f }
    private val redV = 2f * (1f - matrix.kr)
    private val blueU = 2f * (1f - matrix.kb)
    private val greenU = -matrix.kb * blueU / (1f - matrix.kr - matrix.kb)
    private val greenV = -matrix.kr * redV / (1f - matrix.kr - matrix.kb)

    /** Helligkeitsspitze, bis zu der Spitzlichter weich auslaufen; in Vielfachen des Abstands vom Knick bis Weiß. */
    private val highest = ((maxOf((dolbyVision?.peakNits ?: peakNits) / WHITE, 1f) - KNEE) / (1f - KNEE)).coerceAtLeast(1.0001f).let { 1f / (it * it) }

    /** Dolby Vision: die Helligkeit nach ihrer Kurve, und welcher Abschnitt der Farbkurven gilt (Stelle der Werte). */
    private val intensity = dolbyVision?.let { dv -> FloatArray(CODES) { dv.reshape(it / top, 0f, 0f)[0] - dv.offset[0] } } ?: FloatArray(0)
    private val pieces = List(2) { axis -> IntArray(CODES) { code -> dolbyVision?.chromaAt(axis, code / top) ?: 0 } }

    /** Eine Zeile: aus 10-Bit-Werten ([y], [u], [v]) Bildschirmpunkte ([out], BGRA wie unter Windows) und der Platz zum Rechnen. */
    class Line(val width: Int) {
        val y = ShortArray(width)
        val u = ShortArray(width)
        val v = ShortArray(width)
        val out = IntArray(width)
        internal val a = FloatArray(width)
        internal val b = FloatArray(width)
        internal val c = FloatArray(width)
        internal val d = FloatArray(width)
        internal val e = FloatArray(width)
    }

    /**
     * Viele kurze, einfache Schleifen statt einer langen: Daraus macht Java Rechnungen mit acht Werten auf einmal, aus einer zusammengesetzten nicht.
     */
    fun row(line: Line) {
        if (dolbyVision != null) dolbyVision(dolbyVision, line) else {
            rgb(line)
            if (transfer == YuvVideo.Transfer.HLG) hlg(line) else pq(line)
        }
        shown(line)
    }

    /** Codewerte → Rot, Grün und Blau in der Kennlinie des Films. */
    private fun rgb(line: Line) {
        val (y, u, v) = Triple(line.y, line.u, line.v)
        val (r, g, b) = Triple(line.a, line.b, line.c)
        val width = line.width
        for (x in 0 until width) {
            r[x] = light[y[x].toInt() and TOP_CODE]
            g[x] = colour[u[x].toInt() and TOP_CODE]
            b[x] = colour[v[x].toInt() and TOP_CODE]
        }
        val (rv, bu, gu, gv) = listOf(redV, blueU, greenU, greenV)
        for (x in 0 until width) {
            val l = r[x]
            val cb = g[x]
            val cr = b[x]
            r[x] = l + rv * cr
            g[x] = l + gu * cb + gv * cr
            b[x] = l + bu * cb
        }
    }

    private fun pq(line: Line) {
        val curve = PQ
        val (r, g, b) = Triple(line.a, line.b, line.c)
        for (x in 0 until line.width) {
            r[x] = curve[place(r[x])]
            g[x] = curve[place(g[x])]
            b[x] = curve[place(b[x])]
        }
    }

    private fun hlg(line: Line) {
        val curve = HLG
        val system = SYSTEM
        val (r, g, b) = Triple(line.a, line.b, line.c)
        for (x in 0 until line.width) {
            val red = curve[place(r[x])]
            val green = curve[place(g[x])]
            val blue = curve[place(b[x])]
            val scale = system[place(0.2627f * red + 0.6780f * green + 0.0593f * blue)]
            r[x] = red * scale
            g[x] = green * scale
            b[x] = blue * scale
        }
    }

    private fun dolbyVision(dv: DvColor, line: Line) {
        val (yCode, uCode, vCode) = Triple(line.y, line.u, line.v)
        val (y, u, v) = Triple(line.a, line.b, line.c)
        val (p, t) = line.d to line.e
        val width = line.width
        val unit = 1f / top
        for (x in 0 until width) {
            y[x] = (yCode[x].toInt() and TOP_CODE) * unit
            u[x] = (uCode[x].toInt() and TOP_CODE) * unit
            v[x] = (vCode[x].toInt() and TOP_CODE) * unit
        }
        axis(dv, 0, uCode, line, p)
        axis(dv, 1, vCode, line, t)
        for (x in 0 until width) y[x] = intensity[yCode[x].toInt() and TOP_CODE]
        val m = dv.ycc
        val (m0, m1, m2) = m.slice(0..2)
        val (m3, m4, m5) = m.slice(3..5)
        val (m6, m7, m8) = m.slice(6..8)
        for (x in 0 until width) {
            val i = y[x]
            y[x] = m0 * i + m1 * p[x] + m2 * t[x]
            u[x] = m3 * i + m4 * p[x] + m5 * t[x]
            v[x] = m6 * i + m7 * p[x] + m8 * t[x]
        }
        val curve = PQ
        for (x in 0 until width) {
            y[x] = far(curve, y[x])
            u[x] = far(curve, u[x])
            v[x] = far(curve, v[x])
        }
        val c = dv.rgb
        val (c0, c1, c2) = c.slice(0..2)
        val (c3, c4, c5) = c.slice(3..5)
        val (c6, c7, c8) = c.slice(6..8)
        for (x in 0 until width) {
            val l = y[x]
            val n = u[x]
            val s = v[x]
            y[x] = c0 * l + c1 * n + c2 * s
            u[x] = c3 * l + c4 * n + c5 * s
            v[x] = c6 * l + c7 * n + c8 * s
        }
    }

    /** Farbachse [axis] nach ihren Kurven in [out]. Derselbe Abschnitt gilt fast immer für die ganze Zeile. */
    private fun axis(dv: DvColor, axis: Int, codes: ShortArray, line: Line, out: FloatArray) {
        val piece = pieces[axis]
        var from = 0
        while (from < line.width) {
            val at = piece[codes[from].toInt() and TOP_CODE]
            var until = from + 1
            while (until < line.width && piece[codes[until].toInt() and TOP_CODE] == at) until++
            curves(dv.chroma, at, from, until, line.a, line.b, line.c, out)
            from = until
        }
        val low = dv.low[axis + 1]
        val high = dv.high[axis + 1]
        val offset = dv.offset[axis + 1]
        for (x in 0 until line.width) out[x] = Math.min(Math.max(out[x], low), high) - offset
    }

    /** Farbkurve ab Stelle [at] in [DvColor.chroma]: Festwert und je drei Potenzen von y, u, v, yu, yv, uv und yuv. */
    private fun curves(k: FloatArray, at: Int, from: Int, until: Int, yy: FloatArray, uu: FloatArray, vv: FloatArray, out: FloatArray) {
        val fixed = k[at + 3]
        val (y1, y2, y3) = Triple(k[at], k[at + 8], k[at + 16])
        val (u1, u2, u3) = Triple(k[at + 1], k[at + 9], k[at + 17])
        val (v1, v2, v3) = Triple(k[at + 2], k[at + 10], k[at + 18])
        for (x in from until until) {
            val y = yy[x]
            val u = uu[x]
            val v = vv[x]
            out[x] = fixed + y * (y1 + y * (y2 + y * y3)) + u * (u1 + u * (u2 + u * u3)) + v * (v1 + v * (v2 + v * v3))
        }
        // Ohne gemischte Anteile (einfache Kurven) ist es das schon.
        if ((4..7).all { k[at + it] == 0f && k[at + it + 8] == 0f && k[at + it + 16] == 0f }) return
        val (a1, a2, a3) = Triple(k[at + 4], k[at + 12], k[at + 20])
        val (b1, b2, b3) = Triple(k[at + 5], k[at + 13], k[at + 21])
        val (c1, c2, c3) = Triple(k[at + 6], k[at + 14], k[at + 22])
        val (d1, d2, d3) = Triple(k[at + 7], k[at + 15], k[at + 23])
        for (x in from until until) {
            val y = yy[x]
            val v = vv[x]
            val yu = y * uu[x]
            val yv = y * v
            val uv = uu[x] * v
            val yuv = yu * v
            out[x] = out[x] + yu * (a1 + yu * (a2 + yu * a3)) + yv * (b1 + yv * (b2 + yv * b3)) + uv * (c1 + uv * (c2 + uv * c3)) + yuv * (d1 + yuv * (d2 + yuv * d3))
        }
    }

    /** Licht in BT.2020 (1 = Weiß eines normalen Bildschirms) → BT.709, Spitzlichter weich in den Rest, Kennlinie des Bildschirms. */
    private fun shown(line: Line) {
        val width = line.width
        val (r, g, b) = Triple(line.a, line.b, line.c)
        for (x in 0 until width) {
            val red = 1.6605f * r[x] - 0.5876f * g[x] - 0.0728f * b[x]
            val green = -0.1246f * r[x] + 1.1329f * g[x] - 0.0083f * b[x]
            val blue = -0.0182f * r[x] - 0.1006f * g[x] + 1.1187f * b[x]
            r[x] = red
            g[x] = green
            b[x] = blue
        }
        positive(r, width)
        positive(g, width)
        positive(b, width)
        brightness(r, g, b, line.d, width)
        shades(r, line.d, width)
        shades(g, line.d, width)
        shades(b, line.d, width)
        val screen = SCREEN
        val out = line.out
        for (x in 0 until width) {
            out[x] = (0xFF shl 24) or ((screen[r[x].toInt()].toInt() and 255) shl 16) or ((screen[g[x].toInt()].toInt() and 255) shl 8) or (screen[b[x].toInt()].toInt() and 255)
        }
    }

    private fun positive(values: FloatArray, width: Int) {
        for (x in 0 until width) values[x] = Math.max(values[x], 0f)
    }

    /** Wie viel heller oder dunkler ein Bildpunkt wird. Bis zum Knick bleibt er, wie er ist; darüber zählt der Abstand, in Vielfachen dessen bis Weiß. */
    private fun brightness(r: FloatArray, g: FloatArray, b: FloatArray, scale: FloatArray, width: Int) {
        val highest = highest
        for (x in 0 until width) {
            val l = 0.2126f * r[x] + 0.7152f * g[x] + 0.0722f * b[x]
            val over = Math.max((l - KNEE) * (1f / (1f - KNEE)), 0f)
            scale[x] = (Math.min(l, KNEE) + (1f - KNEE) * Math.min(over * (1f + over * highest) / (1f + over), 1f)) / Math.max(l, 1e-9f)
        }
    }

    private fun shades(values: FloatArray, scale: FloatArray, width: Int) {
        for (x in 0 until width) values[x] = Math.min(values[x] * scale[x] * SHADES.toFloat(), SHADES.toFloat()) + 0.5f
    }

    private companion object {
        const val CODES = 1024
        const val TOP_CODE = 1023
        /** Weiß eines normalen Bildschirms (Nits). */
        const val WHITE = 203f
        const val KNEE = 0.8f

        /** So fein sind die Kurven unterteilt: 32-mal feiner als die 10 Bit des Bildes, denn aus großen Unterschieden im Licht werden kleine in der Farbe. */
        const val STEPS = 32_768

        /** Licht → Stufe des Bildschirms. Im Dunkeln ist die Kennlinie am steilsten, eine Stufe ist dort 1/3295. */
        const val SHADES = 65_535

        fun place(value: Float): Int = (value * STEPS + 0.5f).toInt().let { if (it < 0) 0 else if (it > STEPS) STEPS else it }

        /**
         * [PQ] für Dolby Vision, zwischen den Einträgen gemischt: Rot, Grün und Blau sind dort kleine Unterschiede großer Werte. Und es können Werte über dem
         * Höchstwert herauskommen; begrenzt werden erst die Farben daraus.
         */
        fun far(curve: FloatArray, value: Float): Float {
            val at = (value * STEPS).coerceIn(0f, FAR - 1f)
            val i = at.toInt()
            return curve[i] + (at - i) * (curve[i + 1] - curve[i])
        }
        const val FAR = STEPS * 3 / 2

        val PQ = FloatArray(FAR + 1) {
            val p = (it / STEPS.toDouble()).pow(1 / 78.84375)
            ((p - 0.8359375).coerceAtLeast(0.0) / (18.8515625 - 18.6875 * p)).pow(1 / 0.1593017578125).toFloat() * 10_000f / WHITE
        }
        val HLG = FloatArray(STEPS + 1) {
            val e = it / STEPS.toDouble()
            (if (e < 0.5) e * e / 3 else (exp((e - 0.55991073) / 0.17883277) + 0.28466892) / 12).toFloat()
        }

        /** HLG: Helligkeit der Szene → wie viel heller der Bildschirm sie zeigt. */
        val SYSTEM = FloatArray(STEPS + 1) { (maxOf(it / STEPS.toDouble(), 1e-6).pow(0.2) * 1000 / WHITE).toFloat() }
        val SCREEN = ByteArray(SHADES + 1) {
            val v = it / SHADES.toDouble()
            ((if (v < 0.0031308) v * 12.92 else 1.055 * v.pow(1 / 2.4) - 0.055) * 255).let(Math::round).toInt().toByte()
        }
    }
}
