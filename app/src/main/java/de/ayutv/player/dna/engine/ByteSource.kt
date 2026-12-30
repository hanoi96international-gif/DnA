package de.ayutv.player.dna.engine

import de.ayutv.data.security.SealedMedia
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile

/** Daten mit wahlfreiem Zugriff: Datei, HTTP mit Range-Anfragen oder (für Tests) ein Array. */
interface ByteSource : Closeable {
    /** Gesamtlänge, -1 = unbekannt. */
    val length: Long
    val position: Long
    /** Liest bis zu [len] Bytes; -1 am Ende. */
    fun read(buffer: ByteArray, offset: Int, len: Int): Int
    fun seek(position: Long)
}

class ArrayByteSource(private val data: ByteArray) : ByteSource {
    override val length: Long get() = data.size.toLong()
    override var position = 0L
        private set

    override fun read(buffer: ByteArray, offset: Int, len: Int): Int {
        if (position >= data.size) return -1
        val n = minOf(len.toLong(), data.size - position).toInt()
        System.arraycopy(data, position.toInt(), buffer, offset, n)
        position += n
        return n
    }

    override fun seek(position: Long) {
        this.position = position.coerceIn(0, data.size.toLong())
    }

    override fun close() = Unit
}

/** Datei auf dem Gerät; verschlüsselte Aufnahmen und Downloads (siehe [SealedMedia]) werden beim Lesen entschlüsselt. */
class FileByteSource(file: File) : ByteSource {
    private val sealed = if (SealedMedia.isSealed(file)) SealedMedia.reader(file) else null
    private val raf = if (sealed == null) RandomAccessFile(file, "r") else null
    override val length: Long = sealed?.length ?: raf!!.length()
    override var position = 0L
        private set

    override fun read(buffer: ByteArray, offset: Int, len: Int): Int {
        val n = sealed?.read(position, buffer, offset, len) ?: raf!!.read(buffer, offset, len)
        if (n > 0) position += n
        return n
    }

    override fun seek(position: Long) {
        this.position = position
        raf?.seek(position)
    }

    override fun close() {
        sealed?.close()
        raf?.close()
    }
}

private val closer = java.util.concurrent.Executors.newCachedThreadPool { r -> Thread(r, "dna-http-close").apply { isDaemon = true } }

/**
 * Antwort eines Abrufs schließen, der schon abgebrochen ist (`cancel()` trennt sofort). OkHttp will dabei Reste lesen – auf dem
 * Oberflächen-Thread (Film verlassen, spulen, Übertragung beenden) verbietet Android das: Das Schließen brach still ab, und die
 * Verbindung blieb liegen.
 */
internal fun closeAside(response: Closeable) = closer.execute { runCatching { response.close() } }

/**
 * Antwort aus dem Netz, die ein anderer Thread schließen darf als der, der sie liest: Das Schließen wartet, bis das Lesen vorbei ist
 * (vorher `cancel()`, dann dauert das nicht). OkHttp erlaubt nur Abbrechen von außen. Schließt jemand, während gelesen wird, landet
 * derselbe Puffer zweimal im Vorrat, den sich alle Verbindungen und sogar das Zerlegen von Adressen teilen: Daten geraten durcheinander,
 * oder ein ganz anderer Thread dreht sich endlos (30.12.: der Oberflächen-Thread, 5 s lang, bis Android die App beendete).
 */
internal class SharedStream(private val input: InputStream) : InputStream() {
    private val lock = Any()
    override fun read(): Int = synchronized(lock) { input.read() }
    override fun read(b: ByteArray, off: Int, len: Int): Int = synchronized(lock) { input.read(b, off, len) }
    override fun close() = synchronized(lock) { input.close() }
}

/**
 * HTTP mit Range: Spulen = neue Anfrage ab der Stelle (kurze Sprünge nach vorn werden überlesen, das ist schneller als
 * eine neue Verbindung). Bricht die Verbindung ab, geht es an derselben Stelle weiter (bis [retries] Mal hintereinander).
 * Beim Schließen wird der Abruf sofort abgebrochen (Konten mit nur einer Verbindung).
 */
