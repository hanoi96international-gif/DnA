package de.ayutv

import android.app.Activity
import android.app.Instrumentation
import android.graphics.Rect
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.getAllSemanticsNodes

/** Beschriftung dessen, was gerade ausgewählt ist (Fokus der Fernbedienung), leer = nichts. Lange Texte enden nach [most] Zeichen. */
internal fun Instrumentation.focusedText(most: Int = 80): String {
    fun texts(node: AccessibilityNodeInfo?, into: LinkedHashSet<String>) {
        node ?: return
        node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { into += it }
        node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { into += it }
        for (i in 0 until node.childCount) texts(node.getChild(i), into)
    }
    val screen = targetContext.resources.displayMetrics.widthPixels
    fun focused(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        node ?: return null
        // Das innerste ausgewählte Element; die Ansicht, die den ganzen Bildschirm füllt, zählt nicht. Bis 0.75.3 lag die Grenze bei 9/10:
        // Genau so breit sind die Zeilen unter „Länder auswählen“, und der Test sah dort keine Auswahl (26.12.).
        for (i in 0 until node.childCount) focused(node.getChild(i))?.let { return it }
        val area = Rect().also { node.getBoundsInScreen(it) }
        return node.takeIf { it.isFocused && area.width() < screen }
    }
    waitForIdleSync()
    // Neu setzen leert, was sich die Testseite von der Oberfläche gemerkt hat: Compose meldet ihr Änderungen nicht (sie zählt dort
    // nicht als Bedienungshilfe). Nach ▲ kam sonst sekundenlang noch der vorige Sender zurück (Versuch 25.12.).
    uiAutomation.serviceInfo = uiAutomation.serviceInfo
    val root = uiAutomation.rootInActiveWindow ?: return ""
    val node = focused(root) ?: return ""
    return LinkedHashSet<String>().also { texts(node, it) }.joinToString(" ").take(most)
}

/**
 * Ab welchem Bild der App [text] nirgends mehr steht. Nachgesehen wird in der App selbst, bei jedem gezeichneten Bild. [focusedText] und
 * Ähnliches fragen dagegen wie eine Bedienungshilfe, Element für Element, und jede Frage wartet, bis der Hauptfaden zwischen zwei Bildern
 * Zeit hat: Auf dem gebremsten Emulator, der ohne Grafikchip zeichnet, misst das vor allem die Frage. Auf dem Hauptfaden anlegen.
 */
internal class DrawnWithout(activity: Activity, private val text: String) {
    private val window: View = activity.window.decorView
    /** Gezeichnete Bilder seit dem Anlegen. */
    @Volatile var pictures = 0; private set
    /** Wann das erste Bild ohne [text] fertig war (elapsedRealtime), 0 = noch zu sehen. */
    @Volatile var since = 0L; private set

    init {
        check(shows(window)) { "„$text“ steht gar nicht im Bild" }
        window.viewTreeObserver.addOnDrawListener(ViewTreeObserver.OnDrawListener {
            pictures++
            // Hier beginnt das Zeichnen erst; was danach auf dem Hauptfaden an der Reihe ist, kommt nach dem Bild.
            if (since == 0L && !shows(window)) window.post { if (since == 0L) since = SystemClock.elapsedRealtime() }
        })
    }

    private fun shows(view: View): Boolean =
        view is RootForTest && view.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false).any { node -> node.config.any { says(it.value) } } ||
            view is ViewGroup && (0 until view.childCount).any { shows(view.getChildAt(it)) }

    /**
     * Durchgesehen werden alle Angaben eines Elements, nicht nur „Text“: Den Namen dieser Angabe (SemanticsProperties.Text) wirft R8 aus der
     * App, und der Gerätetest baute damit nicht mehr (31.12.). Beschriftungen sind Texte oder Listen von Texten.
     */
    private fun says(value: Any?): Boolean = when (value) {
        is CharSequence -> text in value
        is List<*> -> value.any(::says)
        else -> false
    }
}
