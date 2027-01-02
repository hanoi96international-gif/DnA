package de.ayutv

import android.os.SystemClock
import android.util.Log
import androidx.media3.common.Player
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.ayutv.data.db.PlaylistEntity
import de.ayutv.data.db.PlaylistType
import de.ayutv.player.PlayerActivity
import de.ayutv.player.dna.engine.DnaEngineCore
import de.ayutv.player.dna.engine.DnaEnginePlayer
import de.ayutv.player.dna.engine.DnaLog
import de.ayutv.player.dna.engine.SenderCheck
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicReference

/**
 * Der Decoder des Geräts kommt dauernd nicht nach: Der eigene übernimmt im laufenden Sender, und der bessere bleibt ([de.ayutv.player.dna.engine.DecoderContest]). Uhr und
 * Ton laufen dabei weiter. Gerätetest 01.01. (`bild3`): Der des Geräts zeigte 77 von 250 Bildern, und daneben lag ein eigener, der alle dekodierte.
 */
@RunWith(AndroidJUnit4::class)
class BetterDecoderTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = ApplicationProvider.getApplicationContext<AyuApp>()

    internal fun <T> onMain(read: () -> T): T {
        val result = AtomicReference<T>()
        inst.runOnMainSync { result.set(read()) }
        return result.get()
    }

    private fun waitFor(ms: Long, done: () -> Boolean): Boolean {
        val until = SystemClock.elapsedRealtime() + ms
        while (!done()) {
            if (SystemClock.elapsedRealtime() > until) return false
            Thread.sleep(50)
        }
        return true
    }

    private var playlist = 0L

    @Before
    fun setUp(): Unit = runBlocking {
        inst.setInTouchMode(false)
        app.container.settings.update { it.copy(internetGuide = false, ownGuideOnly = false, countryChoiceDone = true) }
        playlist = app.container.playlists.add(PlaylistEntity(name = "Besser", type = PlaylistType.M3U, url = "http://10.0.2.2:8000/playlist.m3u", epgUrl = null))
        app.container.playlists.sync(playlist)
        DnaEngineCore.forgetContests()
    }

    @After
    fun tearDown(): Unit = runBlocking {
        DnaEngineCore.slowerDeviceMs = 0
        DnaEngineCore.slowerOwnMs = 0
        DnaEngineCore.forgetContests()
        app.container.playlists.delete(playlist)
    }

    internal class Running(val test: BetterDecoderTest, val player: () -> DnaEnginePlayer) {
        val decoder: String get() = test.onMain { player().videoDecoderName } ?: ""
        val own: Boolean get() = decoder.startsWith("FFmpeg")

        /** Bilder je Sekunde, und wie schnell die Uhr dabei lief. */
        fun measure(ms: Long): Pair<Double, Double> {
            fun now() = test.onMain { player().let { Triple(it.renderedFrames, it.currentPosition, SystemClock.elapsedRealtime()) } }
            val before = now()
            Thread.sleep(ms)
            val after = now()
            val took = (after.third - before.third).toDouble()
            return (after.first - before.first) * 1_000 / took to (after.second - before.second) / took
        }

        fun state() = test.onMain { player().engineState() }
    }

    private fun play(channel: String = "HD Test 50fps", block: Running.() -> Unit) {
        val hd = runBlocking { app.container.content.zapList(null, false, merge = false) }.first { it.name == channel }
        SenderCheck.forget()
        ActivityScenario.launch<PlayerActivity>(PlayerActivity.liveIntent(app, hd.key, null)).use { scenario ->
            val found = AtomicReference<PlayerActivity>()
            scenario.onActivity { found.set(it) }
            fun player() = found.get().player as? DnaEnginePlayer
            assertTrue("läuft nicht an", waitFor(40_000) {
                onMain { player()?.let { it.isPlaying && it.playbackState == Player.STATE_READY && it.renderedFrames > 0 } == true }
            })
            Running(this) { player() ?: error("kein Player") }.block()
        }
    }

    @Test
    fun aDecoderThatIsTooSlowIsReplaced() {
        DnaEngineCore.slowerDeviceMs = SLOW_MS
        play {
            assertTrue("fängt mit $decoder an", !own)
            val (few, _) = measure(3_000)
            DnaLog.clear()
            assertTrue("bleibt bei $decoder: ${state()}", waitFor(20_000) { own })
            // Ein Schlüsselbild je Sekunde: Weiter weg liegt das nächste nie. Hatte der vorige es schon angenommen, war es weg, und das Bild stand bis zu 1,7 s.
            val waits = DnaLog.journal().mapNotNull { Regex("weiter mit dem Schlüsselbild in (-?\\d+) ms").find(it)?.groupValues?.get(1)?.toInt() }
            assertTrue("weiter erst nach $waits ms: ${state()}", waits.isNotEmpty() && waits.all { it <= KEY_MS + 50 })
            // Der Wechsel selbst: Die Uhr läuft weiter.
            val (_, pace) = measure(2_000)
            val (many, after) = measure(6_000)
            Log.i(TAG, "Gerät %.0f, eigener %.0f Bilder/s, Uhr beim Wechsel %.2f, danach %.2f".format(few, many, pace, after))
            assertTrue("Uhr beim Wechsel $pace, danach $after: ${state()}", pace in 0.8..1.2 && after in 0.9..1.1)
            assertTrue("$few Bilder/s vorher, $many danach: ${state()}", many > few * 1.5)
            assertTrue("und der eigene bleibt", own)
        }
        // Zeigte auch er nicht alle Bilder, muss er noch einmal gewinnen: Vielleicht war das Gerät nur beschäftigt. Der Emulator schafft mit ihm mal alle, mal nicht.
        play {
            val first = decoder
            assertTrue("auch beim zweiten Mal nicht besser als $first: ${state()}", waitFor(20_000) { own })
            // So lange dauert das Urteil.
            Thread.sleep(8_000)
            assertTrue("und der eigene bleibt auch diesmal", own)
            Log.i(TAG, "beim zweiten Mal zuerst $first")
        }
        // Jetzt ist es bekannt.
        play { assertTrue("wieder mit $decoder", own) }
    }

    @Test
    fun theDecoderOfTheDeviceComesBackIfItIsBetter() {
        DnaEngineCore.slowerDeviceMs = SLOW_MS
        DnaEngineCore.slowerOwnMs = 400
        play {
            val device = decoder
            assertTrue("der eigene darf es nicht versuchen: ${state()}", waitFor(20_000) { own })
            DnaLog.clear()
            assertTrue("der des Geräts kommt nicht zurück: ${state()}", waitFor(20_000) { decoder == device })
            assertTrue("zeigt nach der Rückkehr nichts: ${state()}", waitFor(5_000) { DnaLog.journal().any { "$device: erstes Bild gezeigt" in it } })
            // Der eigene hielt die Bildfläche noch fest: Der des Geräts wurde abgelehnt und lief erst beim zweiten Versuch an.
            val refused = DnaLog.journal().filter { "lehnt" in it || "gerade belegt" in it || "startet nicht" in it }
            assertTrue(refused.joinToString("\n"), refused.isEmpty())
            val (few, pace) = measure(8_000)
            Log.i(TAG, "zurück bei $decoder, %.0f Bilder/s, Uhr %.2f".format(few, pace))
            assertEquals("und dabei bleibt es", device, decoder)
            assertTrue("Uhr $pace: ${state()}", pace in 0.9..1.1)
            assertTrue("$few Bilder/s: ${state()}", few > 3)
        }
        play { assertTrue("noch einmal mit $decoder", !own) }
    }

    /** Geht der eigene daran kaputt, endet der Sender nicht. */
    @Test
    fun aBrokenOwnDecoderGivesWay() {
        DnaEngineCore.slowerDeviceMs = SLOW_MS
        DnaEngineCore.slowerOwnMs = -1
        play {
            val device = decoder
            Thread.sleep(15_000)
            val (few, pace) = measure(4_000)
            Log.i(TAG, "kaputt, wieder $decoder, %.0f Bilder/s, Uhr %.2f".format(few, pace))
            assertEquals(device, decoder)
            assertTrue("$few Bilder/s, Uhr $pace: ${state()}", few > 3 && pace in 0.9..1.1)
        }
        play { assertTrue("noch einmal mit $decoder", !own) }
    }

    /** Kommt er nach, bleibt alles, wie es ist. Mit einem kleinen Sender, den der Emulator sicher schafft; der Regelfall ist [fullHdWithFiftyPicturesKeepsTheBetterOne]. */
    @Test
    fun aGoodDecoderStays() {
        play("HLS Test") {
            val device = decoder
            val (rate, _) = measure(12_000)
            assertTrue("$rate Bilder/s: ${state()}", rate > 22)
            assertEquals(device, decoder)
            assertTrue("$device ist nicht der des Geräts", !own)
        }
    }

    /**
     * Full HD mit 50 Bildern je Sekunde, so senden sehr viele. Ein Fernseher hat dafür einen Chip, der Emulator rechnet alles auf dem Prozessor und kommt mal nach, mal nicht
     * (27 von 50 Bildern am 02.01.). In beiden Fällen gilt: Wer nachkommt, wird nicht abgelöst, und wer am Ende läuft, zeigt nicht weniger als der andere.
     */
    @Test
    fun fullHdWithFiftyPicturesKeepsTheBetterOne() {
        play {
            val device = decoder
            val rates = HashMap<String, ArrayList<Double>>()
            val paces = ArrayList<Double>()
            // So lange dauert ein Vergleich höchstens, samt dem Urteil und einigen Sekunden danach.
            repeat(15) {
                val before = decoder
                val (rate, pace) = measure(2_000)
                // Im Wechsel zeigt keiner etwas, und die ersten zwei Sekunden gehören dem Öffnen.
                if (it > 0 && decoder == before) rates.getOrPut(before) { ArrayList() } += rate
                if (it > 0) paces += pace
            }
            val last = decoder
            // Eben erst gewechselt.
            if (last !in rates) rates[last] = arrayListOf(measure(4_000).first)
            val said = "am Ende $last, Bilder/s ${rates.mapValues { (_, all) -> all.joinToString(" ") { "%.0f".format(it) } }}, Uhr ${paces.joinToString(" ") { "%.2f".format(it) }}"
            Log.i(TAG, "Full HD mit 50 Bildern/s: $said")
            assertTrue("$said: ${state()}", paces.all { it in 0.8..1.2 })
            val others = rates.filterKeys { it != last }
            if (others.isEmpty()) assertTrue("zu langsam, und niemand sah nach: $said", last == device && rates.getValue(last).average() > 50 * 0.6)
            else {
                assertTrue("abgelöst, obwohl er nachkam: $said", rates.getValue(device).average() < 50 * 0.9)
                assertTrue("der schlechtere blieb: $said", others.values.all { rates.getValue(last).average() > it.average() * 0.75 })
            }
        }
    }

    private companion object {
        const val TAG = "AyuBesser"
        const val SLOW_MS = 70
        const val KEY_MS = 1_000
    }
}
