package de.ayutv

import java.io.File

/**
 * Bleibt ein Abschnitt des Rundgangs hängen, lief er bis 0.74.6 stumm in die Zeitgrenze des Skripts (50 Minuten), und niemand wusste,
 * worauf die App wartete. Hier steht nach acht Minuten im Protokoll und in [file], was jeder Thread gerade tut, eine Minute später
 * noch einmal (wartet er oder dreht er sich im Kreis?). Nach weiteren Minuten endet der Test, damit das Skript weitermacht.
 *
 * Langsam ist nicht hängen: 220 Zeilen übersetzt ein auf Stick-Tempo gebremstes Gerät in gut zwölf Minuten. Abschnitte mit so langer
 * Arbeit melden mit [progress] jeden Schritt; gezählt wird dann ab dem letzten.
 */
class HangWatch(private val file: File, private val tell: (String) -> Unit) {
    @Volatile private var section = ""
    @Volatile private var since = 0L

    fun enter(name: String) {
        since = System.nanoTime()
        section = name
    }

    /** Es geht voran: Die Zeit bis zum „Hängen“ zählt ab jetzt neu. */
    fun progress() {
        since = System.nanoTime()
    }

    fun leave() {
        section = ""
    }

    init {
        Thread({
            var told = ""
            var dumps = 0
            while (true) {
                Thread.sleep(5_000)
                val name = section
                if (name.isEmpty()) continue
                val minutes = (System.nanoTime() - since) / 60_000_000_000L
                if (name != told) dumps = 0
                if (minutes < FIRST_MIN + dumps) continue
                if (dumps < 2) {
                    told = name
                    dumps++
                    dump(name, minutes)
                } else if (minutes >= END_MIN) {
                    tell("FEHLER in $name: hängt seit $minutes Minuten, Rundgang beendet (siehe ${file.name})")
                    android.os.Process.killProcess(android.os.Process.myPid())
                }
            }
        }, "HangWatch").apply { isDaemon = true }.start()
    }

    private fun dump(name: String, minutes: Long) {
        val text = Thread.getAllStackTraces().entries.sortedBy { it.key.name }.joinToString("\n\n") { (thread, stack) ->
            "${thread.name} (${thread.state}${if (thread.isDaemon) ", Hintergrund" else ""})\n" + stack.joinToString("\n") { "    $it" }
        }
        file.appendText("=== $name hängt seit $minutes Minuten\n$text\n\n")
        // Zeilenweise: Eine Protokollzeile fasst höchstens 4000 Zeichen. An dieser Zeile erkennt das Skript, dass es nachsehen soll.
        android.util.Log.w(TAG, "HÄNGT in $name seit $minutes Minuten")
        text.lineSequence().filter { it.isNotBlank() }.forEach { android.util.Log.w(TAG, it.take(300)) }
    }

    private companion object {
        const val TAG = "AyuHaenger"
        const val FIRST_MIN = 8L
        const val END_MIN = 13L
    }
}
