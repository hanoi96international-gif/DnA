package de.ayutv

import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.ayutv.player.dna.engine.DnaEnginePlayer
import de.ayutv.player.dna.engine.SenderCheck
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/**
 * Der Sender ist schon da, die Bildfläche noch nicht: Auf einem langsamen Gerät geht die Seite erst nach über einer Sekunde auf. Der Ton lief so lange allein,
 * und das erste Bild kam 1,1 s zu spät (Gerätetest 01.01.). Er wartet jetzt darauf, und beide beginnen zusammen. Bleibt die Fläche aus, kommt der Ton allein.
 */
@RunWith(AndroidJUnit4::class)
class LateSurfaceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = ApplicationProvider.getApplicationContext<AyuApp>()

    private fun <T> onMain(read: () -> T): T {
        val result = AtomicReference<T>()
        inst.runOnMainSync { result.set(read()) }
        return result.get()
    }

    private fun waitFor(ms: Long, done: () -> Boolean): Boolean {
        val until = SystemClock.elapsedRealtime() + ms
        while (!done()) {
            if (SystemClock.elapsedRealtime() > until) return false
            Thread.sleep(20)
        }
        return true
    }

    private fun open(block: (DnaEnginePlayer) -> Unit) {
        SenderCheck.forget()
        val player = onMain {
            DnaEnginePlayer.preview(app.container.http) { null }.apply {
                setMediaItem(MediaItem.fromUri("http://10.0.2.2:8000/hd50.ts"))
                prepare()
                playWhenReady = true
            }
        }
        try {
            block(player)
        } finally {
            onMain { player.release() }
        }
    }

    /** Eine Fläche, die die Seite schon angemeldet hat und die es noch nicht gibt, wie jede [android.view.SurfaceView] beim Öffnen. */
    private class ComingHolder : SurfaceHolder {
        private val callbacks = ArrayList<SurfaceHolder.Callback>()
        private var surface: Surface? = null

        fun comes(now: Surface) {
            surface = now
            callbacks.toList().forEach { it.surfaceCreated(this) }
        }

        override fun addCallback(callback: SurfaceHolder.Callback) { callbacks += callback }
        override fun removeCallback(callback: SurfaceHolder.Callback) { callbacks -= callback }
        override fun getSurface(): Surface? = surface
        override fun getSurfaceFrame() = Rect(0, 0, 1920, 1080)
        override fun isCreating() = false
        @Deprecated("") override fun setType(type: Int) = Unit
        override fun setFixedSize(width: Int, height: Int) = Unit
        override fun setSizeFromLayout() = Unit
        override fun setFormat(format: Int) = Unit
        override fun setKeepScreenOn(on: Boolean) = Unit
        override fun lockCanvas(): Canvas? = null
        override fun lockCanvas(dirty: Rect?): Canvas? = null
        override fun unlockCanvasAndPost(canvas: Canvas?) = Unit
    }

    @Test
    fun theSoundWaitsForTheSurface() = waits { player ->
        { player.setVideoSurface(it) }
    }

    /** So macht es jede Seite: Sie meldet die Fläche an, kurz bevor es sie gibt. Zuerst galt das als „ohne Bild“. */
    @Test
    fun theSoundWaitsForASurfaceThatIsAnnounced() = waits { player ->
        val holder = ComingHolder()
        player.setVideoSurfaceHolder(holder)
        holder::comes
    }

    /** Auch beim Wechsel auf eine andere Fläche, etwa wenn die Seite ihre Ansicht austauscht. */
    @Test
    fun theSoundWaitsForTheNextSurface() = waits { player ->
        player.setVideoSurfaceHolder(ComingHolder())
        val holder = ComingHolder()
        player.setVideoSurfaceHolder(holder)
        holder::comes
    }

    /** [announce] läuft gleich nach dem Öffnen und ergibt, womit die Fläche später kommt. */
    private fun waits(announce: (DnaEnginePlayer) -> (Surface) -> Unit) = open { player ->
        val comes = onMain { announce(player) }
        val alone = waitFor(LATE_MS) { onMain { player.isPlaying } }
        val before = onMain { player.engineState() }
        val texture = onMain { SurfaceTexture(false).apply { setDefaultBufferSize(1920, 1080) } }
        val surface = Surface(texture)
        onMain { comes(surface) }
        val seen = waitFor(10_000) { onMain { player.isPlaying && player.shownMs >= 0 } }
        val (shown, at) = onMain { player.shownMs to player.currentPosition }
        Log.i(TAG, "Fläche nach $LATE_MS ms: Ton allein $alone, Bild $seen, erstes Bild bei $shown ms, Uhr bei $at ms (${onMain { player.engineState() }})")
        onMain { player.clearVideoSurface() }
        surface.release()
        texture.release()
        assertTrue("Der Ton lief ohne Bild los: $before", !alone)
        assertTrue("kein Bild", seen)
        assertTrue("Bild bei $shown ms, Uhr bei $at ms", abs(shown - at) < 400)
    }

    @Test
    fun withoutASurfaceTheSoundComesAlone() = open { player ->
        val from = SystemClock.elapsedRealtime()
        // Zweimal 4 s: bis der Vorrat reicht, und noch einmal für das erste Bild. Bis 0.80.5 galt das zweite je Tonpaket, und es waren 16 s.
        val runs = waitFor(10_000) { onMain { player.isPlaying && player.playbackState == Player.STATE_READY } }
        Log.i(TAG, "ohne Fläche: Ton $runs nach ${SystemClock.elapsedRealtime() - from} ms")
        assertTrue("ohne Bildfläche kein Ton: ${onMain { player.engineState() }}", runs)
    }

    private companion object {
        const val TAG = "AyuFlaeche"
        const val LATE_MS = 2_000L
    }
}
