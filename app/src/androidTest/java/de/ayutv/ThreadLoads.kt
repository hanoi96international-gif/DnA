package de.ayutv

import android.os.Looper
import android.os.SystemClock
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

/**
 * Womit der Hauptfaden zwischen [start] und [stop] beschäftigt war: wie lange insgesamt, der längste Schritt am Stück (so lange steht das Bild)
 * und an welchen Stellen der App. Was der Test selbst dort auslöst – er liest den Bildschirm wie eine Bedienungshilfe –, steht getrennt.
 */
class MainThreadWork {
    private val main = Looper.getMainLooper()
    private val places = java.util.concurrent.ConcurrentHashMap<String, Int>()
    @Volatile private var since = 0L
    @Volatile private var busy = 0L
    @Volatile private var longest = 0L
    @Volatile private var running = true
    private val began = SystemClock.elapsedRealtime()
    private var looks = 0

    private val looking = kotlin.concurrent.thread(name = "hauptfaden-blick", start = false) {
        while (running) {
            if (since != 0L) {
                val stack = main.thread.stackTrace
                looks++
                val test = stack.any { "ccessibility" in it.className }
                val what = when {
                    test -> "Test liest den Bildschirm"
                    stack.any { it.methodName.startsWith("measure") || it.methodName == "onMeasure" } -> "Messen"
                    stack.any { "ecompos" in it.methodName || "ompose" in it.methodName && "runtime" in it.className } -> "Aufbauen"
                    stack.any { it.methodName == "draw" || it.methodName == "performDraw" } -> "Zeichnen"
                    else -> "Sonst"
                }
                val own = if (test) "" else stack.firstOrNull { it.className.startsWith("de.ayutv") }
                    ?.let { " " + it.className.substringAfterLast('.') + "." + it.methodName + ":" + it.lineNumber } ?: (" " + stack.firstOrNull()?.let { it.className.substringAfterLast('.') + "." + it.methodName })
                places.merge(what + own, 1, Int::plus)
            }
            Thread.sleep(20)
        }
    }

    fun start() = apply {
        main.setMessageLogging { line ->
            val now = SystemClock.elapsedRealtime()
            if (line.startsWith(">")) since = now else if (since != 0L) {
                val took = now - since
                busy += took
                longest = maxOf(longest, took)
                since = 0L
            }
        }
        looking.start()
    }

    fun stop(): List<String> {
        running = false
        main.setMessageLogging(null)
        looking.join()
        val all = looks.coerceAtLeast(1)
        return listOf("Hauptfaden: $busy von ${SystemClock.elapsedRealtime() - began} ms beschäftigt, längster Schritt $longest ms") +
            places.entries.sortedByDescending { it.value }.take(16).map { "${it.value * 100 / all} %: ${it.key}" }
    }
}
