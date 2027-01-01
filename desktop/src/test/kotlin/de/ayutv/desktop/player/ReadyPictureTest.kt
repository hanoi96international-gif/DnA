package de.ayutv.desktop.player

import com.sun.jna.Pointer
import de.ayutv.player.dna.engine.DvColor
import org.bytedeco.ffmpeg.avutil.AVFrame
import org.bytedeco.ffmpeg.global.avutil.AV_PIX_FMT_NV12
import org.bytedeco.ffmpeg.global.avutil.AV_PIX_FMT_P010LE
import org.bytedeco.ffmpeg.global.avutil.AV_PIX_FMT_YUV420P
import org.bytedeco.ffmpeg.global.avutil.AV_PIX_FMT_YUV420P10LE
import org.bytedeco.ffmpeg.global.avutil.av_frame_alloc
import org.bytedeco.ffmpeg.global.avutil.av_frame_free
import org.bytedeco.ffmpeg.global.avutil.av_frame_get_buffer
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Surface
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/** Ohne Grafikkarte rechnet die App das Bild selbst fertig: Zu sehen sein muss dasselbe wie mit Grafikkarte, an derselben Stelle, und das Zeichnen ist nur noch eine Kopie. */
class ReadyPictureTest {
    private val picture = ReadyPicture()
    private val frames = ArrayList<AVFrame>()

    @After
    fun release() {
        picture.close()
        frames.forEach { av_frame_free(it) }
    }

    /** Ein Bild mit weichen Verläufen in jeder Ebene (an harten Kanten filtern beide Wege etwas verschieden). */
    private fun source(layout: YuvVideo.Layout, w: Int, h: Int): AVFrame {
        val f = av_frame_alloc()
        frames += f
        f.format(
            when (layout) {
                YuvVideo.Layout.I420 -> AV_PIX_FMT_YUV420P
                YuvVideo.Layout.NV12 -> AV_PIX_FMT_NV12
                YuvVideo.Layout.P010 -> AV_PIX_FMT_P010LE
                YuvVideo.Layout.I010 -> AV_PIX_FMT_YUV420P10LE
            },
        )
        f.width(w)
        f.height(h)
        check(av_frame_get_buffer(f, 32) >= 0)
        fun code(plane: Int, x: Double, y: Double) = when (plane) {
            0 -> 125 + 90 * sin(x * 7 + y * 3)
            1 -> 128 + 60 * cos(x * 5)
            else -> 128 + 60 * sin(y * 6)
        }
        for (i in 0 until layout.planes) {
            val rows = if (i == 0) h else h / 2
            val columns = if (i == 0) w else w / 2
            val both = i == 1 && layout.planes == 2
            val line = Pointer(f.data(i).address())
            for (y in 0 until rows) for (x in 0 until columns) for (part in 0..if (both) 1 else 0) {
                val value = code(i + part, x.toDouble() / columns, y.toDouble() / rows)
                val at = y.toLong() * f.linesize(i) + (if (both) 2 * x + part else x) * if (layout.deep) 2L else 1L
                if (layout.deep) line.setShort(at, ((value * 4).roundToInt() shl if (layout == YuvVideo.Layout.P010) 6 else 0).toShort())
                else line.setByte(at, value.roundToInt().toByte())
            }
        }
        return f
    }

    private fun frame(f: AVFrame, layout: YuvVideo.Layout, aspect: Float, full: Boolean, ready: org.jetbrains.skia.Image?, transfer: YuvVideo.Transfer = YuvVideo.Transfer.SDR): YuvFrame {
        val w = f.width()
        val h = f.height()
        fun plane(i: Int) = (if (i == 0) h else h / 2).let { rows ->
            YuvVideo.copyPlane(f.data(i).capacity(f.linesize(i).toLong() * rows).asByteBuffer(), f.linesize(i), YuvVideo.byteWidth(layout, i, w), rows)
        }
        return YuvFrame(plane(0), plane(1), if (layout.planes == 3) plane(2) else null, w, h, aspect, transfer, fullRange = full, layout = layout, ready = ready)
    }

    private fun drawn(w: Int, h: Int, draw: (Canvas) -> Unit): ByteArray {
        val info = ImageInfo(w, h, ColorType.RGBA_8888, ColorAlphaType.PREMUL)
        return Surface.makeRaster(info).use { surface ->
            surface.canvas.clear(0xFF000000.toInt())
            draw(surface.canvas)
            Bitmap.makeFromImage(surface.makeImageSnapshot()).readPixels(info, w * 4, 0, 0)!!
        }
    }

    /** Wie weit liegen beide im Mittel und höchstens auseinander (0–255)? */
    private fun apart(a: ByteArray, b: ByteArray): Pair<Double, Int> {
        val off = a.indices.map { abs((a[it].toInt() and 0xFF) - (b[it].toInt() and 0xFF)) }
        return off.average() to off.max()
    }

