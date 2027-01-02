package de.ayutv.desktop

import com.sun.management.HotSpotDiagnosticMXBean
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame

/** Die Tests laufen mit demselben Java und denselben Einstellungen wie die App (build.gradle.kts). Dass auch sie es bekam, prüft ihr Selbsttest ([SelfTest]). */
class JavaSettingsTest {
    /** Java lässt Methoden über 8000 Byte von sich aus für immer langsam. */
    @Test
    fun longMethodsAreTranslatedToo() {
        val options = ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean::class.java)
        assertEquals("false", options.getVMOption("DontCompileHugeMethods").value)
    }

    /** Das Verfahren, das nebenher aufräumt. Wie lange es anhält, prüft [de.ayutv.desktop.player.MemoryCleanupTest]. */
    @Test
    fun memoryIsCleanedUpOnTheSide() {
        assertEquals(listOf("Shenandoah Cycles", "Shenandoah Pauses"), ManagementFactory.getGarbageCollectorMXBeans().map { it.name }.sorted())
        val options = ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean::class.java)
        assertEquals("generational", options.getVMOption("ShenandoahGCMode").value)
        // Auch wenn die Zeichenbibliothek es verlangt.
        assertEquals("true", options.getVMOption("ExplicitGCInvokesConcurrent").value)
    }

    /**
     * Vor jeder Aufgabe der Oberfläche fragt Java, wer sie mit welchen Rechten gestellt hat. Bis 23 ging es dafür den Aufrufstapel durch und brauchte eine Sperre, unter der es
     * alle 5 s Speicher wegräumt: Der Faden, der die Bilder zeichnet, stand dann bis 150 ms. Jetzt ist die Antwort immer dieselbe, ohne nachzusehen.
     */
    @Test
    fun nobodyWalksTheStackForEveryTask() {
        val ask = Class.forName("java.security.AccessController").getMethod("getContext")
        assertSame(assertNotNull(ask.invoke(null)), ask.invoke(null))
    }
}
