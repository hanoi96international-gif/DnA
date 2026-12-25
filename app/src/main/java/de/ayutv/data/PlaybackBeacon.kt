package de.ayutv.data

import de.ayutv.data.security.readSealed
import de.ayutv.data.security.writeSealed
import android.content.Context
import android.os.SystemClock
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Lebenszeichen der Wiedergabe: Alle paar Sekunden steht in einer kleinen Datei, was gerade läuft und was die Engine zuletzt
 * gemeldet hat; beim geordneten Verlassen des Players wird sie gelöscht. Liegt sie beim nächsten Start noch da, endete die
 * Wiedergabe nicht geordnet – und war der Fire TV inzwischen neu gestartet, ist der Stick mitten in der Wiedergabe
 * abgestürzt (oder hatte keinen Strom mehr). Kurzbericht 12.12.: „Der Stick ist mehrfach abgestürzt“ – davon stand nichts
 * im Bericht, denn ein Neustart des ganzen Geräts hinterlässt keinen Eintrag bei den Beendigungen der App.
 */
object PlaybackBeacon {
    internal const val FILE = "playback_beacon.txt"
    /** So weit darf die Startzeit des Geräts (Uhr minus Laufzeit) schwanken, ohne dass es ein Neustart war. */
    private const val SAME_BOOT_MS = 120_000L

    /** Startzeit des Geräts nach der Uhr (ms). */
    private fun bootWallMs(): Long = System.currentTimeMillis() - SystemClock.elapsedRealtime()

    private fun bootCount(context: Context): Int =
        runCatching { android.provider.Settings.Global.getInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, -1) }.getOrDefault(-1)

    /**
     * Player, der gerade Lebenszeichen gibt. Beim Wechsel zur nächsten Folge startet der neue Player, bevor der alte stoppt:
     * Das Löschen des alten darf die Lebenszeichen des neuen nicht beenden.
     */
    private var owner: Any? = null

    /** Player sichtbar: ab jetzt Lebenszeichen von [who]. */
    @Synchronized fun start(who: Any) {
        owner = who
    }

    /** Lebenszeichen schreiben (abseits des Hauptthreads aufrufen); nur vom aktuellen Player. */
    @Synchronized fun beat(context: Context, who: Any, title: String, lines: List<String>) {
        if (owner !== who) return
        val head = listOf(bootCount(context), bootWallMs(), System.currentTimeMillis(), android.os.Process.myPid()).joinToString(" ")
        runCatching {
            File(context.filesDir, FILE).writeSealed(head + "\n" + title.replace('\n', ' ') + "\n" + lines.joinToString("\n") { it.replace('\n', ' ').take(220) }, sync = false)
        }
    }

    /** Player [who] geordnet verlassen (nicht mehr sichtbar). */
    @Synchronized fun stop(context: Context, who: Any) {
        if (owner !== who) return
        owner = null
        clear(context)
    }

    private fun clear(context: Context) {
        runCatching { File(context.filesDir, FILE).delete() }
    }

    /**
     * Beim Start der App: Endete die letzte Wiedergabe nicht geordnet? Dann ein kurzer Bericht (was lief, die letzten Zeilen
     * der Engine), sonst null. Läuft der Player in diesem Prozess noch (Bild im Bild), bleibt die Datei liegen.
     */
    @Synchronized fun takePending(context: Context): String? {
        val file = File(context.filesDir, FILE).takeIf { it.isFile } ?: return null
        val text = runCatching { file.readSealed() }.getOrNull() ?: return null
        val all = text.lines()
        val head = all.firstOrNull()?.split(' ')?.mapNotNull { it.toLongOrNull() } ?: return null
        if (head.size < 4) {
            clear(context)
            return null
        }
        val (count, bootWall, at, pid) = head
        val nowCount = bootCount(context)
        val rebooted = if (count >= 0 && nowCount >= 0) nowCount.toLong() != count else kotlin.math.abs(bootWallMs() - bootWall) > SAME_BOOT_MS
        if (!rebooted && (pid == android.os.Process.myPid().toLong() || owner != null)) return null
        clear(context)
        val time = SimpleDateFormat("dd.MM. HH:mm:ss", Locale.GERMANY).format(Date(at))
        val what = if (rebooted) "Fire TV ist während der Wiedergabe neu gestartet (Absturz des Geräts oder Strom weg)"
        else "Die App endete während der Wiedergabe, ohne den Player zu schließen"
        return "$what – letztes Lebenszeichen $time: ${all.getOrNull(1).orEmpty()}\n" + all.drop(2).joinToString("\n") { "  $it" }
    }
}
