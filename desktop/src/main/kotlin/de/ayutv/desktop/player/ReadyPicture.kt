package de.ayutv.desktop.player

import com.sun.jna.Pointer
import de.ayutv.player.dna.engine.DvColor
import org.bytedeco.ffmpeg.avutil.AVFrame
import org.bytedeco.ffmpeg.global.avutil.AV_PIX_FMT_BGR0
import org.bytedeco.ffmpeg.global.avutil.AV_PIX_FMT_YUV444P10LE
import org.bytedeco.ffmpeg.global.avutil.av_frame_alloc
import org.bytedeco.ffmpeg.global.avutil.av_frame_free
import org.bytedeco.ffmpeg.global.avutil.av_frame_get_buffer
import org.bytedeco.ffmpeg.global.avutil.av_frame_unref
import org.bytedeco.ffmpeg.global.avutil.av_opt_set_int
import org.bytedeco.ffmpeg.global.avutil.av_pix_fmt_desc_get
import org.bytedeco.ffmpeg.global.swscale.SWS_BILINEAR
import org.bytedeco.ffmpeg.global.swscale.SWS_CS_BT2020
import org.bytedeco.ffmpeg.global.swscale.SWS_CS_ITU601
import org.bytedeco.ffmpeg.global.swscale.SWS_CS_ITU709
import org.bytedeco.ffmpeg.global.swscale.sws_alloc_context
import org.bytedeco.ffmpeg.global.swscale.sws_freeContext
import org.bytedeco.ffmpeg.global.swscale.sws_getCoefficients
import org.bytedeco.ffmpeg.global.swscale.sws_init_context
import org.bytedeco.ffmpeg.global.swscale.sws_scale_frame
import org.bytedeco.ffmpeg.global.swscale.sws_setColorspaceDetails
import org.bytedeco.ffmpeg.swscale.SwsContext
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skiko.SkiaLayer
import java.awt.Component

/** Wie groß die Oberfläche das Bild gerade zeigt (Bildschirmpunkte). [fit] wie in [YuvFrame.draw]. */
internal data class ShownArea(val width: Int, val height: Int, val fit: Int)

/**
 * Zeichnet der Prozessor, was die Oberfläche zeichnet? Ohne Grafikkarte oder ihren Treiber, im Fernzugriff und in virtuellen Rechnern bildet Windows sie nach.
 */
internal object DrawnByProcessor {
    private val NAMES = listOf("Basic Render", "GDI Generic", "llvmpipe", "softpipe", "swrast", "SwiftShader")

    /** null = noch nicht zu sagen, weil die Oberfläche noch nichts gezeichnet hat. */
    fun at(window: Component): Boolean? {
        val layer: SkiaLayer = ShortWay.layerOf(window) ?: return false
        return runCatching { named(layer.renderApi.name, layer.renderInfo) }.getOrNull()
    }

    fun named(api: String, info: String): Boolean = api.startsWith("SOFTWARE") || NAMES.any { it in info }
}

/**
 * Rechnet ein Bild so groß und in den Farben fertig, wie es auf dem Bildschirm steht: Gezeichnet wird es dann nur noch kopiert. Für Rechner ohne Grafikkarte
 * ([DrawnByProcessor]).
 *
 * Dort zeichnete bis 0.80.5 die nachgebildete Karte, und zwar erst, wenn das Bild dran war: 11 ms Rechenzeit in einem kleinen Fenster, sonst auf vier Kerne
 * verteilt und nach 3 ms fertig. Windows verteilte es aber nicht immer. Dann rechnete einer allein, drei, vier Bilder hintereinander bis 21 ms lang, und sie
 * kamen bis 15 ms nach ihrem Ton (Windows-Prüfrechner 01.01., 4 von 42 Filmen). Hier ist es Arbeit auf Vorrat, neben dem Dekodieren.
 *
 * Nicht für mehrere Threads zugleich.
 */
internal class ReadyPicture : AutoCloseable {
    private val target: AVFrame = av_frame_alloc()
    private var sws: SwsContext? = null
    private var key: Any? = null
    private var colours: ScreenColours? = null
    private var coloursKey: Any? = null

