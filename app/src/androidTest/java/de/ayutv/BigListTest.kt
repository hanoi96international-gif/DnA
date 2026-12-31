package de.ayutv

import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.ayutv.data.UserFirst
import de.ayutv.data.db.GroupKind
import de.ayutv.data.db.GroupToggle
import de.ayutv.data.db.PlaylistEntity
import de.ayutv.data.db.PlaylistType
import de.ayutv.data.parse.EpgSources
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.URL

/**
 * Eine Playlist in der Größe, bei der die App unbedienbar war (Rückmeldung 31.12.2026, Foto: M3U mit 17.831 Sendern): „TV-Guide erstellen,
 * alles mit der M3U synchronisieren dauert ewig. Gruppen ein- und ausblenden sowie Länderauswahl sind nicht ausführbar, da so langsam.“
 *
 * Die Listen erzeugt ci/make-big-list.py. Gemessen wird jeder Schritt einzeln, dazu, womit der Lade-Faden seine Zeit verbringt.
 */
@RunWith(AndroidJUnit4::class)
class BigListTest {
    private val app = ApplicationProvider.getApplicationContext<AyuApp>()
    private val content get() = app.container.content
    private val publicDir = File(app.cacheDir, "epg-public")
    private var playlist = 0L

    @Before
    fun setUp() = runBlocking {
        app.container.settings.update { it.copy(ownGuideOnly = true, internetGuide = true, countryChoiceDone = true) }
        publicDir.mkdirs()
        EpgSources.PUBLIC.forEachIndexed { i, url ->
            URL("$BASE/quelle$i.xml.gz").openStream().use { input -> File(publicDir, EpgSources.cacheName(url)).outputStream().use(input::copyTo) }
        }
    }

    @After
    fun tearDown() = runBlocking {
        if (playlist != 0L) app.container.playlists.delete(playlist)
        publicDir.deleteRecursively()
        app.container.settings.update { it.copy(ownGuideOnly = false, internetGuide = false) }
    }

    private fun say(text: String) = Log.i("AyuListe", text)

    private suspend fun time(block: suspend () -> Unit): Long = SystemClock.elapsedRealtime().let { block(); SystemClock.elapsedRealtime() - it }

    /** [work] ausführen und nebenbei alle 200 ms nachsehen, wo der Lade-Faden steht. */
    private suspend fun watched(what: String, work: suspend () -> Unit): Long {
        val before = ThreadLoads.now()
        val places = HashMap<String, Int>()
        val watcher = CoroutineScope(Dispatchers.Default).launch {
            while (true) {
                val import = Thread.getAllStackTraces().entries.firstOrNull { it.key.name == "ayu-import" }
                if (import != null) {
                    val own = import.value.firstOrNull { it.className.startsWith("de.ayutv") }
                    val at = "${import.value.firstOrNull()?.methodName} < ${own?.className?.substringAfterLast('.')}.${own?.methodName}:${own?.lineNumber}"
                    places.merge(at, 1, Int::plus)
                }
                delay(200)
            }
        }
        val took = time(work)
        watcher.cancel()
        say("$what: $took ms")
        ThreadLoads.now().since(before, took).take(6).forEach { say("  $it") }
        val all = places.values.sum().coerceAtLeast(1)
        places.entries.sortedByDescending { it.value }.take(14).forEach { say("  ${it.value * 100 / all} %: ${it.key}") }
        return took
    }

