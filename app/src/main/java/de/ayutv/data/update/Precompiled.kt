package de.ayutv.data.update

import android.content.Context
import android.os.Build
import java.io.File
import java.io.RandomAccessFile
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Übersetzung der App in schnellen Maschinencode auf Android 9–11 (Fire TV).
 *
 * Diese Geräte übersetzen Apps ohne Store erst nachts im Ruhezustand – nach jedem Update liefen die Menüs bis dahin im
 * langsamen Modus (Kurzbericht 23.12.: jedes zweite Menübild zu spät, eine halbe Stunde nach dem Update). Liegt neben der APK
 * eine „base.dm“ mit dem Profil der App, übersetzt Android gleich beim Installieren.
 */
object Precompiled {
    /** Nur diese Android-Versionen brauchen es und lesen das Profil im Format der APK. */
    val supported: Boolean get() = Build.VERSION.SDK_INT in Build.VERSION_CODES.P..Build.VERSION_CODES.R

    /** Schreibt das Profil aus der [apk] als „base.dm“ nach [target]; false = die APK bringt kein passendes mit. */
    fun writeProfile(apk: File, target: File): Boolean {
        val profile = ZipFile(apk).use { zip ->
            val entry = zip.getEntry("assets/dexopt/baseline.prof") ?: return false
            zip.getInputStream(entry).use { it.readBytes() }
        }
        if (profile.size <= FORMAT_P.size || !profile.copyOf(FORMAT_P.size).contentEquals(FORMAT_P)) return false
        ZipOutputStream(target.outputStream().buffered()).use { out ->
            out.putNextEntry(ZipEntry("primary.prof"))
            out.write(profile)
            out.closeEntry()
        }
        return true
    }

    /** Für den Kurzbericht: ob und wobei diese Fassung übersetzt wurde; null = nicht feststellbar. */
    fun status(context: Context): String? {
        val dir = File(context.applicationInfo.sourceDir ?: return null).parentFile ?: return null
        // Der Ordner lässt sich nicht auflisten, die Dateien darin aber lesen: die möglichen Namen durchprobieren.
        val odex = listOf("arm", "arm64", "x86", "x86_64").map { File(dir, "oat/$it/base.odex") }.firstOrNull { it.canRead() }
            ?: return null
        val head = RandomAccessFile(odex, "r").use { file ->
            ByteArray(minOf(file.length(), HEAD_BYTES).toInt()).also { file.readFully(it) }
        }
        val filter = value(head, "compiler-filter") ?: return null
        return describe(filter, value(head, "compilation-reason"))
    }

    fun describe(filter: String, reason: String?): String = when {
        filter in setOf("assume-verified", "extract", "verify", "quicken") ->
            "noch nicht – das System übersetzt einmal am Tag, wenn das Gerät eine Weile ruht ($filter)"
        else -> "ja, " + when (reason) {
            "install-dm" -> "beim Update"
            "bg-dexopt" -> "im Ruhezustand"
            null -> "wann unbekannt"
            else -> reason
        } + " ($filter)"
    }

    /** Wert zu [key] im Kopf einer übersetzten Datei: dort stehen Schlüssel und Werte hintereinander, je mit einer Null am Ende. */
    fun value(head: ByteArray, key: String): String? {
        val wanted = ("\u0000$key\u0000").toByteArray(Charsets.ISO_8859_1)
        val at = (0..head.size - wanted.size).firstOrNull { i -> wanted.indices.all { head[i + it] == wanted[it] } } ?: return null
        val start = at + wanted.size
        val end = (start until minOf(head.size, start + 64)).firstOrNull { head[it].toInt() == 0 } ?: return null
        return String(head, start, end - start, Charsets.ISO_8859_1).takeIf { it.isNotEmpty() }
    }

    /** Kennung des Profil-Formats von Android 9–11: „pro“, Version 010. */
    private val FORMAT_P = byteArrayOf(0x70, 0x72, 0x6F, 0, 0x30, 0x31, 0x30, 0)
    private const val HEAD_BYTES = 256L * 1024
}