    /**
     * [f] in [width] × [height]; null = geht nicht, dann zeichnet der Shader. [dolbyVision]: Farben dieses Bildes in Profil 5.
     */
    fun make(f: AVFrame, width: Int, height: Int, matrix: YuvVideo.Matrix, fullRange: Boolean, transfer: YuvVideo.Transfer = YuvVideo.Transfer.SDR, dolbyVision: DvColor? = null): Image? {
        if (width !in 1..MOST || height !in 1..MOST || f.width() < 1 || f.height() < 1) return null
        // HDR und Dolby Vision: erst nur die Größe, dann die Farben.
        val colours = if (transfer == YuvVideo.Transfer.SDR && dolbyVision == null) null else colours(transfer, matrix, fullRange, dolbyVision, av_pix_fmt_desc_get(f.format()).comp(0).depth())
        val format = if (colours == null) AV_PIX_FMT_BGR0 else AV_PIX_FMT_YUV444P10LE
        val wanted = listOf(f.width(), f.height(), f.format(), width, height, matrix, fullRange, format)
        if (wanted != key) {
            sws?.let { sws_freeContext(it) }
            sws = context(f, width, height, format, matrix, fullRange)
            av_frame_unref(target)
            target.format(format)
            target.width(width)
            target.height(height)
            if (sws != null && av_frame_get_buffer(target, 64) < 0) error("kein Speicher")
            key = wanted
        }
        if (sws_scale_frame(sws ?: return null, target, f) < 0) return null
        val bitmap = Bitmap()
        if (!bitmap.allocPixels(ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.OPAQUE), width * 4)) error("kein Speicher für ${width}×$height")
        val pixels = Pointer(bitmap.peekPixels()?.addr ?: error("Pixel nicht erreichbar"))
        if (colours == null) copy(pixels, width, height) else colour(colours, pixels, width, height)
        bitmap.setImmutable()
        return Image.makeFromBitmap(bitmap).also { bitmap.close() }
    }

    private fun copy(pixels: Pointer, width: Int, height: Int) {
        val pitch = target.linesize(0)
        val source = target.data(0).capacity(pitch.toLong() * height).asByteBuffer()
        val line = width * 4L
        if (pitch.toLong() == line) pixels.getByteBuffer(0, line * height).put(source)
        else for (y in 0 until height) pixels.getByteBuffer(line * y, line).put(source.limit(pitch * y + line.toInt()).position(pitch * y))
    }

    /** Alle Kerne zusammen, jeder einige Zeilen am Stück. */
    private fun colour(colours: ScreenColours, pixels: Pointer, width: Int, height: Int) {
        val planes = List(3) { Pointer(target.data(it).address()) }
        val pitches = List(3) { target.linesize(it).toLong() }
        java.util.stream.IntStream.range(0, (height + ROWS - 1) / ROWS).parallel().forEach { part ->
            val line = ScreenColours.Line(width)
            val codes = listOf(line.y, line.u, line.v)
            for (y in part * ROWS until minOf(height, (part + 1) * ROWS)) {
                for (i in 0..2) planes[i].read(pitches[i] * y, codes[i], 0, width)
                colours.row(line)
                pixels.write(width * 4L * y, line.out, 0, width)
            }
        }
    }

    /** Bei Dolby Vision kann jede Szene andere Farben haben, meist gelten sie aber lange. */
    private fun colours(transfer: YuvVideo.Transfer, matrix: YuvVideo.Matrix, fullRange: Boolean, dolbyVision: DvColor?, bits: Int): ScreenColours {
        val wanted = listOf(transfer, matrix, fullRange, bits, dolbyVision?.run { listOf(luma, chroma, low, high, ycc, offset, rgb).map { it.toList() } + peakNits })
        colours?.takeIf { wanted == coloursKey }?.let { return it }
        return ScreenColours(transfer, matrix, fullRange, dolbyVision, top = if (bits == 8) 1020f else 1023f).also {
            colours = it
            coloursKey = wanted
        }
    }

    private fun context(f: AVFrame, width: Int, height: Int, format: Int, matrix: YuvVideo.Matrix, fullRange: Boolean): SwsContext? {
        val made = sws_alloc_context() ?: error("kein Speicher")
        for ((name, value) in listOf(
            "srcw" to f.width(), "srch" to f.height(), "src_format" to f.format(), "dstw" to width, "dsth" to height, "dst_format" to format,
            "sws_flags" to SWS_BILINEAR, "threads" to Runtime.getRuntime().availableProcessors().coerceIn(1, 4),
        )) av_opt_set_int(made, name, value.toLong(), 0)
        val colours = sws_getCoefficients(
            when (matrix) {
                YuvVideo.Matrix.BT601 -> SWS_CS_ITU601
                YuvVideo.Matrix.BT709 -> SWS_CS_ITU709
                YuvVideo.Matrix.BT2020 -> SWS_CS_BT2020
            },
        )
        // Bleibt es YUV, bleiben auch die Werte, wie sie sind.
        val works = sws_init_context(made, null, null) >= 0 && (format != AV_PIX_FMT_BGR0 ||
            sws_setColorspaceDetails(made, colours, if (fullRange) 1 else 0, sws_getCoefficients(SWS_CS_ITU709), 1, 0, 1 shl 16, 1 shl 16) >= 0)
        if (!works) sws_freeContext(made)
        return made.takeIf { works }
    }

    override fun close() {
        sws?.let { sws_freeContext(it) }
        sws = null
        key = null
        av_frame_free(target)
    }

    private companion object {
        const val MOST = 8192
        /** So viele Zeilen rechnet ein Kern am Stück. */
        const val ROWS = 16
    }
}
