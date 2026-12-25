package de.ayutv.ui

import android.app.Activity
import android.os.Build
import android.view.View
import android.view.contentcapture.ContentCaptureManager

/**
 * Was im Fenster steht, geht nur den Nutzer an. Die „Inhaltserfassung“ von Android (auf manchen Handys an) liest sonst laufend den Text auf dem
 * Bildschirm mit. Und der Passwort-Manager des Geräts, auf Handys meist der von Google, sieht die Felder und bietet an, die Zugangsdaten in sein
 * Konto zu übernehmen.
 */
fun Activity.keepWindowPrivate() {
    val root = window.decorView
    if (Build.VERSION.SDK_INT >= 26) root.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
    if (Build.VERSION.SDK_INT >= 29) runCatching { getSystemService(ContentCaptureManager::class.java)?.isContentCaptureEnabled = false }
    if (Build.VERSION.SDK_INT >= 30) root.importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
}
