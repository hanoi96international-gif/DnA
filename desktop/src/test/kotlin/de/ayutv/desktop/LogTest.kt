package de.ayutv.desktop

import de.ayutv.data.Redaction
import de.ayutv.data.security.readSealed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class LogTest {
    /** Harter Absturz vom letzten Mal (hs_err_pid…) landet als „absturz-…“ im Protokollordner. */
    @Test
    fun crashFileMovedIntoLogs() {
        val temp = Files.createTempDirectory("dna-tmp").toFile()
        val logs = Files.createTempDirectory("dna-logs").toFile()
        val old = System.getProperty("java.io.tmpdir")
        try {
            System.setProperty("java.io.tmpdir", temp.path)
            File(temp, "hs_err_pid4711.log").writeText("#\n# A fatal error has been detected\n# Problematic frame:\n# C  [libvlc.dll+0x1234]\n")
            File(temp, "anderes.log").writeText("x")
            Log.collectCrashFiles(logs)
            val moved = logs.listFiles { f -> f.name.startsWith("absturz-") }.orEmpty()
            assertEquals(1, moved.size)
            assertTrue(moved[0].readSealed().contains("libvlc.dll"))
            assertTrue("Absturzmeldung lesbar", !moved[0].readText(Charsets.ISO_8859_1).contains("fatal error"))
            assertTrue(!File(temp, "hs_err_pid4711.log").exists())
            assertTrue(File(temp, "anderes.log").exists())
        } finally {
            System.setProperty("java.io.tmpdir", old)
            temp.deleteRecursively(); logs.deleteRecursively()
        }
    }

    /** Auf der Platte nur Verschlüsseltes, auch aus früheren Versionen; in der Zwischenablage weder Server noch Zugangsdaten. */
    @Test
    fun logIsUnreadableOnDiskAndNamesNobody() {
        val dir = Files.createTempDirectory("dna-log").toFile()
        val file = File(dir, "logs/dna-tv.log").apply { parentFile.mkdirs() }
        file.writeText("2026-12-01 INFO alte Zeile http://line.anbieter-x.tv/live/anna/geheim/1.ts\n")
        Redaction.name("line.anbieter-x.tv", "Anbieter 1")
        Log.init(dir)
        Log.warn("Failed to connect to line.anbieter-x.tv/198.51.100.4:80")
        val raw = file.readText()
        assertFalse(raw, listOf("alte Zeile", "anbieter", "Failed", "geheim").any { it in raw })
        val text = Log.text()
        assertTrue(text, text.contains("alte Zeile http://Anbieter 1/…") && text.contains("Failed to connect to Anbieter 1/IP"))
        assertFalse(text, listOf("anbieter-x", "198.51", "anna", "geheim").any { it in text })
        // Noch einmal gestartet: Es bleibt alles lesbar für die App und wird nicht doppelt verschlüsselt.
        Log.init(dir)
        assertTrue(Log.text().contains("alte Zeile"))
    }

    /** Beim Schließen ist alles Mitgeschriebene weg, und was danach noch kommt, legt nichts Neues an. */
    @Test
    fun closingLeavesNoLog() {
        val dir = Files.createTempDirectory("dna-log").toFile()
        Log.init(dir)
        Log.warn("etwas")
        val logs = File(dir, "logs")
        File(logs, "absturz-2026-12-01_10-00-00.log").writeText("x")
        File(logs, "eigene-notiz.txt").writeText("bleibt")
        assertTrue(File(logs, "dna-tv.log").exists())
        Log.wipe()
        Log.warn("danach")
        assertEquals(listOf("eigene-notiz.txt"), logs.list().orEmpty().toList())
        dir.deleteRecursively()
    }
}
