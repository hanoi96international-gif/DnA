package de.ayutv

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.SurfaceTexture
import android.media.ImageReader
import android.opengl.EGL14
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.ayutv.player.dna.engine.GlDeinterlacer
import de.ayutv.player.dna.engine.GlYuvRenderer
import de.ayutv.player.dna.engine.NativeVideo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * Halbbilder (1080i): In einem Bild stecken zwei, zeilenweise verwoben. Auf dem Bildschirm darf immer nur eines davon zu sehen sein, sonst hat alles
 * Bewegte Kämme. Hier ist das obere hell und das untere dunkel, mit eigenen Farben: Jede Zeile muss zum gewählten gehören, auch die oberste und
 * die unterste, und in der richtigen Reihenfolge. Der eigene Decoder zeigte bis 0.80.5 beide zugleich.
 *
 * Jede Art von Bild hat ihr eigenes Programm auf der Grafikkarte ([de.ayutv.player.dna.engine.GlPrograms]): Jedes muss sich übersetzen lassen und die richtigen
 * Farben zeigen, auch HDR für einen normalen Bildschirm, ganz und als Halbbild.
 */
@RunWith(AndroidJUnit4::class)
class HalfPicturesTest {
    private val width = 64
    private val height = 32

    /**
     * Liest mit, was auf den Schirm ginge. Die Fläche hat das Format, das Android beim Zeichnen wählt: ohne Deckkraft, wenn die Grafik keine dafür hat
     * (Emulator). Ein anderes nimmt der [ImageReader] nicht an.
     */
    private fun screen(times: Int = 1): ImageReader {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        assertTrue("eglInitialize", EGL14.eglInitialize(display, IntArray(2), 0, IntArray(2), 1))
        val alpha = IntArray(1)
        assertTrue("eglGetConfigAttrib", EGL14.eglGetConfigAttrib(display, GlYuvRenderer.sdrConfig(display), EGL14.EGL_ALPHA_SIZE, alpha, 0))
        return ImageReader.newInstance(width * times, height * times, if (alpha[0] == 0) PixelFormat.RGBX_8888 else PixelFormat.RGBA_8888, 3)
    }

    /** So groß war das letzte gelesene Bild. */
    private var size = 0 to 0

