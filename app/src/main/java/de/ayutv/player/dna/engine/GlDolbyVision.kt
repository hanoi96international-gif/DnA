package de.ayutv.player.dna.engine

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
import android.opengl.GLES30

/**
 * Dolby Vision Profil 5 auf der GPU ([DvShader]): Farben, die ein normaler HEVC-Decoder grün und lila zeigt, richtig umrechnen.
 * Das geht nur mit den rohen Bildwerten. Vom Decoder des Geräts kommen sie über die Erweiterung GL_EXT_YUV_target (auf dem üblichen
 * Weg rechnet der Treiber selbst in RGB um und schneidet dabei ab), vom eigenen Decoder als drei Ebenen.
 */
internal object GlDolbyVision {
    private const val EGL_OPENGL_ES3_BIT = 0x40

    const val VERTEX = """#version 300 es
in vec2 aPos;
out vec2 vPos;
void main() {
    vPos = aPos * 0.5 + 0.5;
    gl_Position = vec4(aPos, 0.0, 1.0);
}
"""

    private const val PRECISION = """
precision highp float;
precision highp int;
in vec2 vPos;
out vec4 color;
"""

    /** Licht des Films (1.0 = 10 000 Nits, BT.2020) für die Bildfläche: normaler Bildschirm, oder echtes HDR wie in [HdrVariant]. */
    private fun show(hdr: HdrVariant?): String = when {
        hdr == null -> """
void main() {
    color = vec4(pow(dvSdr(dvLight(picture())), vec3(1.0 / 2.2)), 1.0);
}
"""
        // Licht relativ zum Weiß eines normalen Bildschirms (203 Nits = 1.0), Spitzen darüber.
        hdr.linear -> """
void main() {
    color = vec4(max(dvLight(picture()), vec3(0.0)) * (10000.0 / 203.0), 1.0);
}
"""
        else -> """
void main() {
    vec3 p = pow(clamp(dvLight(picture()), 0.0, 1.0), vec3(0.1593017578125));
    color = vec4(pow((0.8359375 + 18.8515625 * p) / (1.0 + 18.6875 * p), vec3(78.84375)), 1.0);
}
"""
    }

    /** Bild aus drei Ebenen (eigener Decoder); die erste Zeile liegt oben. */
    const val PLANES = """
uniform sampler2D sTex0;
uniform sampler2D sTex1;
uniform sampler2D sTex2;
vec3 picture() {
    vec2 p = vec2(vPos.x, 1.0 - vPos.y);
    return vec3(texture(sTex0, p).r, texture(sTex1, p).r, texture(sTex2, p).r);
}
"""

    /** Bild direkt vom Decoder des Geräts, unverändert als Y, U, V. */
    const val EXTERNAL = """
uniform __samplerExternal2DY2YEXT sTex;
uniform mat4 uTex;
vec3 picture() { return texture(sTex, (uTex * vec4(vPos, 0.0, 1.0)).xy).xyz; }
"""

    fun fragment(source: String, extensions: String = "", hdr: HdrVariant? = null): String =
        "#version 300 es\n" + extensions + PRECISION + source + DvShader.SOURCE + show(hdr)

    /**
     * Programm für Bilder vom Decoder des Geräts. Am liebsten mit voller Genauigkeit (ohne die Angabe dürfte die Grafik auf 8 Bit runden,
     * dunkle Flächen bekämen Stufen); nicht jeder Treiber nimmt jede Schreibweise.
     */
    fun externalProgram(hdr: HdrVariant? = null): Int {
        val target = "#extension GL_EXT_YUV_target : require\n"
        val both = "#extension GL_OES_EGL_image_external : require\n$target"
        val exact = EXTERNAL.replace("uniform __sampler", "uniform highp __sampler")
        var failed: Throwable? = null
        for ((source, extensions) in listOf(exact to both, EXTERNAL to both, EXTERNAL to target)) {
            runCatching { link(VERTEX, fragment(source, extensions, hdr)) }.onSuccess { return it }.onFailure { if (failed == null) failed = it }
        }
        throw failed!!
    }

