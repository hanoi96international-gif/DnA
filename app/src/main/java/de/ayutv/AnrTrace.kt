package de.ayutv

/**
 * Kurzfassung eines Protokolls zu „reagierte nicht mehr“ (ANR): Ab Android 11 legt das System die Stapel aller Threads
 * bei ([android.app.ApplicationExitInfo.getTraceInputStream]). Für den Kurzbericht zählt, woran der Hauptthread hing:
 * die obersten Stellen, die eigenen Stellen im Code und – wartete er auf eine Sperre – der Thread, der sie hielt.
 *
 * Kurzbericht 04.12.: „App um 18:41: reagierte nicht mehr · 616 MB belegt“ ohne jeden Hinweis, wo es hing.
 */
object AnrTrace {
    /** Kopf eines Threads: `"main" prio=5 tid=1 Native` (Daemon-Threads mit „daemon“ dazwischen). */
    private val HEADER = Regex("""^"(.*)"(?: daemon)? .*?\btid=(\d+)\s+(\w+)""")
    private val HELD_BY = Regex("""held by (?:thread |tid=)(\d+)""")
    private const val MAX_LINE = 140

    private class Stack(val name: String, val tid: String, val state: String, val lines: List<String>)

    /** Kurzfassung (mehrzeilig) oder null, wenn der Text keinen Hauptthread enthält. */
    fun summary(trace: String): String? {
        val stacks = parse(trace)
        val main = stacks.firstOrNull { it.name == "main" } ?: return null
        val out = ArrayList<String>()
        // „Subject: Input dispatching timed out (… Waited 5001ms for KeyEvent …)“: was zu lange gedauert hat.
        trace.lineSequence().take(40).firstOrNull { it.startsWith("Subject:") }
            ?.let { out += it.removePrefix("Subject:").trim().take(MAX_LINE) }
        out += "Hauptthread (${main.state}):"
        val mainFrames = frames(main, top = 5, own = 4)
        out += mainFrames.map { "  $it" }
        if (mainFrames.firstOrNull()?.contains("MessageQueue.nativePollOnce") == true) {
            out += "  (Hauptthread war frei – es wartete etwas anderes, z. B. ein Dienst)"
        }
        val heldBy = main.lines.firstNotNullOfOrNull { HELD_BY.find(it)?.groupValues?.get(1) }
        stacks.firstOrNull { it.tid == heldBy && it !== main }?.let { owner ->
            out += "wartet auf Thread „${owner.name}“ (${owner.state}):"
            out += frames(owner, top = 3, own = 3).map { "  $it" }
        }
        return out.joinToString("\n")
    }

    private fun parse(trace: String): List<Stack> {
        val stacks = ArrayList<Stack>()
        var head: MatchResult? = null
        var lines = ArrayList<String>()
        fun close() {
            head?.let { stacks += Stack(it.groupValues[1], it.groupValues[2], it.groupValues[3], lines) }
            head = null
            lines = ArrayList()
        }
        for (raw in trace.lineSequence()) {
            val line = raw.trimEnd()
            val match = HEADER.find(line)
            when {
                match != null -> {
                    close()
                    head = match
                }
                line.isBlank() -> close()
                head != null -> lines += line.trim()
            }
        }
        close()
        return stacks
    }

    /**
     * Die obersten [top] Stellen (mit Hinweisen auf Sperren) und bis zu [own] weitere aus DnA-TV, in Stapel-Reihenfolge.
     * Reiner nativer Stapel (keine Java-Zeilen): die obersten nativen Stellen.
     */
    private fun frames(stack: Stack, top: Int, own: Int): List<String> {
        val java = stack.lines.filter { it.startsWith("at ") || it.startsWith("- ") }
        if (java.isEmpty()) {
            return stack.lines.filter { it.startsWith("native:") }.take(top).map(::shortNative)
        }
        val picked = java.indices.take(top).toSortedSet()
        java.indices.filter { it !in picked && "de.ayutv" in java[it] && java[it].startsWith("at ") }.take(own).forEach { picked += it }
        val out = ArrayList<String>()
        var last = -1
        for (i in picked) {
            if (i > last + 1 && last >= 0) out += "…"
            out += java[i].removePrefix("at ").take(MAX_LINE)
            last = i
        }
        return out
    }

    /** „native: #00 pc 0005e2a8  /apex/…/libc.so (__ioctl+8)“ → „libc.so (__ioctl+8)“. */
    private fun shortNative(line: String): String {
        val afterPc = line.substringAfter(" pc ", line).trim().substringAfter(' ').trim()
        return afterPc.substringAfterLast('/').take(MAX_LINE)
    }
}
