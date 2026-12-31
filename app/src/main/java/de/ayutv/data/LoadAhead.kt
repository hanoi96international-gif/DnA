package de.ayutv.data

import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import kotlin.concurrent.thread

/**
 * Holt schon das Nächste, während das Jetzige noch verarbeitet wird. Der TV-Guide kommt aus bis zu acht Quellen: Bis 0.80.5 lud die App eine,
 * las sie ein (auf dem Stick Sekunden, in denen die Leitung stillstand) und fragte erst danach nach der nächsten.
 *
 * Immer nur eines im Voraus. Benutzt wird es von einem einzigen Faden aus; nur [load] läuft auch auf einem zweiten. [abort] bricht ein
 * laufendes [load] ab.
 */
class LoadAhead<T>(private val abort: () -> Unit = {}, private val load: (String) -> T) {
    private class Running<T>(val url: String, val task: FutureTask<T>, val thread: Thread)

    private var running: Running<T>? = null

    /** Mit [url] anfangen, wenn nicht schon etwas im Voraus lädt oder bereitliegt. */
    fun begin(url: String) {
        if (running != null) return
        val task = FutureTask { load(url) }
        running = Running(url, task, thread(name = "ayu-voraus", isDaemon = true) { task.run() })
    }

    /** Das Ergebnis für [url]: im Voraus geladen (wartet auf den Rest) oder jetzt. Scheitert mit derselben Ausnahme wie [load] selbst. */
    fun take(url: String): T {
        val ours = running?.takeIf { it.url == url } ?: return load(url)
        running = null
        return try {
            ours.task.get()
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
    }

    /** Was im Voraus lädt, braucht niemand mehr. Danach läuft nichts weiter, was dem nächsten Mal in die Quere käme. */
    fun close() {
        val ours = running ?: return
        running = null
        if (ours.task.isDone) return
        ours.task.cancel(true)
        abort()
        ours.thread.join(END_MS)
    }

    private companion object {
        const val END_MS = 5_000L
    }
}
