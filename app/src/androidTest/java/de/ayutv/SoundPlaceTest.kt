package de.ayutv

import android.os.SystemClock
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.ayutv.player.dna.engine.DeviceSoundDecoder
import de.ayutv.player.dna.engine.DnaEngineCore
import de.ayutv.player.dna.engine.DnaEnginePlayer
import de.ayutv.player.dna.engine.DnaLog
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.floor

/**
 * Der Ton liegt auf die Millisekunde dort, wo er im Film hingehört, mit dem Decoder des Geräts und mit dem eigenen. Bis 0.80.5 kam HE-AAC aus dem eigenen 20 bis
 * 30 ms zu spät und Ton, den ffmpeg umgerechnet hat, aus beiden 5 bis 23 ms. Und: Kommt der Decoder des Geräts nicht nach, übernimmt der eigene ohne Lücke;
 * bis 0.80.5 standen Bild und Ton dafür 1,4 bis 1,9 s (Gerätetest 01.01.).
 */
@RunWith(AndroidJUnit4::class)
class SoundPlaceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = ApplicationProvider.getApplicationContext<AyuApp>()
    private val notes = CopyOnWriteArrayList<String>()

    /** Nimmt den fertigen Ton mit, so wie er in die Tonausgabe geht. */
    private class Listen(val heard: (left: Short, atUs: Double) -> Unit) : DnaEngineCore.PcmProcessor {
        @Volatile var rate = 0
        private var channels = 1
        private var atUs = 0.0
        @Volatile var flushes = 0
        override fun configure(sampleRate: Int, channels: Int) {
            rate = sampleRate
            this.channels = channels
        }
        override fun flush(positionUs: Long) {
            atUs = positionUs.toDouble()
            flushes++
        }
        override fun process(input: ByteBuffer): ByteBuffer {
            var i = input.position()
            while (i + 2 * channels <= input.limit()) {
                heard(input.getShort(i), atUs)
                atUs += 1e6 / rate
                i += 2 * channels
            }
            return input
        }
        override fun reset() = Unit
    }

    private fun <T> onMain(read: () -> T): T {
        val result = AtomicReference<T>()
        inst.runOnMainSync { result.set(read()) }
        return result.get()
    }

    private fun waitFor(ms: Long, done: () -> Boolean): Boolean {
        val until = SystemClock.elapsedRealtime() + ms
        while (!done()) {
            if (SystemClock.elapsedRealtime() > until) return false
            Thread.sleep(20)
        }
        return true
    }

    private fun play(file: String, listen: Listen, block: (DnaEnginePlayer) -> Unit) {
        val player = onMain {
            DnaEnginePlayer(app.container.http, { null }, isLive = { false }, processors = listOf(listen)).apply {
                // Ohne Bildfläche: Der Ton soll nicht auf sie warten.
                letGoOfPicture()
                volume = 0f
            }
        }
        val before = DnaLog.sink
        DnaLog.sink = { tag, text -> notes += text; before(tag, text) }
        try {
            onMain {
                player.setMediaItem(MediaItem.fromUri("http://10.0.2.2:8000/$file"))
                player.prepare()
                player.playWhenReady = true
            }
            block(player)
        } finally {
            DnaLog.sink = before
            onMain { player.release() }
        }
    }

    @Before
    fun setUp() = DnaEngineCore.forgetSoundDecoders()

    @After
    fun tearDown() {
        DeviceSoundDecoder.slowMs = 0
        DnaEngineCore.forgetSoundDecoders()
    }

    /** Alle Testtöne sind gleich: jede halbe Sekunde 60 ms, Mitte bei 0,25 s + n/2 (+ [leadMs], wo der Vorlauf des Encoders nicht in der Datei steht). */
    private fun place(file: String, leadMs: Double, own: Boolean): String? {
        if (own) DnaEngineCore.useOwnSoundDecoder() else DnaEngineCore.forgetSoundDecoders()
        notes.clear()
        val sum = DoubleArray(5)
        val at = DoubleArray(5)
        val listen = Listen { left, atUs ->
            val spot = (atUs / 1000 - leadMs) / 500
            val tone = floor(spot).toInt()
            if (tone in sum.indices) {
                val power = left.toDouble() * left
                sum[tone] += power
                at[tone] += power * (spot - tone - 0.5) * 500
            }
        }
        var decoder: String? = null
        play(file, listen) { player ->
            waitFor(20_000) { sum[4] > 0 && onMain { player.currentPosition } > 2_600 }
            decoder = notes.firstOrNull { it.startsWith("Ton: ") && " über " in it }?.substringAfter(" über ")
        }
        val off = (0 until 4).map { if (sum[it] > 0) at[it] / sum[it] else Double.NaN }
        val worst = off.maxOf { if (it.isNaN()) 1e9 else abs(it) }
        val line = "$file über $decoder: höchstens ${"%.2f".format(worst)} ms daneben (${off.joinToString(" ") { "%.2f".format(it) }})"
        Log.i(TAG, line)
        return if (worst <= LIMIT_MS) null else line
    }

    @Test
    fun everySoundLiesWhereItBelongs() {
        val files = listOf("aac_lc.mkv" to 2048 / 48.0, "aac_he.mkv" to 4096 / 48.0, "aac_he32.mkv" to 4096 / 32.0, "aac_hev2.mkv" to 6144 / 48.0) +
            (0..5).map { "encoder_delay_$it.mkv" to 0.0 }
        val bad = files.flatMap { (file, leadMs) -> listOfNotNull(place(file, leadMs, own = false), place(file, leadMs, own = true)) }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }

    /** [brakeAfterMs]: Ab da braucht der Decoder des Geräts länger, als der Ton dauert. Der Testton ist ein Sinus: Jeder Sprung und jede Lücke darin fällt auf. */
    private fun takeOver(brakeAfterMs: Long): String? {
        DnaEngineCore.forgetSoundDecoders()
        notes.clear()
        val wave = ArrayList<Short>(48_000 * 20)
        val listen = Listen { left, _ -> synchronized(wave) { if (wave.size < 48_000 * 20) wave += left } }
        var took: String? = null
        var decoder = ""
        if (brakeAfterMs == 0L) DeviceSoundDecoder.slowMs = BRAKE_MS
        play("sinus.mkv", listen) { player ->
            waitFor(20_000) { onMain { player.isPlaying } && notes.any { " über " in it } }
            decoder = notes.first { " über " in it }.substringAfter(" über ")
            Thread.sleep(brakeAfterMs)
            DeviceSoundDecoder.slowMs = BRAKE_MS
            waitFor(10_000) { notes.any { "übernimmt" in it } }
            DeviceSoundDecoder.slowMs = 0
            took = notes.firstOrNull { "übernimmt" in it }
            Thread.sleep(1_500)
        }
        val s = synchronized(wave) { wave.toShortArray() }
        // Ein Sinus mit fester Höhe erfüllt x[n+1] + x[n-1] = k · x[n]. Der Anfang (Einschwingen des Encoders) zählt nicht.
        val from = 9_600
        val k = run {
            var a = 0.0
            var b = 0.0
            for (i in from until s.size - 1) { a += (s[i + 1] + s[i - 1]).toDouble() * s[i]; b += s[i].toDouble() * s[i] }
            a / b
        }
        val peak = (from until s.size).maxOf { abs(s[it].toInt()) }
        var jump = 0.0
        var where = 0
        for (i in from until s.size - 1) abs(s[i + 1] + s[i - 1] - k * s[i]).let { if (it / peak > jump) { jump = it / peak; where = i } }
        val left = took?.substringAfter("noch ")?.substringBefore(" ms")?.toIntOrNull()
        val line = "gebremst nach $brakeAfterMs ms ($decoder): $took; ${s.size / 48} ms Ton, größter Sprung ${"%.3f".format(jump)} bei ${where / 48} ms, neu angesetzt ${listen.flushes}-mal"
        Log.i(TAG, line)
        return if (left != null && left >= 60 && jump < 0.05 && listen.flushes == 1 && s.size > 48_000) null else line
    }

    @Test
    fun theOwnDecoderTakesOverWithoutAGap() {
        // Mehrere Stellen: MKV rundet die Zeiten auf Millisekunden, und ob es knackte, hing am einzelnen Paket (01.01.: bei 182 ms Vorrat nicht, bei 280 ms schon).
        val bad = listOf(0L, 700L, 1_510L, 3_000L).mapNotNull(::takeOver)
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }

    private companion object {
        const val TAG = "AyuTonlage"
        /** MKV nennt ganze Millisekunden, und bei Opus rundet ffmpeg zweimal auf: Die Datei selbst liegt 1,03 ms daneben. */
        const val LIMIT_MS = 1.2
        /** Ein Paket sind 21,3 ms Ton: Mit der Bremse schafft der Decoder höchstens zwei Drittel. */
        const val BRAKE_MS = 32L
    }
}
