package de.ayutv

import android.graphics.Bitmap
import android.graphics.Color
import android.opengl.GLES20
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.ayutv.data.db.HistoryKind
import de.ayutv.player.PlayerActivity
import de.ayutv.player.VodRequest
import de.ayutv.player.dna.engine.DnaEngineCore
import de.ayutv.player.dna.engine.DnaEnginePlayer
import de.ayutv.player.dna.engine.DvColor
import de.ayutv.player.dna.engine.GlDolbyVision
import de.ayutv.player.dna.engine.HdrVariant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.pow

/**
 * Film in Dolby Vision Profil 5 auf einem Handy ohne Dolby-Vision-Decoder: Was in der Bildfläche liegt, muss die richtigen Farben haben.
 * Ohne Umrechnung wäre Weiß grün und Rot lila (gemeldet am 26.12.). Der Film besteht aus Feldern zu 40×40 Punkten
 * (ci/make-test-media.sh); in der sechsten Reihe stehen Weiß, Rot, Grün, Blau, Gelb in der Helligkeit eines normalen Bildschirms.
 */
@RunWith(AndroidJUnit4::class)
class DolbyVisionPlayerTest {
    private val app = ApplicationProvider.getApplicationContext<AyuApp>()

    private fun waitFor(ms: Long, check: () -> Boolean): Boolean {
        val end = SystemClock.elapsedRealtime() + ms
        while (SystemClock.elapsedRealtime() < end) {
            if (check()) return true
            Thread.sleep(200)
        }
        return false
    }

    private fun View.pictureView(): SurfaceView? = when (this) {
        is SurfaceView -> this
        is ViewGroup -> (0 until childCount).firstNotNullOfOrNull { getChildAt(it).pictureView() }
        else -> null
    }

    private fun picture(scenario: ActivityScenario<PlayerActivity>): Bitmap? {
        val thread = HandlerThread("bild").apply { start() }
        try {
            val bitmap = Bitmap.createBitmap(640, 360, Bitmap.Config.ARGB_8888)
            val done = CountDownLatch(1)
            var code = -1
            scenario.onActivity { activity ->
                val view = activity.window.decorView.pictureView()
                if (view?.holder?.surface?.isValid == true) PixelCopy.request(view, bitmap, { code = it; done.countDown() }, Handler(thread.looper))
                else done.countDown()
            }
            done.await(5, TimeUnit.SECONDS)
            return bitmap.takeIf { code == PixelCopy.SUCCESS }
        } finally {
            thread.quitSafely()
        }
    }

    @Test
    fun profileFiveHasTheRightColours() {
        val request = VodRequest("test:vod:dolby", HistoryKind.VOD, "Dolby Vision", null, null, "http://10.0.2.2:8000/dolby5.mkv")
        ActivityScenario.launch<PlayerActivity>(PlayerActivity.vodIntent(app, request)).use { scenario ->
            fun player(): DnaEnginePlayer? {
                var found: DnaEnginePlayer? = null
                scenario.onActivity { found = it.player as? DnaEnginePlayer }
                return found
            }
            val plays = waitFor(60_000) { (player()?.renderedFrames ?: 0) > 10 }
            val decoder = player()?.videoDecoderName
            val journal = DnaEngineCore.journal().takeLast(25).joinToString("\n")
            assertTrue("Film läuft nicht ($decoder)\n$journal", plays)
            var seen = ""
            val right = waitFor(10_000) {
                val shot = picture(scenario) ?: return@waitFor false
                File(app.filesDir, "ci").mkdirs()
                File(app.filesDir, "ci/dolby.png").outputStream().use { shot.compress(Bitmap.CompressFormat.PNG, 100, it) }
                val colours = (0..4).map { shot.getPixel(it * 40 + 20, 5 * 40 + 20) }
                seen = colours.joinToString { "${Color.red(it)}/${Color.green(it)}/${Color.blue(it)}" }
                val (white, red, green, blue, yellow) = colours
                fun high(vararg v: Int) = v.all { it > 200 }
                fun low(vararg v: Int) = v.all { it < 70 }
                high(Color.red(white), Color.green(white), Color.blue(white)) &&
                    high(Color.red(red)) && low(Color.green(red), Color.blue(red)) &&
                    high(Color.green(green)) && low(Color.red(green), Color.blue(green)) &&
                    high(Color.blue(blue)) && low(Color.red(blue), Color.green(blue)) &&
                    high(Color.red(yellow), Color.green(yellow)) && low(Color.blue(yellow))
            }
            Log.i(TAG, "Farben: $seen über $decoder")
            assertTrue("Farben falsch: $seen über $decoder\n$journal", right)
            assertTrue("Nicht als Dolby Vision erkannt: $decoder", decoder.orEmpty().contains("Dolby Vision"))
        }
    }

    /** Ausgabe als echtes HDR: Was die Grafik für ein Feld schreibt, gegen dieselbe Rechnung in Kotlin. */
    @Test
    fun realHdrHasTheRightLight() {
        // Y, U, V (10 Bit): Grau, rötlich, bläulich, alle dunkler als das Weiß eines normalen Bildschirms.
        val fields = listOf(floatArrayOf(400f, 512f, 512f), floatArrayOf(420f, 470f, 580f), floatArrayOf(380f, 560f, 480f))
        for (hdr in HdrVariant.entries) for (field in fields) {
            val code = FloatArray(3) { field[it] / 1023f }
            val light = DvColor.DEFAULT.linear(code[0], code[1], code[2]).map { it.coerceAtLeast(0f) }
            val wanted = light.map { if (hdr.linear) (it * 10_000f / 203f).coerceAtMost(1f) else pq(it) }
            val seen = GlDolbyVision.withContext { drawField(hdr, code) }
            for (i in 0..2) assertTrue("${hdr.name}, ${field.toList()}: $seen statt $wanted", abs(seen[i] - wanted[i]) < 2.5f / 255f)
        }
    }

    /** Licht (1.0 = 10 000 Nits) → PQ-Wert. */
    private fun pq(light: Float): Float {
        val p = light.toDouble().pow(0.1593017578125)
        return ((0.8359375 + 18.8515625 * p) / (1 + 18.6875 * p)).pow(78.84375).toFloat()
    }

    private fun drawField(hdr: HdrVariant, code: FloatArray): List<Float> {
        val program = GlDolbyVision.planesProgram(hdr)
        GLES20.glUseProgram(program)
        val textures = IntArray(3).also { GLES20.glGenTextures(3, it, 0) }
        for (k in 0..2) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + k)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[k])
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
            val value = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(code[k]); position(0) }
            GLES30.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES30.GL_R16F, 1, 1, 0, GLES30.GL_RED, GLES20.GL_FLOAT, value)
            GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "sTex$k"), k)
        }
        GlDolbyVision.Uniforms(program).set(DvColor.DEFAULT)
        val quad = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            .apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }
        val aPos = GLES20.glGetAttribLocation(program, "aPos")
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, quad)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        val pixel = ByteBuffer.allocateDirect(4)
        GLES20.glReadPixels(0, 0, 1, 1, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixel)
        assertEquals("GL-Fehler", GLES20.GL_NO_ERROR, GLES20.glGetError())
        return (0..2).map { (pixel.get(it).toInt() and 0xff) / 255f }
    }

    private companion object {
        const val TAG = "AyuDolby"
    }
}
