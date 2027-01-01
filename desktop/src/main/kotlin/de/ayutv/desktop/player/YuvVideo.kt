package de.ayutv.desktop.player

import com.sun.jna.Native
import com.sun.jna.Pointer
import de.ayutv.player.dna.engine.DvColor
import de.ayutv.player.dna.engine.DvShader
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.FilterTileMode
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Matrix33
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.RuntimeEffect
import org.jetbrains.skia.RuntimeShaderBuilder
import org.jetbrains.skia.SamplingMode
import java.nio.ByteBuffer
import kotlin.math.roundToInt

/**
 * Schneller Videoweg für 4K: Die DNA Engine liefert das Bild als YUV 4:2:0 (drei Ebenen, bei 4K 12 MB statt 33 MB in RGB) und
 * die Grafikkarte rechnet die Farben per Shader um. Das spart die Umrechnung in RGB auf dem Prozessor (bei 4K mit
 * 50 Bildern die teuerste Arbeit) und eine Kopie je Bild.
 *
 * Dabei richtig: Farbmatrix nach Auflösung (BT.601 für SD, BT.709 für HD, BT.2020 für UHD), Seitenverhältnis aus dem
 * Stream (anamorphes SD in 16:9) und HDR: PQ (HDR10) und HLG werden auf einen normalen Bildschirm abgebildet
 * (Tonwerte und Farbraum), statt blass und flau zu erscheinen. Dolby Vision Profil 5 hat gar keine normalen Farben (IPT) und
 * wird mit den Angaben im Film umgerechnet ([DvShader]) – ohne das wäre es grün und lila.
 */
object YuvVideo {
    /** HDR-Art des Bildes. */
    enum class Transfer { SDR, PQ, HLG }

    /**
     * Wie das Bild abgelegt ist.
     * - [I420]: drei Ebenen mit 8 Bit (bisheriger Weg, „Kompatibel“).
     * - [NV12]: Helligkeit + Farbe verschränkt, 8 Bit. So liefert die Hardware-Dekodierung das Bild ohnehin; die Engine muss
     *   nichts umsortieren (bei 4K mit 50 Bildern spart das je Sekunde rund 600 MB Speicherverkehr).
     * - [P010]: wie NV12, aber mit 10 Bit je Wert (in 16 Bit). Für HDR und 10-Bit-HEVC: keine Abstufungen („Banding“)
     *   in Himmel und Verläufen, weil die volle Genauigkeit bis in die Tonwertanpassung erhalten bleibt.
     * - [I010]: drei Ebenen mit 10 Bit (in 16 Bit, Wert in den unteren Bits). So liefert der Software-Decoder 10-Bit-HEVC
     *   (4K HDR ohne Grafikkarten-Dekodierung): keine Umwandlung nötig, die bei 4K50 den Prozessor ausbremsen würde.
     */
    enum class Layout(
        val chroma: String,
        val planes: Int,
        /** 10 Bit je Wert, in zwei Bytes. */
        val deep: Boolean,
        /** Der höchste Codewert (255 bzw. 1023), so wie der Shader ihn liest: 0–1 bezogen auf ein bzw. zwei Bytes. */
        val top: Float,
    ) {
        I420("I420", 3, false, 1f),
        NV12("NV12", 2, false, 1f),
        // 10 Bit in den oberen bzw. unteren Bits.
        P010("P010", 2, true, 1023f * 64 / 65535),
        I010("I010", 3, true, 1023f / 65535),
    }

    /** Farbmatrix (Luma-Anteile Rot/Blau) nach Norm. */
    enum class Matrix(val kr: Float, val kb: Float) {
        BT601(0.299f, 0.114f),
        BT709(0.2126f, 0.0722f),
        BT2020(0.2627f, 0.0593f),
    }

    /** Pitch (Zeilenlänge in Bytes) und Zeilen je Ebene für [layout] (ausgerichtet auf 32 bzw. 16). */
    fun planes(width: Int, height: Int, layout: Layout = Layout.I420): Pair<IntArray, IntArray> {
        val cw = (width + 1) / 2
        val ch = (height + 1) / 2
        return when (layout) {
            Layout.I420 -> intArrayOf(align(width, 32), align(cw, 32), align(cw, 32)) to intArrayOf(align(height, 16), align(ch, 16), align(ch, 16))
            // Farbebene: je Bildpunkt-Paar U und V nebeneinander (NV12: 2 Bytes, P010: 4 Bytes).
            Layout.NV12 -> intArrayOf(align(width, 32), align(cw * 2, 32)) to intArrayOf(align(height, 16), align(ch, 16))
            Layout.P010 -> intArrayOf(align(width * 2, 32), align(cw * 4, 32)) to intArrayOf(align(height, 16), align(ch, 16))
            Layout.I010 -> intArrayOf(align(width * 2, 32), align(cw * 2, 32), align(cw * 2, 32)) to intArrayOf(align(height, 16), align(ch, 16), align(ch, 16))
        }
    }