    fun planesProgram(hdr: HdrVariant? = null): Int = link(VERTEX, fragment(PLANES, hdr = hdr))

    /** Kann die Grafik die rohen Bildwerte des Geräte-Decoders lesen? Einmal je App-Start geprüft, samt Übersetzen des Shaders. */
    val external: Boolean by lazy {
        runCatching { withContext { "GL_EXT_YUV_target" in GLES20.glGetString(GLES20.GL_EXTENSIONS).orEmpty() && externalProgram() > 0 } }
            .onFailure { DnaLog.w("DnaDolbyVision", "Umrechnung über die Grafik geht nicht: ${it.message}") }
            .getOrDefault(false)
    }

    /** [block] mit einem eigenen kleinen OpenGL-ES-3-Kontext auf diesem Thread. */
    fun <T> withContext(block: () -> T): T {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        check(display != EGL14.EGL_NO_DISPLAY && EGL14.eglInitialize(display, version, 0, version, 1)) { "kein EGL" }
        val config = config(display, EGL14.EGL_PBUFFER_BIT)
        val context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        check(context != EGL14.EGL_NO_CONTEXT) { "kein OpenGL ES 3" }
        val surface = EGL14.eglCreatePbufferSurface(display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        try {
            check(EGL14.eglMakeCurrent(display, surface, surface, context)) { "eglMakeCurrent" }
            return block()
        } finally {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
            EGL14.eglDestroyContext(display, context)
            EGL14.eglReleaseThread()
        }
    }

    /** Übliches Format mit 8 Bit je Farbe für OpenGL ES 3. */
    fun config(display: android.opengl.EGLDisplay, surfaceType: Int): EGLConfig {
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT, EGL14.EGL_SURFACE_TYPE, surfaceType,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        check(EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, count, 0) && count[0] > 0) { "kein EGL-Format für OpenGL ES 3" }
        return configs[0]!!
    }

    fun link(vertex: String, fragment: String): Int {
        fun compile(type: Int, source: String): Int {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, source)
            GLES20.glCompileShader(shader)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { "Shader: ${GLES20.glGetShaderInfoLog(shader)}" }
            return shader
        }
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, compile(GLES20.GL_VERTEX_SHADER, vertex))
        GLES20.glAttachShader(p, compile(GLES20.GL_FRAGMENT_SHADER, fragment))
        GLES20.glLinkProgram(p)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "Programm: ${GLES20.glGetProgramInfoLog(p)}" }
        return p
    }

    /** Die Farbangaben an [program] geben (es muss gerade benutzt werden). Gleiche wie zuvor: nichts zu tun. */
    class Uniforms(private val program: Int) {
        private fun at(name: String) = GLES20.glGetUniformLocation(program, name)
        private val luma = at(DvShader.LUMA)
        private val chroma = at(DvShader.CHROMA)
        private val low = at(DvShader.LOW)
        private val high = at(DvShader.HIGH)
        private val ycc = at(DvShader.YCC)
        private val offset = at(DvShader.OFFSET)
        private val rgb = at(DvShader.RGB)
        private val peak = at(DvShader.PEAK)
        private var last: DvColor? = null

        fun set(c: DvColor) {
            if (c === last) return
            last = c
            GLES30.glUniform4fv(luma, DvColor.PIECES, c.luma, 0)
            GLES30.glUniform4fv(chroma, DvShader.CHROMA_VECTORS, c.chroma, 0)
            GLES30.glUniform3fv(low, 1, c.low, 0)
            GLES30.glUniform3fv(high, 1, c.high, 0)
            GLES30.glUniform3fv(ycc, 3, c.ycc, 0)
            GLES30.glUniform3fv(offset, 1, c.offset, 0)
            GLES30.glUniform3fv(rgb, 3, c.rgb, 0)
            GLES30.glUniform1f(peak, c.peakNits)
        }
    }
}
