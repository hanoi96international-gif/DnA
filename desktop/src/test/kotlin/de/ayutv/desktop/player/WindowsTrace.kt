package de.ayutv.desktop.player

import java.io.File
import java.nio.file.Files
import java.time.Instant
import kotlin.math.abs

/**
 * Was Windows selbst über das Zusammensetzen der Fenster, die Grafik und die Rechenkerne mitschreibt (ETW, nur mit Rechten eines Administrators wie auf dem
 * Prüfrechner). Damit ist zu sehen, wer ein übergebenes Bild aufhielt: die nachgebildete Grafik, das Zusammensetzen oder ein Faden, der nicht drankam.
 */
internal class WindowsTrace : AutoCloseable {
    private val dir = Files.createTempDirectory("dna-spur").toFile()
    private val sessions = ArrayList<String>()
    private val own = ProcessHandle.current().pid()
    private val names = ProcessHandle.allProcesses().toList().associate { it.pid() to it.info().command().orElse("").substringAfterLast('\\') }
    /** So viel ist die Zeit von Windows (100 ns seit 1601) der von Java (ns) voraus, aus dem engsten von vielen Blicken auf beide. */
    private val ahead = (1..200).map {
        val from = System.nanoTime()
        val now = Instant.now()
        val to = System.nanoTime()
        to - from to now.epochSecond * 10_000_000 + now.nano / 100 + 116_444_736_000_000_000 - (from + to) / 2 / 100
    }.minBy { it.first }.second

    init {
        val sources = File(dir, "quellen.txt").apply { writeText(SOURCES.joinToString("\r\n") { "\"$it\" 0xffffffffffffffff 0x4" }) }
        start("dna-fenster", "-pf", sources.path)
        start("NT Kernel Logger", "-p", "Windows Kernel Trace", "(thread,dispatcher)")
    }

    private fun run(vararg command: String): Pair<Int, String> {
        val process = ProcessBuilder(*command).redirectErrorStream(true).start()
        process.outputStream.close()
        val text = process.inputStream.bufferedReader().readText().trim()
        return process.waitFor() to text
    }

    private fun start(name: String, vararg what: String) {
        val (code, text) = run("logman", "start", name, *what, "-o", File(dir, name.replace(' ', '-') + ".etl").path, "-ets", "-ct", "perf", "-bs", "1024", "-nb", "32", "128")
        if (code == 0) sessions += name else println("Mitschrift von Windows, $name geht nicht ($code): ${text.replace('\n', ' ')}")
    }

    fun stop() {
        sessions.forEach { run("logman", "stop", it, "-ets") }
        sessions.clear()
    }

    private class Event(val at: Long, val source: String, val kind: String, val id: String, val process: Long, val thread: Long, val core: String, val data: String)

    private fun number(text: String): Long = text.trim().let { if (it.startsWith("0x")) it.drop(2).toULongOrNull(16)?.toLong() else it.toLongOrNull() } ?: -1

    private val table = File(dir, "alles.csv")
    private val letters get() = if (table.inputStream().use { it.read() == 0xFF && it.read() == 0xFE }) Charsets.UTF_16 else Charsets.ISO_8859_1

    /** Beendet die Mitschrift und macht sie lesbar. Ergibt, was nicht ging. */
    private fun read(): String? {
        stop()
        if (table.exists()) return null
        val (code, text) = run("tracerpt", *dir.listFiles { f -> f.extension == "etl" }!!.map { it.path }.toTypedArray(), "-o", table.path, "-of", "CSV", "-y")
        return if (code != 0 || !table.exists()) "tracerpt geht nicht ($code): $text" else null
    }

    /**
     * Wie pünktlich ist der Takt des nachgebildeten Bildschirms? Ihn macht ein Wecker von Windows. Setzte Windows das vorige Bild noch im selben Takt zusammen, wartet
     * das nächste, bis der klingelt.
     */
    fun beats(): String {
        read()?.let { return it }
        val late = ArrayList<Double>()
        val times = ArrayList<Long>()
        var due = 0L
        table.bufferedReader(letters).useLines { lines ->
            for (line in lines) {
                DUE.find(line)?.let { due = it.groupValues[1].toLong() }
                if (due == 0L || !line.contains("DxgKrnl")) continue
                val now = NOW.find(line)?.groupValues?.get(1)?.toLong() ?: continue
                late += (now - due) / 1e4
                times += now
                due = 0
            }
        }
        if (late.size < 10) return "kein Takt in der Mitschrift"
        val apart = times.zipWithNext { a, b -> (b - a) / 1e4 }.sorted()
        late.sort()
        fun List<Double>.at(share: Double) = this[((size - 1) * share).toInt()]
        return "%d Takte, nach ihrer Zeit: im Mittel %.1f, neun von zehn höchstens %.1f, längstens %.1f ms; Abstand im Mittel %.1f, einer von hundert über %.1f, längstens %.1f ms"
            .format(late.size, late.at(.5), late.at(.9), late.last(), apart.at(.5), apart.at(.99), apart.last())
    }