    /** Zeilen von oben nach unten (Rot, Grün, Blau) des nächsten Bildes. */
    private fun ImageReader.nextRows(): List<Triple<Int, Int, Int>> {
        val end = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < end) {
            val image = acquireNextImage()
            if (image == null) {
                Thread.sleep(5)
                continue
            }
            image.use {
                val plane = it.planes[0]
                size = it.width to it.height
                return (0 until it.height).map { y ->
                    val at = y * plane.rowStride + it.width / 2 * plane.pixelStride
                    Triple(plane.buffer.get(at).toInt() and 0xFF, plane.buffer.get(at + 1).toInt() and 0xFF, plane.buffer.get(at + 2).toInt() and 0xFF)
                }
            }
        }
        throw AssertionError("kein Bild")
    }

    private fun assertRows(what: String, rows: List<Triple<Int, Int, Int>>, red: Int, green: Int, blue: Int) = rows.forEachIndexed { y, (r, g, b) ->
        assertTrue("$what: Zeile $y ist $r/$g/$b statt $red/$green/$blue", abs(r - red) <= 4 && abs(g - green) <= 4 && abs(b - blue) <= 4)
    }

    /** Ebene, deren gerade Zeilen [top] sind und deren ungerade [bottom]. */
    private fun plane(w: Int, h: Int, top: Int, bottom: Int): ByteBuffer = ByteBuffer.allocateDirect(w * h).apply {
        for (y in 0 until h) for (x in 0 until w) put((if (y % 2 == 0) top else bottom).toByte())
        position(0)
    }

    /** BT.601 mit vollem Wertebereich. */
    private fun rgb(y: Int, u: Int, v: Int) = Triple(
        (y + 1.402 * (v - 128)).toInt().coerceIn(0, 255),
        (y - 0.344 * (u - 128) - 0.714 * (v - 128)).toInt().coerceIn(0, 255),
        (y + 1.772 * (u - 128)).toInt().coerceIn(0, 255),
    )

    /** BT.2020-Licht (Rot, Grün, Blau, 1 = Weiß) in BT.709, mit [curve] und Gamma 2.2 für den Bildschirm. */
    private fun ordinary(light: List<Double>, curve: (Double) -> Double): Triple<Int, Int, Int> {
        val (r, g, b) = light
        val l = listOf(1.6605 * r - 0.5876 * g - 0.0728 * b, -0.1246 * r + 1.1329 * g - 0.0083 * b, -0.0182 * r - 0.1006 * g + 1.1187 * b)
            .map { (Math.pow(curve(it.coerceAtLeast(0.0)).coerceIn(0.0, 1.0), 1 / 2.2) * 255).toInt() }
        return Triple(l[0], l[1], l[2])
    }

    /** HDR10 (PQ), 203 Nits = Weiß, Spitzen bis 1000 Nits weich abgerundet. */
    private fun fromPq(c: List<Double>): Triple<Int, Int, Int> = ordinary(c.map {
        val p = Math.pow(it / 255.0, 1 / 78.84375)
        Math.pow((p - 0.8359375).coerceAtLeast(0.0) / (18.8515625 - 18.6875 * p), 1 / 0.1593017578125) * 10_000 / 203
    }) { l -> l * (1 + l / (1000.0 / 203).let { it * it }) / (1 + l) }

    /** Die weiten Farben von BT.2020 mit gewöhnlicher Helligkeit. */
    private fun fromWide(c: List<Double>): Triple<Int, Int, Int> = ordinary(c.map { Math.pow(it / 255.0, 2.2) }) { it }

    @Test
    fun ownDecoderShowsEveryKindInItsColours() {
        val reader = screen()
        val renderer = GlYuvRenderer(reader.surface)
        try {
            val (y, u, v) = Triple(130, 120, 140)
            // BT.2020, voller Wertebereich.
            val bright = listOf(y + 1.4746 * (v - 128), y - 0.1646 * (u - 128) - 0.5714 * (v - 128), y + 1.8814 * (u - 128))
            for ((what, transfer, expected) in listOf(Triple("HDR10", 16, fromPq(bright)), Triple("HLG", 18, fromWide(bright)))) {
                val frame = NativeVideo.Frame(width, height, 9, transfer, true, plane(width, height, y, y), plane(width / 2, height / 2, u, u), plane(width / 2, height / 2, v, v))
                renderer.draw(frame, System.nanoTime(), halves = false)
                expected.let { (r, g, b) -> assertRows("$what, ganzes Bild", reader.nextRows(), r, g, b) }
                frame.fields = 1
                renderer.draw(frame, System.nanoTime(), halves = true)
                expected.let { (r, g, b) -> assertRows("$what, Halbbild", reader.nextRows(), r, g, b) }
            }
        } finally {
            renderer.release()
            reader.close()
        }
    }

    @Test
    fun ownDecoderShowsOneHalfAtATime() {
        val reader = screen()
        val renderer = GlYuvRenderer(reader.surface)
        try {
            val frame = NativeVideo.Frame(width, height, 5, 1, true, plane(width, height, 180, 60), plane(width / 2, height / 2, 140, 110), plane(width / 2, height / 2, 100, 150))
            val upper = rgb(180, 140, 100)
            val lower = rgb(60, 110, 150)
            for ((order, both) in listOf(1 to listOf(upper, lower), 2 to listOf(lower, upper))) {
                frame.fields = order
                renderer.draw(frame, System.nanoTime(), halves = true)
                both[0].let { (r, g, b) -> assertRows("Reihenfolge $order, erstes", reader.nextRows(), r, g, b) }
                renderer.drawSecond(frame, System.nanoTime())
                both[1].let { (r, g, b) -> assertRows("Reihenfolge $order, zweites", reader.nextRows(), r, g, b) }
            }
            // Ganze Bilder bleiben, wie sie sind.
            frame.fields = 0
            renderer.draw(frame, System.nanoTime(), halves = true)
            val rows = reader.nextRows().map { it.first + it.second + it.third }
            assertTrue("ganzes Bild verändert: $rows", rows.filterIndexed { y, _ -> y % 2 == 0 }.min() > rows.filterIndexed { y, _ -> y % 2 == 1 }.max() + 100)
        } finally {
            renderer.release()
            reader.close()
        }
    }

    /** Ein kleiner Film auf einem großen Schirm: gezeichnet wird er klein, und jede Zeile stimmt. Vergrößern ist Sache der Anzeige ([de.ayutv.player.dna.engine.PaintSize]). */
    @Test
    fun ownDecoderPaintsASmallFilmSmall() {
        val reader = screen(times = 4)
        val renderer = GlYuvRenderer(reader.surface, filmWidth = width, filmHeight = height)
        fun film(w: Int, h: Int) = NativeVideo.Frame(w, h, 5, 1, true, plane(w, h, 180, 60), plane(w / 2, h / 2, 140, 110), plane(w / 2, h / 2, 100, 150)).also { it.fields = 1 }
        fun both(what: String, w: Int, h: Int) {
            val frame = film(w, h)
            // Ändert sich die Größe mittendrin, gilt sie ab einem der nächsten Bilder.
            repeat(4) {
                renderer.draw(frame, System.nanoTime(), halves = true)
                reader.nextRows()
            }
            renderer.draw(frame, System.nanoTime(), halves = true)
            rgb(180, 140, 100).let { (r, g, b) -> assertRows("$what, oberes", reader.nextRows(), r, g, b) }
            assertEquals(what, w to h, size)
            renderer.drawSecond(frame, System.nanoTime())
            rgb(60, 110, 150).let { (r, g, b) -> assertRows("$what, unteres", reader.nextRows(), r, g, b) }
            assertEquals(what, w to h, size)
        }
        try {
            renderer.draw(film(width, height), System.nanoTime(), halves = true)
            reader.nextRows()
            assertEquals("gleich das erste", width to height, size)
            both("kleiner Film", width, height)
            both("dann ein größerer", width * 2, height * 2)
            both("so groß wie der Schirm", width * 4, height * 4)
            both("und wieder klein", width, height)
        } finally {
            renderer.release()
            reader.close()
        }
    }

    @Test
    fun deviceDecoderPaintsASmallFilmSmall() {
        val reader = screen(times = 4)
        val deinterlacer = GlDeinterlacer(reader.surface, height, videoWidth = width)
        val picture = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            for (y in 0 until height) for (x in 0 until width) picture.setPixel(x, y, if (y % 2 == 0) Color.rgb(200, 180, 160) else Color.rgb(40, 60, 80))
            (GlDeinterlacer::class.java.getDeclaredField("surfaceTexture").apply { isAccessible = true }.get(deinterlacer) as SurfaceTexture).setDefaultBufferSize(width, height)
            deinterlacer.expect(0, 0, intervalUs = 20_000_000)
            val seen = java.util.concurrent.LinkedBlockingQueue<Result<Pair<Pair<Int, Int>, List<Triple<Int, Int, Int>>>>>()
            deinterlacer.presented = { seen.add(runCatching { reader.nextRows().let { size to it } }) }
            val canvas = deinterlacer.inputSurface.lockCanvas(null)
            canvas.drawBitmap(picture, 0f, 0f, null)
            deinterlacer.inputSurface.unlockCanvasAndPost(canvas)
            for ((what, color) in listOf("oberes" to Triple(200, 180, 160), "unteres" to Triple(40, 60, 80))) {
                val (size, rows) = (seen.poll(20, java.util.concurrent.TimeUnit.SECONDS) ?: throw AssertionError("kein Bild")).getOrThrow()
                assertEquals(what, width to height, size)
                assertRows(what, rows, color.first, color.second, color.third)
            }
        } finally {
            deinterlacer.release()
            reader.close()
            picture.recycle()
        }
    }

    /** Zur Probe gezeichnet ist noch nicht zu sehen. Kommt es danach dran, geht genau dieses auf den Schirm, und was zu spät fertig wird, gar nicht. */
    @Test
    fun aRehearsedPictureIsNotSeenBeforeItsTurn() {
        val reader = screen()
        val renderer = GlYuvRenderer(reader.surface)
        fun picture(ptsUs: Long, y: Int, u: Int, v: Int) =
            NativeVideo.Frame(width, height, 5, 1, true, plane(width, height, y, y), plane(width / 2, height / 2, u, u), plane(width / 2, height / 2, v, v)).also { it.ptsUs = ptsUs }
        fun sees(what: String, y: Int, u: Int, v: Int) = rgb(y, u, v).let { (r, g, b) -> assertRows(what, reader.nextRows(), r, g, b) }
        try {
            val first = picture(0, 180, 140, 100)
            val second = picture(20_000, 60, 110, 150)
            renderer.draw(first, System.nanoTime(), halves = false)
            assertTrue(renderer.handedOver)
            sees("das erste", 180, 140, 100)
            repeat(3) { assertTrue("Probe", renderer.rehearse(second, halves = false) > 0) }
            assertTrue("zur Probe auf den Schirm gegangen", !renderer.handedOver && reader.acquireNextImage() == null)
            assertTrue("gehalten", renderer.holds(second, halves = false) && !renderer.holds(first, halves = false) && !renderer.holds(second, halves = true))
            renderer.draw(second, System.nanoTime(), halves = false, finish = true)
            assertTrue(renderer.handedOver && !renderer.holds(second, halves = false))
            sees("das zweite, schon gezeichnet", 60, 110, 150)
            // Ein anderes ist dran: Das geprobte stört nicht.
            renderer.rehearse(second, halves = false)
            renderer.draw(first, System.nanoTime(), halves = false)
            sees("ein anderes", 180, 140, 100)
            // Zu spät fertig.
            renderer.draw(second, System.nanoTime(), halves = false, finish = true, late = { true })
            assertTrue("zu spät und doch übergeben", !renderer.handedOver && !renderer.holds(second, halves = false) && reader.acquireNextImage() == null)
            renderer.draw(first, System.nanoTime(), halves = false, finish = true)
            sees("das danach", 180, 140, 100)
        } finally {
            renderer.release()
            reader.close()
        }
    }

    @Test
    fun deviceDecoderShowsOneHalfAtATime() {
        val reader = screen()
        val deinterlacer = GlDeinterlacer(reader.surface, height)
        val picture = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            for (y in 0 until height) for (x in 0 until width) picture.setPixel(x, y, if (y % 2 == 0) Color.rgb(200, 180, 160) else Color.rgb(40, 60, 80))
            // Die Größe gibt sonst der Decoder vor.
            (GlDeinterlacer::class.java.getDeclaredField("surfaceTexture").apply { isAccessible = true }.get(deinterlacer) as SurfaceTexture).setDefaultBufferSize(width, height)
            val surface = deinterlacer.inputSurface
            // Geprüft wird, was zu sehen ist, nicht wann: Käme das zweite Halbbild zu spät, ließe er es weg, und beim ersten Bild dauert das Zeichnen ohne Grafikchip
            // (Emulator) länger als die üblichen 20 ms dazwischen.
            deinterlacer.expect(0, 0, intervalUs = 20_000_000)
            assertTrue("Vor dem ersten Bild steht nicht fest, wie schnell sie zeichnet", deinterlacer.runUpUs < 0)
            // Jedes gleich abholen, bevor das nächste kommt: Liegt eins noch da, wirft Android es für das neue weg (Erzeuger und Abnehmer gehören beide der App). Auf
            // einem schnellen Rechner fehlte so das erste Halbbild.
            val seen = java.util.concurrent.LinkedBlockingQueue<Result<List<Triple<Int, Int, Int>>>>()
            deinterlacer.presented = { seen.add(runCatching { reader.nextRows() }) }
            fun next() = (seen.poll(20, java.util.concurrent.TimeUnit.SECONDS) ?: throw AssertionError("kein Bild")).getOrThrow()
            for (upperFirst in listOf(true, false)) {
                deinterlacer.topFirst = upperFirst
                val canvas = surface.lockCanvas(null)
                canvas.drawBitmap(picture, 0f, 0f, null)
                surface.unlockCanvasAndPost(canvas)
                repeat(2) { n ->
                    val what = "oberes zuerst $upperFirst, Halbbild ${n + 1}"
                    if (upperFirst == (n == 0)) assertRows(what, next(), 200, 180, 160) else assertRows(what, next(), 40, 60, 80)
                }
            }
            assertEquals("Auch die Probe ist nicht zu sehen", 4, deinterlacer.takeStats().first)
            assertEquals("Für ein Bild alle 20 s ist jede schnell genug", 0L, deinterlacer.runUpUs)
            // HDR10 für einen normalen Bildschirm, als Halbbilder.
            deinterlacer.pq = true
            deinterlacer.topFirst = true
            val halves = listOf(listOf(140, 130, 120), listOf(90, 100, 110))
            for (y in 0 until height) for (x in 0 until width) halves[y % 2].let { (r, g, b) -> picture.setPixel(x, y, Color.rgb(r, g, b)) }
            val canvas = surface.lockCanvas(null)
            canvas.drawBitmap(picture, 0f, 0f, null)
            surface.unlockCanvasAndPost(canvas)
            for (half in halves) fromPq(half.map { it.toDouble() }).let { (r, g, b) -> assertRows("HDR10, Halbbild $half", next(), r, g, b) }
        } finally {
            deinterlacer.release()
            reader.close()
            picture.recycle()
        }
    }
}
