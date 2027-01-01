package de.ayutv.desktop.player

import com.sun.jna.Library
import com.sun.jna.Native

/**
 * Solange etwas läuft, tickt die Uhr von Windows jede Millisekunde statt alle 15,6.
 *
 * Java fordert das bei jedem kurzen Warten selbst an und nimmt es danach gleich zurück. Dazwischen gilt wieder der grobe Takt, auch für die Wecker von Windows.
 */
internal object FineClock {
    @Suppress("FunctionName")
    private interface WinMM : Library {
        fun timeBeginPeriod(ms: Int): Int
        fun timeEndPeriod(ms: Int): Int
    }

    private val winMM: WinMM? by lazy {
        if (DesktopEngine.isWindows) runCatching { Native.load("winmm", WinMM::class.java) }.getOrNull() else null
    }
    private var playing = 0
    private var held = false

    /** Nur zum Vergleichen im Test. */
    @Volatile internal var off = false

    @Synchronized fun begin() {
        if (++playing == 1 && !off) held = winMM?.timeBeginPeriod(1) == 0
    }

    @Synchronized fun end() {
        if (--playing != 0 || !held) return
        winMM?.timeEndPeriod(1)
        held = false
    }
}