    /** Alles in diesen Zeiten (ns, Java), jede Zeile mit ihrer Zeit nach [zeroNs]. [given]: wann Java ein Bild übergeben hatte, damit sind beide Uhren verglichen. */
    fun lines(fromNs: Long, toNs: Long, zeroNs: Long, given: List<Long>): List<String> {
        read()?.let { return listOf(it) }
        val near = ArrayList<Event>()
        val presents = ArrayList<Long>()
        val owner = HashMap<Long, Long>()
        var all = 0
        table.bufferedReader(letters).useLines { lines ->
            var columns = emptyMap<String, Int>()
            for (line in lines) {
                if (columns.isEmpty()) {
                    columns = line.split(',').withIndex().associate { (i, name) -> name.trim() to i }
                    if (CLOCK !in columns || DATA !in columns) return listOf("Unbekannte Spalten: $line")
                    continue
                }
                val fields = line.split(",", limit = columns.getValue(DATA) + 1)
                if (fields.size <= columns.getValue(CLOCK)) continue
                all++
                fun field(name: String) = columns[name]?.let(fields::getOrNull)?.trim()?.trim('"').orEmpty()
                val event = Event(number(field(CLOCK)).let { (it - ahead) * 100 }, field("Event Name"), field("Type"), field("Event ID"), number(field("PID")), number(field("TID")), field("Processor Number"),
                    field(DATA).replace(Regex("\\s+"), " "))
                if (event.source == "Thread" && event.kind in setOf("Start", "DCStart", "DCEnd")) event.data.split(',').let { if (it.size > 1) owner[number(it[1])] = number(it[0]) }
                if (event.source.endsWith("DXGI") && event.id == "43" && event.process == own) presents += event.at
                if (event.at > fromNs - 100_000_000 && event.at < toNs + 100_000_000) near += event
            }
        }
        // Beide Uhren an den Übergaben selbst verglichen: Die Zeit der Mitschrift hängt sonst daran, wie genau Windows ihren Anfang vermerkt hat.
        val late = given.mapNotNull { at -> presents.minByOrNull { abs(it - at) }?.let { it - at } }.sorted().let { if (it.isEmpty()) 0L else it[it.size / 2] }
        fun name(process: Long) = if (process == own) "App" else names[process]?.ifEmpty { null } ?: "$process"
        return listOf("$all Einträge, davon ${near.size} in der Nähe, ${presents.size} Übergaben, ${owner.size} Fäden; Uhr der Mitschrift um ${"%.3f".format(late / 1e6)} ms verschoben") +
            near.asSequence().filter { it.at - late in fromNs..toNs && !(it.source.endsWith("DxgKrnl") && it.id in NOISE) && it.source != SWITCHED }.sortedBy { it.at }.mapNotNull { e ->
                val at = "%.2f".format((e.at - late - zeroNs) / 1e6)
                if (e.source != "Thread") return@mapNotNull "$at ${e.source.removePrefix("Microsoft-Windows-")} ${e.kind} ${e.id} ${name(e.process)}/${e.thread} k${e.core} ${e.data.take(110)}"
                // Wer auf einen Rechenkern kam oder geweckt wurde, nur für die App und das Zusammensetzen.
                val thread = number(e.data.substringBefore(','))
                val process = owner[thread] ?: return@mapNotNull null
                if (process != own && names[process] != "dwm.exe") null else "$at ${e.kind} ${name(process)}/$thread k${e.core} ${e.data.take(60)}"
            }
    }

    override fun close() {
        stop()
        dir.deleteRecursively()
    }

    private companion object {
        /** Der Takt, der jetzt dran ist, mit seiner Zeit. Gleich danach steht ([NOW]), wann das wirklich war (beides in 100 ns). */
        val DUE = Regex("""SignalVSyncEvent[^,]*,\s*\d+,\s*\d+,\s*(\d+),""")
        val NOW = Regex(""",\s*1146,.*0x[0-9A-Fa-f]+,\s*0x[0-9A-Fa-f]+,\s*\d+,\s*(\d{6,}),""")
        const val CLOCK = "Clock-Time"
        const val DATA = "User Data"
        /** Anfang und Ende jedes Aufrufs, Rechenzeiten und Zustände: drei Viertel aller Einträge, ohne sie passt das Übrige ins Protokoll. */
        val NOISE = setOf("20", "105", "106", "113", "182", "436")
        /** Wechsel auf den Rechenkernen kann tracerpt nicht lesen. */
        const val SWITCHED = "{3d6fa8d1-fe05-11d0-9dda-00c04fd7ba7c}"
        val SOURCES = listOf("Microsoft-Windows-Dwm-Core", "Microsoft-Windows-DxgKrnl", "Microsoft-Windows-DXGI")
    }
}
