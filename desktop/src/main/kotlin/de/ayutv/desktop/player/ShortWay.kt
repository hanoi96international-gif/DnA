package de.ayutv.desktop.player

import androidx.compose.runtime.staticCompositionLocalOf
import de.ayutv.desktop.Log
import org.jetbrains.skia.Canvas
import org.jetbrains.skiko.SkiaLayer
import org.jetbrains.skiko.SkiaLayerProperties
import org.jetbrains.skiko.SkikoRenderDelegate
import java.awt.Component
import java.awt.Container
import java.awt.GraphicsEnvironment
import java.awt.Window

/** Das Fenster, in dem die Oberfläche steht. */
val LocalVideoWindow = staticCompositionLocalOf<Window?> { null }

/**
 * Der kurze Weg eines Bildes ins Fenster, solange ein Video läuft (nur Oberflächen-Thread).
 *
 * Bis 0.80.5 übergab die Oberfläche jedes Bild mit „auf den Bildwechsel warten“ an Windows. Gemessen (Windows-Prüfrechner, 31.12.2026): Jedes
 * Bild wartete dort zwei Bildwechsel (32 ms) und danach noch einen, das nächste solange auf seine Reihe – von 50 Bildern je Sekunde kamen
 * 28 auf den Schirm, im Mittel 36, höchstens 58 ms nach ihrem Ton. Ohne das Warten kamen 47, eine Millisekunde nach der Übergabe. Reißen
 * kann das Bild dabei nicht: Windows setzt es selbst zum Bildwechsel in den Schirm.
 *
 * Das Warten hielt aber auch bewegte Oberflächen auf einem Bild je Bildwechsel. Das übernimmt hier [pace].
 */
internal class ShortWay private constructor(private val layer: SkiaLayer) {
    private var users = 0
    private var inner: SkikoRenderDelegate? = null
    private var lastNs = 0L
    private var atOnce = false

    /** Ein neues Bild ist da und wird mit dem nächsten Zeichnen zu sehen sein. */
    private var fresh = false

    /** Ein neues Bild ist unterwegs zu diesem Thread. */
    @Volatile private var coming = false

    /** Bildwechsel je Sekunde (0 = unbekannt). */
    @Volatile var rate = 0

    fun enter() {
        if (users++ > 0) return
        val before = layer.renderDelegate ?: return
        inner = before
        layer.renderDelegate = object : SkikoRenderDelegate {
            override fun onRender(canvas: Canvas, width: Int, height: Int, nanoTime: Long) = before.onRender(canvas, width, height, nanoTime + pace())
        }
        waitForScreen(layer.properties, false)
    }

    fun leave() {
        if (users == 0 || --users > 0) return
        waitForScreen(layer.properties, true)
        inner?.let { layer.renderDelegate = it }
        inner = null
    }

    /** Ein Bild, zu dem Ton läuft, ist fällig (jeder Thread): Eine bewegte Oberfläche hält es nicht auf. */
    fun coming() {
        coming = true
    }

    /** Dieses Bild ist hier angekommen. */
    fun arrived() {
        if (coming) fresh = true
        coming = false
    }

    /** Zeigt der Hauptbildschirm das Fenster? Nur dessen Bildwechsel nennt Windows. */
    val onMainScreen: Boolean get() = runCatching {
        layer.graphicsConfiguration.device == GraphicsEnvironment.getLocalGraphicsEnvironment().defaultScreenDevice
    }.getOrDefault(false)

    /** Zeichnet jetzt gleich und kehrt zurück, wenn das Bild an Windows übergeben ist. */
    fun now() {
        atOnce = true
        try {
            layer.renderImmediately()
        } finally {
            atOnce = false
        }
    }

    /**
     * Höchstens ein Bild je Bildwechsel, sonst zeichnete eine bewegte Oberfläche ohne Pause. Ein Videobild, zu dem Ton läuft, geht vor: Es
     * hat seine Zeit schon abgewartet. Liefert, wie lange gewartet wurde (ns).
     */
    private fun pace(): Long {
        val from = System.nanoTime()
        if (!atOnce && !fresh) {
            val until = nextRefresh(lastNs, from)
            // In kleinen Schritten: Kommt ein Videobild, geht es sofort weiter.
            while (!coming && until - System.nanoTime() > 500_000) Thread.sleep(1)
        }
        fresh = false
        lastNs = System.nanoTime()
        return lastNs - from
    }

    private fun nextRefresh(afterNs: Long, nowNs: Long): Long {
        if (nowNs - afterNs > 50_000_000) return nowNs
        val period = 1_000_000_000L / if (rate in 23..500) rate else 60
        val beat = ScreenClock.beat()?.takeIf { kotlin.math.abs(it.periodNs - period) < period / 20 } ?: return afterNs + period
        return beat.atNs + (Math.floorDiv(afterNs - beat.atNs, beat.periodNs) + 1) * beat.periodNs
    }

    companion object {
        private const val KEY = "dna.shortWay"
        private val field = runCatching { SkiaLayerProperties::class.java.getDeclaredField("isVsyncEnabled").apply { isAccessible = true } }
            .onFailure { Log.warn("Kurzer Bildweg geht nicht", it) }.getOrNull()

        /** Die Oberfläche fragt vor jedem Bild danach, umschalten lässt sie es von sich aus nur beim Anlegen des Fensters. */
        private fun waitForScreen(properties: SkiaLayerProperties, on: Boolean) = runCatching { field!!.setBoolean(properties, on) }.isSuccess

        /** Lässt sich das Warten in dieser Fassung der Oberfläche umschalten? */
        fun possible(): Boolean = SkiaLayerProperties(isVsyncEnabled = true).let { waitForScreen(it, false) && !it.isVsyncEnabled }

        /** Null = nicht unter Windows, oder dieses Fenster lässt sich nicht umstellen: Dann bleibt es beim langen Weg. */
        fun of(window: Component): ShortWay? {
            if (!System.getProperty("os.name").orEmpty().startsWith("Windows")) return null
            val layer = find(window) ?: return null
            (layer.getClientProperty(KEY) as? ShortWay)?.let { return it }
            // Steht das Warten schon aus oder lässt es sich nicht ändern, gibt es hier nichts zu tun.
            if (!layer.properties.isVsyncEnabled || !possible()) return null
            return ShortWay(layer).also { layer.putClientProperty(KEY, it) }
        }

        /** Die Zeichenfläche der Oberfläche in diesem Fenster. */
        fun layerOf(window: Component): SkiaLayer? = find(window)

        private fun find(at: Component): SkiaLayer? = at as? SkiaLayer ?: (at as? Container)?.components?.firstNotNullOfOrNull(::find)
    }
}
