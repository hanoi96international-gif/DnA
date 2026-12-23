package de.ayutv.player.dna.engine

import java.util.concurrent.atomic.AtomicLong

/**
 * Wie viele Bytes vom Anbieter (bzw. Proxy) tatsächlich ankommen – gezählt dort, wo sie aus dem Netz gelesen werden:
 * beim Zeitversatz-Mitschnitt ([LiveTimeshift]) oder im Netz-Puffer ([NetworkPrefetch]) einer direkten Verbindung,
 * nie beim Lesen vom Gerät selbst (127.0.0.1). Der Player liest den Zähler jede Sekunde und rechnet die Datenrate aus.
 *
 * Vorher wurde die Datenrate mit der DNA Engine nie gemessen (StreamStats.bandwidth blieb 0): Im Kurzbericht fehlte
 * „Datenrate“, und ob ein Sender ruckelte, weil zu wenig ankam, war nicht zu sehen.
 */
object NetRate {
    private val bytes = AtomicLong()

    fun add(count: Int) {
        if (count > 0) bytes.addAndGet(count.toLong())
    }

    private val requestCount = AtomicLong()

    /** Neue Anfrage für einen Film (Start, Sprung in der Datei, neu verbunden). */
    fun addRequest() {
        requestCount.incrementAndGet()
    }

    /** Bisher insgesamt gestellte Film-Anfragen (nur Differenzen sind aussagekräftig). */
    fun requests(): Long = requestCount.get()

    /** Bisher insgesamt angekommen (nur Differenzen sind aussagekräftig). */
    fun total(): Long = bytes.get()

    /** Liest diese Adresse aus dem Netz (nicht vom Gerät selbst)? */
    fun isNetwork(host: String?): Boolean {
        val h = host?.lowercase() ?: return false
        return h != "127.0.0.1" && h != "localhost" && h != "::1" && h != "[::1]"
    }
}
