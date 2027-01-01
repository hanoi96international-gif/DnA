package de.ayutv

import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.ayutv.data.db.PlaylistEntity
import de.ayutv.data.db.PlaylistType
import de.ayutv.player.PlayerActivity
import de.ayutv.player.dna.engine.AudioWindow
import de.ayutv.player.dna.engine.DnaEngineCore
import de.ayutv.player.dna.engine.DnaEnginePlayer
import de.ayutv.player.dna.engine.SenderCheck
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicReference

/**
 * Live auf einem Gerät im Tempo eines Fire TV Sticks: Der Vorrat darf nicht leer laufen, solange der Anbieter liefert. Am 31.12. (und schon
 * am 26.12.) stand das Bild dort alle paar Sekunden, obwohl der Testserver schneller schickte als nötig – aber nur auf manchen Testrechnern.
 * Woran es lag, schreibt die App selbst (SupplyTrace); hier kommt dazu, wo die Fäden des Nachschubs dabei standen.
 */
@RunWith(AndroidJUnit4::class)
class LiveSupplyTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = ApplicationProvider.getApplicationContext<AyuApp>()
    private var playlist = 0L

    @Before
    fun setUp(): Unit = runBlocking {
        inst.setInTouchMode(false)
        app.container.settings.update { it.copy(internetGuide = false, ownGuideOnly = false, countryChoiceDone = true) }
        playlist = app.container.playlists.add(PlaylistEntity(name = "Vorrat", type = PlaylistType.M3U, url = "http://10.0.2.2:8000/playlist.m3u", epgUrl = null))
        app.container.playlists.sync(playlist)
    }

    @After
    fun tearDown(): Unit = runBlocking { app.container.playlists.delete(playlist) }

    private fun <T> onMain(read: () -> T): T {
        val result = AtomicReference<T>()
        inst.runOnMainSync { result.set(read()) }
        return result.get()
    }

    /** [tooFast]: Die Tonausgabe des Geräts verbrauchte den Ton viel schneller als in Echtzeit, die Runde sagt nichts über den Nachschub. */
    private class Round(val name: String, val playedPercent: Int, val stops: Int, val explained: List<String>, val tooFast: Boolean)

    /** [beside]: läuft neben der Wiedergabe mit. */
    private fun play(name: String, round: Int, beside: (() -> Unit)? = null): Round {
        val channel = runBlocking { app.container.content.zapList(null, false, merge = false) }.first { it.name == name }
        // Wie im Rundgang: Der Sender ist hier eine Datei. Ab der zweiten Runde hielte die App ihn für einen Ersatzfilm und finge 3 s später an.
        SenderCheck.forget()
        ActivityScenario.launch<PlayerActivity>(PlayerActivity.liveIntent(app, channel.key, null)).use { scenario ->
            val found = AtomicReference<PlayerActivity>()
            scenario.onActivity { found.set(it) }
            val activity = found.get()
            val start = SystemClock.elapsedRealtime()
            while (onMain { activity.player?.isPlaying != true }) {
                assertTrue("$name läuft nicht an", SystemClock.elapsedRealtime() - start < 40_000)
                Thread.sleep(100)
            }
            val before = ThreadLoads.now()
            val from = SystemClock.elapsedRealtime()
            val other = beside?.let { kotlin.concurrent.thread(name = "gegenmessung") { it() } }
            fun sound() = (activity.player as? DnaEnginePlayer)?.audioStats()
            val soundBefore = onMain { sound() }
            val places = ThreadPlaces { it.name in SUPPLY }
            var looks = 0
            var playing = 0
            var stops = 0
            var ran = true
            while (SystemClock.elapsedRealtime() - from < WATCH_MS) {
                val now = onMain { activity.player?.isPlaying == true }
                looks++
                if (now) playing++ else if (ran) stops++
                ran = now
                if (now) places.look()
                Thread.sleep(200)
            }
            val ms = SystemClock.elapsedRealtime() - from
            val after = ThreadLoads.now()
            other?.join()
            // Spielte die Tonausgabe schneller als in Echtzeit? Der Sender kommt nur in Echtzeit herein.
            val pace = soundBefore?.let { b -> onMain { sound() }?.since(b, ms) }
            val percent = playing * 100 / looks
            Log.i(TAG, "Runde $round $name: lief $percent % von $ms ms, $stops× angehalten")
            Log.i(TAG, "  Tonausgabe: ${pace ?: "nicht messbar"}")
            after.since(before, ms).forEach { Log.i(TAG, "  $it") }
            if (stops > 0) places.lines().forEach { Log.i(TAG, "  $it") }
            // Das Protokoll hat eine feste Länge: Nach Zeilen gezählt fand sich hier nichts mehr, sobald es voll war.
            val explained = DnaEngineCore.journal().takeLastWhile { "Neuer Stream" !in it }.filter { "Nachschub in" in it || "Vorrat leer" in it }
            return Round(name, percent, stops, explained + "Tonausgabe: $pace", stops > 0 && outputTooFast(pace, explained))
        }
    }

    /**
     * Lief der Vorrat leer, weil die Tonausgabe des Emulators vorauslief? Am 31.12. war sie einmal nach 26 s um 2,1 s voraus, der Sender kommt aber nur
     * in Echtzeit und hat 2 s Vorlauf: Dann ist nichts mehr da, was die App liefern könnte. Das zählt nur, wenn sie es selbst so meldet (gespielte
     * Proben) und sie bei jedem Leerlaufen schon so weit voraus war.
     */
    private fun outputTooFast(pace: AudioWindow?, explained: List<String>): Boolean {
        val dry = explained.filter { "Vorrat leer" in it }.map { AHEAD.find(it)?.groupValues?.get(1)?.toLong() ?: 0L }
        return (pace?.outputAheadMs ?: 0) >= TOO_FAST_MS && dry.isNotEmpty() && dry.all { it >= TOO_FAST_MS }
    }

    /**
     * Gegenmessung: Was schafft die Leitung zum Testserver, wenn die App nichts abspielt? Am 31.12. kamen auf einem von vier Geräten zeitweise
     * nur 390 bis 750 KB/s an, der Sender braucht 1040, und die Fäden der App warteten dabei fast nur auf das Netz. Ohne diese Zahl bleibt
     * offen, ob die App ausbremst oder das Netz des gebremsten Emulators.
     */
    private fun line(whenever: String): String {
        val buffer = ByteArray(64 * 1024)
        var bytes = 0L
        var gap = 0L
        val from = SystemClock.elapsedRealtime()
        val connection = java.net.URL("http://10.0.2.2:8000/hd50.ts").openConnection() as java.net.HttpURLConnection
        connection.inputStream.use { input ->
            var last = from
            while (last - from < LINE_MS) {
                val n = input.read(buffer)
                if (n < 0) break
                bytes += n
                val now = SystemClock.elapsedRealtime()
                gap = maxOf(gap, now - last)
                last = now
            }
        }
        connection.disconnect()
        val ms = (SystemClock.elapsedRealtime() - from).coerceAtLeast(1)
        return "Leitung $whenever: ${bytes * 1000 / 1024 / ms} KB/s, längste Lücke $gap ms".also { Log.i(TAG, it) }
    }

    /** Was das ganze Gerät tut, auch der Decoder und die Bildausgabe außerhalb der App. */
    private fun device() {
        val out = android.os.ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand("top -b -d 5 -n 2 -m 10 -o %CPU,NAME")).bufferedReader().readText()
        // Der erste Durchgang zählt seit dem Start des Geräts.
        out.substringAfterLast("%cpu", "").let { Log.i(TAG, "Gerät: %cpu" + it.lines().filter(String::isNotBlank).joinToString(" | ") { line -> line.trim() }) }
    }

    @Test
    fun theReserveNeverRunsDry() {
        val rounds = ArrayList<Round>()
        val lines = arrayListOf(line("ohne Player, vorher"))
        for (round in 1..ROUNDS) for (name in listOf("HD Test 50fps", "Wackelige Leitung")) {
            var played = play(name, round)
            // Noch einmal, bis die Tonausgabe mitspielt. Tut sie es nie, bleibt die Runde rot.
            var again = 0
            while (played.tooFast && again++ < AGAIN) {
                Log.i(TAG, "Runde $round $name zählt nicht, die Tonausgabe lief voraus: noch einmal")
                played = play(name, round)
            }
            rounds += played
        }
        lines += line("ohne Player, nachher")
        // Und während der Wiedergabe: Bekommt eine zweite Verbindung dann mehr als die der App, bremst die App; bekommt auch sie kaum etwas, das
        // Netz des Emulators. Diese Runden zählen nicht mit, denn die zweite Verbindung nimmt der ersten etwas weg.
        repeat(2) {
            play("HD Test 50fps", ROUNDS + 1 + it) {
                Thread.sleep(3_000)
                device()
                repeat(3) { lines += line("während der Wiedergabe"); Thread.sleep(2_000) }
            }
        }
        Log.i(TAG, "fertig: ${rounds.joinToString { "${it.playedPercent} %/${it.stops}×" }}")
        val dry = rounds.filter { it.stops > 0 }
        assertTrue("Der Vorrat lief leer (${lines.joinToString("; ")}): " + dry.joinToString("\n") { "${it.name} ${it.stops}× (lief ${it.playedPercent} %) ${it.explained.joinToString("\n  ", "\n  ")}" }, dry.isEmpty())
    }

    private companion object {
        const val TAG = "AyuVorrat"
        const val WATCH_MS = 30_000L
        const val LINE_MS = 4_000L
        const val ROUNDS = 6
        const val AGAIN = 3
        /** Die Hälfte des Vorlaufs, den der Testserver gibt. */
        const val TOO_FAST_MS = 1_000L
        val AHEAD = Regex("Ton ([+-]\\d+) ms")
        /** Fäden vom Netz bis zum Vorrat der Engine. */
        val SUPPLY = setOf("dna-ts-rec", "dna-ts-client", "dna-net-prefetch", "dna-net")
    }
}
