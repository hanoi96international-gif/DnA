package de.ayutv

import android.content.pm.ApplicationInfo
import android.os.Bundle
import android.util.Log
import androidx.test.runner.AndroidJUnitRunner
import de.ayutv.ui.components.touchForTest
import java.io.File

/**
 * Startet die Tests auf einem „Fernseher“: ohne Touchscreen, wie Fire TV und Android TV. Der Emulator meldet immer einen. Bis 0.80.5 liefen die
 * Tests deshalb an vielen Stellen auf den Wegen des Handys – ohne Ruhebildschirm, mit anderem Übergang zum Player, ohne Umschalten der
 * Bildwiederholrate, und beim Verlassen ging der Player ins kleine Fenster (daran starb am 31.12. mehrmals der Bildschirm-Dienst des Emulators).
 *
 * Mit „-e handy 1“ gilt, was das Gerät meldet. Festgelegt wird es hier, weil die App schon beim Starten danach fragt.
 */
class TvRunner : AndroidJUnitRunner() {
    override fun onCreate(arguments: Bundle) {
        if (arguments.getString("handy") != "1") try {
            touchForTest = false
        } catch (_: NoSuchMethodError) {
            // Beim Prüfen des Updates legt dieselbe Test-App erst Daten in der Vorversion an, und die kennt den Schalter nicht.
        }
        // Nach jedem Lauf beendet das Testskript die App hart, manchmal mitten in der Wiedergabe. Sie meldet das beim nächsten Start – zu Recht,
        // aber der Hinweis läge vor dem, was der nächste Test sehen will. Ob er kommt, prüft [UncleanEndTest]. Hier läuft die App noch nicht.
        if (File(targetContext.filesDir, "playback_beacon.txt").delete()) Log.i("AyuStart", "Der vorige Lauf endete mitten in der Wiedergabe")
        val debuggable = targetContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        val code = LoadedCode.of(targetContext.packageName)
        Log.i("AyuStart", if (!debuggable && code.runs) "Der vorübersetzte Code gilt" else "Kein vorübersetzter Code (debuggable $debuggable, geladen: ${code.lines})")
        super.onCreate(arguments)
    }
}
