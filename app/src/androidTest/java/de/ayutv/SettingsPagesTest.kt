package de.ayutv

import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.ayutv.data.db.PlaylistEntity
import de.ayutv.data.db.PlaylistType
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Die Einstellungen mit der Fernbedienung. Playlists: „Mehr …“ auf- und zuklappen, umbenennen (speichern und abbrechen) und löschen. Nach
 * jedem Schritt muss die Auswahl dort stehen, wo man weitermacht, und gelöscht wird erst auf die zweite Bestätigung. Alle anderen Seiten:
 * jede Zeile mit ▼ erreichbar, jeder Abschnitt klappt auf, nie geht die Auswahl verloren, und Zurück führt zum Bereich.
 */
@RunWith(AndroidJUnit4::class)
class SettingsPagesTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val container get() = (inst.targetContext.applicationContext as AyuApp).container
    private var playlist = 0L

    @Before
    fun setUp(): Unit = runBlocking {
        inst.setInTouchMode(false)
        container.settings.update { it.copy(internetGuide = false, countryChoiceDone = true) }
        // Zwei Listen: Nach dem Löschen der ersten bleibt die Seite stehen, statt zur Einrichtung zu springen.
        playlist = container.playlists.add(PlaylistEntity(name = NAME, type = PlaylistType.M3U, url = "http://203.0.113.50/liste.m3u", epgUrl = null))
        container.playlists.add(PlaylistEntity(name = OTHER, type = PlaylistType.M3U, url = "http://203.0.113.51/liste.m3u", epgUrl = null))
        assertEquals("Listen eines anderen Tests sind noch da", listOf(NAME, OTHER), names())
    }

    @After
    fun tearDown(): Unit = runBlocking {
        container.db.playlists().all().filter { it.name == OTHER || it.id == playlist }.forEach { container.playlists.delete(it.id) }
    }

    private fun names() = runBlocking { container.db.playlists().all() }.map { it.name }

    private fun waitFor(what: String, ms: Long = 20_000, quiet: Boolean = false, check: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!check()) {
            if (System.currentTimeMillis() > end) throw AssertionError("$what – gewählt ist „${inst.focusedText()}“, Listen ${names()}")
            Thread.sleep(100)
        }
        if (!quiet) Log.i(TAG, "$what: ok, gewählt ist „${inst.focusedText()}“")
    }

    private fun press(key: Int, expected: String, what: String) {
        inst.sendKeyDownUpSync(key)
        waitFor(what) { expected in inst.focusedText() }
    }

    private fun typing(): Boolean {
        fun any(node: AccessibilityNodeInfo?): Boolean =
            node != null && (node.isEditable && node.isFocused || (0 until node.childCount).any { any(node.getChild(it)) })
        inst.waitForIdleSync()
        inst.uiAutomation.serviceInfo = inst.uiAutomation.serviceInfo
        return any(inst.uiAutomation.rootInActiveWindow)
    }

    /** ▼ (oder eine andere Taste), bis [wanted] gewählt ist. */
    private fun until(key: Int, wanted: String, most: Int) {
        repeat(most) {
            if (wanted in inst.focusedText()) return
            inst.sendKeyDownUpSync(key)
            Thread.sleep(400)
        }
        waitFor("„$wanted“ nicht erreicht", 5_000) { wanted in inst.focusedText() }
    }

    private fun openSettings() {
        waitFor("Seitenleiste ohne Auswahl", 60_000) { inst.focusedText() == "Start" }
        Thread.sleep(2_000)
        until(KeyEvent.KEYCODE_DPAD_DOWN, "Einstellungen", 14)
        press(KeyEvent.KEYCODE_DPAD_CENTER, "Playlists", "OK auf Einstellungen")
    }

    @Test
    fun everyRowOfEveryPage() {
        ActivityScenario.launch(MainActivity::class.java).use {
            openSettings()
            for ((page, sections) in PAGES) {
                until(KeyEvent.KEYCODE_DPAD_DOWN, page, 6)
                // Der Bereich wechselt erst nach kurzem Verweilen.
                Thread.sleep(600)
                inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
                waitFor("OK auf $page führt nicht hinein") { inst.focusedText().let { it.isNotEmpty() && page !in it } }
                val seen = ArrayList<String>()
                val opened = ArrayList<String>()
                var same = 0
                // Mehrere leere Textfelder untereinander sehen gleich aus: Erst nach einigen gleichen ist es das Ende der Seite.
                while (same < 6 && seen.size < 150) {
                    waitFor("$page: nach „${seen.lastOrNull()}“ ist nichts gewählt", 10_000, quiet = true) { inst.focusedText().isNotEmpty() }
                    var text = inst.focusedText()
                    if (CLOSED in text) {
                        val section = text.substringBefore(CLOSED)
                        inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
                        waitFor("$page: „$section“ klappt nicht auf", quiet = true) { inst.focusedText().startsWith(section + OPEN) }
                        opened += section
                        text = inst.focusedText()
                    }
                    if (text == seen.lastOrNull()) same++ else same = 0
                    seen += text
                    inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN)
                    Thread.sleep(120)
                }
                Log.i(TAG, "$page: ${seen.distinct().size} Zeilen, aufgeklappt $opened, zuletzt „${seen.last()}“")
                assertEquals("$page: Abschnitte", sections, opened)
                assertTrue("$page: nur ${seen.distinct()}", seen.distinct().size >= sections.size + 3)
                press(KeyEvent.KEYCODE_BACK, page, "$page: Zurück")
            }
        }
    }

    @Test
    fun renameAndDelete() {
        ActivityScenario.launch(MainActivity::class.java).use {
            openSettings()
            press(KeyEvent.KEYCODE_DPAD_CENTER, "Aktiv", "OK auf Playlists")
            press(KeyEvent.KEYCODE_DPAD_DOWN, "Gruppen", "▼ vom Schalter")

            // Auf- und zuklappen: Die Auswahl bleibt auf dem Knopf.
            until(KeyEvent.KEYCODE_DPAD_RIGHT, "Mehr", 4)
            press(KeyEvent.KEYCODE_DPAD_CENTER, "Weniger", "Mehr aufklappen")
            press(KeyEvent.KEYCODE_DPAD_CENTER, "Mehr", "Mehr zuklappen")
            press(KeyEvent.KEYCODE_DPAD_CENTER, "Weniger", "Mehr wieder aufklappen")
            press(KeyEvent.KEYCODE_DPAD_LEFT, "Löschen", "◀ zu Löschen")
            press(KeyEvent.KEYCODE_DPAD_LEFT, "Umbenennen", "◀ zu Umbenennen")

            // Umbenennen: Das Feld ist gleich gewählt und zeigt den jetzigen Namen.
            press(KeyEvent.KEYCODE_DPAD_CENTER, NAME, "Umbenennen")
            inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
            waitFor("Eingabe öffnet sich nicht") { typing() }
            inst.sendStringSync("neu")
            // Wo der Cursor beim Öffnen steht, ist hier gleich: Der Name ist um das Getippte länger.
            inst.sendKeyDownUpSync(KeyEvent.KEYCODE_ENTER)
            waitFor("Enter speichert den neuen Namen nicht") { names().let { it.size == 2 && it[0].length == NAME.length + 3 && "neu" in it[0] } }
            waitFor("nach dem Speichern nicht wieder auf Umbenennen") { "Umbenennen" in inst.focusedText() }
            val renamed = names()[0]

            // Zurück verwirft und bleibt auf der Seite, „Abbrechen“ genauso.
            press(KeyEvent.KEYCODE_DPAD_CENTER, renamed, "noch einmal umbenennen")
            press(KeyEvent.KEYCODE_BACK, "Umbenennen", "Zurück beim Umbenennen")
            press(KeyEvent.KEYCODE_DPAD_CENTER, renamed, "ein drittes Mal umbenennen")
            press(KeyEvent.KEYCODE_DPAD_RIGHT, "Speichern", "▶ zu Speichern")
            press(KeyEvent.KEYCODE_DPAD_CENTER, "Umbenennen", "Speichern ohne Änderung")
            assertEquals("Name ändert sich ohne Eingabe", listOf(renamed, OTHER), names())

            // Löschen: erst fragen; Zurück nimmt es zurück.
            press(KeyEvent.KEYCODE_DPAD_RIGHT, "Löschen", "▶ zu Löschen")
            press(KeyEvent.KEYCODE_DPAD_CENTER, "Wirklich löschen?", "Löschen fragt nach")
            press(KeyEvent.KEYCODE_BACK, "Löschen", "Zurück bei der Rückfrage")
            waitFor("Rückfrage bleibt stehen") { "Wirklich" !in inst.focusedText() }
            Thread.sleep(1_000)
            assertEquals("ohne Bestätigung gelöscht", listOf(renamed, OTHER), names())
            press(KeyEvent.KEYCODE_DPAD_CENTER, "Wirklich löschen?", "Löschen fragt wieder nach")
            inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
            waitFor("Playlist wird nicht gelöscht") { names() == listOf(OTHER) }
            // Die Zeile mit der Auswahl ist weg: Es muss trotzdem weitergehen, auf dieser Seite.
            waitFor("nach dem Löschen ist nichts gewählt") { inst.focusedText().isNotEmpty() }
            Thread.sleep(1_500)
            // Aus der Mitte der Zeile führt ▼ zum mittleren der drei Knöpfe darunter.
            repeat(4) {
                if (listOf("hinzufügen", "Alles aktualisieren", "Länder").none { it in inst.focusedText() }) inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN)
                Thread.sleep(400)
            }
            until(KeyEvent.KEYCODE_DPAD_LEFT, "Playlist hinzufügen", 3)
        }
    }

    private companion object {
        const val TAG = "AyuSeiten"
        const val CLOSED = "  ›"
        const val OPEN = "  ▾"
        /** Bereich → seine Abschnitte von oben nach unten. */
        val PAGES = listOf(
            "Wiedergabe" to listOf("Technik"),
            "Untertitel & Übersetzung" to listOf("Aussehen der Untertitel", "Untertitel aus dem Internet", "Übersetzung"),
            "Bedienung" to listOf("Doppelte Sender", "TV-Guide", "Aussehen", "Kindersicherung"),
            "Netz & Daten" to listOf("Schutzschild", "VPN-Tunnel & Verschlüsselung", "Proxy", "Prüfen & Testen"),
        )
        const val NAME = "Erste"
        const val OTHER = "Zweite"
    }
}
