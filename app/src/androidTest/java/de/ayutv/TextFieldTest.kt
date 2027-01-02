package de.ayutv

import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.tv.material3.Text
import de.ayutv.ui.components.Button
import de.ayutv.ui.components.TvTextField
import de.ayutv.ui.components.entersAtTop
import de.ayutv.ui.components.focusNow
import de.ayutv.ui.components.rememberFocusRescue
import de.ayutv.ui.theme.AyuTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Ein Textfeld verlassen, ohne dass etwas verloren geht: Zurück und Enter beenden nur die Eingabe, und beide Male wird gespeichert.
 * Bis 0.75.1 schloss das erste Zurück nur die Tastatur, und das zweite verließ die Seite – samt der gerade eingetippten Adresse. Bis
 * 0.75.0 drückte das Loslassen von Enter außerdem das nächste Element: Auf „Playlist hinzufügen“ sprang so die Art der Liste um.
 *
 * Und in den Listen der App: In 0.75.1 lenkten sie jede Auswahl von außen auf ihren ersten Eintrag um. OK auf einem Textfeld der
 * Einstellungen öffnete deshalb keine Eingabe, und Zurück aus einem Film führte an den Anfang der Liste statt zu seinem Poster.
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
            if (System.currentTimeMillis() > end) throw AssertionError("$what – gewählt ist „${inst.focusedText()}“, getippt „$text“, verlassen $left, gespeichert „$saved“, Tastatur: ${keyboard()}")
            Thread.sleep(50)
        }
    }

    /** Was Android über die Bildschirmtastatur weiß: Ist sie offen, bekommt sie Zurück zuerst und schluckt es. */
    private fun keyboard(): String = runCatching {
        android.os.ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand("dumpsys input_method")).bufferedReader().useLines { lines ->
            lines.map { it.trim() }.filter { line -> listOf("mInputShown", "mShowRequested", "mShowInputRequested", "mWindowVisible", "mCurClient", "mServedView", "mCurFocusedWindow=").any { it in line } }
                .joinToString(" · ") { it.take(160) }
        }
    }.getOrElse { "$it" }

    /** Steht der Cursor im Feld? */
    private fun typing(): Boolean {
        fun any(node: AccessibilityNodeInfo?): Boolean =
            node != null && (node.isEditable && node.isFocused || (0 until node.childCount).any { any(node.getChild(it)) })
        inst.waitForIdleSync()
        inst.uiAutomation.serviceInfo = inst.uiAutomation.serviceInfo
        return any(inst.uiAutomation.rootInActiveWindow)
    }

    private fun press(key: Int) = inst.sendKeyDownUpSync(key)

    private fun page(scenario: ActivityScenario<MainActivity>, content: @Composable () -> Unit) {
        scenario.onActivity { activity ->
            activity.setContent {
                AyuTheme {
                    BackHandler { left++ }
                    content()
                }
            }
        }
    }

    @Composable private fun Above() = Button(onClick = { pressed++ }) { Text("Oben") }

    @Composable private fun Field() = TvTextField(text, { text = it }, "Feld", Modifier.width(400.dp), onEditEnd = { saved += "|$text" })

    @Test
    fun backAndEnterOnlyEndTheTyping() = typing { Column { Above(); Field() } }

    /** Wie auf jeder Seite der Einstellungen: in einer Liste, und verschwindet das gewählte Element, hält FocusRescue die Seite. */
    @Test
    fun theSameInsideAList() = typing {
        val rescue = rememberFocusRescue("Seite") {}
        Box(rescue.window) {
            Box(rescue.content) {
                LazyColumn(Modifier.entersAtTop()) {
                    item { Above() }
                    item { Field() }
                }
            }
        }
    }

    /** Von außen genau zu einem Eintrag; mit den Pfeiltasten dagegen zum zuletzt gewählten, sonst zum ersten. */
    @Test
    fun aListLetsTheSelectionThrough() {
        inst.setInTouchMode(false)
        val seventh = FocusRequester()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            page(scenario) {
                Row {
                    Button(onClick = {}) { Text("Außen") }
                    LazyColumn(Modifier.entersAtTop()) {
                        items(30) { Button(onClick = {}, modifier = if (it == 7) Modifier.focusRequester(seventh) else Modifier) { Text("Nr $it") } }
                    }
                }
            }
            waitFor("Seite ist nicht da") { inst.focusedText() == "Außen" || press(KeyEvent.KEYCODE_DPAD_LEFT).let { false } }
            var there = false
            inst.runOnMainSync { there = seventh.focusNow() }
            waitFor("gezielte Auswahl landet woanders (gemeldet: $there)") { inst.focusedText() == "Nr 7" }
            assertTrue(there)
            press(KeyEvent.KEYCODE_DPAD_LEFT)
            waitFor("◀ führt nicht hinaus") { inst.focusedText() == "Außen" }
            press(KeyEvent.KEYCODE_DPAD_RIGHT)
            waitFor("▶ führt nicht zum zuletzt gewählten Eintrag") { inst.focusedText() == "Nr 7" }
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            page(scenario) {
                Row {
                    Button(onClick = {}) { Text("Außen") }
                    LazyColumn(Modifier.entersAtTop()) { items(30) { Button(onClick = {}) { Text("Nr $it") } } }
                }
            }
            waitFor("zweite Seite ist nicht da") { inst.focusedText() == "Außen" || press(KeyEvent.KEYCODE_DPAD_LEFT).let { false } }
            press(KeyEvent.KEYCODE_DPAD_RIGHT)
            waitFor("▶ führt nicht zum ersten Eintrag") { inst.focusedText() == "Nr 0" }
        }
    }

    private fun typing(content: @Composable () -> Unit) {
        inst.setInTouchMode(false)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            page(scenario, content)
            waitFor("Seite ist nicht da") { inst.focusedText() == "Oben" || press(KeyEvent.KEYCODE_DPAD_UP).let { false } }
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            waitFor("Feld nicht erreicht") { "Eingeben" in inst.focusedText() }

            // Mehrmals: Das letzte Zurück ging am 02.01. in einem von drei Läufen verloren.
            var wanted = ""
            for (round in 1..ROUNDS) {
                for ((name, key) in listOf("Zurück" to KeyEvent.KEYCODE_BACK, "Enter" to KeyEvent.KEYCODE_ENTER)) {
                    press(KeyEvent.KEYCODE_DPAD_CENTER)
                    waitFor("$name: Eingabe öffnet sich nicht") { typing() }
                    val before = text
                    inst.sendStringSync("ab")
                    waitFor("$name: Getipptes kommt nicht an") { text.length == before.length + 2 }
                    val typed = text
                    wanted += "|$typed"
                    press(key)
                    waitFor("$name beendet die Eingabe nicht") { !typing() }
                    waitFor("$name: Feld ist danach nicht gewählt") { inst.focusedText() == typed }
                    Thread.sleep(1_000)
                    assertTrue("$name öffnet die Eingabe gleich wieder", !typing())
                    assertEquals("$name verändert das Getippte", typed, text)
                    assertEquals("$name verlässt die Seite", round - 1, left)
                    assertEquals("$name drückt den Knopf darüber", 0, pressed)
                }
                assertEquals("gespeichert wird je Eingabe genau einmal", wanted, saved)
                press(KeyEvent.KEYCODE_BACK)
                waitFor("Runde $round: Zurück außerhalb der Eingabe verlässt die Seite nicht") { left == round }
            }
        }
    }

    private companion object {
        const val ROUNDS = 5
    }
}
