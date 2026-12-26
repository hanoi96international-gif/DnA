package de.ayutv.desktop.data

import com.sun.jna.Platform
import com.sun.jna.platform.win32.Crypt32Util
import com.sun.jna.platform.win32.WinCrypt
import de.ayutv.data.security.Seal
import de.ayutv.data.security.SealedFiles
import de.ayutv.data.security.SealedStore
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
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
    /** Zweite Fassung: Ist die erste beschädigt, wäre sonst alles andere unlesbar. */
    const val KEY_COPY = "$KEY_FILE.sicher"
    private val PURPOSE = "DnA-TV Daten v1".toByteArray()
    private const val TRIES = 5

    /** Der Schlüssel ist da, aber gerade nicht zu bekommen: Dann startet die App besser nicht, statt mit leeren Daten weiterzumachen. */
    class Unavailable(message: String, cause: Throwable?) : IOException(message, cause)

    /** Der Schutz von Windows. Außerhalb (Entwicklung, Tests) schützen nur die Dateirechte. */
    internal interface Protection {
        fun protect(key: ByteArray): ByteArray
        fun unprotect(data: ByteArray): ByteArray
    }

    private object Dpapi : Protection {
        override fun protect(key: ByteArray): ByteArray =
            if (Platform.isWindows()) Crypt32Util.cryptProtectData(key, PURPOSE, WinCrypt.CRYPTPROTECT_UI_FORBIDDEN, "DnA-TV", null) else key

        override fun unprotect(data: ByteArray): ByteArray =
            if (Platform.isWindows()) Crypt32Util.cryptUnprotectData(data, PURPOSE, WinCrypt.CRYPTPROTECT_UI_FORBIDDEN, null) else data
    }

    /** Als Erstes beim Start: Schlüssel holen (oder anlegen) und lesbare Dateien früherer Versionen verschlüsseln. */
    @Throws(Unavailable::class)
    fun install(dir: File) = install(dir, Dpapi, 600)

    internal fun install(dir: File, windows: Protection, pauseMs: Long) {
        dir.mkdirs()
        val file = File(dir, KEY_FILE)
        val copy = File(dir, KEY_COPY)
        val old = existing(listOf(file, copy), windows, pauseMs)
        val files = SealedFiles(Seal(old ?: fresh(file, copy, windows)))
        SealedStore.provider = { files }
        if (old == null) dropLost(dir, files)
        protectLeftovers(dir, files)
    }

    /**
     * Der gespeicherte Schlüssel; null, wenn es keinen gibt oder ihn dieses Konto nie wieder öffnen kann (PC zurückgesetzt, Ordner von
     * einem anderen PC). Kurz nach dem Anmelden oder während ein Virenscanner die Datei hält, klappt es manchmal erst beim nächsten Versuch.
     */
    private fun existing(places: List<File>, windows: Protection, pauseMs: Long): ByteArray? {
        if (places.none { it.isFile }) return null
        var locked: IOException? = null
        repeat(TRIES) { n ->
            if (n > 0) Thread.sleep(pauseMs)
            locked = null
            for (place in places) {
                val sealed = try {
                    if (place.isFile) place.readBytes() else continue
                } catch (e: IOException) {
                    locked = e
                    continue
                }
                val key = attempt { windows.unprotect(sealed) }.getOrNull()?.takeIf { it.size == 32 } ?: continue
                for (other in places) if (other != place && !(attempt { other.readBytes() }.getOrNull()?.contentEquals(sealed) ?: false)) attempt { store(other, sealed) }
                return key
            }
        }
        locked?.let { throw Unavailable("Ein anderes Programm hält die Datei mit dem Schlüssel fest. Bitte den PC neu starten und DnA-TV noch einmal öffnen.", it) }
        return null
    }

    private fun fresh(file: File, copy: File, windows: Protection): ByteArray {
        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        // Geht auch ein neuer nicht hin und zurück, ist nicht der alte verloren, sondern der Schutz von Windows gestört: nichts anfassen.
        val sealed = attempt { windows.protect(key).also { check(windows.unprotect(it).contentEquals(key)) } }
            .getOrElse { throw Unavailable("Der Schutz von Windows (DPAPI) antwortet nicht. Bitte den PC neu starten und DnA-TV noch einmal öffnen.", it) }
        try {
            if (file.isFile) Files.move(file.toPath(), File(file.path + ".unlesbar").toPath(), StandardCopyOption.REPLACE_EXISTING)
            store(file, sealed)
        } catch (e: IOException) {
            throw Unavailable("Der Speicher ist voll, oder der Ordner ${file.parent} lässt sich nicht beschreiben.", e)
        }
        attempt { store(copy, sealed) }
        return key
    }

    /** Auch was kein gewöhnlicher Fehler ist (die Brücke zu Windows lässt sich nicht laden), beendet den Start nicht wortlos. */
    private inline fun <T> attempt(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: Exception) {
        Result.failure(e)
    } catch (e: LinkageError) {
        Result.failure(e)
    }

    private fun store(file: File, data: ByteArray) {
        val temp = File(file.path + ".neu")
        FileOutputStream(temp).use { it.write(data); it.fd.sync() }
        if (!Platform.isWindows()) runCatching { Files.setPosixFilePermissions(temp.toPath(), PosixFilePermissions.fromString("rw-------")) }
        Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    /** Neuer Schlüssel: Was noch mit einem früheren verschlüsselt daliegt, kann niemand mehr lesen. Die Kopien der Einstellungen bleiben liegen. */
    private fun dropLost(dir: File, files: SealedFiles) {
        for (name in listOf("subtitles", "logs")) for (file in File(dir, name).listFiles().orEmpty()) files.dropIfLost(file)
    }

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
