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
import de.ayutv.player.dna.engine.LateSkip
import de.ayutv.player.dna.engine.SenderCheck
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference

/**
 * Ein Sender mit 50 Bildern je Sekunde, und der Decoder kommt nicht nach: Zu sehen sein muss das meiste dessen, was er schafft, beim Decoder des Geräts
 * und beim eigenen, und zwar vom Öffnen an. Am 01.01. waren es auf GitHub 39 Bilder in 5 s, obwohl er 130 geschafft hätte, und beim eigenen 16 in einer halben Minute. Dazu jede
 * Entscheidung mit ihrer Zeit ([LateSkip.notes]): In den Nachbildungen ([de.ayutv.player.dna.engine]) war davon nichts zu sehen.
 */
@RunWith(AndroidJUnit4::class)
class SlowPictureTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = ApplicationProvider.getApplicationContext<AyuApp>()
    private val playlists = ArrayList<Long>()

    @Before
    fun setUp(): Unit = runBlocking {
        inst.setInTouchMode(false)
        app.container.settings.update { it.copy(internetGuide = false, ownGuideOnly = false, countryChoiceDone = true) }
        for (list in listOf("playlist", "ohne_ton")) {
            val id = app.container.playlists.add(PlaylistEntity(name = "Bild $list", type = PlaylistType.M3U, url = "http://10.0.2.2:8000/$list.m3u", epgUrl = null))
            playlists += id
            app.container.playlists.sync(id)
        }
    }

    @After
    fun tearDown(): Unit = runBlocking {
        DnaEngineCore.blockHardware = false
        LateSkip.notes = null
        playlists.forEach { app.container.playlists.delete(it) }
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
            Thread.sleep(50)
        }
        return true
    }

    /** [sixty] = 60 % dessen, was er gerade schafft, auch wo [expected] mehr verlangt. */
    private class Window(val name: String, val shown: Int, val expected: Int, val text: String, val sixty: Int = expected)

    /** Welcher Decoder? [CHOSEN]: wie beim Nutzer, die App wählt ([de.ayutv.player.dna.engine.DecoderContest]). */
    private enum class Who(val text: String) { DEVICE("Gerät"), OWN("eigener"), CHOSEN("gewählter") }

    private fun play(who: Who, round: Int, sound: Boolean = true): List<Window> {
        DnaEngineCore.blockHardware = who == Who.OWN
        DnaEngineCore.contestsOff = who != Who.CHOSEN
        if (who == Who.CHOSEN && round == 1) DnaEngineCore.forgetContests()
        val name = "${who.text}${if (sound) "" else ", ohne Ton"}, Runde $round"
        val hd = runBlocking { app.container.content.zapList(null, false, merge = false) }.first { it.name == if (sound) "HD Test 50fps" else "HD ohne Ton 50fps" }
        val notes = ConcurrentLinkedQueue<String>()
        LateSkip.notes = { notes.add(it) }
        // Wer rechnet beim Öffnen? Gleich nach dem ersten Ton verbrauchte die App über einen Kern, und dem Decoder fehlte er (Gerätetest 01.01.).
        val opening = java.util.concurrent.atomic.AtomicBoolean(true)
        val loads = kotlin.concurrent.thread(name = "bild-last") {
            var before = ThreadLoads.now()
            while (opening.get()) {
                Thread.sleep(LOADS_MS)
                val now = ThreadLoads.now()
                notes.add("F t${System.nanoTime() / 1_000_000} ${now.brief(before)}")
                before = now
            }
        }
        val windows = ArrayList<Window>()
        // Der Testserver schickt den Sender als Datei, und die ist gleich zu Ende: Beim zweiten Öffnen hielt die App ihn für einen Ersatzfilm und fragte
        // dreimal nach, das erste Bild kam nach 4 s statt nach 0,9 s.
        SenderCheck.forget()
        try {
            ActivityScenario.launch<PlayerActivity>(PlayerActivity.liveIntent(app, hd.key, null)).use { scenario ->
                val found = AtomicReference<PlayerActivity>()
                scenario.onActivity { found.set(it) }
                fun player() = found.get().player as? DnaEnginePlayer
                assertTrue("$name: läuft nicht an", waitFor(40_000) {
                    onMain { player()?.let { it.isPlaying && it.playbackState == Player.STATE_READY && it.renderedFrames > 0 } == true }
                })
                // Die erste Sekunde, seit die Uhr läuft: Am 01.01. waren darin 3 von 50 Bildern zu sehen.
                val opened = onMain { player()?.let { intArrayOf(it.renderedFrames, it.currentPosition.toInt()) } } ?: error("kein Player")
                // Und mindestens so lange in Wirklichkeit, seit die Uhr läuft: Verglichen wird mit Bildern je Sekunde, und die nachgebildete Tonkarte des Emulators holt am Anfang auf.
                // Sie spielt dann bis zu doppelt so schnell, und die Sekunde Ton war auf bild3 schon nach 0,2 bis 0,9 s vorbei (Gerätetest 01.01., AudioFlinger meldet es selbst).
                var runsSince = 0L
                waitFor(8_000) {
                    val at = onMain { player()?.currentPosition }
                    val now = SystemClock.elapsedRealtime()
                    if (runsSince == 0L && at != null && at > opened[1]) runsSince = now
                    at == null || at >= opened[1] + FIRST_MS && now - runsSince >= FIRST_MS
                }
                val first = onMain { player()?.let { it.renderedFrames - opened[0] } } ?: error("kein Player")
                notes.add("| erste Sekunde zu Ende")
                opening.set(false)
                // Beim ersten Mal steht noch nicht fest, wer mehr schafft: Das darf ein paar Sekunden dauern.
                val comparing = who == Who.CHOSEN && round == 1
                if (comparing) Thread.sleep(COMPARE_MS)
                for (part in 1..PARTS) {
                    val before = onMain { player()?.let { intArrayOf(it.renderedFrames, it.decodedFrames, it.droppedFrames, it.currentPosition.toInt()) } } ?: error("kein Player")
                    // Sein Tempo im Mittel über die Messung: Es schwankt darin zwischen 40 und 70 %. Erst galt der letzte Wert für die ganzen fünf Sekunden.
                    val speeds = ArrayList<Int>()
                    val until = SystemClock.elapsedRealtime() + PART_MS
                    while (SystemClock.elapsedRealtime() < until) {
                        Thread.sleep((until - SystemClock.elapsedRealtime()).coerceIn(1, 250))
                        onMain { player()?.let { speeds += minOf(it.decoderSpeedPercent, 100) } }
                    }
                    val sound = onMain { player()?.audioStats() }
                    val after = onMain { player()?.let { intArrayOf(it.renderedFrames, it.decodedFrames, it.droppedFrames, it.currentPosition.toInt(), it.displaySpeedPercent) } } ?: error("kein Player")
                    val (shown, decoded, dropped, ran) = List(4) { after[it] - before[it] }
                    val speed = speeds.average().toInt()
                    val display = after[4]
                    // Wie im Rundgang (dna_engine): 60 % dessen, was er gerade schafft. Zeichnet die App selbst, auch nicht mehr, als die Grafik schafft: Hier rechnet sie
                    // der Prozessor, und ein Bild zu zeichnen dauert bis zu Sekunden.
                    val expected = minOf(if (speed < 20) decoded * 6 / 10 else 250 * speed / 100 * 6 / 10, 250 * display / 100 * 6 / 10)
                    val text = "$name, Teil $part: gezeigt $shown, aus dem Decoder $decoded, verworfen $dropped, $speed % Echtzeit, Anzeige $display %, erwartet ≥ $expected, Uhr $ran ms in $PART_MS ms, ${onMain { player()?.videoDecoderName }}, Ton-Faden bisher ${sound?.decoderWaitMs} ms beim Decoder des Geräts und ${sound?.sinkFullMs} ms an der vollen Tonausgabe, ${sound?.underruns}-mal leer"
                    Log.i(TAG, text)
                    notes.add("| Teil $part zu Ende")
                    if (part == 1 && !comparing) {
                        // Sein Tempo ist darin noch nicht bekannt: Es gilt das gleich danach.
                        val least = (FIRST_MS / 20).toInt() * minOf(speed, display, 100) / 100 * 6 / 10
                        val start = "$name, erste Sekunde: gezeigt $first, danach $speed % Echtzeit, Anzeige $display %, erwartet ≥ $least"
                        Log.i(TAG, start)
                        windows += Window("$name, erste Sekunde", first, least, start)
                    }
                    windows += Window("$name, Teil $part", shown, expected, text)
                    // Und der Ton läuft dabei in seinem Tempo: Am 01.01. spielte er über 13 s lang nur mit einem Drittel, und das Bild lief mit.
                    windows += Window("$name, Teil $part, Uhr", ran, (PART_MS * 95 / 100).toInt(), text)
                }
                Log.i(TAG, "$name: ${onMain { player()?.engineState() }}")
            }
        } finally {
            opening.set(false)
            loads.join()
            LateSkip.notes = null
            DnaEngineCore.contestsOff = false
        }
        notes.chunked(NOTES_IN_LINE).forEach { Log.i(TAG_NOTES, it.joinToString("; ")) }
        return windows
    }

    @Test
    fun theMostOfWhatItManagesIsShown() {
        // Ohne Ton einmal: Dort wartet die Uhr selbst, bis der Decoder in Gang ist.
        val each = (1..rounds).flatMap { round -> alone.flatMap { who -> play(who, round) } } +
            alone.flatMap { who -> play(who, 1, sound = false) }
        // Und wie beim Nutzer: Am Ende läuft der, der mehr zeigt.
        val best = alone.maxOf { who -> each.filter { it.name.startsWith(who.text) && it.name.contains(PART) && !it.name.contains("Uhr") }.map { it.shown }.average() }
        val windows = each + (1..CHOSEN_ROUNDS).flatMap { round -> play(Who.CHOSEN, round) }.map {
            if (!it.name.contains(PART) || it.name.contains("Uhr")) it
            else Window(it.name, it.shown, maxOf(it.expected, (best * NEARLY).toInt()), "${it.text}, der bessere allein ${best.toInt()}", it.sixty)
        }
        // Einmal darf es knapper sein, im Mittel nicht: Da sind es 70 % dessen, was er schafft. Bis 0.80.5 waren es keine 60.
        val mean = Who.entries.map { who ->
            val parts = windows.filter { it.name.startsWith(who.text) && it.name.contains(PART) && !it.name.contains("Uhr") }
            val shown = parts.sumOf { it.shown } / parts.size
            val least = parts.sumOf { it.sixty } * 7 / 6 / parts.size
            Window("${who.text}, im Mittel", shown, least, "${who.text}, im Mittel über ${parts.size} Abschnitte: gezeigt $shown, erwartet ≥ $least")
        }
        mean.forEach { Log.i(TAG, it.text) }
        Log.i(TAG, "fertig: ${(windows + mean).joinToString { "${it.name}: ${it.shown}/${it.expected}" }}")
        val few = (windows + mean).filter { it.shown < it.expected }
        assertTrue("Zu wenige Bilder:\n" + few.joinToString("\n") { it.text }, few.isEmpty())
    }

    private companion object {
        const val TAG = "AyuBild"
        const val TAG_NOTES = "AyuBildNotiz"
        const val PARTS = 2
        const val FIRST_MS = 1_000L
        const val PART_MS = 5_000L
        const val LOADS_MS = 200L
        /** Eine Zeile im Protokoll fasst rund 4000 Zeichen. */
        const val NOTES_IN_LINE = 50
        /** So lange darf die App beim ersten Mal vergleichen. */
        const val COMPARE_MS = 14_000L
        const val CHOSEN_ROUNDS = 3
        const val PART = ", Teil "
        /** Von Runde zu Runde schwankt jeder um gut ein Zehntel. */
        const val NEARLY = 0.8
        private val alone = listOf(Who.DEVICE, Who.OWN)
        val rounds = InstrumentationRegistry.getArguments().getString("runden")?.toInt() ?: 3
    }
}
