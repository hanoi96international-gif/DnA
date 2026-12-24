package de.ayutv

import android.accessibilityservice.AccessibilityServiceInfo
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.ayutv.data.update.Precompiled
import de.ayutv.data.update.SelfCompile
import de.ayutv.data.update.Updater
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Update aus der App heraus auf Android 11 – nur aus ci/run-device-tour.sh heraus sinnvoll (dort liegt die neue APK bereit). */
@RunWith(AndroidJUnit4::class)
class UpdateInstallTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    /** Knopf der Nachfrage „Update installieren?“ drücken; Abbrechen ist der andere. */
    private fun confirm(node: AccessibilityNodeInfo?): Boolean {
        if (node == null) return false
        val text = node.text?.toString().orEmpty()
        if (node.isClickable && (text.equals("Update", true) || text.equals("Install", true))) return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        return (0 until node.childCount).any { confirm(node.getChild(it)) }
    }

    /** Gelingt es, beendet Android die App und damit diesen Test; ob der Installer danach „Öffnen“ anbietet, prüft das Skript. */
    @Test
    fun installsWithTheDevicesInstaller() {
        val app = instrumentation.targetContext.applicationContext as AyuApp
        val apk = File(app.cacheDir, "update/test.apk")
        assumeTrue("keine APK bereitgelegt", apk.isFile)
        // Bleibt über das Update erhalten: Die neue Fassung soll den alten Prozess wie auf dem Fire TV selbst beenden.
        SelfCompile.behaveLikeTv(app)
        val automation = instrumentation.uiAutomation
        automation.serviceInfo = automation.serviceInfo.apply { flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS }
        ActivityScenario.launch(MainActivity::class.java)
        val release = Updater.Release(BuildConfig.VERSION_NAME, "", apk.length(), "")
        app.container.updates.install(release, apk) { app.startActivity(it) }
        assertTrue("Installer nicht geöffnet: ${app.container.updates.state.value}", app.container.updates.state.value is Updater.State.Ready)
        repeat(120) {
            confirm(automation.rootInActiveWindow)
            Thread.sleep(500)
        }
        fail("nach einer Minute noch nicht installiert: ${app.container.updates.state.value}")
    }

    /** Danach, in der installierten Release-Fassung, die sich im Hintergrund selbst übersetzt hat: Der Kurzbericht erkennt es. */
    @Test
    fun reportsCompilation() {
        val status = Precompiled.status(instrumentation.targetContext).orEmpty()
        assertTrue(status, status.startsWith("ja, ") && status.endsWith("(speed-profile)"))
    }
}
