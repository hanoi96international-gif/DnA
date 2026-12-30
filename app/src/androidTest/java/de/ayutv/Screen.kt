package de.ayutv

import android.app.Instrumentation
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo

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
