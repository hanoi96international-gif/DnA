package de.ayutv

import android.graphics.Bitmap
import android.graphics.Color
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
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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

    private companion object {
        const val TAG = "AyuDolby"
    }
}
