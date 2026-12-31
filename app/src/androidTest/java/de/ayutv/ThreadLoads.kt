package de.ayutv

import java.io.File

/** Wie lange jeder Faden der App bisher rechnete und auf einen Kern wartete (laut Kernel) – ausgewertet wird der Unterschied zweier Stände. */
class ThreadLoads private constructor(private val all: Map<Int, Load>) {
    private class Load(val name: String, val ranNs: Long, val waitedNs: Long)

    /** Die acht fleißigsten Fäden seit [before] und alle der Engine; [ms] = echte Zeit dazwischen. */
    fun since(before: ThreadLoads, ms: Long): List<String> = all.entries
        .map { (id, load) ->
            val old = before.all[id]
            Load(load.name, load.ranNs - (old?.ranNs ?: 0L), load.waitedNs - (old?.waitedNs ?: 0L))
        }
        .sortedByDescending { it.ranNs }
        .filterIndexed { index, load -> index < 8 || load.name.startsWith("dna-") }
        .map {
            val ran = it.ranNs / 1_000_000
            val waited = it.waitedNs / 1_000_000
            "${it.name} rechnet $ran, wartet auf Kern $waited, sonst ${ms - ran - waited} ms"
        }

    companion object {
        fun now() = ThreadLoads(File("/proc/self/task").list().orEmpty().mapNotNull { id ->
            runCatching {
                val (ran, waited) = File("/proc/self/task/$id/schedstat").readText().trim().split(' ')
                id.toInt() to Load(File("/proc/self/task/$id/comm").readText().trim(), ran.toLong(), waited.toLong())
            }.getOrNull()
        }.toMap())
    }
}

/** Wo ausgesuchte Fäden stehen: bei jedem [look] ein Blick auf ihren Stapel, danach die häufigsten Stellen. */
class ThreadPlaces(which: (Thread) -> Boolean) {
    private val seen = Thread.getAllStackTraces().keys.filter(which).associateWith { HashMap<String, Int>() }

    fun look() {
        for ((thread, places) in seen) {
            val at = thread.stackTrace.take(6).joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
            places.merge("${thread.state} $at", 1, Int::plus)
        }
    }

    fun lines(most: Int = 4): List<String> = seen.flatMap { (thread, places) ->
        places.entries.sortedByDescending { it.value }.take(most).map { "${thread.name} ${it.value}×: ${it.key}" }
    }
}
