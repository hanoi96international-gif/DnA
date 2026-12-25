package de.ayutv.desktop.data

import com.sun.jna.Platform
import com.sun.jna.platform.win32.Crypt32Util
import com.sun.jna.platform.win32.WinCrypt
import de.ayutv.data.security.Seal
import de.ayutv.data.security.SealedFiles
import de.ayutv.data.security.SealedStore
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom

/**
 * Alles, was die Windows-App ablegt (Playlists mit Zugangsdaten, Proxy, Schlüssel, Favoriten, Verlauf, Sender, TV-Guide,
 * Untertitel, Protokoll), ist mit AES-256-GCM verschlüsselt. Den Schlüssel dazu versiegelt Windows selbst mit dem Konto des
 * Nutzers (DPAPI): Eine kopierte Datei, eine ausgebaute Festplatte oder ein anderes Konto am selben PC nützt nichts.
 */
object WindowsVault {
    const val KEY_FILE = "schluessel.dna"
    private val PURPOSE = "DnA-TV Daten v1".toByteArray()

    /** Als Erstes beim Start: Schlüssel holen (oder anlegen) und lesbare Dateien früherer Versionen verschlüsseln. */
    fun install(dir: File) {
        dir.mkdirs()
        val files = SealedFiles(Seal(root(File(dir, KEY_FILE))))
        SealedStore.provider = { files }
        protectLeftovers(dir, files)
    }

    private fun root(file: File): ByteArray {
        if (file.isFile) {
            val key = runCatching { unprotect(file.readBytes()) }.getOrNull()?.takeIf { it.size == 32 }
            if (key != null) return key
            // Mit diesem Konto nicht mehr zu öffnen (PC zurückgesetzt, Ordner von einem anderen PC): Auch die Daten sind es nicht.
            runCatching { Files.move(file.toPath(), File(file.path + ".unlesbar").toPath(), StandardCopyOption.REPLACE_EXISTING) }
        }
        val fresh = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val temp = File(file.path + ".neu")
        FileOutputStream(temp).use { it.write(protect(fresh)); it.fd.sync() }
        if (!Platform.isWindows()) runCatching { Files.setPosixFilePermissions(temp.toPath(), PosixFilePermissions.fromString("rw-------")) }
        Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        return fresh
    }

    // Außerhalb von Windows (Entwicklung, Tests) schützen nur die Dateirechte.
    private fun protect(key: ByteArray): ByteArray =
        if (Platform.isWindows()) Crypt32Util.cryptProtectData(key, PURPOSE, WinCrypt.CRYPTPROTECT_UI_FORBIDDEN, "DnA-TV", null) else key

    private fun unprotect(data: ByteArray): ByteArray =
        if (Platform.isWindows()) Crypt32Util.cryptUnprotectData(data, PURPOSE, WinCrypt.CRYPTPROTECT_UI_FORBIDDEN, null) else data

    /**
     * Dateien früherer Versionen lagen offen da, auch die Kopien daneben („.sicher“, „.defekt“, „.tmp“). Jede wird an Ort und
     * Stelle durch die verschlüsselte Fassung ersetzt; die lesbare gibt es danach nicht mehr.
     */
    internal fun protectLeftovers(dir: File, files: SealedFiles) {
        for (file in dir.listFiles().orEmpty()) {
            if (!file.isFile || file.name.startsWith(KEY_FILE)) continue
            // Abgebrochenes Schreiben: Rest ohne Wert.
            if (file.name.endsWith(".neu")) { file.delete(); continue }
            runCatching {
                val raw = file.readBytes()
                if (raw.isNotEmpty() && !Seal.isSealed(raw)) replace(file, files.seal.seal(logicalName(file.name), raw))
            }
        }
        files.hideNames(File(dir, "subtitles"))
        val logs = File(dir, "logs")
        for (file in logs.listFiles().orEmpty()) if (file.isFile && file.name.startsWith("absturz-")) runCatching { files.protect(file) }
    }

    /** Kopien gehören zur Datei, von der sie stammen: „user.json.sicher“ → „user.json“. */
    fun logicalName(name: String): String = name.removeSuffix(".tmp").removeSuffix(".sicher").removeSuffix(".defekt")

    private fun replace(file: File, data: ByteArray) {
        val at = file.lastModified()
        val fresh = File(file.path + ".neu")
        FileOutputStream(fresh).use { it.write(data); it.fd.sync() }
        // Das Alter entscheidet, welche von zwei Fassungen gilt.
        fresh.setLastModified(at)
        Files.move(fresh.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }
}