    @Test
    fun aListOfThisSizeStaysUsable() = runBlocking {
        val playlists = app.container.playlists
        val db = app.container.db
        playlist = playlists.add(PlaylistEntity(name = "2", type = PlaylistType.M3U, url = "$BASE/liste.m3u", epgUrl = null))
        watched("Playlist zum ersten Mal laden") { playlists.sync(playlist, withEpg = false) }
        assertEquals("Sender", 17_831, db.channels().countFor(playlist))
        assertEquals("Filme", 60_000, db.vod().countFor(playlist))
        watched("Playlist von Hand aktualisieren, nichts geändert") { playlists.sync(playlist, withEpg = false) }
        watched("TV-Guide erstellen") { playlists.syncEpg(playlist) }
        playlists.epgStatus(playlist)!!.let { s -> say("TV-Guide: ${s.withGuide} von ${s.total} Sendern, ${s.sources}, ${db.programmes().countFor(playlist)} Sendungen") }

        groupsPage("in Ruhe")
        countries()

        // Wer auf „Aktualisieren“ drückt und dabei weiter durch die Menüs geht.
        var pressing = true
        val user = CoroutineScope(Dispatchers.Default).launch { while (pressing) { UserFirst.touched(); delay(1_000) } }
        val loading = async(Dispatchers.Default) { watched("Playlist aktualisieren, während jemand die App bedient") { playlists.sync(playlist, withEpg = false) } }
        val end = SystemClock.elapsedRealtime() + 240_000
        while (loading.isActive && SystemClock.elapsedRealtime() < end) delay(100)
        if (loading.isActive) say("Nach 240 s Bedienen noch nicht fertig")
        pressing = false
        user.join()
        loading.await()

        val guide = async(Dispatchers.Default) { playlists.syncEpg(playlist) }
        delay(5_000)
        groupsPage("während der TV-Guide lädt")
        guide.await()
    }

    /** Wie die Seite „Gruppen“: alle drei Listen beobachten, dann eine Gruppe nach der anderen umschalten und warten, bis das Häkchen wechselt. */
    private suspend fun groupsPage(whenever: String) {
        val page = CoroutineScope(Dispatchers.Default + Job())
        val began = SystemClock.elapsedRealtime()
        val lists = GroupKind.entries.associateWith { kind -> content.groupToggles(playlist, kind).stateIn(page, SharingStarted.Eagerly, emptyList()) }
        lists.getValue(GroupKind.LIVE).first { it.isNotEmpty() }
        val live = SystemClock.elapsedRealtime() - began
        lists.getValue(GroupKind.VOD).first { it.isNotEmpty() }
        say("Gruppenseite $whenever: Sender nach $live ms, Filme nach ${SystemClock.elapsedRealtime() - began} ms (${lists.values.map { it.value.size }} Gruppen)")
        val toggled = ArrayList<Long>()
        for (at in listOf(3, 40, 90, 150, 200)) {
            val list = lists.getValue(GroupKind.LIVE)
            val group: GroupToggle = list.value[at]
            toggled += time {
                content.setGroupsHidden(playlist, GroupKind.LIVE, listOf(group.name), hidden = true)
                list.first { all -> all.first { it.name == group.name }.hidden }
            }
        }
        say("Gruppe umschalten $whenever, bis das Häkchen wechselt: $toggled ms")
        val names = lists.getValue(GroupKind.LIVE).value.filter { it.hidden }.map { it.name }
        content.setGroupsHidden(playlist, GroupKind.LIVE, names, hidden = false)
        page.cancel()
    }

    private suspend fun countries() {
        var choices = content.countryChoices()
        val read = time { choices = content.countryChoices() }
        say("Länderseite: $read ms, ${choices.size} Einträge")
        // Wie „Nur Deutschland, Österreich, Schweiz“.
        val others = choices.filter { it.visible && it.code.isNotEmpty() && it.code !in setOf("DE", "AT", "CH") }
        var done = 0
        val end = SystemClock.elapsedRealtime() + 240_000
        val took = time {
            for (c in others) {
                if (SystemClock.elapsedRealtime() > end) break
                content.setCountryVisible(c.code, false)
                done++
            }
        }
        say("Nur Deutschland, Österreich, Schweiz: $took ms für $done von ${others.size} Ländern")
        val shown = time { content.groups.first { list -> list.size < 200 } }
        say("Danach Senderliste neu: $shown ms")
        content.setGroupsHidden(playlist, GroupKind.LIVE, app.container.db.hiddenGroups().all().filter { it.kind == GroupKind.LIVE }.map { it.name }, hidden = false)
        content.setGroupsHidden(playlist, GroupKind.VOD, app.container.db.hiddenGroups().all().filter { it.kind == GroupKind.VOD }.map { it.name }, hidden = false)
    }

    private companion object {
        const val BASE = "http://10.0.2.2:8000/gross"
    }
}
