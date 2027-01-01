package de.ayutv.desktop.player

import de.ayutv.player.dna.engine.DvColor
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Surface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class YuvVideoTest {
    /** Einfarbiges Bild w×h in YUV rendern und den mittleren Bildpunkt (R, G, B) lesen. */
    private fun render(yv: Int, uv: Int, vv: Int, transfer: YuvVideo.Transfer = YuvVideo.Transfer.SDR, w: Int = 64, h: Int = 36, outW: Int = 128, outH: Int = 72): IntArray {
        val (pitches, lines) = YuvVideo.planes(w, h)
        val y = YuvVideo.planeFrom(ByteArray(pitches[0] * lines[0]) { yv.toByte() }, pitches[0], w, h)
        val u = YuvVideo.planeFrom(ByteArray(pitches[1] * lines[1]) { uv.toByte() }, pitches[1], (w + 1) / 2, (h + 1) / 2)
        val v = YuvVideo.planeFrom(ByteArray(pitches[2] * lines[2]) { vv.toByte() }, pitches[2], (w + 1) / 2, (h + 1) / 2)
        val frame = YuvFrame(y, u, v, w, h, w.toFloat() / h, transfer)
        val surface = Surface.makeRaster(ImageInfo(outW, outH, ColorType.RGBA_8888, ColorAlphaType.PREMUL))
        frame.draw(surface.canvas, outW.toFloat(), outH.toFloat())
        val pixels = surface.makeImageSnapshot().let { img ->
            val bmp = org.jetbrains.skia.Bitmap.makeFromImage(img)
            bmp.readPixels(ImageInfo(outW, outH, ColorType.RGBA_8888, ColorAlphaType.PREMUL), outW * 4, 0, 0)!!
        }
        val at = (outH / 2 * outW + outW / 2) * 4
        frame.close()
        return intArrayOf(pixels[at].toInt() and 0xFF, pixels[at + 1].toInt() and 0xFF, pixels[at + 2].toInt() and 0xFF)
    }

    private fun near(expected: IntArray, actual: IntArray, tolerance: Int = 4) =
        assertTrue("erwartet ${expected.toList()}, ist ${actual.toList()}", expected.indices.all { kotlin.math.abs(expected[it] - actual[it]) <= tolerance })

    @Test
    fun everyShaderCompiles() {
        assertTrue(YuvVideo.available)
        for (layout in YuvVideo.Layout.entries) {
            for (transfer in YuvVideo.Transfer.entries) assertTrue("$layout $transfer", YuvVideo.effect(layout, transfer) != null)
            assertTrue("$layout Dolby Vision", YuvVideo.effect(layout, YuvVideo.Transfer.SDR, dolbyVision = true) != null)
        }
    }

    /**
     * Ohne Grafiktreiber zeichnet der Prozessor, und der rechnet für jeden Bildpunkt beide Zweige jeder Abfrage aus. Steht im Shader etwas, das dieses Bild nicht
     * braucht, kommen einzelne Bilder zu spät auf den Schirm (Messung auf dem Testgerät: 9 bis 26 ms fürs Zeichnen).
     */
    @Test
    fun aPictureOnlyPaysForWhatItNeeds() {
        for (layout in YuvVideo.Layout.entries) for (transfer in YuvVideo.Transfer.entries) {
            val source = YuvVideo.sksl(layout, transfer, dolbyVision = false).lines().joinToString("\n") { it.substringBefore("//") }
            val what = "$layout $transfer"
            val hdr = transfer != YuvVideo.Transfer.SDR
            assertEquals("$what: Farbkurve", hdr, "pow(" in source)
            assertEquals("$what: nur die eigene Kurve", transfer == YuvVideo.Transfer.HLG, "exp(" in source)
            assertEquals("$what: zwei Bytes je Wert", layout.deep, "Word(" in source)
            assertEquals("$what: Farbe selbst mischen", layout != YuvVideo.Layout.I420, "chromaLinear(" in source)
            // Nur die Rundung heller Stellen hängt am einzelnen Bildpunkt.
            assertEquals("$what: Abfragen", if (hdr) 1 else 0, source.split("if (").size - 1)
            assertFalse("$what: Dolby Vision", "dvLight" in source)
        }
    }

    /** Dasselbe Bild in allen Formaten, vergrößert, verkleinert und so groß wie es ist: überall dieselben Bildpunkte, auch zwischen den Zeilen. */
    @Test
    fun allLayoutsScaleAlike() {
        val w = 64
        val h = 36
        val random = java.util.Random(7)
        fun codes(pw: Int, ph: Int) = Array(ph) { IntArray(pw) { 40 + random.nextInt(170) } }
        val luma = codes(w, h)
        val cb = codes(w / 2, h / 2)
        val cr = codes(w / 2, h / 2)
        fun picture(layout: YuvVideo.Layout): YuvFrame {
            val (pitches, lines) = YuvVideo.planes(w, h, layout)
            val shift = if (layout == YuvVideo.Layout.P010) 8 else 2
            fun plane(index: Int, rows: List<List<Int>>): org.jetbrains.skia.Image {
                val bytes = ByteArray(pitches[index] * lines[index])
                rows.forEachIndexed { y, row ->
                    row.forEachIndexed { x, code ->
                        if (!layout.deep) bytes[y * pitches[index] + x] = code.toByte() else {
                            bytes[y * pitches[index] + 2 * x] = (code shl shift).toByte()
                            bytes[y * pitches[index] + 2 * x + 1] = (code shl shift shr 8).toByte()
                        }
                    }
                }
                return YuvVideo.planeFrom(bytes, pitches[index], YuvVideo.byteWidth(layout, index, w), rows.size)
            }
            val u = cb.map { it.toList() }
            val v = cr.map { it.toList() }
            val apart = layout.planes == 3
            return YuvFrame(plane(0, luma.map { it.toList() }), plane(1, if (apart) u else u.zip(v) { a, b -> a.zip(b).flatMap { it.toList() } }), if (apart) plane(2, v) else null,
                w, h, w.toFloat() / h, YuvVideo.Transfer.SDR, layout = layout)
        }
        fun pixels(layout: YuvVideo.Layout, outW: Int, outH: Int): ByteArray {
            val surface = Surface.makeRaster(ImageInfo(outW, outH, ColorType.RGBA_8888, ColorAlphaType.PREMUL))
            picture(layout).use { it.draw(surface.canvas, outW.toFloat(), outH.toFloat()) }
            return org.jetbrains.skia.Bitmap.makeFromImage(surface.makeImageSnapshot())
                .readPixels(ImageInfo(outW, outH, ColorType.RGBA_8888, ColorAlphaType.PREMUL), outW * 4, 0, 0)!!
        }
        for ((outW, outH) in listOf(64 to 36, 160 to 90, 48 to 27)) {
            val expected = pixels(YuvVideo.Layout.I420, outW, outH)
            for (layout in YuvVideo.Layout.entries) {
                val actual = pixels(layout, outW, outH)
                val worst = actual.indices.maxBy { kotlin.math.abs((actual[it].toInt() and 0xFF) - (expected[it].toInt() and 0xFF)) }
                val off = kotlin.math.abs((actual[worst].toInt() and 0xFF) - (expected[worst].toInt() and 0xFF))
                assertTrue("$layout in $outW×$outH: $off daneben bei ${worst / 4 % outW}/${worst / 4 / outW}", off <= 2)
            }
        }
    }

    @Test
    fun limitedRangeWhiteBlackGrey() {
        near(intArrayOf(255, 255, 255), render(235, 128, 128))
        near(intArrayOf(0, 0, 0), render(16, 128, 128))
        near(intArrayOf(128, 128, 128), render(126, 128, 128), 2)
    }

    @Test
    fun bt709Red() {
        // Reines Rot in BT.709, begrenzter Bereich: Y=63, Cb=102, Cr=240 (64×36 → HD-Matrix erst ab 700 Zeilen).
        near(intArrayOf(255, 0, 0), render(63, 102, 240, h = 720, w = 1280), 6)
    }

    @Test
    fun bt601Red() {
        // Reines Rot in BT.601: Y=81, Cb=90, Cr=240.
        near(intArrayOf(255, 0, 0), render(81, 90, 240), 6)
    }

    @Test
    fun hdrIsMappedNotWashedOut() {
        // PQ-Weiß bei 203 Nits ≈ Code 0.58 → Y ≈ 16 + 0.58·219 ≈ 143. Ergibt Weiß wie SDR-Referenz (nicht grau).
        val white203 = render(143, 128, 128, YuvVideo.Transfer.PQ)
        assertTrue("PQ 203 Nits soll fast weiß sein: ${white203.toList()}", white203.all { it in 230..255 })
        // Ohne Anpassung wäre derselbe Wert ein mittleres Grau (der „blasse“ Eindruck).
        val raw = render(143, 128, 128)
        assertTrue(raw.all { it in 130..160 })
        // Sehr hell (PQ 1.0 = 10000 Nits): rund weiß, nicht übersteuert.
        near(intArrayOf(255, 255, 255), render(235, 128, 128, YuvVideo.Transfer.PQ), 3)
        // Dunkel bleibt dunkel.
        val dark = render(40, 128, 128, YuvVideo.Transfer.PQ)
        assertTrue(dark.all { it < 40 })
    }

    @Test
    fun aspectAddsBlackBars() {
        // 4:3-Bild in 16:9-Fläche: links und rechts schwarz.
        val (pitches, lines) = YuvVideo.planes(64, 48)
        val y = YuvVideo.planeFrom(ByteArray(pitches[0] * lines[0]) { 235.toByte() }, pitches[0], 64, 48)
        val u = YuvVideo.planeFrom(ByteArray(pitches[1] * lines[1]) { 128.toByte() }, pitches[1], 32, 24)
        val v = YuvVideo.planeFrom(ByteArray(pitches[2] * lines[2]) { 128.toByte() }, pitches[2], 32, 24)
        val frame = YuvFrame(y, u, v, 64, 48, 4f / 3f, YuvVideo.Transfer.SDR)
        val surface = Surface.makeRaster(ImageInfo(160, 90, ColorType.RGBA_8888, ColorAlphaType.PREMUL))
        frame.draw(surface.canvas, 160f, 90f)
        val bmp = org.jetbrains.skia.Bitmap.makeFromImage(surface.makeImageSnapshot())
        val px = bmp.readPixels(ImageInfo(160, 90, ColorType.RGBA_8888, ColorAlphaType.PREMUL), 160 * 4, 0, 0)!!
        assertEquals(0, px[(45 * 160 + 5) * 4].toInt() and 0xFF)
        assertEquals(255, px[(45 * 160 + 80) * 4].toInt() and 0xFF)
    }

    /** Mittlerer Bildpunkt eines fertigen Bildes. */
    private fun center(frame: YuvFrame, outW: Int = 128, outH: Int = 72, x: Int = outW / 2, y: Int = outH / 2): IntArray {
        val surface = Surface.makeRaster(ImageInfo(outW, outH, ColorType.RGBA_8888, ColorAlphaType.PREMUL))
        frame.draw(surface.canvas, outW.toFloat(), outH.toFloat())
        val px = org.jetbrains.skia.Bitmap.makeFromImage(surface.makeImageSnapshot())
            .readPixels(ImageInfo(outW, outH, ColorType.RGBA_8888, ColorAlphaType.PREMUL), outW * 4, 0, 0)!!
        frame.close()
        val at = (y * outW + x) * 4
        return intArrayOf(px[at].toInt() and 0xFF, px[at + 1].toInt() and 0xFF, px[at + 2].toInt() and 0xFF)
    }

    @Test
    fun edgesStayClean() {
        // Am Rand dürfen Low/High-Byte bzw. U/V nicht vertauscht werden (eigene Randbehandlung im Shader).
        for (layout in YuvVideo.Layout.entries) {
            val frame = { YuvVideo.solid(layout, 64, 36, 81, 90, 240) }
            near(intArrayOf(255, 0, 0), center(frame(), x = 127, y = 71), 8)
            near(intArrayOf(255, 0, 0), center(frame(), x = 0, y = 0), 8)
        }
    }

    @Test
    fun allLayoutsGiveTheSameColours() {
        for (layout in YuvVideo.Layout.entries) {
            near(intArrayOf(255, 255, 255), center(YuvVideo.solid(layout, 64, 36, 235, 128, 128)))
            near(intArrayOf(0, 0, 0), center(YuvVideo.solid(layout, 64, 36, 16, 128, 128)))
            // Rot (BT.601) und Testblau des Starttests: U und V dürfen nicht vertauscht sein.
            near(intArrayOf(255, 0, 0), center(YuvVideo.solid(layout, 64, 36, 81, 90, 240)), 6)
            near(intArrayOf(0, 0, 255), center(YuvVideo.solid(layout, 64, 36, 41, 240, 110)), 8)
        }
    }

    @Test
    fun p010KeepsTenBitSteps() {
        // Zwei Grauwerte, die sich nur um einen 10-Bit-Schritt unterscheiden, ergeben in P010 verschiedene Eingangswerte;
        // in 8 Bit wären sie gleich. Hier: der Shader liest die 16-Bit-Ebene überhaupt (sonst wäre alles schwarz).
        val grey = center(YuvVideo.solid(YuvVideo.Layout.P010, 64, 36, 126, 128, 128))
        near(intArrayOf(128, 128, 128), grey, 2)
        val hdr = center(YuvVideo.solid(YuvVideo.Layout.P010, 64, 36, 143, 128, 128, YuvVideo.Transfer.PQ))
        assertTrue("P010 HDR 203 Nits soll fast weiß sein: ${hdr.toList()}", hdr.all { it in 230..255 })
    }

    @Test
    fun planeSizesFitTheLayout() {
        val (p420, _) = YuvVideo.planes(3840, 2160, YuvVideo.Layout.I420)
        val (nv12, nvLines) = YuvVideo.planes(3840, 2160, YuvVideo.Layout.NV12)
        val (p010, _) = YuvVideo.planes(3840, 2160, YuvVideo.Layout.P010)
        assertEquals(3, p420.size)
        assertEquals(listOf(3840, 3840), nv12.toList())
        assertEquals(listOf(2160, 1088), nvLines.toList())
        assertEquals(listOf(7680, 7680), p010.toList())
    }

    /** Ein Bildpunkt in Dolby Vision Profil 5 aus 10-Bit-Codewerten, wie er auf dem Bildschirm steht (R, G, B). */
    private fun dolby(y: Int, u: Int, v: Int, color: DvColor, layout: YuvVideo.Layout): IntArray {
        val w = 16
        val h = 16
        val (pitches, lines) = YuvVideo.planes(w, h, layout)
        val shift = if (layout == YuvVideo.Layout.P010) 6 else 0
        fun word(code: Int) = (code shl shift).let { byteArrayOf(it.toByte(), (it shr 8).toByte()) }
        fun plane(i: Int, rows: Int, pattern: ByteArray) =
            YuvVideo.planeFrom(ByteArray(pitches[i] * lines[i]) { pattern[(it % pitches[i]) % pattern.size] }, pitches[i], YuvVideo.byteWidth(layout, i, w), rows)
        val two = layout == YuvVideo.Layout.P010
        val frame = YuvFrame(plane(0, h, word(y)), plane(1, h / 2, if (two) word(u) + word(v) else word(u)), if (two) null else plane(2, h / 2, word(v)),
            w, h, 1f, YuvVideo.Transfer.SDR, fullRange = true, layout = layout, dolbyVision = color)
        val surface = Surface.makeRaster(ImageInfo(w, h, ColorType.RGBA_8888, ColorAlphaType.PREMUL))
        frame.draw(surface.canvas, w.toFloat(), h.toFloat())
        val bmp = org.jetbrains.skia.Bitmap.makeFromImage(surface.makeImageSnapshot())
        val pixels = bmp.readPixels(ImageInfo(w, h, ColorType.RGBA_8888, ColorAlphaType.PREMUL), w * 4, 0, 0)!!
        frame.close()
        return IntArray(3) { pixels[(8 * w + 8) * 4 + it].toInt() and 0xFF }
    }

    /** Dieselbe Rechnung wie im Shader, ohne Grafik. */
    private fun expected(y: Int, u: Int, v: Int, color: DvColor): IntArray {
        val n = color.linear(y / 1023f, u / 1023f, v / 1023f).map { it * 10_000.0 / 203 }
        val l = listOf(
            1.6605 * n[0] - 0.5876 * n[1] - 0.0728 * n[2], -0.1246 * n[0] + 1.1329 * n[1] - 0.0083 * n[2], -0.0182 * n[0] - 0.1006 * n[1] + 1.1187 * n[2],
        ).map { it.coerceAtLeast(0.0) }
        val bright = 0.2126 * l[0] + 0.7152 * l[1] + 0.0722 * l[2]
        val w = ((color.peakNits / 203.0).coerceAtLeast(1.0) - 0.8) / 0.2
        val x = ((bright - 0.8) / 0.2).coerceAtLeast(0.0)
        val mapped = if (bright > 0.8) 0.8 + 0.2 * (x * (1 + x / (w * w)) / (1 + x)).coerceAtMost(1.0) else bright
        return IntArray(3) {
            val c = (if (bright > 0.0) l[it] * mapped / bright else 0.0).coerceIn(0.0, 1.0)
            ((if (c <= 0.0031308) c * 12.92 else 1.055 * Math.pow(c, 1 / 2.4) - 0.055) * 255).toInt()
        }
    }

    @Test
    fun dolbyVisionShaderMatchesTheCalculation() {
        // Kurven mit mehreren Abschnitten, damit jede Zeile des Shaders etwas zu tun hat.
        val poly = { a: Double, b: Double, c: Double -> DvColor.Companion.Curve(doubleArrayOf(a, b, c)) }
        val mmr = DvColor.Companion.Curve(DoubleArray(3), 0.02, arrayOf(
            doubleArrayOf(0.03, 0.8, 0.05, -0.05, 0.04, 0.02, -0.03), doubleArrayOf(-0.02, 0.1, 0.02, 0.03, -0.02, 0.05, 0.01), doubleArrayOf(0.01, 0.05, 0.0, 0.02, 0.01, -0.04, 0.02),
        ))
        val curves = DvColor.of(DvColor.Companion.Mapping(
            arrayOf(floatArrayOf(0f, 0.2f, 0.5f, 1f), floatArrayOf(0f, 0.45f, 1f), floatArrayOf(0f, 0.5f, 0.6f, 1f)),
            arrayOf(
                arrayOf(poly(0.0, 1.05, -0.1), poly(0.004, 1.0, 0.02), poly(0.01, 0.98, 0.01)),
                arrayOf(mmr, poly(0.01, 0.95, 0.03)),
                arrayOf(poly(0.0, 1.0, 0.0), poly(0.02, 0.9, 0.1), poly(-0.01, 1.02, 0.0)),
            ),
        ), null, 600f)
        for (color in listOf(DvColor.DEFAULT, curves)) for (layout in listOf(YuvVideo.Layout.I010, YuvVideo.Layout.P010))
            for ((y, u, v) in listOf(Triple(594, 512, 512), Triple(300, 512, 512), Triple(408, 700, 640), Triple(450, 380, 620), Triple(382, 400, 330), Triple(120, 500, 540), Triple(760, 512, 512)))
                near(expected(y, u, v, color), dolby(y, u, v, color, layout), 3)
    }
}
