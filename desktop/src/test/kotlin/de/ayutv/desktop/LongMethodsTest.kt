package de.ayutv.desktop

import com.sun.management.HotSpotDiagnosticMXBean
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals

/** Java lässt Methoden über 8000 Byte von sich aus für immer langsam. Die Tests laufen mit denselben Einstellungen wie die App (build.gradle.kts). */
class LongMethodsTest {
    @Test
    fun theyAreTranslatedToo() {
        val options = ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean::class.java)
        assertEquals("false", options.getVMOption("DontCompileHugeMethods").value)
    }
}