class HttpByteSource(
    private val http: OkHttpClient,
    private val url: String,
    private val userAgent: String?,
    private val retries: Int = 10,
) : ByteSource {
    override var length: Long = -1
        private set
    override var position = 0L
        private set
    @Volatile private var call: okhttp3.Call? = null
    @Volatile private var input: InputStream? = null
    @Volatile private var inputAt = -1L
    @Volatile private var closed = false
    /** Der Server kann keine Range-Anfragen (dann nur vorwärts lesen). */
    @Volatile var rangeSupported = true
        private set
    /** Der Server hat schon eine Range-Anfrage richtig beantwortet. */
    @Volatile var rangeConfirmed = false
        private set
    /** Kann der Server nicht springen: höchstens so viele Bytes dafür überlesen, sonst [NoRangeException]. */
    @Volatile var skipLimit = Long.MAX_VALUE

    /** Der Server lehnt genau diese Anfrage endgültig ab (404, 416 …): Wiederholen hilft nicht. */
    class FinalHttpException(val code: Int) : IOException("HTTP $code")

    /** Der Server liefert Dateien nur von vorn; die Stelle liegt zu weit hinten, um bis dorthin zu lesen. */
    class NoRangeException : IOException("Server kann nicht springen")
    /** Bytes kommen aus dem Netz (nicht vom Gerät selbst): für die Datenrate im Kurzbericht ([NetRate]). */
    private val countRate = NetRate.isNetwork(runCatching { java.net.URI(url).host }.getOrNull())

    private fun open(at: Long) {
        closeInput()
        if (closed) throw IOException("geschlossen")
        noteRequest(at)
        val request = Request.Builder().url(url)
            .apply { userAgent?.let { header("User-Agent", it) } }
            .apply { if (at > 0) header("Range", "bytes=$at-") }
            .build()
        val c = http.newCall(request)
        call = c
        val response = c.execute()
        if (!response.isSuccessful) {
            response.close()
            // 4xx außer den Ablehnungen wegen des Verbindungslimits: Das gibt es dort nicht – 416 etwa, wenn das Verzeichnis
            // eines unvollständig hochgeladenen Films hinter dem Dateiende läge. Wiederholt kostete das über 20 s.
            if (response.code in 400..499 && response.code != 408 && !ProviderRefusal.isRefusal(response.code)) throw FinalHttpException(response.code)
            throw IOException("HTTP ${response.code}")
        }
        if (response.code == 206) rangeConfirmed = true
        // Der Server sagt selbst, dass er nicht springen kann: gleich merken, nicht erst beim ersten Spulen.
        else if (response.header("Accept-Ranges")?.trim().equals("none", ignoreCase = true)) rangeSupported = false
        val body = response.body
        val stream = SharedStream(body.byteStream())
        if (at > 0 && response.code != 206) {
            // Server ignoriert Range: bis zur Stelle überlesen.
            rangeSupported = false
            try {
                if (at > skipLimit) throw NoRangeException()
                skipFully(stream, at)
            } catch (e: IOException) {
                c.cancel()
                response.close()
                throw e
            }
        }
        if (length < 0) {
            val range = response.header("Content-Range")
            length = range?.substringAfter('/')?.toLongOrNull()
                ?: body.contentLength().takeIf { it >= 0 }?.let { if (response.code == 206) it + at else it } ?: -1
        }
        input = stream
        inputAt = at
        // Während der Anfrage geschlossen (anderer Thread): Die Antwort bliebe sonst offen und belegte beim Anbieter weiter
        // die Verbindung – bei Konten mit nur einer lehnte er dann den nächsten Film ab.
        if (closed) {
            closeInput()
            throw IOException("geschlossen")
        }
    }

    private var manySince = 0L
    private var manyCount = 0

    /** Viele Anfragen kurz hintereinander drücken die Datenrate auf fast nichts – dann soll es im Protokoll stehen. */
    private fun noteRequest(at: Long) {
        if (countRate) NetRate.addRequest()
        val now = System.nanoTime() / 1_000_000
        if (manyCount == 0 || now - manySince > MANY_WINDOW_MS) {
            manySince = now
            manyCount = 0
        }
        if (++manyCount == MANY_REQUESTS) {
            DnaLog.w(TAG, "Film: $MANY_REQUESTS neue Anfragen in ${(now - manySince) / 1000} s (jetzt bei ${at / (1024 * 1024)} MB) – Datei ungünstig gepackt, lädt langsam")
        }
    }

    private fun skipFully(stream: InputStream, count: Long) {
        var left = count
        val scratch = ByteArray(64 * 1024)
        while (left > 0) {
            val n = stream.read(scratch, 0, minOf(left, scratch.size.toLong()).toInt())
            if (n < 0) throw EOFException()
            left -= n
        }
    }

    /**
     * Erste Anfrage (Länge, Erreichbarkeit). Geduldig wie das Lesen: Lehnt der Anbieter ab, weil die vorige Verbindung
     * (eben geschauter Sender, voriger Film) bei ihm noch offen ist, oder hakt der Weg kurz, wird gewartet und neu gefragt.
     * Vorher scheiterte schon diese eine Anfrage endgültig – der Film brach ab, erst der zweite Start lief.
     * Nicht wiederholt: Was es nicht gibt (404 …).
     */
    fun connect() {
        var failures = 0
        var refusals = 0
        while (input == null) {
            try {
                open(position)
            } catch (e: IOException) {
                if (closed) throw e
                closeInput()
                val refusal = ProviderRefusal.codeOf(e.message)
                // Endgültig: Adresse gibt es nicht bzw. Anfrage falsch (4xx ohne Limit-Ablehnung).
                if (e is FinalHttpException) throw e
                if (Thread.currentThread().isInterrupted || ++failures > CONNECT_RETRIES) throw e
                if (refusal != null) refusals++ else refusals = 0
                if (VpnRefusal.certain(e.message, url, refusals)) throw e
                val waitMs = if (refusals > 0) ProviderRefusal.waitMs(refusals) else minOf(500L * failures, 2_000L)
                DnaLog.w(TAG, (if (refusal != null) ProviderRefusal.describe(refusal, waitMs) else "Film: Start-Anfrage gescheitert (${e.message}) – neuer Versuch in $waitMs ms") +
                    " ($failures/$CONNECT_RETRIES)")
                Thread.sleep(waitMs)
            }
        }
        VpnRefusal.delivered(url)
        if (failures > 0) DnaLog.i(TAG, "Film: Verbindung steht nach $failures Fehlversuch(en)")
    }

    override fun read(buffer: ByteArray, offset: Int, len: Int): Int {
        var failures = 0
        while (true) {
            if (closed) throw IOException("geschlossen")
            // Am oder hinter dem Ende (abgeschnittene Datei): nicht erst anfragen, der Server lehnt das ab (416).
            if (length in 0..position) return -1
            try {
                if (input == null || inputAt != position) open(position)
                val n = input!!.read(buffer, offset, len)
                if (n < 0) {
                    if (length >= 0 && position < length) throw IOException("Verbindung vorzeitig zu Ende")
                    return -1
                }
                position += n
                inputAt = position
                if (countRate) NetRate.add(n)
                if (failures > 0) DnaLog.i(TAG, "Film: Verbindung wieder da nach $failures Versuch(en)")
                return n
            } catch (e: IOException) {
                if (closed) throw e
                closeInput()
                if (e is FinalHttpException || e is NoRangeException) throw e
                if (Thread.currentThread().isInterrupted || ++failures > retries) throw e
                // Bisher still: Im Kurzbericht 29.11. 21:47 lief der 4K-Vorrat leer, ohne dass zu sehen war, ob und
                // warum der Anbieter die Verbindung trennte oder ablehnte (HTTP 509/403 bei Konten mit einer Verbindung).
                DnaLog.w(TAG, "Film: Verbindung bei ${position / (1024 * 1024)} MB unterbrochen (${e.message}) – Versuch $failures/$retries")
                // Anbieter mit nur einer Verbindung geben die alte oft erst nach Sekunden frei (sonst HTTP 509/403):
                // geduldig weiter versuchen statt den Film abzubrechen (dann setzte die App neu an).
                Thread.sleep(minOf(400L * failures, 3_000L))
            }
        }
    }

    override fun seek(position: Long) {
        if (position == this.position) return
        val forward = position - this.position
        val stream = input
        if (stream != null && inputAt == this.position && forward in 1..SKIP_FORWARD) {
            runCatching { skipFully(stream, forward) }.onSuccess {
                this.position = position
                inputAt = position
                return
            }
            closeInput()
        }
        this.position = position
        if (!rangeSupported && position < (inputAt.takeIf { it >= 0 } ?: 0)) closeInput()
    }

    /** Laufenden Abruf abbrechen (Spulen, Stopp); die Quelle bleibt nutzbar, der nächste Zugriff fragt neu an. */
    fun abort() = closeInput()

    private fun closeInput() {
        call?.cancel()
        val open = input
        input = null
        inputAt = -1
        if (open != null) closeAside(open)
    }

    override fun close() {
        closed = true
        closeInput()
    }

    companion object {
        private const val TAG = "DnaHttp"
        /** Erste Anfrage eines Films: so oft neu (Ablehnungen: 1,5 + 3 + 5 + 8 s, sonst kürzer). */
        private const val CONNECT_RETRIES = 4
        private const val MANY_WINDOW_MS = 20_000L
        private const val MANY_REQUESTS = 15
        /** Bis so weit nach vorn wird überlesen statt neu angefragt. */
        private const val SKIP_FORWARD = 512L * 1024
    }
}

