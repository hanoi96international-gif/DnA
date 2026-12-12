package de.ayutv.player

import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.PixelCopy
import android.view.SurfaceHolder
import android.view.SurfaceView

/**
 * Bild-Probe: kopiert, was gerade in der Bildfläche liegt (PixelCopy, 32×18 Punkte), auf einem eigenen Thread – bis
 * Android 13 kopiert PixelCopy synchron auf dem aufrufenden Thread, auf dem Hauptthread kostete das die Oberfläche.
 *
 * Kurzbericht 12.12.: DAZN 1 lief laut Engine normal (50 Bilder/s, nichts verworfen), der Fernseher zeigte eine
 * gleichmäßig lila Fläche. Ob das Bild schon so aus dem Decoder kam oder erst zwischen Fire TV und Fernseher (HDMI,
 * Farbformat) so wurde, stand nirgends. Die Probe liest den Puffer, den der Decoder geschrieben hat – nicht das, was
 * am Fernseher ankommt: zeigt sie Inhalt, liegt der Fehler hinter dem Gerät.
 */
internal class FrameProbe {
    private val thread = HandlerThread("dna-bildprobe").apply { start() }
    private val handler = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    private val bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
    private val pixels = IntArray(WIDTH * HEIGHT)

    /**
     * Gibt die Fläche frei, während kopiert wird: SurfaceView gibt sie gleich nach surfaceDestroyed frei, eine Kopie darf
     * dann nicht mehr laufen (sie läse aus einer freigegebenen Fläche). surfaceDestroyed wartet kurz auf eine laufende Kopie.
     */
    private val gate = Object()
    private var surfaceReady = false
    private var copying = false
    private var view: SurfaceView? = null
    private val callback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) = synchronized(gate) { surfaceReady = true }
        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
        override fun surfaceDestroyed(holder: SurfaceHolder) {
            synchronized(gate) {
                surfaceReady = false
                val until = SystemClock.elapsedRealtime() + 300
                while (copying) {
                    val left = until - SystemClock.elapsedRealtime()
                    if (left <= 0) break
                    runCatching { gate.wait(left) }
                }
            }
        }
    }

    /** Seit wann die laufende Kopie unterwegs ist (0 = keine). Hängt sie, hängt auch die Grafik des Geräts. */
    @Volatile var busySinceMs = 0L
        private set
    @Volatile private var released = false

    /**
     * Kopie von [target] anstoßen. [done] kommt auf dem Hauptthread: das Ergebnis oder null mit dem Fehlercode von
     * PixelCopy (-1: Fläche nicht bereit). false: nicht angestoßen (älteres Android, vorige Kopie läuft noch).
     */
    fun request(target: SurfaceView, done: (FrameLook.Look?, Int) -> Unit): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || released || busySinceMs != 0L) return false
        if (target !== view) {
            view?.holder?.removeCallback(callback)
            view = target
            target.holder.addCallback(callback)
            synchronized(gate) { surfaceReady = target.holder.surface?.isValid == true }
        }
        val surface = target.holder.surface ?: return false
        busySinceMs = SystemClock.elapsedRealtime()
        handler.post {
            val started = synchronized(gate) {
                if (!surfaceReady || released || !surface.isValid) false else { copying = true; true }
            }
            if (!started) {
                finish(null, -1, done)
                return@post
            }
            try {
                PixelCopy.request(surface, bitmap, { code ->
                    val look = if (code == PixelCopy.SUCCESS) {
                        bitmap.getPixels(pixels, 0, WIDTH, 0, 0, WIDTH, HEIGHT)
                        FrameLook.classify(pixels)
                    } else null
                    finish(look, code, done)
                }, handler)
            } catch (e: Exception) {
                finish(null, -1, done)
            } finally {
                // Bis Android 13 ist die Kopie hier schon fertig; danach liest PixelCopy selbst sicher weiter.
                synchronized(gate) {
                    copying = false
                    gate.notifyAll()
                }
            }
        }
        return true
    }

    private fun finish(look: FrameLook.Look?, code: Int, done: (FrameLook.Look?, Int) -> Unit) {
        busySinceMs = 0L
        if (!released) main.post { if (!released) done(look, code) }
    }

    /** Auf dem Hauptthread. */
    fun release() {
        if (released) return
        released = true
        view?.holder?.removeCallback(callback)
        view = null
        thread.quitSafely()
    }

    private companion object {
        const val WIDTH = 32
        const val HEIGHT = 18
    }
}
