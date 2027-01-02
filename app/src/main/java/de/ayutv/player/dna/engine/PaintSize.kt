package de.ayutv.player.dna.engine

import android.view.Surface

/**
 * So groß zeichnet die App ihre Bilder: nie größer als den Film. Auf die ganze Fläche vergrößert sie die Anzeige des Geräts, wie beim Decoder des Geräts auch, und das
 * kostet nichts.
 *
 * Ohne das war jedes Bild so groß wie der Bildschirm: bei einem Sender mit 1280×720 gut doppelt so viele Bildpunkte wie nötig, bei 720×576 fünfmal so viele. Auf einem langsamen
 * Gerät schaffte die Anzeige so nur 35 bis 45 % der Bilder, obwohl der eigene Decoder alle schaffte (Gerätetest 01.01.).
 *
 * Nicht synchronisiert: alles auf dem Thread, der zeichnet.
 */
internal class PaintSize(private val set: (width: Int, height: Int) -> Unit) {
    /** So groß sind die Bilder gerade, weil der Film so groß ist; 0 = so groß wie die Fläche. */
    private var width = 0
    private var height = 0

    /** Bevor die App anfängt, auf die Fläche zu zeichnen: Von einem Film davor kann noch dessen Größe gelten. */
    fun begin(filmWidth: Int, filmHeight: Int, windowWidth: Int, windowHeight: Int) {
        width = 0
        height = 0
        if (smaller(filmWidth, filmHeight, windowWidth, windowHeight)) use(filmWidth, filmHeight) else set(0, 0)
    }

    /** Vor jedem Bild: Der Film ist [filmWidth]×[filmHeight], und es würde [nowWidth]×[nowHeight] groß. Ändert sich das, gilt es ab einem der nächsten. */
    fun fit(filmWidth: Int, filmHeight: Int, nowWidth: Int, nowHeight: Int) {
        if (filmWidth == width && filmHeight == height) return
        if (smaller(filmWidth, filmHeight, nowWidth, nowHeight)) use(filmWidth, filmHeight)
        else if (width > 0) use(0, 0) // Der Film ist jetzt größer: erst wieder so groß wie die Fläche, dann zeigt sich, ob das reicht.
    }

    private fun smaller(filmWidth: Int, filmHeight: Int, nowWidth: Int, nowHeight: Int) =
        filmWidth > 0 && filmHeight > 0 && filmWidth.toLong() * filmHeight < nowWidth.toLong() * nowHeight

    private fun use(width: Int, height: Int) {
        this.width = width
        this.height = height
        set(width, height)
    }

    companion object {
        /** Für diese Fläche, gleich mit der Größe des Films. Geht es nicht, bleibt alles so groß wie die Fläche. */
        fun on(surface: Surface, filmWidth: Int, filmHeight: Int): PaintSize {
            val size = PaintSize { width, height -> if (NativeVideo.available) runCatching { nativeSet(surface, width, height) } }
            val window = if (NativeVideo.available) runCatching { nativeWindow(surface) }.getOrDefault(0L) else 0L
            size.begin(filmWidth, filmHeight, (window shr 32).toInt(), window.toInt())
            return size
        }

        @JvmStatic private external fun nativeWindow(surface: Surface): Long
        @JvmStatic private external fun nativeSet(surface: Surface, width: Int, height: Int): Boolean
    }
}