/**
 * Gepuffertes Lesen mit Position über einer [ByteSource] – für die Container-Leser (MKV, MP4). Kurze Sprünge im
 * Puffer kosten nichts.
 */
class SourceReader(val source: ByteSource, bufferSize: Int = 256 * 1024) {
    private val buffer = ByteArray(bufferSize)
    private var bufferStart = 0L
    private var bufferLength = 0
    private var offset = 0

    val position: Long get() = bufferStart + offset
    val length: Long get() = source.length

    private fun fill(): Boolean {
        bufferStart += bufferLength
        offset = 0
        bufferLength = 0
        if (source.position != bufferStart) source.seek(bufferStart)
        val n = source.read(buffer, 0, buffer.size)
        if (n <= 0) return false
        bufferLength = n
        return true
    }

    fun seek(to: Long) {
        if (to >= bufferStart && to <= bufferStart + bufferLength) {
            offset = (to - bufferStart).toInt()
            return
        }
        bufferStart = to
        bufferLength = 0
        offset = 0
        source.seek(to)
    }

    /** Weiter vor; nie zurück: Eine unsinnige Länge in einer kaputten Datei ließ den Leser sonst dieselbe Stelle endlos lesen. */
    fun skip(count: Long) {
        if (count < 0 || count > Long.MAX_VALUE - position) throw java.io.IOException("unplausible Länge $count")
        seek(position + count)
    }

