package de.ayutv.player.dna.engine

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Halbbilder auf 50 Bilder/s (Bob-Deinterlacing auf der GPU, wie Kodi/mpv „bob“): Der Decoder schreibt jedes Vollbild
 * (zwei verwobene Halbbilder, 1080i) in eine eigene Fläche; daraus entstehen zwei Bilder – erst das obere Halbbild, 20 ms
 * später das untere –, jeweils auf volle Höhe gerechnet und auf einen Bildwechsel des Displays gelegt. Ohne das zeigt
 * das Gerät 1080i mit nur 25 Bildern/s: Bewegung und Laufschriften ruckeln.
 *
 * Liefert der Decoder schon 50 Bilder/s (deinterlact selbst), wird jedes Bild unverändert durchgereicht; wie viele er
 * liefert, sagt die Engine ([expect]) – hier kommen nur die gezeigten an.
 * Über denselben Weg laufen Bilder, die die Grafik nur umrechnen soll (HDR10 → SDR, Dolby Vision Profil 5).
 * Jeder Fehler beim Einrichten wirft im Konstruktor – die Engine spielt dann ohne Umrechnung.
 */
internal class GlDeinterlacer(
    private val output: Surface,
    @Volatile var videoHeight: Int,
    /** false: jedes Bild unverändert durchreichen (Decoder schreibt über die GPU statt direkt in die Anzeige). */
    private val deinterlace: Boolean = true,
    /** Dolby Vision Profil 5: jedes Bild durchreichen und dabei die Farben umrechnen ([GlDolbyVision.external] vorher prüfen). */
    val dolbyVision: Boolean = false,
    /** Dolby Vision als echtes HDR ausgeben (im HDR-Testbild gewählt), null = für einen normalen Bildschirm. */
    private val hdr: HdrVariant? = null,
) : SurfaceTexture.OnFrameAvailableListener {
    /** HDR10 (PQ): beim Zeichnen auf SDR abbilden. */
    @Volatile var pq = false
    // Hoch wie der Bild-Thread der Engine (Halbbilder zur Zeit zeichnen); bisher normale Priorität.
    private val thread = HandlerThread("dna-deinterlace", android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
    private val handler = Handler(thread.looper)

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var texture = 0
    private lateinit var surfaceTexture: SurfaceTexture
    /** Hierhin dekodiert der Decoder. */
    lateinit var inputSurface: Surface
        private set

    private val transform = FloatArray(16)
    private val quad: FloatBuffer = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        .apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }
    private var aPos = 0
    private var uTex = 0
    private var uH = 0
    private var uParity = 0
    private var uPq = 0

    private var dvUniforms: GlDolbyVision.Uniforms? = null
    /** Farbangaben je Bildzeit (µs), bis das Bild aus dem Decoder kommt; danach gelten die letzten weiter. */
    private val dvColors = ConcurrentHashMap<Long, DvColor>()
    private var dvLast = DvColor.DEFAULT

    /** Gewünschte Anzeigezeit (System.nanoTime, noch nicht auf den Bildwechsel gelegt) je Bildzeit (µs). */
    private val wanted = ConcurrentHashMap<Long, Long>()
    /** Abstand der Bilder aus dem Decoder (µs), siehe [InterlaceFlow]. */
    @Volatile private var intervalUs = InterlaceFlow.DEFAULT_US
    @Volatile private var playSpeed = 1f
    /** Wie viel schafft die Grafik? */
    private val pace = DisplayPace()
    /** Wann zuletzt ein Bild an die Anzeige ging (System.nanoTime, nur GL-Thread). */
    private var presentedNs = 0L
    /** Für Tests: gleich nach jedem übergebenen Bild, auf dem GL-Thread. */
    @Volatile var presented: (() -> Unit)? = null
    /** Hierher gegebene Bilder, die nie zu sehen waren, seit der letzten Abfrage. */
    private val skipped = java.util.concurrent.atomic.AtomicInteger()
    /** Auf die Bildfläche gezeichnete Bilder und das längste Zeichnen (ms) seit der letzten Abfrage (Protokoll). */
    private val drawn = java.util.concurrent.atomic.AtomicInteger()
    private val slowestMs = java.util.concurrent.atomic.AtomicLong()
    @Volatile private var released = false
    /** Reihenfolge der Halbbilder: oberes zuerst (üblich im Fernsehen), oder unteres (DV, manche SD-Sender). Bis 0.80.5 galt immer oberes, das zitterte dann. */
    @Volatile var topFirst = true

    init {
        val ready = CountDownLatch(1)
        var error: Throwable? = null
        handler.post {
            try {
                setUp()
            } catch (e: Throwable) {
                error = e
            } finally {
                ready.countDown()
            }
        }
        if (!ready.await(3, TimeUnit.SECONDS)) error = IllegalStateException("GL-Einrichtung hängt")
        error?.let {
            release()
            throw IllegalStateException("Deinterlacing nicht möglich: ${it.message}", it)
        }
    }

    private fun setUp() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(display != EGL14.EGL_NO_DISPLAY) { "kein EGL-Display" }
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize" }
        val config = if (dolbyVision) hdr?.let { GlYuvRenderer.hdrConfig(display, it) } ?: GlDolbyVision.config(display, EGL14.EGL_WINDOW_BIT) else GlYuvRenderer.sdrConfig(display)
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, if (dolbyVision) 3 else 2, EGL14.EGL_NONE), 0)
        check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext" }
        eglSurface = EGL14.eglCreateWindowSurface(display, config, output, GlYuvRenderer.surfaceAttribs(hdr), 0)
        check(eglSurface != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface ${EGL14.eglGetError()}" }
        check(EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)) { "eglMakeCurrent" }

        program = if (dolbyVision) GlDolbyVision.externalProgram(hdr).also { dvUniforms = GlDolbyVision.Uniforms(it) } else GlDolbyVision.link(VERTEX, FRAGMENT)
        aPos = GLES20.glGetAttribLocation(program, "aPos")
        uTex = GLES20.glGetUniformLocation(program, "uTex")
        uH = GLES20.glGetUniformLocation(program, "uH")
        uParity = GLES20.glGetUniformLocation(program, "uParity")
        uPq = GLES20.glGetUniformLocation(program, "uPq")

        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        texture = tex[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        surfaceTexture = SurfaceTexture(texture)
        surfaceTexture.setOnFrameAvailableListener(this, handler)
        inputSurface = Surface(surfaceTexture)
        checkGl("Einrichtung")
    }

    /** Die Engine gibt gleich das Bild mit [ptsUs] frei; es soll zu [wantedNs] erscheinen ([AT_ONCE] = sofort). [intervalUs]: Abstand der Bilder aus dem Decoder. */
    fun expect(ptsUs: Long, wantedNs: Long, intervalUs: Long, playSpeed: Float = 1f) {
        this.intervalUs = intervalUs
        this.playSpeed = playSpeed
        wanted[ptsUs] = wantedNs
        if (wanted.size > 64) wanted.keys.filter { it < ptsUs - 5_000_000 }.forEach { wanted.remove(it) }
    }

    /** Dolby Vision: Farben des Bildes mit [ptsUs], das gerade in den Decoder geht. */
    fun colors(ptsUs: Long, color: DvColor) {
        dvColors[ptsUs] = color
        // Bilder, die nie gezeigt werden (zu spät, gespult), bleiben sonst liegen.
        if (dvColors.size > 128) dvColors.keys.filter { it < ptsUs - 5_000_000 || it > ptsUs + 5_000_000 }.forEach { dvColors.remove(it) }
    }

    override fun onFrameAvailable(st: SurfaceTexture) {
        if (released) return
        try {
            draw()
        } catch (e: Throwable) {
            DnaLog.w(TAG, "Deinterlacing: ${e.javaClass.simpleName} ${e.message}")
        }
    }

    /** Das Umrechnen und Zeichnen eines Bildes dauert so lange (µs). */
    val paintUs: Long get() = pace.paintUs

    /**
     * So lange vor seiner Zeit muss ein Bild hier sein, um pünktlich zu sehen zu sein (µs). Bis 0.80.5 waren es feste 8 ms: Bis es gezeichnet war, hatte Android den
     * passenden Bildwechsel meist schon vorbereitet, und es kam einen später – ohne dass das jemand mitrechnete.
     */
    val aheadUs: Long get() = pace.aheadUs(DRAW_AHEAD_US, VsyncSampler.toScreenUs, intervalUs, playSpeed)

    /** So viel der Bilder schafft die Grafik (%). */
    val speedPercent: Int get() = pace.percent(intervalUs, playSpeed)

    /** Hierher gegebene Bilder, die seit der letzten Abfrage ausfielen, weil die Grafik nicht nachkam. */
    fun takeSkipped(): Int = skipped.getAndSet(0)

    /** Gezeichnete Bilder und das längste Zeichnen (ms) seit der letzten Abfrage. */
    fun takeStats(): Pair<Int, Long> = drawn.getAndSet(0) to slowestMs.getAndSet(0)

    private fun draw() {
        val started = System.nanoTime()
        surfaceTexture.updateTexImage()
        surfaceTexture.getTransformMatrix(transform)
        val ptsUs = surfaceTexture.timestamp / 1000
        val planned = wanted.remove(ptsUs)?.takeIf { it != AT_ONCE }
        // Solange hier gezeichnet wird, wartet nur ein Bild: Kommt noch eins, ersetzt es das. Was davor lag, kommt nicht mehr.
        for (before in wanted.keys) if (before < ptsUs && wanted.remove(before) != null) skipped.incrementAndGet()
        if (dolbyVision) dvColors.remove(ptsUs)?.let { dvLast = it }
        val interval = intervalUs
        val speed = playSpeed
        fun lateUs(atNs: Long) = VsyncSampler.toScreenUs + pace.paintUs - (atNs - System.nanoTime()) / 1000
        // Kommt die Grafik nicht nach, fällt aus, was ohnehin zu spät käme. Sonst wäre auch alles danach zu spät.
        if (planned != null && pace.skips(lateUs(planned), (started - presentedNs) / 1000, interval, speed)) {
            skipped.incrementAndGet()
            return
        }
        val at = planned ?: System.nanoTime()
        val finish = pace.finish(interval, speed)
        val paintUs: Long
        val w = IntArray(1)
        val h = IntArray(1)
        EGL14.eglQuerySurface(display, eglSurface, EGL14.EGL_WIDTH, w, 0)
        EGL14.eglQuerySurface(display, eglSurface, EGL14.EGL_HEIGHT, h, 0)
        GLES20.glViewport(0, 0, w[0], h[0])
        // Kommen schon ~50 Bilder/s (Decoder deinterlact selbst): unverändert. Sonst zwei Halbbilder je Vollbild.
        if (!deinterlace || interval < InterlaceFlow.DOUBLE_BELOW_US) {
            paintUs = present(-1f, at, started, finish)
        } else {
            paintUs = present(if (topFirst) 0f else 1f, at, started, finish)
            // Schon vorbei: auslassen. Sonst staut sich hier alles, und der Decoder steht, bis eine Fläche frei wird.
            val second = InterlaceFlow.secondAtNs(at, interval, speed)
            if (InterlaceFlow.drawSecondField(interval, second, System.nanoTime()) && !(pace.tooSlow(interval, speed) && pace.tooLate(lateUs(second), interval, speed))) {
                present(if (topFirst) 1f else 0f, second, started, finish = false)
            }
        }
        val tookUs = (System.nanoTime() - started) / 1000
        pace.shown(0, paintUs, tookUs)
        LateSkip.notes?.invoke("Y${ptsUs / 1000} t${started / 1_000_000} f${(at - started) / 1_000_000} p${paintUs / 1000} d${tookUs / 1000}")
        if (tookUs / 1000 > slowestMs.get()) slowestMs.set(tookUs / 1000)
    }

    /** Liefert, wie lange es seit [from] dauerte, bis das Bild fertig gezeichnet war (µs), wenn es mit [finish] darauf wartet, sonst 0. */
    private fun present(parity: Float, atNs: Long, from: Long, finish: Boolean): Long {
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        GLES20.glUniformMatrix4fv(uTex, 1, false, transform, 0)
        GLES20.glUniform1f(uH, videoHeight.coerceAtLeast(2).toFloat())
        GLES20.glUniform1f(uParity, parity)
        GLES20.glUniform1f(uPq, if (pq) 1f else 0f)
        dvUniforms?.set(dvLast)
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, quad)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        EGLExt.eglPresentationTimeANDROID(display, eglSurface, VsyncSampler.adjust(atNs))
        // Bis hier ist nur der Auftrag erteilt (siehe [DisplayPace.finish]).
        if (finish) GLES20.glFinish()
        val paintUs = if (finish) ((System.nanoTime() - from) / 1000).coerceAtLeast(1) else 0L
        EGL14.eglSwapBuffers(display, eglSurface)
        presentedNs = System.nanoTime()
        drawn.incrementAndGet()
        presented?.invoke()
        return paintUs
    }

    fun release() {
        if (released) return
        released = true
        // Warten, bis die Fläche wirklich frei ist (höchstens 0,5 s): Gleich danach kann ein anderer Decoder oder die
        // Anzeige des Software-Decoders sie belegen wollen – solange EGL sie hält, scheitert das (EGL_BAD_ALLOC).
        val done = CountDownLatch(1)
        val posted = handler.post {
            try {
                releaseNow()
            } finally {
                done.countDown()
            }
        }
        if (posted && Thread.currentThread() != thread) runCatching { done.await(500, TimeUnit.MILLISECONDS) }
    }

    private fun releaseNow() {
        run {
            runCatching { if (::surfaceTexture.isInitialized) surfaceTexture.setOnFrameAvailableListener(null) }
            runCatching { if (::inputSurface.isInitialized) inputSurface.release() }
            runCatching { if (::surfaceTexture.isInitialized) surfaceTexture.release() }
            runCatching {
                if (display != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, eglSurface)
                    if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                    EGL14.eglReleaseThread()
                    // Kein eglTerminate: Die Standard-Anzeige teilen sich alle (auch die Anzeige des Software-Decoders).
                }
            }
            thread.quitSafely()
        }
    }

    private fun checkGl(what: String) {
        val e = GLES20.glGetError()
        check(e == GLES20.GL_NO_ERROR) { "$what: GL-Fehler $e" }
    }

    companion object {
        /** Für [expect]: sofort zeigen, auch zu spät. */
        const val AT_ONCE = 0L
        /** So früh vor seiner Zeit wird gezeichnet, wenn das nicht länger dauert als üblich: wie beim eigenen Decoder. */
        private const val DRAW_AHEAD_US = 24_000L
        private const val TAG = "DnaDeinterlace"

        private const val VERTEX = """
attribute vec2 aPos;
varying vec2 vPos;
void main() {
    vPos = aPos * 0.5 + 0.5;
    gl_Position = vec4(aPos, 0.0, 1.0);
}
"""

        /**
         * Bob mit linearer Zwischenzeile: Für das gewählte Halbbild (Zeilen [uParity], +2, +4 …) liegt jede Ausgabezeile
         * zwischen zwei Zeilen dieses Halbbilds und wird aus beiden gemischt – so entsteht ein volles Bild ohne Kammeffekt.
         * Gelesen wird immer genau in Zeilenmitte (keine Mischung mit dem anderen Halbbild). uParity < 0: unverändert.
         */
        private const val FRAGMENT = """
#extension GL_OES_EGL_image_external : require
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
uniform samplerExternalOES sTex;
uniform mat4 uTex;
uniform float uH;
uniform float uParity;
uniform float uPq;
varying vec2 vPos;
const mat3 TO709 = mat3(1.6605, -0.1246, -0.0182, -0.5876, 1.1329, -0.1006, -0.0728, -0.0083, 1.1187);
vec4 sdr(vec4 c) {
    if (uPq < 0.5) return c;
    // PQ → Licht (SDR-Weiß 203 nits), BT.2020 → BT.709, Spitzen weich (1000 nits), Gamma 2.2.
    vec3 p = pow(max(c.rgb, 0.0), vec3(1.0 / 78.84375));
    vec3 l = pow(max(p - 0.8359375, 0.0) / (18.8515625 - 18.6875 * p), vec3(1.0 / 0.1593017578125)) * (10000.0 / 203.0);
    l = max(TO709 * l, 0.0);
    float w = 1000.0 / 203.0;
    l = l * (1.0 + l / (w * w)) / (1.0 + l);
    return vec4(pow(clamp(l, 0.0, 1.0), vec3(1.0 / 2.2)), 1.0);
}
vec4 row(float x, float r) {
    float v = 1.0 - (r + 0.5) / uH;
    return texture2D(sTex, (uTex * vec4(x, v, 0.0, 1.0)).xy);
}
void main() {
    if (uParity < 0.0) {
        gl_FragColor = sdr(texture2D(sTex, (uTex * vec4(vPos, 0.0, 1.0)).xy));
        return;
    }
    float y = (1.0 - vPos.y) * uH - 0.5;
    float f = (y - uParity) / 2.0;
    float f0 = floor(f);
    // Ganz oben und ganz unten gibt es nur eine Nachbarzeile. Sie muss aus demselben Halbbild sein.
    float last = uH - 2.0 + uParity;
    float r0 = clamp(f0 * 2.0 + uParity, uParity, last);
    float r1 = clamp(f0 * 2.0 + 2.0 + uParity, uParity, last);
    gl_FragColor = sdr(mix(row(vPos.x, r0), row(vPos.x, r1), f - f0));
}
"""
    }
}
