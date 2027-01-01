package de.ayutv.desktop.player

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import kotlin.concurrent.thread

/**
 * Liest einen Punkt des Bildschirms mit, wie Windows ihn ausgibt (Desktop Duplication): bei jedem neuen Bild die Helligkeit und die Zeit, die
 * Windows selbst dazu nennt. Javas Robot schafft nur 30 Blicke je Sekunde, viel zu grob für die Frage, ob ein Bild 10 ms daneben liegt.
 */
internal class WindowsScreen(x: Int, y: Int, private val changed: (bright: Boolean, ns: Long) -> Unit) : AutoCloseable {
    @Suppress("FunctionName")
    private interface Dxgi : Library { fun CreateDXGIFactory1(id: Pointer, out: PointerByReference): Int }
    @Suppress("FunctionName")
    private interface D3d11 : Library {
        fun D3D11CreateDevice(adapter: Pointer?, kind: Int, software: Pointer?, flags: Int, levels: Pointer?, count: Int, sdk: Int, device: PointerByReference, level: Pointer?, context: PointerByReference): Int
    }

    private val out = PointerByReference()
    private val device: Wasapi.Com
    private val context: Wasapi.Com
    private val copy: Pointer
    private val duplication: Wasapi.Com
    private val box = Memory(24).apply { intArrayOf(x, y, 0, x + 1, y + 1, 1).forEachIndexed { i, v -> setInt(i * 4L, v) } }
    /** Wann Windows jedes davon ausgab (System.nanoTime): Da hat es die Fenster zusammengesetzt. */
    val shown = java.util.concurrent.CopyOnWriteArrayList<Long>()
    /** Die davon, bei denen sich an dieser Stelle gar nichts neu gezeichnet hat: Windows setzte wegen etwas anderem zusammen, und dahin muss der Bereich. */
    val others = java.util.concurrent.ConcurrentHashMap<Long, String>()
    private val point = x to y
    @Volatile private var on = true
    @Volatile var problem: Throwable? = null
        private set
    /** So viele Bilder gab Windows bisher aus. */
    @Volatile var pictures = 0
        private set
    /** So viele davon kamen schneller, als sie hier zu lesen waren. */
    @Volatile var missed = 0
        private set

    init {
        check(Native.load("dxgi", Dxgi::class.java).CreateDXGIFactory1(Wasapi.guid("770aae78-f26f-4dba-a829-253c83d1b387"), out) >= 0)
        val factory = Wasapi.Com(out.value)
        // Die Grafikkarte, an der der Bildschirm hängt.
        var found: Pair<Pointer, Wasapi.Com>? = null
        for (i in 0..7) {
            if (factory.call(7, i, out) < 0) break
            val adapter = out.value
            if (Wasapi.Com(adapter).call(7, 0, out) >= 0) {
                found = adapter to Wasapi.Com(out.value)
                break
            }
        }
        val (adapter, screen) = checkNotNull(found) { "kein Bildschirm" }
        val made = PointerByReference()
        val result = Native.load("d3d11", D3d11::class.java).D3D11CreateDevice(adapter, 0, null, 0, null, 0, 7, out, null, made)
        check(result >= 0) { "D3D11CreateDevice 0x%08x".format(result) }
        val devicePointer = out.value
        device = Wasapi.Com(devicePointer)
        context = Wasapi.Com(made.value)
        // 1×1, lesbar für den Prozessor.
        val desc = Memory(44).apply { intArrayOf(1, 1, 1, 1, 87, 1, 0, 3, 0, 0x20000, 0).forEachIndexed { i, v -> setInt(i * 4L, v) } }
        device.must("CreateTexture2D", 5, desc, null, out)
        copy = out.value
        screen.must("IDXGIOutput1", 0, Wasapi.guid("00cddea8-939b-4b83-a340-a685226666cc"), out)
        Wasapi.Com(out.value).must("DuplicateOutput", 22, devicePointer, out)
        duplication = Wasapi.Com(out.value)
    }

    private val worker = thread(name = "bildschirm") { runCatching { watch() }.onFailure { problem = it } }

    private fun watch() {
        val info = Memory(48)
        val mapped = Memory(16)
        val rects = Memory(16L * MOST_RECTS)
        val used = com.sun.jna.ptr.IntByReference()
        val ahead = Wasapi.aheadOfJava()
        val texture = Wasapi.guid("6f15aaf2-d208-4e89-9ab4-489535d34f9c")
        val seconds = Wasapi.ticksPerSecond
        var last: Boolean? = null
        while (on) {
            val result = duplication.call(8, 100, info, out)
            if (result == TIMEOUT) continue
            check(result >= 0) { "AcquireNextFrame 0x%08x".format(result) }
            val resource = Wasapi.Com(out.value)
            val at = info.getLong(0)
            // 0 = nur der Mauszeiger.
            if (at != 0L) {
                val since = info.getInt(16)
                pictures += since
                missed += since - 1
                val atNs = (at / seconds * 10_000_000 + at % seconds * 10_000_000 / seconds - ahead) * 100
                // Mehr Bereiche, als hineinpassen: nicht zu sagen.
                if (duplication.call(9, 16 * MOST_RECTS, rects, used) >= 0) {
                    val dirty = (0 until used.value / 16).map { rects.getIntArray(it * 16L, 4) }
                    if (dirty.none { (l, t, r, b) -> point.first in l until r && point.second in t until b }) {
                        others[atNs] = dirty.joinToString("+") { (l, t, r, b) -> "${r - l}x${b - t}@$l,$t" }.ifEmpty { "nichts" }
                    }
                }
                shown += atNs
                resource.must("Texture2D", 0, texture, out)
                val picture = Wasapi.Com(out.value)
                context.call(46, copy, 0, 0, 0, 0, out.value, 0, box)
                picture.release()
                context.must("Map", 14, copy, 0, 1, 0, mapped)
                val bright = mapped.getPointer(0).getByte(1).toInt() and 0xFF > 128
                context.call(15, copy, 0)
                if (last != null && bright != last) changed(bright, atNs)
                last = bright
            }
            resource.release()
            duplication.must("ReleaseFrame", 14)
        }
    }

    override fun close() {
        on = false
        worker.join()
        duplication.release()
        context.release()
        device.release()
    }

    private companion object {
        const val TIMEOUT = 0x887A0027.toInt()
        const val MOST_RECTS = 64
    }
}
