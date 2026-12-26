package de.ayutv

import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.tv.material3.Text
import de.ayutv.ui.components.Button
import de.ayutv.ui.components.TvTextField
import de.ayutv.ui.theme.AyuTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Ein Textfeld verlassen, ohne dass etwas verloren geht: Zurück und Enter beenden nur die Eingabe, und beide Male wird gespeichert.
 * Bis 0.75.1 schloss das erste Zurück nur die Tastatur, und das zweite verließ die Seite – samt der gerade eingetippten Adresse. Bis
 * 0.75.0 drückte das Loslassen von Enter außerdem das nächste Element: Auf „Playlist hinzufügen“ sprang so die Art der Liste um.
 */
@RunWith(AndroidJUnit4::class)
class TextFieldTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private var text by mutableStateOf("")
    @Volatile private var pressed = 0
    @Volatile private var left = 0
    @Volatile private var saved = ""

    private fun waitFor(what: String, ms: Long = 20_000, check: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!check()) {
            if (System.currentTimeMillis() > end) throw AssertionError("$what – gewählt ist „${inst.focusedText()}“, getippt „$text“")
            Thread.sleep(50)
        }
    }

    /** Steht der Cursor im Feld? */
    private fun typing(): Boolean {
        fun any(node: AccessibilityNodeInfo?): Boolean =
            node != null && (node.isEditable && node.isFocused || (0 until node.childCount).any { any(node.getChild(it)) })
        inst.waitForIdleSync()
        inst.uiAutomation.serviceInfo = inst.uiAutomation.serviceInfo
        return any(inst.uiAutomation.rootInActiveWindow)
    }

    private fun press(key: Int) = inst.sendKeyDownUpSync(key)

    @Test
    fun backAndEnterOnlyEndTheTyping() {
        inst.setInTouchMode(false)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    AyuTheme {
                        BackHandler { left++ }
                        Column {
                            Button(onClick = { pressed++ }) { Text("Oben") }
                            TvTextField(text, { text = it }, "Feld", Modifier.width(400.dp), onEditEnd = { saved += "|$text" })
                        }
                    }
                }
            }
            waitFor("Seite ist nicht da") { inst.focusedText() == "Oben" || press(KeyEvent.KEYCODE_DPAD_UP).let { false } }
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            waitFor("Feld nicht erreicht") { "Eingeben" in inst.focusedText() }

            for ((name, key) in listOf("Zurück" to KeyEvent.KEYCODE_BACK, "Enter" to KeyEvent.KEYCODE_ENTER)) {
                press(KeyEvent.KEYCODE_DPAD_CENTER)
                waitFor("$name: Eingabe öffnet sich nicht") { typing() }
                val before = text
                inst.sendStringSync("ab")
                waitFor("$name: Getipptes kommt nicht an") { text.length == before.length + 2 }
                val typed = text
                press(key)
                waitFor("$name beendet die Eingabe nicht") { !typing() }
                waitFor("$name: Feld ist danach nicht gewählt") { inst.focusedText() == typed }
                Thread.sleep(1_000)
                assertTrue("$name öffnet die Eingabe gleich wieder", !typing())
                assertEquals("$name verändert das Getippte", typed, text)
                assertEquals("$name verlässt die Seite", 0, left)
                assertEquals("$name drückt den Knopf darüber", 0, pressed)
            }
            assertEquals("gespeichert wird je Eingabe genau einmal", "|ab|$text", saved)
            press(KeyEvent.KEYCODE_BACK)
            waitFor("Zurück außerhalb der Eingabe verlässt die Seite nicht") { left == 1 }
        }
    }
}
