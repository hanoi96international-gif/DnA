package de.ayutv.desktop.player

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer

/**
 * Solange etwas läuft, kommt die App vor Programmen im Hintergrund an die Rechenkerne: Ein Bild hat eine feste Zeit, ein Update oder Virenscanner nicht.
 * Belegen sie alle Kerne, bekam die App nur ihren Anteil, und Bilder kamen 46 ms zu spät (Prüfrechner, 01.01.: eine halbe Sekunde lang kein Kern frei).
 * „Höher als normal“ wie bei anderen Playern, nicht „hoch“: Maus, Tastatur und Windows selbst bleiben davor.
 *
 * Dasselbe gilt für den Teil von Windows, der die Fenster zum Bildschirm zusammensetzt ([composer]): Auch ein pünktlich übergebenes Bild ist erst zu sehen, wenn er
 * es nimmt, und so lange hält er den Platz für das nächste besetzt.
 */
internal object Precedence {
    @Suppress("FunctionName")
    private interface Kernel32 : Library {
        fun GetCurrentProcess(): Pointer
        fun GetPriorityClass(process: Pointer): Int
        fun SetPriorityClass(process: Pointer, level: Int): Boolean
    }

    @Suppress("FunctionName")
    private interface Dwm : Library { fun DwmEnableMMCSS(on: Boolean): Int }

    private val dwm: Dwm? by lazy {
        if (DesktopEngine.isWindows) runCatching { Native.load("dwmapi", Dwm::class.java) }.getOrNull() else null
    }

    private val kernel32: Kernel32? by lazy {
        if (DesktopEngine.isWindows) runCatching { Native.load("kernel32", Kernel32::class.java) }.getOrNull() else null
    }
    private var playing = 0
    /** Vorrang der App, bevor etwas lief, null = unverändert gelassen. */
    private var before: Int? = null

    /** Nur zum Vergleichen im Test. */
    @Volatile internal var off = false
    @Volatile internal var composerOff = false
    /** Hat Windows den Vorrang fürs Zusammensetzen gerade? */
    internal var composer = false
        private set

    /**
     * Auch „niedriger als normal“ wird angehoben: So startet Windows, was eine Aufgabe oder ein Programm im Hintergrund öffnet, und dann ging der App
     * alles andere vor. „Hoch“ und „Leerlauf“ stellt nur jemand von Hand ein, das bleibt.
     */
    @Synchronized fun begin() {
        if (++playing != 1 || off) return
        if (!composerOff) composer(true)
        before = level()?.takeIf { it == NORMAL || it == BELOW_NORMAL }?.also { set(ABOVE_NORMAL) }
    }

    /** Zurück auf den Stand davor, außer jemand hat ihn inzwischen selbst verstellt. */
    @Synchronized fun end() {
        if (--playing != 0) return
        if (composer) composer(false)
        before?.let { if (level() == ABOVE_NORMAL) set(it) }
        before = null
    }

    /** Den Vorrang für Multimedia fürs Zusammensetzen der Fenster, oder nicht mehr. Endet die App, nimmt Windows ihn selbst zurück. */
    private fun composer(on: Boolean) {
        val result = dwm?.DwmEnableMMCSS(on) ?: return
        composer = on && result >= 0
        if (result < 0) de.ayutv.desktop.Log.warn("Vorrang fürs Zusammensetzen: Windows lehnt ab (0x%08x)".format(result))
    }

    /** Was Windows der App gerade gibt, null = kein Windows. */
    internal fun level(): Int? = kernel32?.run { GetPriorityClass(GetCurrentProcess()) }

    internal fun set(level: Int) {
        kernel32?.run { if (!SetPriorityClass(GetCurrentProcess(), level)) de.ayutv.desktop.Log.warn("Vorrang beim Abspielen: Windows lehnt ab (${Native.getLastError()})") }
    }

    internal const val NORMAL = 0x20
    internal const val BELOW_NORMAL = 0x4000
    internal const val ABOVE_NORMAL = 0x8000
    internal const val HIGH = 0x80
}
