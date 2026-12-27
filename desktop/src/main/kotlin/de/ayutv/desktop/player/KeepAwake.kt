package de.ayutv.desktop.player

import com.sun.jna.Library
import com.sun.jna.Native
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Solange ein Video läuft, gehen Bildschirm und PC nicht schlafen: Windows sieht nur, dass niemand Maus oder Tastatur
 * benutzt, und schaltete sonst mitten im Film ab. Bei einer laufenden Aufnahme bleibt der PC wach, der Bildschirm darf ausgehen.
 */
object KeepAwake {
    enum class Need { NOTHING, PC, SCREEN }

    @Suppress("FunctionName")
    private interface Kernel32 : Library {
        fun SetThreadExecutionState(flags: Int): Int
    }

    private val kernel32: Kernel32? by lazy {
        if (System.getProperty("os.name").orEmpty().startsWith("Windows")) runCatching { Native.load("kernel32", Kernel32::class.java) }.getOrNull() else null
    }

    /** Der Zustand gehört in Windows dem Thread, der ihn setzt: immer derselbe. */
    private val timer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "keep-awake").apply { isDaemon = true } }
    private var repeating: ScheduledFuture<*>? = null
    @Volatile var need = Need.NOTHING; private set

    @Synchronized
    fun set(wanted: Need) {
        if (wanted == need) return
        need = wanted
        repeating?.cancel(false)
        repeating = null
        if (kernel32 == null) return
        // Regelmäßig statt „bis auf Weiteres“: Stürzt die App ab, schläft der PC wieder wie gewohnt.
        if (wanted != Need.NOTHING) repeating = timer.scheduleAtFixedRate({ runCatching { reset(wanted) } }, 0, 30, TimeUnit.SECONDS)
    }

    /** Einmal an Windows melden; false = Windows hat es nicht angenommen (für den Selbsttest). */
    internal fun reset(wanted: Need): Boolean =
        (kernel32 ?: return false).SetThreadExecutionState(if (wanted == Need.SCREEN) ES_SYSTEM_REQUIRED or ES_DISPLAY_REQUIRED else ES_SYSTEM_REQUIRED) != 0

    private const val ES_SYSTEM_REQUIRED = 0x1
    private const val ES_DISPLAY_REQUIRED = 0x2
}
