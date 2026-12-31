package de.ayutv.desktop.player

import com.sun.jna.Function
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.LongByReference
import com.sun.jna.ptr.PointerByReference
import de.ayutv.desktop.Log

/** Die Tonschnittstelle von Windows (WASAPI), soweit DnA-TV sie braucht. Reines COM: Zeiger auf eine Tabelle von Funktionen. */
internal object Wasapi {
    @Suppress("FunctionName")
    private interface Ole32 : Library {
        fun CoIncrementMTAUsage(cookie: PointerByReference): Int
        fun CoCreateInstance(kind: Pointer, outer: Pointer?, context: Int, id: Pointer, result: PointerByReference): Int
        fun CoTaskMemFree(memory: Pointer)
    }

    @Suppress("FunctionName")
    private interface Kernel32 : Library {
        fun QueryPerformanceCounter(count: LongByReference): Boolean
        fun QueryPerformanceFrequency(count: LongByReference): Boolean
    }

    /** Ein COM-Objekt. */
    class Com(private val at: Pointer) {
        fun call(index: Int, vararg args: Any?): Int =
            Function.getFunction(at.getPointer(0).getPointer(index * Native.POINTER_SIZE.toLong()), Function.ALT_CONVENTION)
                .invokeInt(arrayOf(at, *args))

        /** Wie [call], ein Fehler bricht ab. */
        fun must(what: String, index: Int, vararg args: Any?) {
            val result = call(index, *args)
            if (result < 0) error("$what: 0x%08x".format(result))
        }

        fun release() { call(2) }
    }

    private val ole32: Ole32? by lazy {
        if (!System.getProperty("os.name").orEmpty().startsWith("Windows")) null
        else runCatching {
            // Ab hier darf jeder Thread die Tonobjekte benutzen, ohne sich einzeln anzumelden: Die Uhr fragen Bild, Ton und Oberfläche.
            Native.load("ole32", Ole32::class.java).also { check(it.CoIncrementMTAUsage(PointerByReference()) >= 0) }
        }.onFailure { Log.warn("Windows-Ton nicht verfügbar", it) }.getOrNull()
    }
    private val kernel32: Kernel32 by lazy { Native.load("kernel32", Kernel32::class.java) }

    val available: Boolean get() = ole32 != null

    fun guid(text: String): Memory {
        val hex = text.replace("-", "")
        fun byte(i: Int) = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        // Die ersten drei Teile stehen im Speicher mit dem kleinsten Byte voran.
        return Memory(16).apply { intArrayOf(3, 2, 1, 0, 5, 4, 7, 6, 8, 9, 10, 11, 12, 13, 14, 15).forEachIndexed { to, from -> setByte(to.toLong(), byte(from)) } }
    }

    /** Das Gerät, auf dem Windows gerade spielt, und seine Kennung. Null = keins da. */
    fun speaker(): Pair<Com, String>? {
        val lib = ole32 ?: return null
        val out = PointerByReference()
        if (lib.CoCreateInstance(guid("BCDE0395-E52F-467C-8E3D-C4579291692E"), null, CLSCTX_ALL, guid("A95664D2-9614-4F35-A746-DE8DB63617E6"), out) < 0) return null
        val devices = Com(out.value)
        try {
            if (devices.call(4, 0 /* Wiedergabe */, 0 /* Standard */, out) < 0) return null
            val device = Com(out.value)
            if (device.call(5, out) < 0) return null.also { device.release() }
            val id = out.value.getWideString(0)
            lib.CoTaskMemFree(out.value)
            return device to id
        } finally {
            devices.release()
        }
    }

    /** Ein noch nicht eingerichteter Strom auf [device]. */
    fun client(device: Com): Com = PointerByReference().let { out ->
        device.must("Activate", 3, guid("1CB9AD4C-DBFA-4c32-B178-C2F568A703B2"), CLSCTX_ALL, null, out)
        Com(out.value)
    }

    fun service(client: Com, id: String): Com = PointerByReference().let { out ->
        client.must("GetService", 14, guid(id), out)
        Com(out.value)
    }

    fun free(memory: Pointer) { ole32?.CoTaskMemFree(memory) }

    val ticksPerSecond: Long by lazy { LongByReference().also { kernel32.QueryPerformanceFrequency(it) }.value }

    /** Die Uhr, nach der Windows Ton stempelt (in 100 ns). */
    fun now(): Long {
        val count = LongByReference().also { kernel32.QueryPerformanceCounter(it) }.value
        return count / ticksPerSecond * 10_000_000 + count % ticksPerSecond * 10_000_000 / ticksPerSecond
    }

    /** So viel zeigt sie mehr als [System.nanoTime] (in 100 ns): einmal gemessen, dann reicht die schnellere von Java. */
    fun aheadOfJava(): Long = (0 until 8).map {
        val before = System.nanoTime()
        val at = now()
        val after = System.nanoTime()
        after - before to at - (before + (after - before) / 2) / 100
    }.minBy { it.first }.second

    private const val CLSCTX_ALL = 23
}

/**
 * Tonausgang über WASAPI. Bis 0.80.5 ging der Ton unter Windows über Java Sound, also über DirectSound. Dessen Stelle sagt nur, was es an Windows
 * weitergab, und das in Schritten; der Weg durch Windows bis zum Lautsprecher (bei Bluetooth weit mehr als bei Kabel) fehlte, und um so viel lief
 * das Bild dem Ton voraus. Hier sagt Windows selbst, welche Probe gerade am Lautsprecher ist, und wann das war (IAudioClock).
 */
