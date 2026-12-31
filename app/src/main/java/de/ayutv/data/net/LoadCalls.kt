package de.ayutv.data.net

import okhttp3.Call
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException
import java.util.Collections
import java.util.WeakHashMap

/**
 * Die Abrufe eines Ladevorgangs, damit er sich ganz abbrechen lässt. Als Interceptor in dessen eigenen Client einsetzen.
 *
 * `Dispatcher.cancelAll()` von OkHttp genügt dafür nicht: Es vergisst einen Abruf, sobald die Antwort beginnt. Bis 0.80.5 verließ sich die App
 * trotzdem darauf. Blieb der Anbieter mitten in der Playlist hängen, lief das Laden nach dem Löschen bis zu zwei Minuten weiter, und alles
 * andere wartete darauf.
 *
 * [stopped]: abgebrochen – dann geht auch nichts Neues mehr hinaus. Scheitern etwa die Filme, macht das Laden mit den Serien weiter.
 */
class LoadCalls(private val stopped: () -> Boolean) : Interceptor {
    /** Solange jemand eine Antwort liest, hält sie ihren Abruf fest; danach verschwindet er hier von selbst. */
    private val calls = Collections.newSetFromMap(WeakHashMap<Call, Boolean>())

    override fun intercept(chain: Interceptor.Chain): Response {
        synchronized(calls) { calls += chain.call() }
        // Erst danach nachsehen: Ein Abbruch genau jetzt trifft den Abruf hier oder in [cancelAll].
        if (stopped()) throw IOException("Laden abgebrochen")
        return chain.proceed(chain.request())
    }

    /** Alle laufenden beenden, auch mitten im Lesen. Vorher muss [stopped] schon gelten, sonst beginnt gleich der nächste. */
    fun cancelAll() = synchronized(calls) { calls.toList() }.forEach { it.cancel() }
}