    /**
     * Breite der Ebene [index] als Graustufenbild in Bytes: Alle Ebenen werden als 8-Bit-Graustufen hochgeladen (das
     * kann jede Grafik); verschränkte Farbe (U/V) und 16-Bit-Werte setzt der Shader selbst zusammen.
     */
    fun byteWidth(layout: Layout, index: Int, width: Int): Int {
        val cw = (width + 1) / 2
        return when (layout) {
            Layout.I420 -> if (index == 0) width else cw
            Layout.NV12 -> if (index == 0) width else cw * 2
            Layout.P010 -> if (index == 0) width * 2 else cw * 4
            Layout.I010 -> if (index == 0) width * 2 else cw * 2
        }
    }

    private fun align(value: Int, to: Int) = (value + to - 1) / to * to

    /** Helligkeit und Farbe eines Bildpunkts als `float3 picture(float2 p)` (0–1 bezogen auf 8 bzw. 16 Bit), nur das Nötige für dieses Format. */
    private fun reading(layout: Layout): String = when (layout) {
        // Die Grafik filtert selbst.
        Layout.I420 -> """
float3 picture(float2 p) {
    return float3(luma.eval(p).r, cb.eval(p * 0.5).r, cr.eval(p * 0.5).r);
}
"""
        Layout.NV12 -> byte("cb") + """
float2 chromaAt(float2 t) {
    t = clamp(t, float2(0.0), chromaSize - 1.0);
    return float2(cbByte(2.0 * t.x, t.y), cbByte(2.0 * t.x + 1.0, t.y));
}
$CHROMA_LINEAR
float3 picture(float2 p) {
    return float3(luma.eval(p).r, chromaLinear(p * 0.5));
}
"""
        Layout.P010, Layout.I010 -> word("luma") + word("cb") + (if (layout == Layout.I010) word("cr") else "") + """
float lumaAt(float2 t) {
    t = clamp(t, float2(0.0), lumaSize - 1.0);
    return lumaWord(2.0 * t.x, t.y);
}

float2 chromaAt(float2 t) {
    t = clamp(t, float2(0.0), chromaSize - 1.0);
    return ${if (layout == Layout.P010) "float2(cbWord(4.0 * t.x, t.y), cbWord(4.0 * t.x + 2.0, t.y))" else "float2(cbWord(2.0 * t.x, t.y), crWord(2.0 * t.x, t.y))"};
}

float lumaLinear(float2 p) {
    float2 q = p - 0.5;
    float2 i = floor(q);
    float2 f = q - i;
    return mix(mix(lumaAt(i), lumaAt(i + float2(1.0, 0.0)), f.x), mix(lumaAt(i + float2(0.0, 1.0)), lumaAt(i + float2(1.0, 1.0)), f.x), f.y);
}
$CHROMA_LINEAR
float3 picture(float2 p) {
    return float3(lumaLinear(p), chromaLinear(p * 0.5));
}
"""
    }

    /** Ein Bildpunkt (ganzzahlig) der Ebene [plane] als Graustufe; sie wird dafür ohne Filter gelesen. Je Ebene eine eigene Funktion: Übergeben lässt sie sich nicht. */
    private fun byte(plane: String) = """
float ${plane}Byte(float x, float y) {
    return $plane.eval(float2(x + 0.5, y + 0.5)).r;
}
"""

    /** Zwei Bytes der Ebene [plane] als ein Wert, das untere zuerst. */
    private fun word(plane: String) = byte(plane) + """
float ${plane}Word(float x, float y) {
    return (${plane}Byte(x + 1.0, y) * 255.0 * 256.0 + ${plane}Byte(x, y) * 255.0) / 65535.0;
}
"""

    /** Bilinear wie die Grafikkarte, aber selbst gerechnet: Verschränkte Werte dürfen nicht gemischt werden. */
    private const val CHROMA_LINEAR = """
float2 chromaLinear(float2 p) {
    float2 q = p - 0.5;
    float2 i = floor(q);
    float2 f = q - i;
    return mix(mix(chromaAt(i), chromaAt(i + float2(1.0, 0.0)), f.x), mix(chromaAt(i + float2(0.0, 1.0)), chromaAt(i + float2(1.0, 1.0)), f.x), f.y);
}
"""

