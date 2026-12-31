package de.ayutv

import android.content.Intent
import android.provider.Settings
import android.view.KeyEvent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.ayutv.data.PlaybackBeacon
import de.ayutv.data.security.writeSealed
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Endete die App mitten in der Wiedergabe (Absturz, Stecker gezogen), sagt sie es beim nächsten Start: einmal, und mit OK ist der Hinweis weg.
 * Solange er zu sehen ist, liegt er vor den Menüs – daran scheiterte am 31.12. ein Lauf von [RandomKeysTest], der auf die Menüs wartete.
 */
@RunWith(AndroidJUnit4::class)
class UncleanEndTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = ApplicationProvider.getApplicationContext<AyuApp>()

    private fun menusInFront() = app.container.foreground?.get()?.hasWindowFocus() == true

    private fun noticeOpen() = frontWindow().any { TITLE in it }

    /** Wartet auf [until]; die Meldung nennt, was am Ende vorn lag. */
    private fun require(what: String, ms: Long, until: () -> Boolean) {
        if (!wait(ms, until)) fail("$what, vorn liegt: ${frontWindow()}")
    }

    private fun wait(ms: Long, until: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (!until()) {
            if (System.currentTimeMillis() > end) return false
            Thread.sleep(100)
        }
        return true
    }

    private fun open() = app.startActivity(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))

    @Test
    fun theNoticeComesOnceAndOkClosesIt() {
        inst.setInTouchMode(false)
        // Was vom letzten Schließen noch zu löschen ist, zuerst: Sonst nähme es die Datei gleich mit.
        runBlocking { app.traces.catchUp() }
        val boots = Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, -1)
        val now = System.currentTimeMillis()
        val booted = now - android.os.SystemClock.elapsedRealtime()
        val otherProcess = android.os.Process.myPid() + 1
        File(app.filesDir, PlaybackBeacon.FILE).writeSealed("$boots $booted $now $otherProcess\nTestsender\nBild: im Test", sync = false)

        open()
        require("Kein Hinweis nach dem harten Ende", 30_000, ::noticeOpen)
        require("Der Hinweis nennt nicht, was lief", 5_000) { frontWindow().any { "Testsender" in it } }
        assertFalse("Der Hinweis liegt nicht vor den Menüs", menusInFront())
        inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
        require("OK schließt den Hinweis nicht", 10_000) { !noticeOpen() && menusInFront() }

        open()
        require("Menüs gehen nicht wieder auf", 30_000, ::menusInFront)
        assertFalse("Derselbe Vorfall wird zweimal gemeldet", wait(4_000, ::noticeOpen))
    }

    companion object {
        private const val TITLE = "Beim letzten Mal ist etwas schiefgegangen"

        /** Alle Texte des Fensters, das gerade vorn liegt – auch wenn es nicht zur App gehört. */
        fun frontWindow(): List<String> {
            val texts = ArrayList<String>()
            fun collect(node: android.view.accessibility.AccessibilityNodeInfo?) {
                if (node == null || texts.size >= 40) return
                node.text?.let { texts += it.toString() }
                for (i in 0 until node.childCount) collect(node.getChild(i))
            }
            val root = runCatching { InstrumentationRegistry.getInstrumentation().uiAutomation.rootInActiveWindow }.getOrNull()
            root?.packageName?.let { texts += it.toString() }
            collect(root)
            return texts
        }
    }
}
