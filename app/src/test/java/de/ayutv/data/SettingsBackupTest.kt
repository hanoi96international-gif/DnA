package de.ayutv.data

import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Beschädigte Einstellungen: Die App darf nicht mit leeren (also ohne Proxy und ohne PIN) weiterlaufen. */
class SettingsBackupTest {
    @get:Rule val folder = TemporaryFolder()
    private val proxy = stringPreferencesKey("proxy")
    private val settings get() = File(folder.root, "settings.dna")
    /** Die lesbare Datei bis 0.74. */
    private val old get() = File(folder.root, "datastore/settings.preferences_pb")
    private val copy get() = File(folder.root, "settings.sicher")

    /** Wie beim Start der App öffnen, [change] ausführen und den Stand liefern. */
    private fun start(change: String? = null): Preferences = runBlocking {
        val job = Job()
        val store = SealedSettings.create(settings, old, copy, CoroutineScope(Dispatchers.IO + job))
        if (change != null) store.edit { it[proxy] = change }
        store.data.first().also { job.cancelAndJoin() }
    }

    private fun save(prefs: Preferences) = runBlocking { SettingsBackup.save(prefs, copy) }

    @Test
    fun damagedFileComesBackFromTheCopy() {
        save(start("an"))
        for (broken in listOf(byteArrayOf(0x7F, 0x01, 0x55, 0x12), ByteArray(0))) {
            settings.writeBytes(broken)
            assertEquals("an", start()[proxy])
            // Und steht danach wieder richtig in der eigentlichen Datei.
            copy.renameTo(File(folder.root, "weg"))
            assertEquals("an", start()[proxy])
            File(folder.root, "weg").renameTo(copy)
        }
        settings.delete()
        assertEquals("an", start()[proxy])
    }

    @Test
    fun goodFileIsNeverReplacedByAnOlderCopy() {
        save(start("alt"))
        start("neu")
        assertEquals("neu", start()[proxy])
    }

    @Test
    fun bothDamagedStillOpens() {
        save(start("an"))
        settings.writeBytes(byteArrayOf(0x7F, 0x01, 0x55, 0x12))
        copy.writeBytes(byteArrayOf(0x7F, 0x01, 0x55, 0x12))
        assertNull(start()[proxy])
        assertEquals("aus", start("aus")[proxy])
    }

    @Test
    fun emptySettingsNeverOverwriteTheCopy() {
        save(preferencesOf(proxy to "an"))
        save(emptyPreferences())
        assertEquals("an", runBlocking { SettingsBackup.read(copy) }!![proxy])
        assertFalse(File(copy.path + ".neu").exists())
    }

    /** Einstellungen einer älteren Version: Alles kommt mit, danach steht nichts mehr lesbar auf dem Gerät. */
    @Test
    fun readableSettingsMoveAndDisappear() {
        old.parentFile!!.mkdirs()
        old.writeBytes(runBlocking { SealedSettings.pack(preferencesOf(proxy to "proxy.example ich geheim")) })
        copy.writeBytes(old.readBytes())
        val prefs = start()
        assertEquals("proxy.example ich geheim", prefs[proxy])
        assertFalse(old.exists())
        save(prefs)
        for (file in folder.root.walkTopDown().filter { it.isFile }) {
            assertFalse(file.name, String(file.readBytes(), Charsets.ISO_8859_1).contains("geheim"))
        }
        assertEquals("proxy.example ich geheim", start()[proxy])
        assertEquals("proxy.example ich geheim", runBlocking { SettingsBackup.read(copy) }!![proxy])
    }

    /** Die alte Datei ist beschädigt: Die zweite Fassung gilt, und die unbrauchbare Datei bleibt nicht liegen. */
    @Test
    fun damagedReadableSettingsFallBackToTheCopy() {
        copy.writeBytes(runBlocking { SealedSettings.pack(preferencesOf(proxy to "an")) })
        old.parentFile!!.mkdirs()
        old.writeBytes(byteArrayOf(0x7F, 0x01, 0x55, 0x12))
        assertEquals("an", start()[proxy])
        assertFalse(old.exists())
        assertEquals("an", start()[proxy])
    }
}
