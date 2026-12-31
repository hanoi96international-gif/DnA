package de.ayutv.player.dna.engine

import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * Warum lief der Live-Vorrat leer? „Vorrat leer“ allein ließ offen, ob der Anbieter zu wenig schickte oder die Daten längst auf dem Gerät
 * lagen und nur nicht bis zum Player kamen (Rundgang im Tempo eines Sticks, 26. und 31.12.: Der Server lieferte schnell genug, das Bild
 * stand trotzdem alle paar Sekunden). Jetzt folgt auf jede solche Meldung eine Zeile: was auf jeder Stufe des Weges ankam (Anbieter,
 * Aufzeichnung, Zerlegen) und ob die Fäden dazwischen rechneten oder auf einen Prozessorkern warteten.
 *
 * Kostet im Lauf nur ein paar Zähler; nachgesehen wird erst, wenn der Vorrat leer ist, auf einem eigenen Faden.
 */
internal object SupplyTrace {
    /** Ein Faden der App: so lange rechnete er, so lange wartete er auf einen Kern (ms, laut Kernel). */
    class Load(val name: String, val ranMs: Long, val waitedMs: Long)

    /** Stand der Zähler zu einem Zeitpunkt. [loads]: je Faden (Nummer im System), null = nicht nachgesehen. */
    class Mark(
        val atMs: Long, val receivedBytes: Long, val servedBytes: Long, val parsedBytes: Long, val roomMs: Long, val cpuMs: Long,
        val loads: Map<Int, Load>? = null,
    )

    private val served = AtomicLong()
    private val parsed = AtomicLong()
    private val room = AtomicLong()
    @Volatile private var last: Mark? = null
    /** Rechenzeit der ganzen App (ms); setzt der Player der Android-App, die Windows-App zählt sie nicht. */
    @Volatile var cpuMs: () -> Long = { 0L }

    /** Aus der eigenen Aufzeichnung an den Player gegeben. */
    fun served(bytes: Int) {
        served.addAndGet(bytes.toLong())
    }

    /** In Bilder und Ton zerlegt. */
    fun parsed(bytes: Int) {
        parsed.addAndGet(bytes.toLong())
    }

    /** So lange wartete der Leser, weil der Vorrat voll war. */
    fun waitedForRoom(ms: Long) {
        room.addAndGet(ms)
    }

    private fun mark(loads: Map<Int, Load>?) =
        Mark(System.nanoTime() / 1_000_000, NetRate.total(), served.get(), parsed.get(), room.get(), cpuMs(), loads)

    /** Neuer Sender: ab hier zählen. */
    fun begin() {
        last = mark(null)
    }

    /** Der Vorrat ist leer. [report] bekommt gleich die Erklärung, von einem anderen Faden. */
    fun ranDry(report: (String) -> Unit) = aside {
        val before = last ?: return@aside
        val after = mark(loads())
        last = after
        report(describe(before, after))
    }

    /** Es geht weiter: Was während des Pufferns geschah, gehört nicht zur nächsten Erklärung. */
    fun refilled() = aside { if (last?.loads != null) last = mark(loads()) }

    private fun aside(block: () -> Unit) {
        Thread({ runCatching(block) }, "dna-trace").apply { isDaemon = true }.start()
    }

    /** Rechen- und Wartezeit aller Fäden der App. Fehlt die Angabe im Kernel, ist die Liste leer. */
    private fun loads(): Map<Int, Load> = File("/proc/self/task").list().orEmpty().mapNotNull { id ->
        runCatching {
            val (ran, waited) = File("/proc/self/task/$id/schedstat").readText().trim().split(' ')
            id.toInt() to Load(File("/proc/self/task/$id/comm").readText().trim(), ran.toLong() / 1_000_000, waited.toLong() / 1_000_000)
        }.getOrNull()
    }.toMap()

    /** Die Zeile fürs Protokoll. Ohne Fäden in [before] zählen nur die des Nachschubs: Sie beginnen mit jedem Sender neu. */
    fun describe(before: Mark, after: Mark): String {
        val ms = (after.atMs - before.atMs).coerceAtLeast(1)
        fun kb(bytes: Long) = "${bytes / 1024} KB"
        fun seconds(value: Long) = "%.1f s".format(java.util.Locale.GERMANY, value / 1000.0)
        val steps = listOfNotNull(
            "vom Anbieter ${kb(after.receivedBytes - before.receivedBytes)}",
            (after.servedBytes - before.servedBytes).takeIf { it > 0 }?.let { "aus der Aufzeichnung ${kb(it)}" },
            "zerlegt ${kb(after.parsedBytes - before.parsedBytes)}",
            (after.roomMs - before.roomMs).takeIf { it >= 100 }?.let { "Vorrat voll ${seconds(it)}" },
        )
        val used = after.loads.orEmpty().map { (id, load) ->
            val old = before.loads?.get(id)?.takeIf { it.name == load.name }
            Load(load.name, load.ranMs - (old?.ranMs ?: 0L), load.waitedMs - (old?.waitedMs ?: 0L))
        }
        val supply = STAGES.mapNotNull { (name, label) ->
            val own = used.filter { it.name == name }.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            "$label ${seconds(own.sumOf { it.ranMs })} (${seconds(own.sumOf { it.waitedMs })})"
        }
        val others = if (before.loads == null) emptyList() else used.filter { load -> STAGES.none { it.first == load.name } && load.ranMs >= ms / 20 }
            .sortedByDescending { it.ranMs }.take(3).map { "${it.name} ${seconds(it.ranMs)}" }
        return "Nachschub in ${seconds(ms)}: ${steps.joinToString()}" +
            (if (supply.isEmpty()) "" else "; gerechnet (auf einen Kern gewartet): ${supply.joinToString()}") +
            ", App zusammen ${seconds(after.cpuMs - before.cpuMs)}" +
            (if (others.isEmpty()) "" else ", davon ${others.joinToString()}")
    }

    /** Fäden vom Netz bis zum Vorrat; der Kernel kennt von jedem Namen nur 15 Zeichen. */
    private val STAGES = listOf(
        "dna-ts-rec" to "Aufzeichnen", "dna-ts-client" to "Weitergeben", "dna-net-prefetch".take(15) to "Netz-Puffer", "dna-net" to "Zerlegen",
    )
}
