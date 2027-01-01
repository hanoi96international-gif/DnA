package de.ayutv.desktop.player

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer

/**
 * Solange etwas läuft, kommt die App vor Programmen im Hintergrund an die Rechenkerne: Ein Bild hat eine feste Zeit, ein Update oder Virenscanner nicht.
 * Belegen sie alle Kerne, bekam die App nur ihren Anteil, und Bilder kamen 46 ms zu spät (Prüfrechner, 01.01.: eine halbe Sekunde lang kein Kern frei).
 * „Höher als normal“ wie bei anderen Playern, nicht „hoch“: Maus, Tastatur und Windows selbst bleiben davor.
 */
internal object Precedence {
    @Suppress("FunctionName")
    private interface Kernel32 : Library {
        fun GetCurrentProcess(): Pointer
        fun GetPriorityClass(process: Pointer): Int
        fun SetPriorityClass(process: Pointer, level: Int): Boolean
    }

    private val kernel32: Kernel32? by lazy {
        if (DesktopEngine.isWindows) runCatching { Native.load("kernel32", Kernel32::class.java) }.getOrNull() else null
    }
    private var playing = 0

    /** Nur zum Vergleichen im Test. */
    @Volatile internal var off = false

    @Synchronized fun begin() { if (++playing == 1 && !off) change(NORMAL, ABOVE_NORMAL) }
    @Synchronized fun end() { if (--playing == 0) change(ABOVE_NORMAL, NORMAL) }

    /** Was Windows der App gerade gibt, null = kein Windows. */
    internal fun level(): Int? = kernel32?.run { GetPriorityClass(GetCurrentProcess()) }

    /** Wer im Task-Manager etwas anderes eingestellt hat, behält es. */
    private fun change(from: Int, to: Int) {
        kernel32?.run {
            val own = GetCurrentProcess()
            if (GetPriorityClass(own) == from && !SetPriorityClass(own, to)) de.ayutv.desktop.Log.warn("Vorrang beim Abspielen: Windows lehnt ab (${Native.getLastError()})")
        }
    }

    internal const val NORMAL = 0x20
    internal const val ABOVE_NORMAL = 0x8000
}