    @Test
    fun itLooksLikeWithAGraphicsCard() {
        val bad = ArrayList<String>()
        var index = 0
        for (layout in YuvVideo.Layout.entries) for ((w, h) in listOf(320 to 180, 720 to 576, 1280 to 720, 1920 to 1080)) {
            val f = source(layout, w, h)
            val full = index++ % 2 == 1
            // Auch SD in 16:9 (Bildpunkte nicht quadratisch), kleiner, größer und so groß, wie es ist.
            val aspect = 16f / 9f
            for ((dstW, dstH) in listOf(640 to 381, 1000 to 400, 320 to 180, 1280 to 720)) for (fit in 0..2) {
                val (shownW, shownH) = YuvVideo.shownSize(dstW.toFloat(), dstH.toFloat(), aspect, fit)
                val ready = picture.make(f, shownW.roundToInt(), shownH.roundToInt(), YuvVideo.matrixFor(h, YuvVideo.Transfer.SDR), full)
                assertNotNull("$layout $w×$h", ready)
                val expected = frame(f, layout, aspect, full, null).use { drawn(dstW, dstH) { c -> it.draw(c, dstW.toFloat(), dstH.toFloat(), fit) } }
                val actual = frame(f, layout, aspect, full, ready).use { drawn(dstW, dstH) { c -> it.draw(c, dstW.toFloat(), dstH.toFloat(), fit) } }
                val (mean, most) = apart(expected, actual)
                if (mean > 1.5) bad += "$layout $w×$h in $dstW×$dstH, Einpassung $fit, voller Bereich $full: im Mittel %.2f, höchstens %d daneben".format(mean, most)
            }
        }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }

    /** Die Umrechnung mit voller Genauigkeit (0–255 je Farbe): Der Prozessor-Zeichner nähert Potenzen selbst nur an, bei satten Farben liegt er bis zu fünf Stufen daneben. */
    private fun exactly(codes: List<Int>, transfer: YuvVideo.Transfer, full: Boolean, dolby: DvColor?): List<Double> {
        val light = if (dolby != null) dolby.linear(codes[0] / 1023f, codes[1] / 1023f, codes[2] / 1023f).map { it * 10_000.0 } else {
            val y = if (full) codes[0] / 1023.0 else (codes[0] - 64) / 876.0
            val (u, v) = codes.drop(1).map { (it - 512) / if (full) 1023.0 else 896.0 }
            val (kr, kb) = 0.2627 to 0.0593
            val rgb = listOf(y + 2 * (1 - kr) * v, y - (kb * 2 * (1 - kb) * u + kr * 2 * (1 - kr) * v) / (1 - kr - kb), y + 2 * (1 - kb) * u).map { it.coerceIn(0.0, 1.0) }
            if (transfer == YuvVideo.Transfer.PQ) rgb.map {
                val p = it.pow(1 / 78.84375)
                (maxOf(p - 0.8359375, 0.0) / (18.8515625 - 18.6875 * p)).pow(1 / 0.1593017578125) * 10_000
            } else {
                val scene = rgb.map { if (it < 0.5) it * it / 3 else (exp((it - 0.55991073) / 0.17883277) + 0.28466892) / 12 }
                scene.map { it * maxOf(0.2627 * scene[0] + 0.6780 * scene[1] + 0.0593 * scene[2], 1e-6).pow(0.2) * 1000 }
            }
        }
        val (r, g, b) = light.map { it / 203 }
        val bt709 = listOf(1.6605 * r - 0.5876 * g - 0.0728 * b, -0.1246 * r + 1.1329 * g - 0.0083 * b, -0.0182 * r - 0.1006 * g + 1.1187 * b).map { maxOf(it, 0.0) }
        val sum = 0.2126 * bt709[0] + 0.7152 * bt709[1] + 0.0722 * bt709[2]
        val most = (maxOf((dolby?.peakNits ?: 1000f) / 203.0, 1.0) - 0.8) / 0.2
        val x = (sum - 0.8) / 0.2
        val scale = if (sum > 0.8) (0.8 + 0.2 * minOf(x * (1 + x / most / most) / (1 + x), 1.0)) / sum else 1.0
        return bt709.map { (it * scale).coerceIn(0.0, 1.0) }.map { (if (it < 0.0031308) it * 12.92 else 1.055 * it.pow(1 / 2.4) - 0.055) * 255 }
    }

