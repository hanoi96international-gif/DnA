package de.ayutv

import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.room.withTransaction
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.ayutv.data.UserFirst
import de.ayutv.data.db.AyuDatabase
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
import org.junit.Assert.assertTrue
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
    private val inst = InstrumentationRegistry.getInstrumentation()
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
        app.container.db.playlists().all().forEach { app.container.playlists.delete(it.id) }
        publicDir.deleteRecursively()
        app.container.settings.update { it.copy(ownGuideOnly = false, internetGuide = false) }
    }

    private fun say(text: String) = Log.i("AyuListe", text)

    /**
     * Was länger dauerte als erlaubt. Die Grenzen gelten für das gebremste Gerät und liegen beim Doppelten des Gemessenen, höchstens aber unter
     * dem Stand, der dem Nutzer zu langsam war (72 s zum Aktualisieren, 37 s für die Länder, 240 bis 460 ms je Gruppe).
     */
    private val tooSlow = ArrayList<String>()

    private fun within(most: Long, what: String, took: Long) = took.also { if (it > most) tooSlow += "$what: $it ms statt höchstens $most" }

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
        playlist = playlists.add(PlaylistEntity(name = LIST, type = PlaylistType.M3U, url = "$BASE/liste.m3u", epgUrl = null))
        watched("Playlist zum ersten Mal laden") { playlists.sync(playlist, withEpg = false) }.also { within(26_000, "Playlist laden", it) }
        assertEquals("Sender", 17_831, db.channels().countFor(playlist))
        assertEquals("Filme", 60_000, db.vod().countFor(playlist))
        watched("Playlist von Hand aktualisieren, nichts geändert") { playlists.sync(playlist, withEpg = false) }.also { within(12_000, "Playlist aktualisieren", it) }
        watched("TV-Guide erstellen") { playlists.syncEpg(playlist) }.also { within(65_000, "TV-Guide erstellen", it) }
        playlists.epgStatus(playlist)!!.let { s -> say("TV-Guide: ${s.withGuide} von ${s.total} Sendern, ${s.sources}, ${db.programmes().countFor(playlist)} Sendungen") }

        groupsPage("in Ruhe", 150)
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
        within(20_000, "Playlist aktualisieren, während jemand die App bedient", loading.await())

        val guide = async(Dispatchers.Default) { playlists.syncEpg(playlist) }
        delay(5_000)
        groupsPage("während der TV-Guide lädt", 400)
        guide.await()

        // Einmal beim Update auf 0.81.0 (siehe AyuDatabase.MIGRATION_5_6), mit so vielen Einträgen wie beim Nutzer.
        db.withTransaction { db.openHelper.writableDatabase.backToVersion5() }
        val update = time { db.withTransaction { AyuDatabase.MIGRATION_5_6.migrate(db.openHelper.writableDatabase) } }
        say("Umstellung der Datenbank: $update ms")
        within(10_000, "Umstellung der Datenbank", update)
        withTheRemote()
        assertEquals("Zu langsam", emptyList<String>(), tooSlow)
    }

    /** Vom Start bis zur Gruppenseite dieser Playlist. */
    private fun openGroups(whenever: String) {
        reached("Startseite") { inst.focusedText() == "Start" }
        until(KeyEvent.KEYCODE_DPAD_DOWN, "Einstellungen", 14)
        opened("Einstellungen öffnen, $whenever") { "Playlists" in inst.focusedText() }
        opened("Playlists öffnen, $whenever") { "Aktiv" in inst.focusedText() }
        press(KeyEvent.KEYCODE_DPAD_DOWN) { "Gruppen" in inst.focusedText() }
        within(4_000, "Gruppenseite öffnen, $whenever", opened("Gruppenseite öffnen, $whenever") { "Live TV (" in inst.focusedText() })
    }

    /** OK drücken, bis [done] gilt, und mitschreiben, womit der Hauptfaden solange zu tun hatte. */
    private fun opened(what: String, done: () -> Boolean): Long {
        val work = MainThreadWork().start()
        val took = press(KeyEvent.KEYCODE_DPAD_CENTER, done)
        say("$what: $took ms")
        val lines = work.stop()
        lines.forEach { say("  $it") }
        assertTrue("$what: QR-Code im Hauptfaden gerechnet", lines.none { "qrPicture" in it })
        return took
    }

    /** Dasselbe über die Seiten der App: Die Playlist lädt, und nebenbei blendet jemand Gruppen aus und löscht sie am Ende. */
    private suspend fun withTheRemote() {
        val playlists = app.container.playlists
        val db = app.container.db
        playlists.add(PlaylistEntity(name = OTHER, type = PlaylistType.M3U, url = "http://203.0.113.51/liste.m3u", epgUrl = null, enabled = false))
        inst.setInTouchMode(false)
        ActivityScenario.launch(MainActivity::class.java).use { openGroups("in Ruhe") }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            reached("Startseite") { inst.focusedText() == "Start" }
            Thread.sleep(2_000)
            val loading = app.container.scope.launch { playlists.sync(playlist) }
            openGroups("während die Playlist lädt")
            until(KeyEvent.KEYCODE_DPAD_DOWN, "DE| SPORT", 6)
            val total = content.groupToggles(playlist, GroupKind.LIVE).first().size
            val ticking = MainThreadWork().start()
            val ticks = (1..6).map { count ->
                val took = press(KeyEvent.KEYCODE_DPAD_CENTER) { onScreen("Live TV (${total - count}/$total)") }
                val row = inst.focusedText()
                press(KeyEvent.KEYCODE_DPAD_DOWN) { inst.focusedText() != row }
                took
            }
            say("Gruppen auf der Seite ausblenden, vom Tastendruck bis zum Häkchen: $ticks ms")
            ticking.stop().forEach { say("  $it") }
            within(1_500, "Gruppen mit der Fernbedienung ausblenden", ticks.max())
            press(KeyEvent.KEYCODE_BACK) { "Einstellungen" in inst.focusedText() }
            // Die Einstellungen stehen noch auf der Seite „Playlists“.
            press(KeyEvent.KEYCODE_DPAD_CENTER) { "Aktiv" in inst.focusedText() }
            press(KeyEvent.KEYCODE_DPAD_DOWN) { "Gruppen" in inst.focusedText() }
            until(KeyEvent.KEYCODE_DPAD_RIGHT, "Mehr", 4)
            press(KeyEvent.KEYCODE_DPAD_CENTER) { "Weniger" in inst.focusedText() }
            press(KeyEvent.KEYCODE_DPAD_LEFT) { "Löschen" in inst.focusedText() }
            press(KeyEvent.KEYCODE_DPAD_CENTER) { "Wirklich" in inst.focusedText() }
            say("Playlist lädt noch: ${loading.isActive}")
            // Bis 0.80.5 stand ihr Name oben noch, bis das Laden zu Ende war („Große Liste: … wird geladen“).
            lateinit var picture: DrawnWithout
            scenario.onActivity { picture = DrawnWithout(it, LIST) }
            val pressed = SystemClock.elapsedRealtime()
            loading.invokeOnCompletion { say("Laden zu Ende ${SystemClock.elapsedRealtime() - pressed} ms nach dem Löschen") }
            opened("Playlist löschen, bis die Bedienungshilfe sie nicht mehr sieht") { !onScreen(LIST) && onScreen(OTHER) }
            reached("Bild ohne die gelöschte Playlist") { picture.since > 0 }
            val gone = picture.since - pressed
            say("Playlist löschen, bis sie aus dem Bild ist: $gone ms (${picture.pictures} Bilder gezeichnet)")
            within(2_000, "Playlist löschen", gone)
            val rest = time { while (db.channels().countFor(playlist) + db.vod().countFor(playlist) + db.programmes().countFor(playlist) > 0) delay(100) }
            say("Danach aufgeräumt nach $rest ms")
            within(60_000, "Aufräumen nach dem Löschen", rest)
            loading.join()
        }
    }

    private fun press(key: Int, done: () -> Boolean): Long {
        val began = SystemClock.elapsedRealtime()
        inst.sendKeyDownUpSync(key)
        reached("Taste $key", done)
        return SystemClock.elapsedRealtime() - began
    }

    private fun reached(what: String, done: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 120_000
        while (!done()) {
            if (SystemClock.elapsedRealtime() > end) throw AssertionError("$what – gewählt ist „${inst.focusedText()}“")
            Thread.sleep(50)
        }
    }

    private fun until(key: Int, wanted: String, most: Int) {
        repeat(most) {
            if (wanted in inst.focusedText()) return
            inst.sendKeyDownUpSync(key)
            Thread.sleep(400)
        }
        reached("„$wanted“ nicht erreicht") { wanted in inst.focusedText() }
    }

    private fun onScreen(text: String): Boolean {
        fun any(node: AccessibilityNodeInfo?): Boolean =
            node != null && (node.text?.contains(text) == true || (0 until node.childCount).any { any(node.getChild(it)) })
        inst.uiAutomation.serviceInfo = inst.uiAutomation.serviceInfo
        return any(inst.uiAutomation.rootInActiveWindow)
    }

    /** Wie die Seite „Gruppen“: alle drei Listen beobachten, dann eine Gruppe nach der anderen umschalten und warten, bis das Häkchen wechselt. */
    private suspend fun groupsPage(whenever: String, most: Long) {
        val page = CoroutineScope(Dispatchers.Default + Job())
        val began = SystemClock.elapsedRealtime()
        val lists = GroupKind.entries.associateWith { kind -> content.groupToggles(playlist, kind).stateIn(page, SharingStarted.Eagerly, emptyList()) }
        lists.getValue(GroupKind.LIVE).first { it.isNotEmpty() }
        val live = SystemClock.elapsedRealtime() - began
        lists.getValue(GroupKind.VOD).first { it.isNotEmpty() }
        say("Gruppenseite $whenever: Sender nach $live ms, Filme nach ${SystemClock.elapsedRealtime() - began} ms (${lists.values.map { it.value.size }} Gruppen)")
        val toggled = ArrayList<Long>()
        val saved = ArrayList<Long>()
        val stalls = ArrayList<String>()
        val watch = StallWatch()
        val loads = ThreadLoads.now()
        val switching = SystemClock.elapsedRealtime()
        for (at in listOf(3, 40, 90, 150, 200)) {
            val list = lists.getValue(GroupKind.LIVE)
            val group: GroupToggle = list.value[at]
            // Wie auf der Seite: Das Häkchen wechselt sofort, gespeichert wird daneben – und das wartet, solange der TV-Guide gerade schreibt.
            val began = SystemClock.elapsedRealtime()
            val saving = page.launch { content.setGroupsHidden(playlist, GroupKind.LIVE, listOf(group.name), hidden = true) }
            list.first { all -> all.first { it.name == group.name }.hidden }
            val seen = SystemClock.elapsedRealtime()
            toggled += seen - began
            if (seen - began > most / 4) stalls += listOf("Gruppe $at, ${seen - began} ms:") + watch.between(began, seen).map { "  $it" }
            saving.join()
            saved += SystemClock.elapsedRealtime() - began
        }
        say("Gruppe umschalten $whenever, bis das Häkchen wechselt: $toggled ms, bis es gespeichert ist: $saved ms")
        watch.close()
        if (stalls.isNotEmpty()) (ThreadLoads.now().since(loads, SystemClock.elapsedRealtime() - switching) + stalls).forEach { say("  $it") }
        within(most, "Gruppe umschalten $whenever", toggled.max())
        within(2_000, "Gruppe umschalten $whenever, bis es gespeichert ist", saved.max())
        within(500, "Gruppen lesen $whenever", live)
        val names = lists.getValue(GroupKind.LIVE).value.filter { it.hidden }.map { it.name }
        content.setGroupsHidden(playlist, GroupKind.LIVE, names, hidden = false)
        page.cancel()
    }

    private suspend fun countries() {
        var choices = content.countries.first()
        val read = time { choices = content.countries.first() }
        say("Länderseite: $read ms, ${choices.size} Einträge")
        within(300, "Länderseite", read)
        // Wie „Nur Deutschland, Österreich, Schweiz“.
        val others = choices.filter { it.visible && it.code.isNotEmpty() && it.code !in setOf("DE", "AT", "CH") }
        val seen = time {
            CoroutineScope(Dispatchers.Default).launch { content.setCountriesVisible(others.associate { it.code to false }) }
            content.countries.first { list -> list.none { c -> c.visible && c.code in others.map { it.code } } }
        }
        say("Nur Deutschland, Österreich, Schweiz: $seen ms für ${others.size} Länder")
        within(1_000, "Länder wählen", seen)
        val shown = time { content.groups.first { list -> list.size < 200 } }
        say("Danach Senderliste neu: $shown ms")
        // Alles wieder zeigen. Gefragt wird die App, nicht die Datenbank: Gespeichert ist die Wahl hier manchmal noch nicht.
        content.groupToggles(playlist).first().forEach { (kind, groups) -> content.setGroupsHidden(playlist, kind, groups.filter { it.hidden }.map { it.name }, hidden = false) }
        assertEquals("noch ausgeblendet", 0, content.groupToggles(playlist).first().values.sumOf { all -> all.count { it.hidden } })
    }

    private companion object {
        const val BASE = "http://10.0.2.2:8000/gross"
        const val LIST = "Große Liste"
        const val OTHER = "Andere Liste"
    }
}
