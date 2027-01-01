package de.ayutv.desktop.player

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer

/** Wann der Bildschirm das Bild wechselt. Windows nennt den letzten Wechsel und den Abstand der Wechsel. */
internal object ScreenClock {
    /** Ein Wechsel war um [atNs] (System.nanoTime), danach alle [periodNs]. */
    class Beat(val atNs: Long, val periodNs: Long)

    @Suppress("FunctionName")
    private interface Dwm : Library { fun DwmGetCompositionTimingInfo(window: Pointer?, info: Pointer): Int }

    private val dwm: Dwm? by lazy {
        if (!System.getProperty("os.name").orEmpty().startsWith("Windows")) null
        else runCatching { Native.load("dwmapi", Dwm::class.java) }.getOrNull()
    }
    private val javaAhead by lazy { Wasapi.aheadOfJava() }

    /** DWM_TIMING_INFO, liegt ohne Lücken im Speicher. */
    private fun info(): Memory? {
        val lib = dwm ?: return null
        val info = Memory(SIZE).apply { clear(); setInt(0, SIZE.toInt()) }
        return info.takeIf { lib.DwmGetCompositionTimingInfo(null, it) >= 0 }
    }

    /** So viele Bilder setzte Windows bisher aus den Fenstern zusammen. Null = nicht zu sagen. */
    fun composed(): Long? = counted { info()?.getLong(56) }

    /**
     * Ein Zähler von Windows, falls er wirklich etwas zählt: Auf dem Prüfrechner geht er mit jeder Abfrage um eins weiter (Messung 01.01.), dann sagt er nichts über
     * den Bildschirm. Zweimal gleich hintereinander gefragt muss dasselbe herauskommen; dass genau dazwischen ein Bild fiel, passiert nicht dreimal nacheinander.
     */
    internal fun counted(read: () -> Long?): Long? {
        repeat(3) {
            val first = read() ?: return null
            if (read() == first) return first
        }
        return null
    }

    /** Für Messungen: was Windows nennt, ohne Deutung (Wechsel gezählt, zusammengesetzt gezählt, beides am Schirm bestätigt). */
    internal fun raw(): List<Long> = info()?.let { listOf(it.getLong(36), it.getLong(56), it.getLong(68), it.getLong(76), it.getLong(88)) }.orEmpty()

    /** Null = nicht zu sagen (kein Windows, kein Bildschirm). */
    fun beat(): Beat? {
        val info = info() ?: return null
        val perSecond = Wasapi.ticksPerSecond
        val period = info.getLong(12) * 1_000_000_000 / perSecond
        val at = info.getLong(28)
        if (at <= 0 || period !in 2_000_000..50_000_000) return null
        return Beat((at / perSecond * 10_000_000 + at % perSecond * 10_000_000 / perSecond - javaAhead) * 100, period)
    }

    private const val SIZE = 292L
}
