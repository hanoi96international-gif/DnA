package de.ayutv.data.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Angabe im Kurzbericht, ob die App schon übersetzt ist. */
class PrecompiledTest {
    @Test
    fun readsHowTheAppWasCompiled() {
        fun head(filter: String, reason: String) = ("ELF…oat\n183\u0000…\u0000classpath\u0000PCL[/system/x.jar*1]\u0000compilation-reason\u0000$reason\u0000" +
            "compiler-filter\u0000$filter\u0000debuggable\u0000false\u0000").toByteArray(Charsets.ISO_8859_1)
        val compiled = head("speed-profile", "install-dm")
        assertEquals("speed-profile", Precompiled.value(compiled, "compiler-filter"))
        assertEquals("install-dm", Precompiled.value(compiled, "compilation-reason"))
        assertNull(Precompiled.value(compiled, "filter"))
        assertNull(Precompiled.value(ByteArray(5), "compiler-filter"))
        assertEquals("ja, beim Update (speed-profile)", Precompiled.describe("speed-profile", "install-dm"))
        assertTrue(Precompiled.describe("speed-profile", "install").startsWith("noch nicht"))
        assertEquals("ja, im Ruhezustand (speed-profile)", Precompiled.describe("speed-profile", "bg-dexopt"))
        assertEquals("ja, von der App selbst angestoßen (speed-profile)", Precompiled.describe("speed-profile", "unknown"))
        assertTrue(Precompiled.describe("quicken", "install").startsWith("noch nicht"))
        assertTrue(Precompiled.isTranslated("speed-profile", "bg-dexopt") && Precompiled.isTranslated("speed", null))
        assertTrue(!Precompiled.isTranslated("speed-profile", "install") && !Precompiled.isTranslated("verify", "bg-dexopt"))
    }
}
