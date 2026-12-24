package de.ayutv

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import java.util.concurrent.Executor

/**
 * Stößt die Verteilung der Hintergrund-Aufträge regelmäßig an.
 *
 * kotlinx.coroutines 1.11 lässt in seltenen Fällen einen Auftrag liegen: Alle Arbeiter schlafen, obwohl noch einer wartet, und er
 * kommt erst dran, wenn irgendein anderer Auftrag einen Arbeiter weckt („no progress being made“, in 1.12 behoben, davon gibt es
 * bisher nur eine Vorabfassung). Wer auf ihn wartet, hängt so lange – die Einstellungen etwa kommen über Dispatchers.Default. Der
 * Rundgang zu 0.74.6 blieb an so einer Stelle stehen. Mit dem Anstoß dauert das höchstens so lange wie die Pause dazwischen.
 *
 * Mit 1.12 kann das hier weg (siehe DispatcherNudgeTest).
 */
object DispatcherNudge {
    /** So viele Arbeiter weckt jeder Anstoß. Einer reicht nicht: Seine eigene Schlange übersieht ein geweckter Arbeiter, andere nehmen sie ihm ab. */
    private const val WAKE = 3
    private val nothing = Runnable { }

    /** [pauseMs] wird vor jeder Pause neu gefragt. */
    fun start(pauseMs: () -> Long) {
        val target = Dispatchers.Default.asExecutor()
        Thread({
            while (true) {
                try {
                    Thread.sleep(pauseMs())
                    nudge(target)
                } catch (e: Exception) {
                    // Darf nie ausfallen; ohne Pause drehte sich die Schleife im Kreis.
                    runCatching { Thread.sleep(1_000) }
                }
            }
        }, "DnA-Anstoss").apply { isDaemon = true }.start()
    }

    internal fun nudge(target: Executor) = repeat(WAKE) { target.execute(nothing) }
}
