package de.ayutv

import android.accessibilityservice.AccessibilityServiceInfo
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.ayutv.data.update.Precompiled
import de.ayutv.data.update.Updater
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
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

    /** Gelingt es, beendet Android die App und damit diesen Test; ob übersetzt wurde, prüft das Skript. */
    @Test
    fun installsWithProfile() {
        val app = instrumentation.targetContext.applicationContext as AyuApp
        val apk = File(app.cacheDir, "update/test.apk")
        assumeTrue("keine APK bereitgelegt", apk.isFile)
        val automation = instrumentation.uiAutomation
        automation.serviceInfo = automation.serviceInfo.apply { flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS }
        ActivityScenario.launch(MainActivity::class.java)
        val release = Updater.Release(BuildConfig.VERSION_NAME, "", apk.length(), "")
        assertTrue("Sitzung nicht angelegt", runBlocking { app.container.updates.installPrecompiled(release, apk) { app.startActivity(it) } })
        assertTrue(app.container.updates.state.value is Updater.State.Installing)
        repeat(120) {
            confirm(automation.rootInActiveWindow)
            Thread.sleep(500)
        }
        fail("nach einer Minute noch nicht installiert: ${app.container.updates.state.value}")
    }

    /** Danach, in der installierten Release-Fassung: Der Kurzbericht erkennt, dass beim Update übersetzt wurde. */
    @Test
    fun reportsCompilation() {
        assertEquals("ja, beim Update (speed-profile)", Precompiled.status(instrumentation.targetContext))
    }
}
