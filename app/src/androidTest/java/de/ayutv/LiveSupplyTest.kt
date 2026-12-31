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
import de.ayutv.player.dna.engine.DnaEngineCore
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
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

    /** Ein Faden der App: so lange gerechnet, so lange auf einen Kern gewartet (ns, laut Kernel). */
    private class Load(val name: String, val ranNs: Long, val waitedNs: Long)

    private fun loads(): Map<Int, Load> = File("/proc/self/task").list().orEmpty().mapNotNull { id ->
        runCatching {
            val (ran, waited) = File("/proc/self/task/$id/schedstat").readText().trim().split(' ')
            id.toInt() to Load(File("/proc/self/task/$id/comm").readText().trim(), ran.toLong(), waited.toLong())
        }.getOrNull()
    }.toMap()

    private fun <T> onMain(read: () -> T): T {
        val result = AtomicReference<T>()
        inst.runOnMainSync { result.set(read()) }
        return result.get()
    }

    private class Round(val name: String, val playedPercent: Int, val stops: Int, val explained: List<String>)

    private fun play(name: String, round: Int): Round {
        val channel = runBlocking { app.container.content.zapList(null, false, merge = false) }.first { it.name == name }
        ActivityScenario.launch<PlayerActivity>(PlayerActivity.liveIntent(app, channel.key, null)).use { scenario ->
            val found = AtomicReference<PlayerActivity>()
            scenario.onActivity { found.set(it) }
            val activity = found.get()
            val start = SystemClock.elapsedRealtime()
            while (onMain { activity.player?.isPlaying != true }) {
                assertTrue("$name läuft nicht an", SystemClock.elapsedRealtime() - start < 40_000)
                Thread.sleep(100)
            }
            val before = loads()
            val from = SystemClock.elapsedRealtime()
            val journalAt = DnaEngineCore.journal().size
            val threads = Thread.getAllStackTraces().keys.filter { it.name in SUPPLY }
            val places = threads.associateWith { HashMap<String, Int>() }
            var looks = 0
            var playing = 0
            var stops = 0
            var ran = true
            while (SystemClock.elapsedRealtime() - from < WATCH_MS) {
                val now = onMain { activity.player?.isPlaying == true }
                looks++
                if (now) playing++ else if (ran) stops++
                ran = now
                if (now) for ((thread, seen) in places) {
                    val at = thread.stackTrace.take(6).joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
                    seen.merge("${thread.state} $at", 1, Int::plus)
                }
                Thread.sleep(200)
            }
            val ms = SystemClock.elapsedRealtime() - from
            val after = loads()
            fun line(id: Int, load: Load): String {
                val old = before[id]
                val ranMs = (load.ranNs - (old?.ranNs ?: 0L)) / 1_000_000
                val waitedMs = (load.waitedNs - (old?.waitedNs ?: 0L)) / 1_000_000
                return "${load.name} rechnet $ranMs, wartet auf Kern $waitedMs, sonst ${ms - ranMs - waitedMs} ms"
            }
            val percent = playing * 100 / looks
            Log.i(TAG, "Runde $round $name: lief $percent % von $ms ms, $stops× angehalten")
            after.entries.sortedByDescending { (id, load) -> load.ranNs - (before[id]?.ranNs ?: 0L) }
                .filterIndexed { index, (_, load) -> index < 8 || load.name.startsWith("dna-") }.forEach { (id, load) -> Log.i(TAG, "  ${line(id, load)}") }
            if (stops > 0) for ((thread, seen) in places)
                seen.entries.sortedByDescending { it.value }.take(4).forEach { Log.i(TAG, "  ${thread.name} ${it.value}×: ${it.key}") }
            return Round(name, percent, stops, DnaEngineCore.journal().drop(journalAt).filter { "Nachschub in" in it })
        }
    }

    @Test
    fun theReserveNeverRunsDry() {
        val rounds = ArrayList<Round>()
        for (round in 1..ROUNDS) for (name in listOf("HD Test 50fps", "Wackelige Leitung")) rounds += play(name, round)
        Log.i(TAG, "fertig: ${rounds.joinToString { "${it.playedPercent} %/${it.stops}×" }}")
        val dry = rounds.filter { it.stops > 0 }
        assertTrue("Der Vorrat lief leer: " + dry.joinToString("\n") { "${it.name} ${it.stops}× (lief ${it.playedPercent} %) ${it.explained.joinToString("\n  ", "\n  ")}" }, dry.isEmpty())
    }

    private companion object {
        const val TAG = "AyuVorrat"
        const val WATCH_MS = 30_000L
        const val ROUNDS = 6
        /** Fäden vom Netz bis zum Vorrat der Engine. */
        val SUPPLY = setOf("dna-ts-rec", "dna-ts-client", "dna-net-prefetch", "dna-net")
    }
}
