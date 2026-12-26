package de.ayutv

import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.ayutv.data.db.GroupKind
import de.ayutv.data.db.PlaylistEntity
import de.ayutv.data.db.PlaylistType
import de.ayutv.data.repo.SyncState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.ServerSocket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.concurrent.thread

/**
 * Die Unterseiten mit der Fernbedienung: Gruppen, Länder, TV-Guide zuordnen, Sprache der Untertitel und Profile. Beim Öffnen muss etwas
 * gewählt sein, jedes OK wirkt und lässt die Auswahl stehen, und Zurück führt wieder dorthin, wo man weitermacht.
 */
@RunWith(AndroidJUnit4::class)
class SubPagesTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val container get() = (inst.targetContext.applicationContext as AyuApp).container
    private val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
    private val base = "http://127.0.0.1:${server.localPort}"
    private var playlist = 0L

    /** Sender: zwei stehen im TV-Guide, zwei nicht. */
    private val channels = listOf(SPORT to "Nordlicht", SPORT to "Bergblick", KINO to "Seestern", FRANCE to "Vollmond")

    private fun list() = channels.joinToString("\n", "#EXTM3U\n") { (group, name) ->
        "#EXTINF:-1 tvg-id=\"${name.lowercase()}.test\" group-title=\"$group\",$name\n$base/$name.ts"
    } + "\n#EXTINF:-1 group-title=\"$FILMS\",Film\n$base/film.mkv\n"

    private fun guide(): String {
        val time = SimpleDateFormat("yyyyMMddHHmmss Z", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }
        val now = System.currentTimeMillis()
        val names = listOf("Nordlicht", "Bergblick", "Kometenschweif")
        return names.joinToString("", "<?xml version=\"1.0\" encoding=\"UTF-8\"?><tv>") {
            "<channel id=\"${it.lowercase()}.test\"><display-name>$it</display-name></channel>"
        } + names.joinToString("", postfix = "</tv>") {
            "<programme start=\"${time.format(Date(now - HOUR))}\" stop=\"${time.format(Date(now + 9 * HOUR))}\" channel=\"${it.lowercase()}.test\">" +
                "<title>Sendung auf $it</title></programme>"
        }
    }

    private fun serve() = thread(isDaemon = true) {
        while (!server.isClosed) runCatching {
            server.accept().use { socket ->
                socket.soTimeout = 2_000
                val request = socket.getInputStream().bufferedReader()
                val asked = request.readLine().orEmpty()
                while (!request.readLine().isNullOrEmpty()) Unit
                val body = (if ("epg.xml" in asked) guide() else list()).toByteArray()
                socket.getOutputStream().run {
                    write("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                    write(body)
                    flush()
                }
            }
        }
    }

    @Before
    fun setUp(): Unit = runBlocking {
        inst.setInTouchMode(false)
        serve()
        container.settings.update { it.copy(internetGuide = false, ownGuideOnly = false, countryChoiceDone = true, subtitleLanguage = "de") }
        playlist = container.playlists.add(PlaylistEntity(name = "Unterseiten", type = PlaylistType.M3U, url = "$base/liste.m3u", epgUrl = "$base/epg.xml"))
        container.playlists.sync(playlist)
        val state = container.playlists.state.value
        assertTrue("Playlist ließ sich nicht laden: $state", state !is SyncState.Failed)
        assertEquals("Listen eines anderen Tests sind noch da", 1, container.db.playlists().all().size)
    }

    @After
    fun tearDown(): Unit = runBlocking {
        container.playlists.delete(playlist)
        container.settings.update { it.copy(subtitleLanguage = "en") }
        container.profiles.all.value.filter { it.name == PROFILE }.forEach { container.profiles.remove(it) }
        server.close()
    }

    private fun waitFor(what: String, ms: Long = 20_000, check: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!check()) {
            if (System.currentTimeMillis() > end) throw AssertionError("$what – gewählt ist „${inst.focusedText()}“")
            Thread.sleep(100)
        }
        Log.i(TAG, "$what: ok, gewählt ist „${inst.focusedText()}“")
    }

    private fun press(key: Int, expected: String, what: String) {
        inst.sendKeyDownUpSync(key)
        waitFor(what) { expected in inst.focusedText() }
    }

    private fun ok(expected: String, what: String) = press(KeyEvent.KEYCODE_DPAD_CENTER, expected, what)

    /** OK gedrückt halten. */
    private fun hold() {
        val down = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER)
        inst.sendKeySync(down)
        Thread.sleep(600)
        inst.sendKeySync(KeyEvent.changeTimeRepeat(down, SystemClock.uptimeMillis(), 1))
        inst.sendKeySync(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER))
    }

    /** Die Taste, bis [wanted] gewählt ist. */
    private fun until(key: Int, wanted: String, most: Int) {
        repeat(most) {
            if (wanted in inst.focusedText()) return
            inst.sendKeyDownUpSync(key)
            Thread.sleep(400)
        }
        waitFor("„$wanted“ nicht erreicht", 5_000) { wanted in inst.focusedText() }
    }

    /** Erst nach unten, dann nach oben: Wo die Suche nach dem nächstgelegenen Platz ankam, ist hier gleich. */
    private fun find(wanted: String) {
        for (key in listOf(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_UP)) repeat(6) {
            if (wanted in inst.focusedText()) return
            inst.sendKeyDownUpSync(key)
            Thread.sleep(400)
        }
        waitFor("„$wanted“ nicht erreicht", 5_000) { wanted in inst.focusedText() }
    }

    /** ▲ bis in die Reihe mit diesen Knöpfen, dann ◀ bis zum ersten: Aus einer breiten Zeile geht es zum mittleren. */
    private fun upTo(vararg row: String) {
        repeat(5) {
            if (row.none { it in inst.focusedText() }) inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_UP)
            Thread.sleep(400)
        }
        until(KeyEvent.KEYCODE_DPAD_LEFT, row.first(), row.size)
    }

    private fun onScreen(text: String): Boolean {
        fun any(node: AccessibilityNodeInfo?): Boolean =
            node != null && (node.text?.contains(text) == true || (0 until node.childCount).any { any(node.getChild(it)) })
        inst.waitForIdleSync()
        inst.uiAutomation.serviceInfo = inst.uiAutomation.serviceInfo
        return any(inst.uiAutomation.rootInActiveWindow)
    }

    private fun hidden(kind: GroupKind = GroupKind.LIVE): Set<String> =
        runBlocking { container.content.groupToggles(playlist, kind).first() }.filter { it.hidden }.map { it.name }.toSet()

    private fun start(then: () -> Unit) {
        ActivityScenario.launch(MainActivity::class.java).use {
            waitFor("Seitenleiste ohne Auswahl", 60_000) { inst.focusedText() == "Start" }
            Thread.sleep(2_000)
            then()
        }
    }

    /** Einstellungen → Playlists, auf „Gruppen“ der Playlist. */
    private fun openPlaylists() {
        until(KeyEvent.KEYCODE_DPAD_DOWN, "Einstellungen", 14)
        ok("Playlists", "OK auf Einstellungen")
        ok("Aktiv", "OK auf Playlists")
        press(KeyEvent.KEYCODE_DPAD_DOWN, "Gruppen", "▼ vom Schalter")
    }

    @Test
    fun groups() = start {
        openPlaylists()
        ok("Live TV (3/3)", "OK auf Gruppen")
        press(KeyEvent.KEYCODE_DPAD_RIGHT, "Filme (1/1)", "▶ zu den Filmen")
        ok("Filme (1/1)", "OK auf Filme")
        waitFor("Gruppe der Filme fehlt") { onScreen(FILMS) }
        press(KeyEvent.KEYCODE_DPAD_LEFT, "Live TV", "◀ zu den Sendern")
        ok("Live TV", "OK auf Live TV")
        waitFor("Gruppen der Sender fehlen") { onScreen(KINO) }
        until(KeyEvent.KEYCODE_DPAD_DOWN, SPORT, 6)
        press(KeyEvent.KEYCODE_DPAD_DOWN, KINO, "▼ zur zweiten Gruppe")
        inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
        waitFor("OK blendet die Gruppe nicht aus") { hidden() == setOf(KINO) }
        waitFor("nach dem Ausblenden ist etwas anderes gewählt") { KINO in inst.focusedText() }
        waitFor("Zahl der sichtbaren Gruppen stimmt nicht") { onScreen("Live TV (2/3)") }
        inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
        waitFor("OK blendet die Gruppe nicht wieder ein") { hidden().isEmpty() }

        // Alle auf einmal: der Knopf über der Liste, und die Auswahl bleibt auf ihm.
        upTo("zum Eingeben", "Alle einblenden", "Alle ausblenden")
        press(KeyEvent.KEYCODE_DPAD_RIGHT, "Alle einblenden", "▶ vom Filter")
        press(KeyEvent.KEYCODE_DPAD_RIGHT, "Alle ausblenden", "▶ zu Alle ausblenden")
        ok("Alle ausblenden", "OK auf Alle ausblenden")
        waitFor("nicht alle Gruppen ausgeblendet") { hidden() == setOf(SPORT, KINO, FRANCE) }
        assertEquals("Filme mit ausgeblendet", emptySet<String>(), hidden(GroupKind.VOD))
        press(KeyEvent.KEYCODE_DPAD_LEFT, "Alle einblenden", "◀ zu Alle einblenden")
        ok("Alle einblenden", "OK auf Alle einblenden")
        waitFor("nicht alle Gruppen wieder da") { hidden().isEmpty() }
        press(KeyEvent.KEYCODE_BACK, "Einstellungen", "Zurück aus den Gruppen")
    }

    @Test
    fun countries() = start {
        openPlaylists()
        // Aus der Mitte der Zeile führt ▼ zum mittleren der drei Knöpfe darunter.
        repeat(4) {
            if (listOf("Playlist hinzufügen", "Alles aktualisieren", "Länder").none { it in inst.focusedText() }) inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN)
            Thread.sleep(400)
        }
        until(KeyEvent.KEYCODE_DPAD_RIGHT, "Länder auswählen", 3)
        ok("Fertig", "OK auf Länder auswählen")
        until(KeyEvent.KEYCODE_DPAD_DOWN, "Deutschland", 3)
        press(KeyEvent.KEYCODE_DPAD_DOWN, "Frankreich", "▼ zum zweiten Land")
        ok("Ausgeblendet", "OK auf Frankreich")
        assertTrue("falsches Land gewählt: ${inst.focusedText()}", "Frankreich" in inst.focusedText())
        assertEquals(setOf(FRANCE), hidden())
        ok("Sichtbar", "OK noch einmal")
        assertEquals(emptySet<String>(), hidden())
        upTo("Fertig", "Nur Deutschland", "Alle zeigen")
        press(KeyEvent.KEYCODE_DPAD_RIGHT, "Nur Deutschland", "▶ von Fertig")
        ok("Nur Deutschland", "OK auf Nur Deutschland")
        waitFor("Frankreich ist noch da") { hidden() == setOf(FRANCE) }
        // Vorher nimmt die Seite den nächsten Knopf nicht an.
        waitFor("Seite zeigt Frankreich noch als sichtbar") { onScreen("○ Ausgeblendet") }
        Thread.sleep(300)
        press(KeyEvent.KEYCODE_DPAD_RIGHT, "Alle zeigen", "▶ zu Alle zeigen")
        ok("Alle zeigen", "OK auf Alle zeigen")
        waitFor("nicht alle Länder wieder da") { hidden().isEmpty() }
        until(KeyEvent.KEYCODE_DPAD_LEFT, "Fertig", 4)
        ok("Einstellungen", "OK auf Fertig")
    }

    @Test
    fun guideForAChannelWithoutOne() = start {
        openPlaylists()
        until(KeyEvent.KEYCODE_DPAD_RIGHT, "TV-Guide zuordnen", 4)
        inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
        waitFor("Seite geht nicht auf") { onScreen("2 Sender ohne Programm") }
        // Etwas auf dieser Seite muss gewählt sein, nicht die Seitenleiste.
        waitFor("beim Öffnen ist nichts auf der Seite gewählt") {
            inst.focusedText().let { it.isNotEmpty() && it !in setOf("Start", "Einstellungen") && "zuordnen" !in it }
        }
        find("Seestern")
        inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
        waitFor("OK auf dem Sender zeigt rechts nichts") { onScreen("Programm für „Seestern“ suchen") && onScreen("Kometenschweif") }
        waitFor("nach dem Wählen steht die Auswahl woanders") { "Seestern" in inst.focusedText() }
        inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
        waitFor("▶ führt nicht nach rechts") { inst.focusedText().let { it.isNotEmpty() && "Seestern" !in it } }
        find("Kometenschweif")
        inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
        val key = runBlocking { container.db.channels().refs(playlist) }.first { it.name == "Seestern" }.key
        waitFor("Zuordnung wird nicht gespeichert") { container.epgOverrides.get(key) == "kometenschweif.test" }
        waitFor("nach dem Zuordnen steht die Auswahl woanders") { "Kometenschweif" in inst.focusedText() }
        // Schließen lädt den TV-Guide neu, mit der neuen Zuordnung.
        press(KeyEvent.KEYCODE_BACK, "Playlists", "Zurück")
        waitFor("Sender hat danach kein Programm", 60_000) {
            runBlocking {
                container.db.channels().forEpg(playlist).first { it.name == "Seestern" }.epgId
                    ?.let { container.db.programmes().upcoming(it, System.currentTimeMillis(), 1).firstOrNull()?.title } == "Sendung auf Kometenschweif"
            }
        }
        container.epgOverrides.set(key, null)
    }

    @Test
    fun subtitleLanguage() = start {
        until(KeyEvent.KEYCODE_DPAD_DOWN, "Einstellungen", 14)
        ok("Playlists", "OK auf Einstellungen")
        until(KeyEvent.KEYCODE_DPAD_DOWN, "Untertitel & Übersetzung", 4)
        Thread.sleep(600)
        inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
        waitFor("OK auf Untertitel führt nicht hinein") { inst.focusedText().let { it.isNotEmpty() && "Untertitel & Übersetzung" !in it } }
        until(KeyEvent.KEYCODE_DPAD_DOWN, "Bevorzugte Sprache", 5)
        ok("Deutsch", "OK auf Bevorzugte Sprache")
        press(KeyEvent.KEYCODE_DPAD_DOWN, "Englisch", "▼ zur nächsten Sprache")
        ok("Untertitel & Übersetzung", "OK auf Englisch")
        waitFor("Sprache wird nicht gespeichert") { runBlocking { container.settings.current() }.subtitleLanguage == "en" }
    }

    @Test
    fun profiles() = start {
        val profiles = container.profiles
        val before = profiles.all.value.size
        val mine = profiles.active.value.name
        inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
        waitFor("▶ auf Start führt nicht auf die Seite") { inst.focusedText().let { it.isNotEmpty() && it != "Start" } }
        until(KeyEvent.KEYCODE_DPAD_UP, mine, 6)
        inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
        waitFor("Auswahl der Profile geht nicht auf") { onScreen("Wer schaut?") }
        waitFor("beim Öffnen ist nicht das eigene Profil gewählt") { mine in inst.focusedText() }

        // Anlegen: Danach steht die Auswahl noch auf dieser Seite.
        until(KeyEvent.KEYCODE_DPAD_RIGHT, "Neues Profil", 6)
        inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
        waitFor("Formular fehlt") { onScreen("Name") }
        repeat(6) {
            if (listOf("Kinderprofil", "Anlegen").none { it in inst.focusedText() }) inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN)
            Thread.sleep(400)
        }
        until(KeyEvent.KEYCODE_DPAD_LEFT, "Kinderprofil", 2)
        press(KeyEvent.KEYCODE_DPAD_RIGHT, "Anlegen", "▶ zu Anlegen")
        inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
        // Ohne Eingabe heißt es „Profil“.
        waitFor("Profil wird nicht angelegt") { profiles.all.value.size == before + 1 && profiles.all.value.last().name == PROFILE }
        waitFor("nach dem Anlegen ist nichts gewählt") { inst.focusedText().let { it.isNotEmpty() && it != "Start" } }

        // Löschen erst nach zweimal langem Druck.
        until(KeyEvent.KEYCODE_DPAD_RIGHT, "Neues Profil", 6)
        inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_LEFT)
        waitFor("◀ führt nicht zum neuen Profil") { inst.focusedText().let { PROFILE in it && "Neues" !in it } }
        hold()
        waitFor("keine Rückfrage vor dem Löschen") { onScreen("Nochmal lange OK") }
        assertEquals("nach dem ersten langen Druck schon gelöscht", before + 1, profiles.all.value.size)
        assertEquals("langer Druck hat das Profil gewechselt", mine, profiles.active.value.name)
        hold()
        waitFor("Profil wird nicht gelöscht") { profiles.all.value.size == before }
        // Ohne weitere Taste: Die Auswahl geht auf den Nachbarn über.
        waitFor("nach dem Löschen ist nichts gewählt") { inst.focusedText().let { it.isNotEmpty() && it != "Start" } }
        inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        waitFor("Auswahl bleibt offen") { !onScreen("Wer schaut?") }
        waitFor("nach dem Schließen nicht wieder auf dem Profil") { mine in inst.focusedText() }
    }

    private companion object {
        const val TAG = "AyuSeiten"
        const val SPORT = "DE Sport"
        const val KINO = "DE Kino"
        const val FRANCE = "FR Sport"
        const val FILMS = "DE Filme"
        const val PROFILE = "Profil"
        const val HOUR = 3_600_000L
    }
}
