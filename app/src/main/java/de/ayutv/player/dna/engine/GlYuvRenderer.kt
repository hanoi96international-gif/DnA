package de.ayutv.player.dna.engine

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.GLES30
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Zeigt Bilder des eigenen Software-Decoders ([NativeVideo]) über die GPU: drei 8-Bit-Ebenen (YUV 4:2:0) als Texturen,
 * Farbumrechnung im Shader (BT.601/709/2020, begrenzter oder voller Wertebereich). HDR10 (PQ) wird auf SDR
 * umgerechnet (Helligkeit abgebildet, BT.2020-Farben nach BT.709) – sonst wirkt es blass und dunkel. HLG ist weitgehend
 * SDR-verträglich und bekommt nur die Farbumrechnung.
 *
 * Über EGL statt direkt in die Fläche schreiben: EGL gibt die Fläche beim Freigeben wieder ab, danach kann ein
 * Hardware-Decoder sie wieder nutzen (nächster Sender). Alle Aufrufe auf einem Thread (dem des Software-Decoders).
 */
internal class GlYuvRenderer(
    output: Surface,
    val hdr: Boolean = false,
    private val variant: HdrVariant = HdrVariant.PQ10,
    /** Dolby Vision Profil 5: Die Farben umrechnen ([GlDolbyVision]), für einen normalen Bildschirm oder mit [hdr] als echtes HDR. */
    val dolbyVision: Boolean = false,
    /** So groß ist der Film, soweit schon bekannt ([PaintSize]). */
    filmWidth: Int = 0,
    filmHeight: Int = 0,
) {
    private val paintSize = PaintSize.on(output, filmWidth, filmHeight)
    private var dvUniforms: GlDolbyVision.Uniforms? = null
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private val programs = GlPrograms<Kind> { kind ->
        if (dolbyVision) GlDolbyVision.planesProgram(variant.takeIf { hdr }).also { dvUniforms = GlDolbyVision.Uniforms(it) }
        else GlDolbyVision.link(VERTEX, fragment(kind))
    }
    private val textures = IntArray(3)
    private var texW = 0
    private var texH = 0
    private var texHalf = false
    /** So lange dauerte beim letzten Bild das Hochladen. */
    var uploadUs = 0L
        private set
    private val wait = HandoverWait()
    /** Und so lange wartete es beim Übergeben nur auf das vorige. */
    val waitedUs: Long get() = wait.waitedUs
    /** Das letzte Bild ging auf den Schirm. */
    var handedOver = false
        private set
    private val quad: FloatBuffer = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        .apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }
    private var released = false

    init {
        try {
            setUp(output)
        } catch (e: Throwable) {
            release()
            throw IllegalStateException("Anzeige des Software-Decoders: ${e.message}", e)
        }
    }

    private fun setUp(output: Surface) {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(display != EGL14.EGL_NO_DISPLAY) { "kein EGL-Display" }
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize" }
        // HDR: 10 Bit je Farbe, OpenGL ES 3 (Halbfließkomma-Texturen) und eine Fläche in BT.2020/PQ – das System gibt
        // sie dann als HDR10 an das Display. Sonst 8 Bit SDR wie bisher.
        val config = when {
            hdr -> hdrConfig(display, variant)
            dolbyVision -> GlDolbyVision.config(display, EGL14.EGL_WINDOW_BIT)
            else -> sdrConfig(display)
        }
        val es3 = hdr || dolbyVision
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, if (es3) 3 else 2, EGL14.EGL_NONE), 0)
        check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext" }
        eglSurface = EGL14.eglCreateWindowSurface(display, config, output, surfaceAttribs(variant.takeIf { hdr }), 0)
        check(eglSurface != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface ${EGL14.eglGetError()}" }
        check(EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)) { "eglMakeCurrent" }

        // Gleich das übliche: Geht das nicht, soll es hier auffallen.
        programs.use(Kind())
        GLES20.glGenTextures(3, textures, 0)
        for (k in 0 until 3) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + k)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[k])
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        }
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        val e = GLES20.glGetError()
        check(e == GLES20.GL_NO_ERROR) { "GL-Fehler $e" }
    }

    /**
     * Bild zeigen (sofort; [presentNs]: gewünschter Zeitpunkt, System.nanoTime), bei [halves] nur das erste seiner beiden Halbbilder. Liefert, wie lange
     * das Hochladen und Zeichnen dauerte (µs), wenn es mit [finish] darauf wartet, sonst 0. Dann fragt es auch noch, ob es dafür [late] ist, und geht nicht auf den Schirm.
     */
    fun draw(frame: NativeVideo.Frame, presentNs: Long, halves: Boolean, finish: Boolean = false, late: () -> Boolean = { false }): Long {
        if (released) return 0L
        val from = System.nanoTime()
        if (holds(frame, halves)) {
            uploadUs = 0
            wait.begin()
            EGLExt.eglPresentationTimeANDROID(display, eglSurface, VsyncSampler.adjust(presentNs))
            handOver(presentNs, late())
            return 1L
        }
        val w = frame.width
        val h = frame.height
        val planes = arrayOf(frame.y, frame.u, frame.v)
        for (k in 0 until 3) {
            val pw = if (k == 0) w else w / 2
            val ph = if (k == 0) h else h / 2
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + k)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[k])
            val realloc = w != texW || h != texH || frame.half != texHalf
            if (frame.half) {
                // 10 Bit als Halbfließkomma (nur mit OpenGL ES 3: HDR, Dolby Vision): keine 8-Bit-Stufen in Verläufen.
                if (realloc) GLES30.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES30.GL_R16F, pw, ph, 0, GLES30.GL_RED, GLES30.GL_HALF_FLOAT, planes[k])
                else GLES30.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, pw, ph, GLES30.GL_RED, GLES30.GL_HALF_FLOAT, planes[k])
            } else if (realloc) {
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, pw, ph, 0, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, planes[k])
            } else {
                GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, pw, ph, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, planes[k])
            }
        }
        texW = w
        texH = h
        texHalf = frame.half
        uploadUs = (System.nanoTime() - from) / 1000
        wait.begin()
        return present(frame, presentNs, from, if (!halves || frame.fields == 0) -1 else frame.fields - 1, finish, late)
    }

    /** Zur Probe zeichnen, zu sehen ist es noch nicht ([DisplayPace.rehearses]). Ist es als Nächstes dran, muss es nur noch auf den Schirm ([holds]). */
    fun rehearse(frame: NativeVideo.Frame, halves: Boolean): Long {
        held = null
        val tookUs = draw(frame, System.nanoTime(), halves, finish = true, late = { true })
        held = frame
        heldUs = frame.ptsUs
        heldHalves = halves
        return tookUs
    }

    /**
     * Dieses Bild ist schon fertig gezeichnet ([rehearse]). Nach dem ersten ist das nächste bei 50 Hz schon nach 20 ms dran, allein der Weg auf den Schirm braucht 25: Erst dann zu
     * zeichnen, war immer zu spät.
     */
    fun holds(frame: NativeVideo.Frame, halves: Boolean): Boolean = held === frame && heldUs == frame.ptsUs && heldHalves == halves && size() == drawnSize

    private var held: NativeVideo.Frame? = null
    private var heldUs = 0L
    private var heldHalves = false
    /** So groß war die Bildfläche beim letzten Zeichnen. */
    private var drawnSize = 0 to 0

    private fun size(): Pair<Int, Int> {
        val w = IntArray(1)
        val h = IntArray(1)
        EGL14.eglQuerySurface(display, eglSurface, EGL14.EGL_WIDTH, w, 0)
        EGL14.eglQuerySurface(display, eglSurface, EGL14.EGL_HEIGHT, h, 0)
        return w[0] to h[0]
    }

    /** Das zweite Halbbild von [frame], das gerade gezeigt wurde. */
    fun drawSecond(frame: NativeVideo.Frame, presentNs: Long) {
        if (!released) present(frame, presentNs, System.nanoTime(), 2 - frame.fields, finish = false)
    }

    /** [field]: 0 = nur die Zeilen des oberen Halbbilds, 1 = des unteren, -1 = alle. */
    private fun present(frame: NativeVideo.Frame, presentNs: Long, from: Long, field: Int, finish: Boolean, late: () -> Boolean = { false }): Long {
        held = null
        drawnSize = size()
        paintSize.fit(frame.width, frame.height, drawnSize.first, drawnSize.second)
        GLES20.glViewport(0, 0, drawnSize.first, drawnSize.second)
        val program = programs.use(if (dolbyVision) Kind() else Kind(colors(frame), field >= 0))
        dvUniforms?.set(frame.dolbyVision ?: DvColor.DEFAULT) ?: run {
            GLES20.glUniformMatrix3fv(program["uMatrix"], 1, false, matrix(frame), 0)
            GLES20.glUniform3fv(program["uOffset"], 1, offset(frame), 0)
        }
        if (field >= 0) {
            GLES20.glUniform1f(program["uField"], field.toFloat())
            GLES20.glUniform1f(program["uH"], frame.height.toFloat())
        }
        GLES20.glEnableVertexAttribArray(program.corner)
        GLES20.glVertexAttribPointer(program.corner, 2, GLES20.GL_FLOAT, false, 0, quad)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        EGLExt.eglPresentationTimeANDROID(display, eglSurface, VsyncSampler.adjust(presentNs))
        // Bis hier ist nur der Auftrag erteilt, zu sehen ist das Bild erst fertig gezeichnet (siehe [DisplayPace.finish]).
        if (finish) GLES20.glFinish()
        // Das Übergeben wartet, solange die Anzeige keine Fläche frei hat. Das ist keine Arbeit am Bild.
        val tookUs = if (finish) ((System.nanoTime() - from) / 1000).coerceAtLeast(1) else 0L
        handOver(presentNs, finish && late())
        return tookUs
    }

    private fun handOver(presentNs: Long, late: Boolean) {
        handedOver = !late
        if (late) return
        held = null
        val handNs = System.nanoTime()
        EGL14.eglSwapBuffers(display, eglSurface)
        wait.handed(handNs, System.nanoTime(), presentNs)
    }

    private fun colors(frame: NativeVideo.Frame): Colors = when {
        hdr && frame.transfer == TRC_PQ -> if (variant.linear) Colors.LIGHT else Colors.AS_IS
        frame.transfer == TRC_PQ -> Colors.PQ
        frame.colorSpace == CS_BT2020_NCL || frame.colorSpace == CS_BT2020_CL || frame.transfer == TRC_HLG -> Colors.WIDE
        else -> Colors.SDR
    }

    /** YUV → RGB (Spalten für GLSL), je nach Farbraum und Wertebereich. */
    private fun matrix(frame: NativeVideo.Frame): FloatArray {
        val (kr, kb) = when (frame.colorSpace) {
            CS_BT2020_NCL, CS_BT2020_CL -> 0.2627f to 0.0593f
            CS_BT470BG, CS_SMPTE170M -> 0.299f to 0.114f
            CS_BT709 -> 0.2126f to 0.0722f
            // Unbekannt: SD nach BT.601, sonst BT.709.
            else -> if (frame.height < 600) 0.299f to 0.114f else 0.2126f to 0.0722f
        }
        val kg = 1f - kr - kb
        // Begrenzter Wertebereich: 8 Bit 16–235/240, 10 Bit (Halbfließkomma, ÷1023) 64–940/960.
        val ys = if (frame.fullRange) 1f else if (frame.half) 1023f / 876f else 255f / 219f
        val cs = if (frame.fullRange) 1f else if (frame.half) 1023f / 896f else 255f / 224f
        val rv = 2f * (1f - kr) * cs
        val bu = 2f * (1f - kb) * cs
        val gu = -2f * kb * (1f - kb) / kg * cs
        val gv = -2f * kr * (1f - kr) / kg * cs
        // Spaltenweise: Spalte 0 = Y, 1 = U, 2 = V.
        return floatArrayOf(ys, ys, ys, 0f, gu, bu, rv, gv, 0f)
    }

    private fun offset(frame: NativeVideo.Frame): FloatArray = when {
        frame.half -> floatArrayOf(if (frame.fullRange) 0f else 64f / 1023f, 512f / 1023f, 512f / 1023f)
        frame.fullRange -> floatArrayOf(0f, 0.5f, 0.5f)
        else -> floatArrayOf(16f / 255f, 0.5f, 0.5f)
    }

    fun release() {
        if (released) return
        released = true
        runCatching {
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, eglSurface)
                if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                EGL14.eglReleaseThread()
            }
        }
    }

    /** Was mit den Farben des Bildes geschieht. */
    internal enum class Colors {
        /** Nichts weiter. */
        SDR,
        /** PQ (HDR10) für einen normalen Bildschirm. */
        PQ,
        /** BT.2020-Farben (HLG oder SDR) für einen normalen Bildschirm. */
        WIDE,
        /** HDR10 unverändert: Die Werte sind schon PQ-kodiert in BT.2020, die Fläche auch. */
        AS_IS,
        /** HDR10 als Licht relativ zum SDR-Weiß (203 nits = 1.0), Spitzen darüber: lineare BT.2020-Fläche. */
        LIGHT,
    }

    /** [half]: nur eines der beiden Halbbilder. */
    internal data class Kind(val colors: Colors = Colors.SDR, val half: Boolean = false)

    companion object {
        private const val EGL_OPENGL_ES3_BIT = 0x40
        private const val EGL_GL_COLORSPACE_KHR = 0x309D
        private const val EGL_GL_COLORSPACE_BT2020_PQ_EXT = 0x3340
        private const val EGL_GL_COLORSPACE_BT2020_LINEAR_EXT = 0x333F
        private const val EGL_COLOR_COMPONENT_TYPE_EXT = 0x3339
        private const val EGL_COLOR_COMPONENT_TYPE_FLOAT_EXT = 0x333B

        private fun choose(display: EGLDisplay, attribs: IntArray): EGLConfig {
            val configs = arrayOfNulls<EGLConfig>(1)
            val count = IntArray(1)
            check(EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, count, 0) && count[0] > 0) { "kein EGL-Format" }
            return configs[0]!!
        }

        /** Format einer gewöhnlichen Fläche (SDR) für OpenGL ES 2. */
        fun sdrConfig(display: EGLDisplay): EGLConfig = choose(display, intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_NONE,
        ))

        /** Format einer HDR-Fläche für OpenGL ES 3; wirft, wenn die Grafik [variant] nicht kann. */
        fun hdrConfig(display: EGLDisplay, variant: HdrVariant): EGLConfig {
            check(supports(display, variant)) { "EGL ohne ${variant.name}" }
            return choose(display, if (variant.float16) intArrayOf(
                // Halbfließkomma-Fläche (RGBA 16F): manche Grafik/Displays geben 10-Bit-Flächen falsch weiter.
                EGL_COLOR_COMPONENT_TYPE_EXT, EGL_COLOR_COMPONENT_TYPE_FLOAT_EXT,
                EGL14.EGL_RED_SIZE, 16, EGL14.EGL_GREEN_SIZE, 16, EGL14.EGL_BLUE_SIZE, 16, EGL14.EGL_ALPHA_SIZE, 16,
                EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_NONE,
            ) else intArrayOf(
                EGL14.EGL_RED_SIZE, 10, EGL14.EGL_GREEN_SIZE, 10, EGL14.EGL_BLUE_SIZE, 10, EGL14.EGL_ALPHA_SIZE, 2,
                EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_NONE,
            ))
        }

        /** Farbraum der Bildfläche: BT.2020 in der gewählten Ausgabe, null = normal (SDR). */
        fun surfaceAttribs(hdr: HdrVariant?): IntArray = if (hdr == null) intArrayOf(EGL14.EGL_NONE) else intArrayOf(
            EGL_GL_COLORSPACE_KHR, if (hdr.linear) EGL_GL_COLORSPACE_BT2020_LINEAR_EXT else EGL_GL_COLORSPACE_BT2020_PQ_EXT, EGL14.EGL_NONE,
        )

        private fun supports(display: EGLDisplay, variant: HdrVariant): Boolean {
            val ext = EGL14.eglQueryString(display, EGL14.EGL_EXTENSIONS).orEmpty()
            val space = if (variant.linear) "EGL_EXT_gl_colorspace_bt2020_linear" else "EGL_EXT_gl_colorspace_bt2020_pq"
            return space in ext && (!variant.float16 || "EGL_EXT_pixel_format_float" in ext)
        }

        /** Welche HDR-Ausgaben die Grafik anlegen kann. Einmal geprüft. */
        val availableVariants: List<HdrVariant> by lazy {
            runCatching {
                val d = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
                val v = IntArray(2)
                if (d == EGL14.EGL_NO_DISPLAY || !EGL14.eglInitialize(d, v, 0, v, 1)) emptyList()
                else HdrVariant.entries.filter { supports(d, it) }
            }.getOrDefault(emptyList())
        }

        /** Kann die Grafik eine HDR10-Fläche (BT.2020/PQ) anlegen? */
        val hdrAvailable: Boolean get() = availableVariants.isNotEmpty()

        // AVColorSpace / AVColorTransferCharacteristic (FFmpeg).
        private const val CS_BT709 = 1
        private const val CS_BT470BG = 5
        private const val CS_SMPTE170M = 6
        private const val CS_BT2020_NCL = 9
        private const val CS_BT2020_CL = 10
        private const val TRC_PQ = 16
        private const val TRC_HLG = 18

        private const val VERTEX = """
attribute vec2 aPos;
varying vec2 vPos;
void main() {
    vPos = vec2(aPos.x * 0.5 + 0.5, 0.5 - aPos.y * 0.5);
    gl_Position = vec4(aPos, 0.0, 1.0);
}
"""

        /** Das Programm für genau diese Art von Bild (siehe [GlPrograms]), nur mit dem, was sie braucht. */
        internal fun fragment(kind: Kind): String = """
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
uniform sampler2D sTex0;
uniform sampler2D sTex1;
uniform sampler2D sTex2;
uniform mat3 uMatrix;
uniform vec3 uOffset;
varying vec2 vPos;
""" + (if (kind.half) HALF_PICTURE else WHOLE_PICTURE) + when (kind.colors) {
            Colors.SDR, Colors.AS_IS -> """
vec3 shown(vec3 rgb) { return rgb; }
"""
            Colors.PQ -> PQ_LIGHT + PQ_TO_SDR + """
vec3 shown(vec3 rgb) { return pqToSdr(rgb); }
"""
            Colors.WIDE -> TO_709 + """
vec3 shown(vec3 rgb) { return pow(clamp(TO709 * pow(rgb, vec3(2.2)), 0.0, 1.0), vec3(1.0 / 2.2)); }
"""
            Colors.LIGHT -> PQ_LIGHT + """
vec3 shown(vec3 rgb) { return pqToLight(rgb); }
"""
        } + """
void main() {
    gl_FragColor = vec4(shown(clamp(uMatrix * (picture() - uOffset), 0.0, 1.0)), 1.0);
}
"""

        private const val WHOLE_PICTURE = """
vec3 picture() { return vec3(texture2D(sTex0, vPos).r, texture2D(sTex1, vPos).r, texture2D(sTex2, vPos).r); }
"""

        /** Wie in [GlDeinterlacer]: Jede Ausgabezeile liegt zwischen zwei Zeilen des gewählten Halbbilds (0 = oberes) und wird aus beiden gemischt. */
        private const val HALF_PICTURE = """
uniform float uField;
uniform float uH;
float plane(sampler2D s, float h) {
    float f = (vPos.y * h - 0.5 - uField) / 2.0;
    float r = floor(f);
    float last = h - 2.0 + uField;
    float a = texture2D(s, vec2(vPos.x, (clamp(r * 2.0 + uField, uField, last) + 0.5) / h)).r;
    float b = texture2D(s, vec2(vPos.x, (clamp(r * 2.0 + 2.0 + uField, uField, last) + 0.5) / h)).r;
    return mix(a, b, f - r);
}
vec3 picture() { return vec3(plane(sTex0, uH), plane(sTex1, uH * 0.5), plane(sTex2, uH * 0.5)); }
"""

        private const val TO_709 = """
const mat3 TO709 = mat3(1.6605, -0.1246, -0.0182, -0.5876, 1.1329, -0.1006, -0.0728, -0.0083, 1.1187);
"""

        /** PQ-Kennlinie → Licht, 1.0 = SDR-Weiß (203 nits). */
        internal const val PQ_LIGHT = """
vec3 pqToLight(vec3 e) {
    vec3 p = pow(max(e, 0.0), vec3(1.0 / 78.84375));
    return pow(max(p - 0.8359375, 0.0) / (18.8515625 - 18.6875 * p), vec3(1.0 / 0.1593017578125)) * (10000.0 / 203.0);
}
"""

        /** PQ → SDR: in Licht, BT.2020 → BT.709, Spitzen weich abgerundet (erweiterter Reinhard, ausgelegt auf 1000 nits), Gamma 2.2. Braucht [PQ_LIGHT]. */
        internal const val PQ_TO_SDR = TO_709 + """
vec3 pqToSdr(vec3 rgb) {
    vec3 l = max(TO709 * pqToLight(rgb), 0.0);
    float w = 1000.0 / 203.0;
    l = l * (1.0 + l / (w * w)) / (1.0 + l);
    return pow(clamp(l, 0.0, 1.0), vec3(1.0 / 2.2));
}
"""
    }
}

/**
 * Wie der eigene Software-Decoder HDR10 an das Display gibt. Geräte setzen die Flächen unterschiedlich um (Xiaomi 11T:
 * 10-Bit-PQ-Fläche rotstichig und zu dunkel) – im HDR-Testbild wählt man die, die richtig aussieht.
 */
enum class HdrVariant(val label: String, val float16: Boolean, val linear: Boolean) {
    PQ10("A: 10 Bit, PQ", false, false),
    PQ16("B: 16 Bit, PQ", true, false),
    LINEAR16("C: 16 Bit, linear", true, true),
}
