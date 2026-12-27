package de.ayutv.desktop.data

import java.io.File

/** Was DnA-TV auf der Platte belegt, und was davon weg kann (wie auf dem Fire TV). */
object StorageCleaner {
    private const val DAY = 24 * 3_600_000L
    private const val SUBTITLES_KEPT_MS = 60 * DAY
    private const val MODELS_KEPT_MS = 30 * DAY

    private fun bytes(folder: File): Long = folder.walk().filter { it.isFile }.sumOf { it.length() }

    fun format(bytes: Long): String =
        if (bytes >= 1_000_000_000) "%.1f GB".format(java.util.Locale.GERMANY, bytes / 1e9) else "${(bytes + 500_000) / 1_000_000} MB"

    /** Lesbar, eine Zeile je Posten. [data]: Ordner der App, [recordings]: Ordner der Aufnahmen. */
    fun usage(data: File, recordings: File): String = buildString {
        append("Frei: ").append(format(data.usableSpace))
        for ((label, folder) in listOf(
            "Sprachmodelle" to File(data, "uebersetzer"), "Texterkennung" to File(data, "texterkennung"),
            "Untertitel und Übersetzungen" to File(data, "subtitles"), "Aufnahmen" to recordings,
        )) bytes(folder).takeIf { it > 500_000 }?.let { append("\n").append(label).append(": ").append(format(it)) }
    }

    /**
     * Lange Unbenutztes löschen; liefert die freigewordenen Bytes. Jedes Modell bekommt beim Laden einen frischen Zeitstempel
     * ([touch]), Untertitel beim Schreiben.
     */
    fun clean(data: File, now: Long = System.currentTimeMillis()): Long {
        var freed = 0L
        for (model in File(data, "uebersetzer").listFiles().orEmpty().filter { it.isDirectory }) {
            if (now - model.lastModified() < MODELS_KEPT_MS) continue
            val size = bytes(model)
            if (model.deleteRecursively()) freed += size
        }
        for (file in File(data, "subtitles").listFiles().orEmpty().filter { it.isFile }) {
            if (now - file.lastModified() < SUBTITLES_KEPT_MS) continue
            val size = file.length()
            if (file.delete()) freed += size
        }
        return freed
    }

    /** [folder] wird gerade benutzt. */
    fun touch(folder: File) { folder.setLastModified(System.currentTimeMillis()) }
}