    /** Ein Byte (0..255), -1 am Ende. */
    fun readByte(): Int {
        if (offset >= bufferLength && !fill()) return -1
        return buffer[offset++].toInt() and 0xFF
    }

    fun readFully(target: ByteArray, at: Int = 0, len: Int = target.size - at) {
        var done = 0
        while (done < len) {
            if (offset >= bufferLength && !fill()) throw EOFException()
            val n = minOf(len - done, bufferLength - offset)
            System.arraycopy(buffer, offset, target, at + done, n)
            offset += n
            done += n
        }
    }

    /** Liest [count] Bytes; unplausible Größen (kaputte Datei) sind ein Lesefehler statt Speicher-Überlauf. */
    fun readBytes(count: Int): ByteArray {
        if (count < 0 || count > MAX_ELEMENT) throw java.io.IOException("unplausible Größe $count")
        if (length in 0 until position + count) throw EOFException()
        return ByteArray(count).also { readFully(it) }
    }

    fun u8(): Int = readByte().also { if (it < 0) throw EOFException() }
    fun u16(): Int = (u8() shl 8) or u8()
    fun u24(): Int = (u16() shl 8) or u8()
    fun u32(): Long = (u16().toLong() shl 16) or u16().toLong()
    fun u64(): Long = (u32() shl 32) or u32()
    fun atEnd(): Boolean = (length in 0..position) || (offset >= bufferLength && !fill())

    companion object {
        /** Größte einzelne Einheit (ein 4K-Bild ist weit darunter). */
        const val MAX_ELEMENT = 64 * 1024 * 1024
    }
}