    /** HDR: in Licht (Nits) zurückrechnen, BT.2020 → BT.709, Tonwerte auf SDR (Weiß = 203 Nits) abbilden. */
    private const val TO_SDR = """
half4 shown(float3 rgb) {
    float3 nits = toNits(rgb);
    float3 lin = float3(
        1.6605 * nits.r - 0.5876 * nits.g - 0.0728 * nits.b,
        -0.1246 * nits.r + 1.1329 * nits.g - 0.0083 * nits.b,
        -0.0182 * nits.r - 0.1006 * nits.g + 1.1187 * nits.b
    ) / 203.0;
    lin = max(lin, float3(0.0));
    float l = dot(lin, float3(0.2126, 0.7152, 0.0722));
    float white = max(peak / 203.0, 1.0);
    // Bis 80 % des SDR-Weiß unverändert (Hauttöne, Mitten wie gemastert); darüber werden die Spitzlichter bis zur
    // Spitzenhelligkeit weich in den Rest gerundet statt abgeschnitten (ähnlich BT.2390).
    const float knee = 0.8;
    float mapped = l;
    if (l > knee) {
        float x = (l - knee) / (1.0 - knee);
        float w = max((white - knee) / (1.0 - knee), 1.0001);
        mapped = knee + (1.0 - knee) * min(x * (1.0 + x / (w * w)) / (1.0 + x), 1.0);
    }
    float3 out3 = l > 1e-6 ? lin * (mapped / l) : lin;
    return half4(half3(srgbEncode(out3)), 1.0);
}
"""

    private const val SRGB = """
float3 srgbEncode(float3 v) {
    v = clamp(v, 0.0, 1.0);
    return mix(v * 12.92, 1.055 * pow(v, float3(1.0 / 2.4)) - 0.055, step(0.0031308, v));
}
"""

    /** Aus den Farben des Bildes die des Bildschirms (sRGB) als `half4 shown(float3 rgb)`. */
    private fun showing(transfer: Transfer): String = when (transfer) {
        Transfer.SDR -> """
half4 shown(float3 rgb) {
    return half4(half3(clamp(rgb, 0.0, 1.0)), 1.0);
}
"""
        Transfer.PQ -> """
float3 toNits(float3 e) {
    float3 p = pow(clamp(e, 0.0, 1.0), float3(1.0 / 78.84375));
    float3 num = max(p - 0.8359375, float3(0.0));
    float3 den = 18.8515625 - 18.6875 * p;
    return pow(num / den, float3(1.0 / 0.1593017578125)) * 10000.0;
}
$SRGB$TO_SDR"""
        Transfer.HLG -> """
float3 toNits(float3 e) {
    e = clamp(e, 0.0, 1.0);
    float3 low = e * e / 3.0;
    float3 high = (exp((e - 0.55991073) / 0.17883277) + 0.28466892) / 12.0;
    float3 scene = mix(low, high, step(0.5, e));
    float ys = dot(scene, float3(0.2627, 0.6780, 0.0593));
    return scene * pow(max(ys, 1e-6), 0.2) * 1000.0;
}
$SRGB$TO_SDR"""
    }

    /**
     * Der Shader für genau dieses Bild: Ebenen lesen, Farbmatrix, Wertebereich, HDR-Anpassung. Ausgabe in sRGB für den Bildschirm.
     *
     * Je Format und Farbart ein eigener, nicht einer mit Abfragen: Zeichnet der Prozessor (kein Grafiktreiber, Fernzugriff), rechnet er für jeden
     * Bildpunkt beide Zweige jeder Abfrage aus. Bis 0.80.5 las er so auch ein gewöhnliches Bild in allen vier Formaten und mit der HDR-Umrechnung (ein Bild in 1280×720 in
     * NV12: 211 statt 57 ms).
     */
    internal fun sksl(layout: Layout, transfer: Transfer, dolbyVision: Boolean): String {
        return """
uniform shader luma;
uniform shader cb;
uniform shader cr;
uniform float2 lumaSize;   // Bildpunkte der Helligkeit
uniform float2 chromaSize; // Bildpunkte der Farbe
uniform float3 zero;       // Farbmatrix und Wertebereich, siehe [YuvFrame.toRgb]
uniform float3 red;
uniform float3 green;
uniform float3 blue;
uniform float peak;        // Spitzenhelligkeit des Inhalts (Nits) für die Tonwertanpassung
${reading(layout)}
""" + (if (dolbyVision) SRGB + DvShader.SOURCE + """
half4 main(float2 p) {
    return half4(half3(srgbEncode(dvSdr(dvLight(picture(p) / ${layout.top})))), 1.0);
}
""" else showing(transfer) + """
half4 main(float2 p) {
    float3 yuv = picture(p) - zero;
    return shown(float3(dot(red, yuv), dot(green, yuv), dot(blue, yuv)));
}
""")
    }

