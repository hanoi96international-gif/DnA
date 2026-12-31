package de.ayutv.player.dna.engine

import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException

/**
 * Netz-Puffer für Live-Ströme (wie der Netz-Cache von VLC): Ein eigener Thread liest die Verbindung ständig leer und legt
 * die Bytes in einen Ringpuffer; der Leser der Engine (TS zerlegen, Bilder trennen) holt sie dort ab.
 *
 * Vorher las derselbe Thread das Netz und zerlegte den Strom: War der Vorrat der Engine voll oder das Zerlegen bei 4K
 * (5–10 MB/s) gerade langsamer, wurde die Verbindung eine Weile nicht gelesen. Der Strom staute sich beim Anbieter bzw.
 * Proxy, kam danach stoßweise, und manche Server trennen Abnehmer, die nicht mitlesen („vom Anbieter beendet“).
 *
 * [capacity] Bytes höchstens; ist der Ring voll, wartet auch der Netz-Thread (nie unbegrenzt Speicher).
 *
 * Der Ring beginnt klein und wächst nur, wenn der Leser nicht nachkommt. Bisher war er sofort so groß wie erlaubt, auf dem Fire TV
 * mit Puffer „Stabil“ 48 MB: Jeder Senderwechsel (auch jedes Zurückspulen im Zwischenspeicher) verlangte 48 MB am Stück, dafür musste
 * erst aufgeräumt werden, und weil der Strom reihum schrieb, waren nach einer Minute alle 48 MB belegt – für meist unter 1 MB Inhalt.
 *
 * [source] gehört ab jetzt dem Netz-Thread, nur er schließt sie ([SharedStream] erklärt, warum). [close] ruft [cancel], damit er sofort
 * aufhört, und wartet nicht auf ihn: Der nächste Sender soll gleich starten.
 */
class NetworkPrefetch(
    private val source: InputStream,
    private val capacity: Int,
    /** Trennt die Verbindung von außen, während gelesen wird (`Call.cancel`). */
    private val cancel: () -> Unit,
    name: String = "dna-net-prefetch",
    /** Bytes für [NetRate] zählen (nur bei einer Verbindung ins Netz, nicht beim Lesen vom Gerät selbst). */
    private val countRate: Boolean = false,
) : InputStream() {
    private var ring = ByteArray(capacity.coerceIn(MIN_BYTES, START_BYTES))
    /** Mehr geht nicht: so groß wie erlaubt, oder der Speicher des Geräts gibt nicht mehr her. */
    private var full = ring.size >= capacity
    private val lock = Object()
    private var readPos = 0L
    private var writePos = 0L
    private var ended = false
    private var error: IOException? = null
    @Volatile private var closed = false

    /** Bytes, die schon da, aber noch nicht abgeholt sind. */
    val buffered: Int get() = synchronized(lock) { (writePos - readPos).toInt() }

    /** So viel Speicher belegt der Ring gerade. */
    internal val size: Int get() = synchronized(lock) { ring.size }

    private val thread = Thread({ pump() }, name).apply {
        isDaemon = true
        priority = SUPPLY_PRIORITY
        start()
    }

    /** Der Ring ist voll: doppelt so groß weiter, solange das erlaubt ist. Nur unter [lock]. */
    private fun grow(): Boolean {
        if (full) return false
        val larger = try {
            ByteArray(minOf(ring.size * 2L, capacity.toLong()).toInt())
        } catch (e: OutOfMemoryError) {
            // Kein Fehler des Stroms: Mit dem, was da ist, läuft er weiter.
            full = true
            return false
        }
        val count = (writePos - readPos).toInt()
        val at = (readPos % ring.size).toInt()
        val first = minOf(count, ring.size - at)
        System.arraycopy(ring, at, larger, 0, first)
        System.arraycopy(ring, 0, larger, first, count - first)
        ring = larger
        readPos = 0
        writePos = count.toLong()
        full = ring.size >= capacity
        return true
    }

    private fun pump() {
        val chunk = ByteArray(64 * 1024)
        try {
            while (!closed) {
                val n = source.read(chunk)
                if (n < 0) break
                if (countRate) NetRate.add(n)
                var done = 0
                while (done < n && !closed) {
                    synchronized(lock) {
                        while (!closed && writePos - readPos >= ring.size && !grow()) lock.wait(50)
                        if (closed) return@synchronized
                        val free = ring.size - (writePos - readPos).toInt()
                        val at = (writePos % ring.size).toInt()
                        val count = minOf(n - done, free, ring.size - at)
                        System.arraycopy(chunk, done, ring, at, count)
                        writePos += count
                        done += count
                        lock.notifyAll()
                    }
                }
            }
        } catch (e: InterruptedException) {
            // beendet
        } catch (e: IOException) {
            synchronized(lock) { error = e }
        } catch (e: Throwable) {
            // Auch Errors: Okio wirft auf Android beim Lesen einer gerade geschlossenen Verbindung AssertionError –
            // ungefangen beendete das die ganze App (Fire TV, 0.60.1). Wie ein Lesefehler behandeln (neu verbinden).
            synchronized(lock) { error = IOException(e.message ?: e.javaClass.simpleName, e) }
        } finally {
            synchronized(lock) {
                ended = true
                lock.notifyAll()
            }
            runCatching { source.close() }
        }
    }

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        synchronized(lock) {
            while (writePos == readPos) {
                if (closed) throw IOException("geschlossen")
                if (ended) {
                    error?.let { throw it }
                    return -1
                }
                try {
                    lock.wait(50)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw InterruptedIOException("unterbrochen")
                }
            }
            val available = (writePos - readPos).toInt()
            val at = (readPos % ring.size).toInt()
            val count = minOf(len, available, ring.size - at)
            System.arraycopy(ring, at, b, off, count)
            readPos += count
            // Alles abgeholt: vorn weiter, statt nach und nach den ganzen Ring zu belegen.
            if (readPos == writePos) {
                readPos = 0
                writePos = 0
            }
            lock.notifyAll()
            return count
        }
    }

    override fun available(): Int = buffered

    override fun close() {
        closed = true
        val reading = synchronized(lock) {
            lock.notifyAll()
            !ended
        }
        if (reading) runCatching(cancel)
        thread.interrupt()
    }

    companion object {
        /**
         * Vorrang der Fäden, die einen laufenden Sender vom Netz bis in den Vorrat bringen (Aufzeichnung, Weitergeben, Netz-Puffer, Zerlegen).
         * Sie liefen gleichrangig mit allem, was die App nebenbei tut. Ein Film hat dafür eine halbe Minute Vorrat, ein Sender oft nur
         * zwei Sekunden: Kam auf einem ausgelasteten Stick zu selten einer an die Reihe, stand das Bild. Auf Android ist das Stufe -8,
         * unter der Bedienung (-10) und unter Bild und Ton (-16).
         */
        internal const val SUPPLY_PRIORITY = Thread.MAX_PRIORITY
        private const val MIN_BYTES = 64 * 1024
        private const val START_BYTES = 1024 * 1024
    }
}
