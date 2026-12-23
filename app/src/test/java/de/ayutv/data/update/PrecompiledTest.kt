package de.ayutv.data.update

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Profil für die Übersetzung beim Installieren, und die Angabe dazu im Kurzbericht. */
class PrecompiledTest {
    private fun apk(vararg entries: Pair<String, ByteArray>) = File.createTempFile("app", ".apk").apply {
        deleteOnExit()
        ZipOutputStream(outputStream()).use { zip -> entries.forEach { (name, data) -> zip.putNextEntry(ZipEntry(name)); zip.write(data); zip.closeEntry() } }
    }

    private val profile = byteArrayOf(0x70, 0x72, 0x6F, 0, 0x30, 0x31, 0x30, 0) + ByteArray(500) { it.toByte() }

    @Test
    fun profileComesFromTheNewApk() {
        val target = File.createTempFile("base", ".dm").apply { deleteOnExit() }
        assertTrue(Precompiled.writeProfile(apk("classes.dex" to ByteArray(10), "assets/dexopt/baseline.prof" to profile), target))
        ZipFile(target).use { dm ->
            assertEquals(listOf("primary.prof"), dm.entries().toList().map { it.name })
            assertArrayEquals(profile, dm.getInputStream(dm.getEntry("primary.prof")).readBytes())
        }
    }

    /** Kein Profil oder eins in einem anderen Format (Android 12+): lieber wie bisher installieren. */
    @Test
    fun withoutFittingProfileNothingIsWritten() {
        val target = File.createTempFile("base", ".dm").apply { delete() }
        assertFalse(Precompiled.writeProfile(apk("classes.dex" to ByteArray(10)), target))
        assertFalse(Precompiled.writeProfile(apk("assets/dexopt/baseline.prof" to profile.copyOf().also { it[5] = 0x35 }), target))
        assertFalse(Precompiled.writeProfile(apk("assets/dexopt/baseline.prof" to ByteArray(3)), target))
        assertFalse(target.exists())
    }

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
        assertEquals("ja, im Ruhezustand (speed-profile)", Precompiled.describe("speed-profile", "bg-dexopt"))
        assertTrue(Precompiled.describe("quicken", "install").startsWith("noch nicht"))
    }
}