    private val effects = java.util.concurrent.ConcurrentHashMap<String, java.util.Optional<RuntimeEffect>>()

    /**
     * Übersetzter Shader für dieses Bild, jeder einmal beim ersten Mal; null, wenn die Grafik das nicht kann (dann nimmt der Player den RGB-Weg).
     * [dolbyVision]: mit der Umrechnung für Profil 5.
     */
    fun effect(layout: Layout, transfer: Transfer, dolbyVision: Boolean = false): RuntimeEffect? {
        val kind = if (dolbyVision) "$layout Dolby Vision" else "$layout $transfer"
        return effects.computeIfAbsent(kind) {
            java.util.Optional.ofNullable(runCatching { RuntimeEffect.makeForShader(sksl(layout, transfer, dolbyVision)) }
                .onFailure { de.ayutv.desktop.Log.warn("Shader $kind: ${it.message}") }.getOrNull())
        }.orElse(null)
    }

    val available: Boolean by lazy { Layout.entries.all { layout -> Transfer.entries.all { effect(layout, it) != null } } }

    /** Ebene aus dem Puffer des Decoders kopieren (eine Kopie im nativen Speicher, ohne Umweg über Java). */
    fun copyPlane(source: ByteBuffer, pitch: Int, width: Int, height: Int): Image {
        val info = ImageInfo(width, height, ColorType.GRAY_8, ColorAlphaType.OPAQUE)
        val bitmap = Bitmap()
        if (!bitmap.allocPixels(info, pitch)) error("kein Speicher für ${width}×$height")
        // Skia legt nur (Zeilen − 1) × Abstand + Breite an: die letzte Zeile ohne Polster (sonst schreibt die Kopie
        // über das Ende hinaus, sobald der Zeilenabstand größer ist als die Breite).
        val size = pitch * (height - 1) + width
        val pixels = bitmap.peekPixels() ?: error("Pixel nicht erreichbar")
        val target = Pointer(pixels.addr).getByteBuffer(0, size.toLong())
        val view = source.duplicate()
        view.rewind()
        view.limit(minOf(size, view.capacity()))
        target.put(view)
        bitmap.setImmutable()
        return Image.makeFromBitmap(bitmap).also { bitmap.close() }
    }

    /** Für Tests: Ebene aus einem Byte-Feld. */
    fun planeFrom(bytes: ByteArray, pitch: Int, width: Int, height: Int): Image {
        val buffer = ByteBuffer.allocateDirect(bytes.size).put(bytes)
        return copyPlane(buffer, pitch, width, height)
    }

    /** Für Tests und den Starttest: einfarbiges Bild in [layout] aus 8-Bit-Codewerten (bei P010 ×4). */
    fun solid(layout: Layout, width: Int, height: Int, y: Int, u: Int, v: Int, transfer: Transfer = Transfer.SDR): YuvFrame {
        val (pitches, lines) = planes(width, height, layout)
        val cw = (width + 1) / 2
        val ch = (height + 1) / 2
        fun plane(index: Int, w: Int, h: Int, pattern: ByteArray): Image {
            val bytes = ByteArray(pitches[index] * lines[index]) { pattern[(it % pitches[index]) % pattern.size] }
            return planeFrom(bytes, pitches[index], byteWidth(layout, index, width), h)
        }
        fun p010(code8: Int): ByteArray { val word = (code8 * 4) shl 6; return byteArrayOf(word.toByte(), (word shr 8).toByte()) }
        fun i010(code8: Int): ByteArray { val word = code8 * 4; return byteArrayOf(word.toByte(), (word shr 8).toByte()) }
        return when (layout) {
            Layout.I420 -> YuvFrame(plane(0, width, height, byteArrayOf(y.toByte())), plane(1, cw, ch, byteArrayOf(u.toByte())), plane(2, cw, ch, byteArrayOf(v.toByte())), width, height, width.toFloat() / height, transfer)
            Layout.NV12 -> YuvFrame(plane(0, width, height, byteArrayOf(y.toByte())), plane(1, cw, ch, byteArrayOf(u.toByte(), v.toByte())), null, width, height, width.toFloat() / height, transfer, layout = layout)
            Layout.P010 -> YuvFrame(plane(0, width, height, p010(y)), plane(1, cw, ch, p010(u) + p010(v)), null, width, height, width.toFloat() / height, transfer, layout = layout)
            Layout.I010 -> YuvFrame(plane(0, width, height, i010(y)), plane(1, cw, ch, i010(u)), plane(2, cw, ch, i010(v)), width, height, width.toFloat() / height, transfer, layout = layout)
        }
    }

