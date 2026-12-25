package de.ayutv

import android.content.pm.PackageManager
import android.os.ParcelFileDescriptor
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import de.ayutv.data.db.PlaylistEntity
import de.ayutv.data.db.PlaylistType
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Der Passwort-Manager des Geräts sieht die Felder der App nicht, also auch keine Zugangsdaten. Gegenprobe: Ohne den Schutz sähe er sie. */
class PrivateWindowTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = inst.targetContext.applicationContext as AyuApp
    private val secret = "Geheimwort"
    private var playlist = 0L

    private fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand(command)).bufferedReader().readText()
    /** Trennt die Versuche im Protokoll: Leeren lässt es sich nicht auf jedem Gerät. */
    private var mark = ""
    private fun seen() = shell("logcat -d -v raw -s TestFill").substringAfterLast(mark, "")

    /** Das Feld mit diesem Text (das Bedienbare darum, nicht der Text selbst). */
    private fun field(): AccessibilityNodeInfo? {
        fun find(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            node ?: return null
            if (node.text?.toString() == secret) return node
            for (i in 0 until node.childCount) find(node.getChild(i))?.let { return it }
            return null
        }
        inst.uiAutomation.serviceInfo = inst.uiAutomation.serviceInfo
        return generateSequence(find(inst.uiAutomation.rootInActiveWindow)) { it.parent }.firstOrNull { it.isClickable }
    }

    private fun waitFor(what: String, seconds: Int = 30, done: () -> Boolean) {
        val until = System.currentTimeMillis() + seconds * 1000
        while (!done()) if (System.currentTimeMillis() > until) org.junit.Assert.fail("$what\n${seen()}") else Thread.sleep(200)
    }

    @Before
    fun on() {
        // Ein Bericht über einen früheren Lauf läge sonst als Fenster darüber.
        CrashReport.takePending(app)
        runBlocking {
            app.container.settings.update { it.copy(countryChoiceDone = true) }
            // Ohne Playlist käme statt der Suche die Einrichtung.
            playlist = app.container.playlists.add(PlaylistEntity(name = "Klein", type = PlaylistType.M3U, url = "http://203.0.113.50/liste.m3u", epgUrl = null))
        }
        shell("settings put secure autofill_service de.ayutv.test/de.ayutv.testvpn.TestFill")
    }

    @After
    fun off() {
        shell("settings delete secure autofill_service")
        app.container.searchRequests.value = null
        runBlocking { app.container.playlists.delete(playlist) }
    }

    /** Was der Passwort-Manager von der Suche sieht, wenn jemand das Feld antippt. */
    private fun look(open: Boolean): String {
        mark = "Versuch ${System.nanoTime()}"
        android.util.Log.i("TestFill", mark)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            if (open) scenario.onActivity { it.window.decorView.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_AUTO }
            app.container.searchRequests.value = secret
            // Auf einem langsamen Gerät braucht die Seite beim ersten Tippen länger als die zwei Sekunden, die Android auf sie wartet: Dann
            // fragt niemand. Noch einmal hinein, bis er zum Zug kam.
            repeat(6) {
                waitFor("Suche", 90) { field() != null }
                Thread.sleep(2_000)
                assertTrue(field()!!.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                val until = System.currentTimeMillis() + 8_000
                while ("fertig" !in seen() && System.currentTimeMillis() < until) Thread.sleep(500)
                if ("fertig" in seen()) return seen()
                scenario.onActivity { it.currentFocus?.clearFocus() }
            }
        }
        throw AssertionError("Der Passwort-Manager kam nie zum Zug")
    }

    @Test
    fun thePasswordManagerSeesNoFields() {
        val open = look(open = true)
        assertTrue("Der Versuch beweist nichts, auch ohne Schutz sieht er kein Feld: $open", "EditText" in open)
        val shut = look(open = false)
        assertFalse(shut, "EditText" in shut || secret in shut)
    }

    /** Kein fremder Baustein schickt Nutzungsdaten (der für Chromecast tut es sonst, vorbei an Proxy und VPN-Sperre). */
    @Test
    fun noLibraryReportsUsage() {
        val found = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_SERVICES or PackageManager.GET_PROVIDERS or PackageManager.GET_META_DATA)
        val senders = found.services.orEmpty().filter { it.metaData?.keySet().orEmpty().any { key -> key.startsWith("backend:") } }.map { it.name } +
            found.providers.orEmpty().map { it.name }.filter { "telemetry" in it.lowercase() }
        assertTrue(senders.toString(), senders.isEmpty())
    }
}