internal class WasapiLine private constructor(private val rate: Int, private val device: String, private val client: Wasapi.Com) : SoundLine {
    private val bufferFrames = IntByReference().also { client.must("GetBufferSize", 4, it) }.value
    private val render = Wasapi.service(client, "F294ACFC-3146-4483-A7BF-ADDCA7C260E2")
    private val clock = Wasapi.service(client, "CD63314F-3FBA-4a1b-812C-EF96358728E7")
    private val perSecond = LongByReference().also { clock.must("GetFrequency", 3, it) }.value.also { check(it > 0) }
    private val javaAhead = Wasapi.aheadOfJava()

    /** Nur der Ton-Thread. */
    private var lookedNs = System.nanoTime()

    // Alles Weitere nur unter dieser Sperre: Wer nach der Stelle fragt, während der Ausgang schließt, griffe sonst in freigegebenen Speicher.
    private val lock = Any()
    private var closed = false
    private var written = 0L
    private var last = 0L
    private val padding = IntByReference()
    private val buffer = PointerByReference()
    private val at = LongByReference()
    private val stamp = LongByReference()

    @Volatile override var running = false
        private set
    @Volatile override var gone = false
        private set

    override val position: Long get() = synchronized(lock) {
        if (closed || gone) return last
        if (clock.call(4, at, stamp) < 0) {
            gone = true
            return last
        }
        var frames = at.value.toDouble() * rate / perSecond
        // Die Meldung ist einige Millisekunden alt (ein Takt des Geräts): bis jetzt weiterrechnen.
        if (running && at.value > 0) frames += (System.nanoTime() / 100 + javaAhead - stamp.value).coerceIn(0, MAX_AGE) * rate / 1e7
        last = frames.toLong().coerceIn(0, written)
        last
    }

    override fun write(data: ByteArray, offset: Int, length: Int): Int {
        var done = 0
        var progress = System.nanoTime()
        while (done < length) {
            // Kopfhörer eingesteckt, anderer Ausgang gewählt: Windows zieht einen laufenden Strom nicht mit um. Das Nachsehen dauert, also nicht
            // unter der Sperre: Auf sie wartet auch, wer die Stelle für ein Bild braucht.
            if (System.nanoTime() - lookedNs > LOOK_NS) {
                val now = Wasapi.speaker()
                now?.first?.release()
                if (now?.second != device) gone = true
                lookedNs = System.nanoTime()
            }
            val n = synchronized(lock) { put(data, offset + done, length - done) }
            if (n < 0) return done
            if (n > 0) {
                done += n
                progress = System.nanoTime()
            } else {
                // Ein Gerät, das stehen bleibt, ohne einen Fehler zu melden: Der Aufrufer entscheidet.
                if (System.nanoTime() - progress > STUCK_NS) return done
                Thread.sleep(5)
            }
        }
        return done
    }

    /** So viel, wie jetzt hineinpasst; −1 = er nimmt nichts mehr an. */
    private fun put(data: ByteArray, offset: Int, length: Int): Int {
        if (closed || gone) return -1
        if (client.call(6, padding) < 0) return -1.also { gone = true }
        val frames = minOf(bufferFrames - padding.value, length / FRAME)
        if (frames <= 0) return 0
        if (render.call(3, frames, buffer) < 0) return -1.also { gone = true }
        buffer.value.write(0, data, offset, frames * FRAME)
        if (render.call(4, frames, 0) < 0) return -1.also { gone = true }
        written += frames
        return frames * FRAME
    }

    override fun start() {
        synchronized(lock) {
            if (closed || running) return
            if (client.call(10) < 0) gone = true else running = true
        }
    }

    override fun stop() {
        synchronized(lock) {
            if (closed || !running) return
            // Was bis hier zu hören war, gilt bis zum Weiterspielen.
            position
            client.call(11)
            running = false
        }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            if (running) client.call(11)
            running = false
            closed = true
            clock.release()
            render.release()
            client.release()
        }
    }

    companion object {
        private const val FRAME = 4
        /** Älter ist keine Meldung eines laufenden Geräts (in 100 ns). */
        private const val MAX_AGE = 500_000L
        private const val LOOK_NS = 1_000_000_000L
        private const val STUCK_NS = 500_000_000L
        private const val AUTOCONVERTPCM = 0x80000000.toInt()
        private const val SRC_DEFAULT_QUALITY = 0x08000000

        /** Null: kein Windows, kein Gerät, oder es nimmt den Ton nicht an. */
        fun open(rate: Int): WasapiLine? {
            if (!Wasapi.available) return null
            val (device, id) = runCatching { Wasapi.speaker() }.getOrNull() ?: return null
            return try {
                val client = Wasapi.client(device)
                try {
                    val format = Memory(18).apply {
                        setShort(0, 1)
                        setShort(2, 2)
                        setInt(4, rate)
                        setInt(8, rate * FRAME)
                        setShort(12, FRAME.toShort())
                        setShort(14, 16)
                        setShort(16, 0)
                    }
                    // Geteilt mit allen anderen; Windows rechnet auf den Takt des Geräts um.
                    client.must("Initialize", 3, 0, AUTOCONVERTPCM or SRC_DEFAULT_QUALITY, SoundLine.BUFFER_MS * 10_000L, 0L, format, null)
                    WasapiLine(rate, id, client).apply { start() }
                } catch (e: Throwable) {
                    client.release()
                    throw e
                }
            } catch (e: Throwable) {
                Log.warn("Windows-Ton lässt sich nicht öffnen, weiter mit Java Sound", e)
                null
            } finally {
                device.release()
            }
        }
    }
}
