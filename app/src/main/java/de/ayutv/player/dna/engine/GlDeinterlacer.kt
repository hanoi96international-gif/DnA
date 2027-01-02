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
    /** 0 = nicht bekannt, siehe [PaintSize]. */
    @Volatile var videoWidth: Int = 0,
) : SurfaceTexture.OnFrameAvailableListener {
    /** HDR10 (PQ): beim Zeichnen auf SDR abbilden. */
    @Volatile var pq = false
    // Hoch wie der Bild-Thread der Engine (Halbbilder zur Zeit zeichnen); bisher normale Priorität.
    private val thread = HandlerThread("dna-deinterlace", android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
    private val handler = Handler(thread.looper)

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private val paintSize = PaintSize.on(output, videoWidth, videoHeight)
    private val programs = GlPrograms<Kind> { kind ->
        if (dolbyVision) GlDolbyVision.externalProgram(hdr).also { dvUniforms = GlDolbyVision.Uniforms(it) } else GlDolbyVision.link(VERTEX, fragment(kind))
    }
    private var texture = 0
    private lateinit var surfaceTexture: SurfaceTexture
    /** Hierhin dekodiert der Decoder. */
    lateinit var inputSurface: Surface
        private set

    private val transform = FloatArray(16)
    private val quad: FloatBuffer = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        .apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }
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
    private val wait = HandoverWait()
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

        // Gleich alle, die kommen können: Geht eins nicht, soll es hier auffallen.
        if (deinterlace) programs.use(Kind(half = true))
        programs.use(Kind())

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
            rehearsing = false
            DnaLog.w(TAG, "Deinterlacing: ${e.javaClass.simpleName} ${e.message}")
        }
    }

    /** Das Umrechnen und Zeichnen eines Bildes dauert so lange (µs). */
    val paintUs: Long get() = pace.paintUs

    /**
     * So lange vor seiner Zeit muss ein Bild hier sein, um pünktlich zu sehen zu sein (µs).
     */
    val aheadUs: Long get() = pace.aheadUs(VsyncSampler.toScreenUs, intervalUs, playSpeed)

    /** So viel Stille braucht sie vor dem ersten Ton (µs), 0 = keine ([DisplayPace.runUpUs]), negativ = das steht noch nicht fest. */
    val runUpUs: Long get() = if (rehearsing) -1 else pace.runUpUs(VsyncSampler.toScreenUs, intervalUs, playSpeed)
    /** Das erste Bild kommt noch, oder gleich danach wird zur Probe gezeichnet ([DisplayPace.rehearses]). */
    @Volatile private var rehearsing = true

    /** So viel der Bilder schafft die Grafik (%). */
    val speedPercent: Int get() = pace.percent(intervalUs, playSpeed)

    /** Hierher gegebene Bilder, die seit der letzten Abfrage ausfielen, weil die Grafik nicht nachkam. */
    fun takeSkipped(): Int = skipped.getAndSet(0)

    /** Gezeichnete Bilder und das längste Zeichnen (ms) seit der letzten Abfrage. */
    fun takeStats(): Pair<Int, Long> = drawn.getAndSet(0) to slowestMs.getAndSet(0)

    private fun draw() {
        val started = System.nanoTime()
        wait.begin()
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
        // Kommt die Grafik nicht nach, oder ist das nächste schon da, fällt aus, was ohnehin zu spät käme. Sonst wäre auch alles danach zu spät.
        if (planned != null && pace.skips(lateUs(planned), (started - presentedNs) / 1000, interval, speed, next = wanted.isNotEmpty())) {
            skipped.incrementAndGet()
            return
        }
        val at = planned ?: System.nanoTime()
        val finish = pace.finish(interval, speed)
        val inTime = planned != null && lateUs(at) <= LateSkip.LATEST_US
        val late = { inTime && pace.misses((at - System.nanoTime()) / 1000, VsyncSampler.toScreenUs, (System.nanoTime() - presentedNs) / 1000) }
        val paintUs: Long
        val w = IntArray(1)
        val h = IntArray(1)
        EGL14.eglQuerySurface(display, eglSurface, EGL14.EGL_WIDTH, w, 0)
        EGL14.eglQuerySurface(display, eglSurface, EGL14.EGL_HEIGHT, h, 0)
        GLES20.glViewport(0, 0, w[0], h[0])
        paintSize.fit(videoWidth, videoHeight, w[0], h[0])
        // Kommen schon ~50 Bilder/s (Decoder deinterlact selbst): unverändert. Sonst zwei Halbbilder je Vollbild.
        if (!deinterlace || interval < InterlaceFlow.DOUBLE_BELOW_US) {
            paintUs = present(-1f, at, started, finish, late)
        } else {
            paintUs = present(if (topFirst) 0f else 1f, at, started, finish, late)
            // Schon vorbei: auslassen. Sonst staut sich hier alles, und der Decoder steht, bis eine Fläche frei wird.
            val second = InterlaceFlow.secondAtNs(at, interval, speed)
            if (InterlaceFlow.drawSecondField(interval, second, System.nanoTime()) && !(pace.tooSlow(interval, speed) && pace.tooLate(lateUs(second), interval, speed))) {
                present(if (topFirst) 1f else 0f, second, started, finish = false)
            }
        }
        val tookUs = (System.nanoTime() - started) / 1000
        pace.shown(0, paintUs, tookUs, wait.waitedUs)
        LateSkip.notes?.invoke("Y${ptsUs / 1000} t${started / 1_000_000} f${(at - started) / 1_000_000} p${paintUs / 1000} d${tookUs / 1000}")
        if (tookUs / 1000 > slowestMs.get()) slowestMs.set(tookUs / 1000)
        // Das erste ist zu sehen, und das nächste ist noch nicht da.
        while (rehearsing && !released && wanted.isEmpty() && pace.rehearses(interval, speed)) {
            val testUs = present(if (!deinterlace || interval < InterlaceFlow.DOUBLE_BELOW_US) -1f else 0f, at, System.nanoTime(), finish = true, late = { true })
            pace.rehearsed(0, testUs)
            LateSkip.notes?.invoke("V${ptsUs / 1000} t${System.nanoTime() / 1_000_000} p${testUs / 1000}")
        }
        rehearsing = false
    }

    /**
     * Liefert, wie lange es seit [from] dauerte, bis das Bild fertig gezeichnet war (µs), wenn es mit [finish] darauf wartet, sonst 0. Ist es dann [late], geht es nicht auf
     * den Schirm.
     */
    private fun present(parity: Float, atNs: Long, from: Long, finish: Boolean, late: () -> Boolean = { false }): Long {
        val program = programs.use(if (dolbyVision) Kind() else Kind(half = parity >= 0f, pq = pq))
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        GLES20.glUniformMatrix4fv(program["uTex"], 1, false, transform, 0)
        if (parity >= 0f) {
            GLES20.glUniform1f(program["uH"], videoHeight.coerceAtLeast(2).toFloat())
            GLES20.glUniform1f(program["uParity"], parity)
        }
        dvUniforms?.set(dvLast)
        GLES20.glEnableVertexAttribArray(program.corner)
        GLES20.glVertexAttribPointer(program.corner, 2, GLES20.GL_FLOAT, false, 0, quad)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        EGLExt.eglPresentationTimeANDROID(display, eglSurface, VsyncSampler.adjust(atNs))
        // Bis hier ist nur der Auftrag erteilt (siehe [DisplayPace.finish]).
        if (finish) GLES20.glFinish()
        val paintUs = if (finish) ((System.nanoTime() - from) / 1000).coerceAtLeast(1) else 0L
        if (finish && late()) return paintUs
        val handNs = System.nanoTime()
        EGL14.eglSwapBuffers(display, eglSurface)
        presentedNs = System.nanoTime()
        wait.handed(handNs, presentedNs, atNs)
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

    /** [half]: nur eines der beiden Halbbilder. [pq]: HDR10 für einen normalen Bildschirm. */
    internal data class Kind(val half: Boolean = false, val pq: Boolean = false)

    companion object {
        /** Für [expect]: sofort zeigen, auch zu spät. */
        const val AT_ONCE = 0L
        private const val TAG = "DnaDeinterlace"

        private const val VERTEX = """
attribute vec2 aPos;
varying vec2 vPos;
void main() {
    vPos = aPos * 0.5 + 0.5;
    gl_Position = vec4(aPos, 0.0, 1.0);
}
"""

        /** Das Programm für genau diese Art von Bild (siehe [GlPrograms]), nur mit dem, was sie braucht. */
        internal fun fragment(kind: Kind): String = """
#extension GL_OES_EGL_image_external : require
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
uniform samplerExternalOES sTex;
uniform mat4 uTex;
varying vec2 vPos;
""" + (if (kind.half) HALF_PICTURE else WHOLE_PICTURE) + (if (kind.pq) GlYuvRenderer.PQ_LIGHT + GlYuvRenderer.PQ_TO_SDR + """
void main() { gl_FragColor = vec4(pqToSdr(picture().rgb), 1.0); }
""" else """
void main() { gl_FragColor = picture(); }
""")

        private const val WHOLE_PICTURE = """
vec4 picture() { return texture2D(sTex, (uTex * vec4(vPos, 0.0, 1.0)).xy); }
"""

        /**
         * Bob mit linearer Zwischenzeile: Für das gewählte Halbbild (Zeilen [uParity], +2, +4 …) liegt jede Ausgabezeile
         * zwischen zwei Zeilen dieses Halbbilds und wird aus beiden gemischt – so entsteht ein volles Bild ohne Kammeffekt.
         * Gelesen wird immer genau in Zeilenmitte (keine Mischung mit dem anderen Halbbild).
         */
        private const val HALF_PICTURE = """
uniform float uH;
uniform float uParity;
vec4 row(float x, float r) {
    float v = 1.0 - (r + 0.5) / uH;
    return texture2D(sTex, (uTex * vec4(x, v, 0.0, 1.0)).xy);
}
vec4 picture() {
    float y = (1.0 - vPos.y) * uH - 0.5;
    float f = (y - uParity) / 2.0;
    float f0 = floor(f);
    // Ganz oben und ganz unten gibt es nur eine Nachbarzeile. Sie muss aus demselben Halbbild sein.
    float last = uH - 2.0 + uParity;
    float r0 = clamp(f0 * 2.0 + uParity, uParity, last);
    float r1 = clamp(f0 * 2.0 + 2.0 + uParity, uParity, last);
    return mix(row(vPos.x, r0), row(vPos.x, r1), f - f0);
}
"""
    }
}