    /** Adresse eines direkten Puffers (nur zur Kontrolle, ob der Decoder wirklich native Puffer liefert). */
    fun isNative(buffer: ByteBuffer): Boolean = buffer.isDirect && Pointer.nativeValue(Native.getDirectBufferPointer(buffer)) != 0L

    /** So groß ist ein Bild mit [aspect] in einer Fläche von [width] × [height] zu sehen ([fit] wie in [YuvFrame.draw]). Gefüllt ragt es darüber hinaus. */
    fun shownSize(width: Float, height: Float, aspect: Float, fit: Int): Pair<Float, Float> {
        val wider = width / height > aspect
        return when {
            fit == 2 -> width to height
            fit == 1 && wider -> width to width / aspect
            fit == 1 -> height * aspect to height
            wider -> height * aspect to height
            else -> width to width / aspect
        }
    }

    /** Passende Farbmatrix: UHD/HDR = BT.2020, HD = BT.709, SD = BT.601. */
    fun matrixFor(height: Int, transfer: Transfer): Matrix = when {
        transfer != Transfer.SDR || height >= 2000 -> Matrix.BT2020
        height >= 700 -> Matrix.BT709
        else -> Matrix.BT601
    }
}

/**
 * Ein Bild in drei Ebenen. [aspect] ist das Seitenverhältnis, wie es gezeigt werden soll (Breite/Höhe).
 * Gehört nach dem Zeichnen der Oberfläche; [close] gibt den Speicher sofort frei.
 */
