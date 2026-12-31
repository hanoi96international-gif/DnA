package de.ayutv

import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.ayutv.data.db.PlaylistEntity
import de.ayutv.data.db.PlaylistType
import de.ayutv.player.PlayerActivity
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
 * am 26.12.) stand das Bild dort alle paar Sekunden, obwohl der Testserver schneller schickte als nötig. Gemessen wird deshalb auch, woran
 * der Nachschub hängt: rechnet sein Faden, wartet er auf einen Prozessorkern oder auf etwas anderes?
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

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand(command)).use { it.readBytes().decodeToString() }

    private class Round(val playedPercent: Int, val stops: Int)

    private fun play(name: String, raised: Boolean, system: Boolean): Round {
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
            if (raised) loads().forEach { (id, load) -> if (load.name in SUPPLY) runCatching { Process.setThreadPriority(id, RAISED) } }
            val before = loads()
            val from = SystemClock.elapsedRealtime()
            var looks = 0
            var playing = 0
            var stops = 0
            var ran = true
            while (SystemClock.elapsedRealtime() - from < WATCH_MS) {
                val now = onMain { activity.player?.isPlaying == true }
                looks++
                if (now) playing++ else if (ran) stops++
                ran = now
                Thread.sleep(200)
            }
            val ms = SystemClock.elapsedRealtime() - from
            val after = loads()
            fun line(id: Int, load: Load): String {
                val old = before[id]
                val ranMs = (load.ranNs - (old?.ranNs ?: 0L)) / 1_000_000
                val waitedMs = (load.waitedNs - (old?.waitedNs ?: 0L)) / 1_000_000
                return "${load.name} rechnet $ranMs, wartet auf Kern $waitedMs, sonst ${ms - ranMs - waitedMs} ms (Stufe ${runCatching { Process.getThreadPriority(id) }.getOrDefault(99)})"
            }
            val supply = after.filter { it.value.name in SUPPLY }
            val others = after.filter { it.value.name !in SUPPLY }.entries.sortedByDescending { (id, load) -> load.ranNs - (before[id]?.ranNs ?: 0L) }.take(10)
            Log.i(TAG, "$name${if (raised) " mit Vorrang" else ""}: lief ${playing * 100 / looks} % von $ms ms, $stops× angehalten")
            supply.forEach { (id, load) -> Log.i(TAG, "  Nachschub: ${line(id, load)}") }
            others.forEach { (id, load) -> Log.i(TAG, "  ${line(id, load)}") }
            if (system) shell("top -H -b -n 2 -d 5 -m 18").substringAfterLast("PID").lines().forEach { Log.i(TAG, "  System: ${it.trim()}") }
            return Round(playing * 100 / looks, stops)
        }
    }

    @Test
    fun theReserveNeverRunsDry() {
        val rounds = ArrayList<Round>()
        for (pass in 1..2) for (name in listOf("HD Test 50fps", "Wackelige Leitung")) for (raised in listOf(false, true))
            rounds += play(name, raised, system = pass == 2)
        Log.i(TAG, "fertig: ${rounds.joinToString { "${it.playedPercent} %/${it.stops}×" }}")
    }

    private companion object {
        const val TAG = "AyuVorrat"
        const val WATCH_MS = 30_000L
        const val RAISED = -8
        /** Fäden vom Netz bis zum Vorrat der Engine (der Kernel kennt nur 15 Zeichen). */
        val SUPPLY = setOf("dna-ts-rec", "dna-ts-client", "dna-net-prefetch".take(15), "dna-net")
    }
}