    /** Jede Farbe, auch die sattesten: 4096 Felder aus allen Helligkeiten und Farben, in HDR und Dolby Vision (ohne Kurven und mit den krummsten). */
    @Test
    fun everyColourIsTheSame() {
        val curved = DvColor.of(
            DvColor.Companion.Mapping(
                arrayOf(floatArrayOf(0f, 0.3f, 0.7f, 1f), floatArrayOf(0.02f, 0.5f, 0.95f), floatArrayOf(0f, 1f)),
                arrayOf(
                    arrayOf(doubleArrayOf(0.0, 0.8, 0.2), doubleArrayOf(0.01, 0.85, 0.1), doubleArrayOf(-0.05, 1.1, -0.05)).map { DvColor.Companion.Curve(it) }.toTypedArray(),
                    arrayOf(
                        DvColor.Companion.Curve(doubleArrayOf(0.02, 0.95, 0.05)),
                        DvColor.Companion.Curve(DoubleArray(3), 0.1, Array(3) { o -> DoubleArray(7) { (if (it == 1 && o == 0) 0.8 else 0.0) + 0.03 * (if ((it + o) % 2 == 0) 1 else -1) } }),
                    ),
                    arrayOf(DvColor.Companion.Curve(DoubleArray(3), -0.05, Array(2) { o -> DoubleArray(7) { (if (it == 2 && o == 0) 1.0 else 0.0) + 0.04 * (if (it % 3 == 0) 1 else -1) } })),
                ),
            ),
            null, 1400f,
        )
        val side = 16
        val field = 8
        val size = side * side * field / 4
        fun codes(plane: Int, x: Int, y: Int): Int = ((y / field) * (size / field) + x / field).let { n -> listOf(n / side / side, n / side % side, n % side)[plane] * 1023 / (side - 1) }
        fun plane(index: Int): org.jetbrains.skia.Image {
            val step = if (index == 0) 1 else 2
            val bytes = java.nio.ByteBuffer.allocate(size / step * size / step * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            for (y in 0 until size / step) for (x in 0 until size / step) bytes.putShort(codes(index, x * step, y * step).toShort())
            return YuvVideo.planeFrom(bytes.array(), size / step * 2, size / step * 2, size / step)
        }
        for ((name, transfer, dolby) in listOf(
            Triple("PQ", YuvVideo.Transfer.PQ, null), Triple("HLG", YuvVideo.Transfer.HLG, null),
            Triple("Dolby Vision", YuvVideo.Transfer.PQ, DvColor.DEFAULT), Triple("Dolby Vision mit Kurven", YuvVideo.Transfer.PQ, curved),
        )) for (full in if (dolby == null) listOf(false, true) else listOf(true)) {
            val shader = YuvFrame(plane(0), plane(1), plane(2), size, size, 1f, transfer, fullRange = full, layout = YuvVideo.Layout.I010, dolbyVision = dolby).use {
                drawn(size, size) { c -> it.draw(c, size.toFloat(), size.toFloat()) }
            }
            val colours = ScreenColours(transfer, YuvVideo.matrixFor(size, transfer), full, dolby)
            var sum = 0L
            var most = 0.0
            var worst = ""
            val line = ScreenColours.Line(size)
            for (y in field / 2 until size step field) {
                listOf(line.y, line.u, line.v).forEachIndexed { p, row -> for (x in 0 until size) row[x] = codes(p, x, y).toShort() }
                colours.row(line)
                for (x in field / 2 until size step field) {
                    val code = (0..2).map { codes(it, x, y) }
                    val exact = exactly(code, transfer, full, dolby)
                    for (i in 0..2) {
                        val own = line.out[x] shr (16 - 8 * i) and 255
                        sum += abs((shader[(y * size + x) * 4 + i].toInt() and 255) - own)
                        val off = abs(exact[i] - own)
                        if (off > most) { most = off; worst = "$code: $own statt %.2f".format(exact[i]) }
                    }
                }
            }
            val mean = sum / (3.0 * side * side * side)
            val result = "$name, voller Bereich $full: 4096 Farben, im Mittel %.3f neben dem Shader, höchstens %.2f neben der genauen Rechnung ($worst)".format(mean, most)
            println(result)
            // Eine halbe Stufe ist das Runden.
            assertTrue(result, mean < 0.2 && most <= 1)
        }
    }

    /** HDR: dieselben Farben wie aus dem Shader, über den ganzen Bereich von Helligkeit und Farbe. */
    @Test
    fun highDynamicRangeLooksTheSame() {
        val bad = ArrayList<String>()
        for (transfer in listOf(YuvVideo.Transfer.PQ, YuvVideo.Transfer.HLG)) for (layout in listOf(YuvVideo.Layout.P010, YuvVideo.Layout.I010, YuvVideo.Layout.I420)) for (full in listOf(false, true)) {
            val f = source(layout, 1280, 720)
            for ((w, h) in listOf(640 to 360, 1280 to 720)) {
                val ready = picture.make(f, w, h, YuvVideo.Matrix.BT2020, full, transfer)
                assertNotNull("$transfer $layout", ready)
                val expected = frame(f, layout, 16f / 9f, full, null, transfer).use { drawn(w, h) { c -> it.draw(c, w.toFloat(), h.toFloat()) } }
                val actual = frame(f, layout, 16f / 9f, full, ready, transfer).use { drawn(w, h) { c -> it.draw(c, w.toFloat(), h.toFloat()) } }
                val (mean, most) = apart(expected, actual)
                val line = "$transfer $layout in $w×$h, voller Bereich $full: im Mittel %.2f, höchstens %d daneben".format(mean, most)
                println(line)
                if (mean > 0.3) bad += line
            }
        }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }

    /** Gleich nach einer neuen Fenstergröße liegen noch Bilder in der alten bereit: Dann zeichnet der Shader, scharf und an der richtigen Stelle. */
    @Test
    fun inAnotherSizeTheShaderDraws() {
        val f = source(YuvVideo.Layout.I420, 320, 180)
        val old = picture.make(f, 320, 180, YuvVideo.Matrix.BT601, false)
        val expected = frame(f, YuvVideo.Layout.I420, 16f / 9f, false, null).use { drawn(960, 540) { c -> it.draw(c, 960f, 540f) } }
        val actual = frame(f, YuvVideo.Layout.I420, 16f / 9f, false, old).use { drawn(960, 540) { c -> it.draw(c, 960f, 540f) } }
        assertEquals(0, apart(expected, actual).second)
    }

    /** Dafür ist es da: Zu zeichnen bleibt ein Bruchteil der Arbeit übrig. */
    @Test
    fun drawingItIsOnlyACopy() {
        val f = source(YuvVideo.Layout.I420, 1280, 720)
        val ready = picture.make(f, 1280, 720, YuvVideo.Matrix.BT709, false)
        fun cost(image: org.jetbrains.skia.Image?): Double = frame(f, YuvVideo.Layout.I420, 16f / 9f, false, image).use { picture ->
            Surface.makeRaster(ImageInfo(1280, 720, ColorType.BGRA_8888, ColorAlphaType.PREMUL)).use { surface ->
                (1..8).minOf { val from = System.nanoTime(); picture.draw(surface.canvas, 1280f, 720f); (System.nanoTime() - from) / 1e6 }
            }
        }
        val from = System.nanoTime()
        repeat(20) { picture.make(f, 1280, 720, YuvVideo.Matrix.BT709, false)!!.close() }
        val made = (System.nanoTime() - from) / 20e6
        val shader = cost(null)
        val copy = cost(ready)
        println("1280×720 auf einem Kern gezeichnet: Shader %.1f ms, fertiges Bild %.1f ms, es fertig zu machen %.1f ms".format(shader, copy, made))
        assertTrue("Shader $shader ms, fertiges Bild $copy ms", copy < shader / 5)
        val hdr = source(YuvVideo.Layout.P010, 3840, 2160)
        repeat(30) { picture.make(hdr, 1920, 1080, YuvVideo.Matrix.BT2020, false, YuvVideo.Transfer.PQ)!!.close() }
        val hdrMade = (1..10).minOf { val at = System.nanoTime(); picture.make(hdr, 1920, 1080, YuvVideo.Matrix.BT2020, false, YuvVideo.Transfer.PQ)!!.close(); (System.nanoTime() - at) / 1e6 }
        repeat(30) { picture.make(hdr, 1920, 1080, YuvVideo.Matrix.BT2020, true, YuvVideo.Transfer.PQ, DvColor.DEFAULT)!!.close() }
        val dolbyMade = (1..10).minOf { val at = System.nanoTime(); picture.make(hdr, 1920, 1080, YuvVideo.Matrix.BT2020, true, YuvVideo.Transfer.PQ, DvColor.DEFAULT)!!.close(); (System.nanoTime() - at) / 1e6 }
        println("4K für 1920×1080 fertig zu machen: HDR %.1f ms, Dolby Vision %.1f ms".format(hdrMade, dolbyMade))
    }

    @Test
    fun aComputerWithoutAGraphicsCardIsRecognised() {
        fun direct3d(card: String) = DrawnByProcessor.named("DIRECT3D", "GraphicsApi: DIRECT3D\nOS: Windows X64\nVideo card: $card\nTotal VRAM: 0 MB\n")
        assertTrue(direct3d("Microsoft Basic Render Driver"))
        assertFalse(direct3d("NVIDIA GeForce GTX 1650"))
        assertFalse(direct3d("Intel(R) UHD Graphics 620"))
        assertTrue(DrawnByProcessor.named("SOFTWARE_FAST", ""))
        assertTrue(DrawnByProcessor.named("SOFTWARE_COMPAT", ""))
        assertTrue(DrawnByProcessor.named("OPENGL", "Vendor: Microsoft Corporation\nModel: GDI Generic"))
        assertFalse(DrawnByProcessor.named("OPENGL", "Vendor: NVIDIA Corporation\nModel: GeForce"))
    }
}
