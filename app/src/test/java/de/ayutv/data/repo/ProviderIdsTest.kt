package de.ayutv.data.repo

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProviderIdsTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun `merkt sich, was der Anbieter zuletzt lieferte`() {
        val file = folder.root.resolve("neu/ids-1.bin")
        ProviderIds(file).run {
            assertFalse("beim ersten Mal ist nichts bekannt", same("1:c:1", "ard"))
            assertFalse(same("1:c:2", null))
            assertFalse(same("1:c:3", ""))
            save()
        }
        ProviderIds(file).run {
            assertTrue(same("1:c:1", "ard"))
            assertTrue(same("1:c:2", null))
            assertFalse("neue Kennung", same("1:c:3", "zdf"))
            assertFalse("neuer Sender", same("1:c:4", null))
            save()
        }
        ProviderIds(file).run {
            assertTrue(same("1:c:3", "zdf"))
            assertFalse("doppelt mit anderer Kennung", same("1:c:3", "ard"))
        }
    }

    @Test
    fun `eine unlesbare Datei gilt als leer`() {
        val file = folder.newFile("ids-1.bin")
        file.writeBytes(byteArrayOf(0, 0, 0, 9, 1, 2))
        assertFalse(ProviderIds(file).same("1:c:1", null))
        file.writeBytes(byteArrayOf(127, 127, 127, 127))
        assertFalse(ProviderIds(file).same("1:c:1", null))
    }
}