class YuvFrame(
    val y: Image,
    /** Farbe: bei I420 nur U, bei NV12/P010 U und V verschränkt. */
    val u: Image,
    /** Nur bei I420. */
    val v: Image?,
    val width: Int,
    val height: Int,
    val aspect: Float,
    val transfer: YuvVideo.Transfer,
    val fullRange: Boolean = false,
    val peakNits: Float = 1000f,
    val layout: YuvVideo.Layout = YuvVideo.Layout.I420,
    /** Dolby Vision Profil 5: Farben dieses Bildes; null = normales Bild. */
    val dolbyVision: DvColor? = null,
) : AutoCloseable {
    /** Dasselbe Bild, schon fertig in der Größe, in der es zu sehen ist ([ReadyPicture]); null = die Grafikkarte rechnet. */
    @Volatile internal var ready: Image? = null
        private set
    /** Für diese Fläche wurde es fertig gemacht (oder es ging nicht). */
    @Volatile internal var readyFor: ShownArea? = null
        private set

    /** Nur solange es auf Vorrat liegt und niemand es zeichnet. */
    internal fun prepare(area: ShownArea, image: Image?) {
        ready?.close()
        ready = image
        readyFor = area
    }

    val matrix: YuvVideo.Matrix = YuvVideo.matrixFor(height, transfer)

    /** Die Werte für Schwarz und Grau und dann Rot, Grün und Blau aus den drei gelesenen Werten (Y, U, V), für den Shader: einmal je Bild statt je Bildpunkt gerechnet. */
    private fun toRgb(): List<FloatArray> {
        val one = layout.top / (if (layout.deep) 1023f else 255f) * (if (layout.deep) 4f else 1f)
        val kr = matrix.kr
        val kb = matrix.kb
        // Begrenzter Bereich (16–235/240, bei 10 Bit 64–940/960) ist bei Fernsehen üblich.
        val ys = 1f / if (fullRange) layout.top else 219f * one
        val cs = 1f / if (fullRange) layout.top else 224f * one
        val rv = 2f * (1f - kr) * cs
        val bu = 2f * (1f - kb) * cs
        val kg = 1f - kr - kb
        return listOf(
            floatArrayOf(if (fullRange) 0f else 16f * one, 128f * one, 128f * one),
            floatArrayOf(ys, 0f, rv),
            floatArrayOf(ys, -kb * bu / kg, -kr * rv / kg),
            floatArrayOf(ys, bu, 0f),
        )
    }

    /** In [dstWidth] × [dstHeight] zeichnen. [fit]: 0 = ganzes Bild (schwarze Ränder), 1 = Bild füllen (Ränder abschneiden), 2 = strecken. */
    fun draw(canvas: Canvas, dstWidth: Float, dstHeight: Float, fit: Int = 0) {
        if (dstWidth <= 0f || dstHeight <= 0f) return
        val (shownWidth, shownHeight) = YuvVideo.shownSize(dstWidth, dstHeight, aspect, fit)
        val ready = ready
        if (ready != null && ready.width == shownWidth.roundToInt() && ready.height == shownHeight.roundToInt()) return copy(ready, canvas, dstWidth, dstHeight)
        val dv = dolbyVision?.takeIf { YuvVideo.effect(layout, transfer, dolbyVision = true) != null }
        val effect = YuvVideo.effect(layout, transfer, dolbyVision = dv != null) ?: return
        val left = (dstWidth - shownWidth) / 2f
        val top = (dstHeight - shownHeight) / 2f
        val builder = RuntimeShaderBuilder(effect)
        // Ein Byte je Wert und eine Ebene für sich: die Grafikkarte filtert. Sonst Bytes unverändert lesen, der Shader filtert selbst.
        val lumaSampling = if (layout.deep) SamplingMode.DEFAULT else SamplingMode.LINEAR
        val chromaSampling = if (layout == YuvVideo.Layout.I420) SamplingMode.LINEAR else SamplingMode.DEFAULT
        builder.child("luma", y.makeShader(FilterTileMode.CLAMP, FilterTileMode.CLAMP, lumaSampling, null))
        builder.child("cb", u.makeShader(FilterTileMode.CLAMP, FilterTileMode.CLAMP, chromaSampling, null))
        builder.child("cr", (v ?: u).makeShader(FilterTileMode.CLAMP, FilterTileMode.CLAMP, chromaSampling, null))
        builder.uniform("lumaSize", width.toFloat(), height.toFloat())
        builder.uniform("chromaSize", ((width + 1) / 2).toFloat(), ((height + 1) / 2).toFloat())
        for ((name, v) in listOf("zero", "red", "green", "blue") zip toRgb()) builder.uniform(name, v[0], v[1], v[2])
        builder.uniform("peak", peakNits)
        if (dv != null) {
            builder.uniform(DvShader.LUMA, dv.luma)
            builder.uniform(DvShader.CHROMA, dv.chroma)
            builder.uniform(DvShader.LOW, dv.low)
            builder.uniform(DvShader.HIGH, dv.high)
            builder.uniform(DvShader.YCC, dv.ycc)
            builder.uniform(DvShader.OFFSET, dv.offset)
            builder.uniform(DvShader.RGB, dv.rgb)
            builder.uniform(DvShader.PEAK, dv.peakNits)
        }
        // Bildschirmpunkt → Bildpunkt der Y-Ebene.
        val sx = width / shownWidth
        val sy = height / shownHeight
        val local = Matrix33(1f / sx, 0f, left, 0f, 1f / sy, top, 0f, 0f, 1f)
        val shader = builder.makeShader(local)
        Paint().use { paint ->
            paint.shader = shader
            canvas.drawRect(Rect.makeXYWH(maxOf(left, 0f), maxOf(top, 0f), minOf(shownWidth, dstWidth), minOf(shownHeight, dstHeight)), paint)
        }
        shader.close()
        builder.close()
    }

    /** Punkt für Punkt in die Mitte. Was über den Rand ragt, bleibt weg. */
    private fun copy(picture: Image, canvas: Canvas, dstWidth: Float, dstHeight: Float) {
        val left = ((dstWidth - picture.width) / 2f).roundToInt().toFloat()
        val top = ((dstHeight - picture.height) / 2f).roundToInt().toFloat()
        val width = minOf(picture.width.toFloat(), dstWidth)
        val height = minOf(picture.height.toFloat(), dstHeight)
        canvas.drawImageRect(picture, Rect.makeXYWH(maxOf(-left, 0f), maxOf(-top, 0f), width, height), Rect.makeXYWH(maxOf(left, 0f), maxOf(top, 0f), width, height),
            SamplingMode.DEFAULT, null, true)
    }

    override fun close() {
        ready?.close()
        y.close()
        u.close()
        v?.close()
    }
}
