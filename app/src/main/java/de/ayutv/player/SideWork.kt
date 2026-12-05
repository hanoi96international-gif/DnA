package de.ayutv.player

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import java.util.concurrent.Executors

/**
 * Rechenarbeit neben dem laufenden Bild (Untertitel am Ton oder an eingebetteten Zeilen ausrichten): ein eigener Thread
 * mit etwas niedrigerer Priorität statt Dispatchers.Default. Kurzbericht 05.12.: Bei Serien, deren Untertitel alle 20 s
 * am Ton nachgeprüft wurden, verwarf der Player 3493 Bilder als „zu spät“ (Decoder 100 % Echtzeit), bei Filmen ohne
 * Nachprüfen kaum welche. Die Rechnung lief gleichrangig mit Bild und Ton; auf dem Fire TV Stick (4 kleine Kerne) dauert
 * eine Runde gut eine Sekunde. Bild- und Ton-Thread der Engine laufen inzwischen mit hoher Priorität (wie Media3), hier
 * zusätzlich etwas darunter – aber nicht in der Hintergrund-Gruppe des Systems (ab Stufe 10), dort teils nur ein Kern,
 * und die erste Ausrichtung soll schnell da sein.
 */
object SideWork {
    /** Nice-Wert (0 = normal, 10 = Hintergrund-Gruppe). */
    private const val NICE = 5

    val dispatcher: CoroutineDispatcher = Executors.newSingleThreadExecutor { task ->
        Thread({
            runCatching { android.os.Process.setThreadPriority(NICE) }
            task.run()
        }, "DnA-Ausrichtung").apply { isDaemon = true }
    }.asCoroutineDispatcher()
}
