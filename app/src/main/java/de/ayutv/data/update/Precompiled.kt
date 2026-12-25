package de.ayutv.data.update

import android.content.Context
import android.os.Build
import java.io.File
import java.io.RandomAccessFile

/**
 * Ist die App auf Android 9–11 (Fire TV) schon in schnellen Maschinencode übersetzt? Für den Kurzbericht.
 *
 * Diese Geräte übersetzen Apps ohne Store im Ruhezustand; bis dahin laufen die Menüs im langsameren Modus. Android sagt der App dort
 * nicht, wie weit es ist, deshalb liest sie es aus der übersetzten Datei.
 */
object Precompiled {
    /** Nur auf diesen Android-Versionen muss die App selbst nachsehen. */
    val supported: Boolean get() = Build.VERSION.SDK_INT in Build.VERSION_CODES.P..Build.VERSION_CODES.R

    /** Für den Kurzbericht: ob und wobei diese Fassung übersetzt wurde; null = nicht feststellbar. */
    fun status(context: Context): String? = read(context)?.let { (filter, reason) ->
        describe(filter, reason) + when {
            // Wichtig beim Lesen der Messwerte: Dieser Prozess läuft noch mit dem langsamen Code.
            isTranslated(filter, reason) -> when {
                !SelfCompile.fresh -> ""
                SelfCompile.endsItself(context) -> ", gilt nach dem nächsten Verlassen der App"
                else -> ", gilt nach dem nächsten Neustart der App"
            }
            else -> SelfCompile.refusal(context)?.let { ", selbst angefragt: „$it“" }.orEmpty()
        }
    }

    /** Läuft die App schon übersetzt? null = nicht feststellbar. Liest eine Datei: nicht im Hauptthread. */
    fun translated(context: Context): Boolean? =
        if (!supported) null else runCatching { read(context) }.getOrNull()?.let { (filter, reason) -> isTranslated(filter, reason) }

    private fun read(context: Context): Pair<String, String?>? {
        val dir = File(context.applicationInfo.sourceDir ?: return null).parentFile ?: return null
        // Der Ordner lässt sich nicht auflisten, die Dateien darin aber lesen: die möglichen Namen durchprobieren.
        val odex = listOf("arm", "arm64", "x86", "x86_64").map { File(dir, "oat/$it/base.odex") }.firstOrNull { it.canRead() }
            ?: return null
        val head = RandomAccessFile(odex, "r").use { file ->
            ByteArray(minOf(file.length(), HEAD_BYTES).toInt()).also { file.readFully(it) }
        }
        val filter = value(head, "compiler-filter") ?: return null
        return filter to value(head, "compilation-reason")
    }

    /**
     * Gewöhnlich installiert („install“) heißt der Modus schon „speed-profile“, ein Profil gibt es da aber noch nicht: Übersetzt ist
     * dann nichts (nachgesehen auf Android 11: 0,6 MB für 37 MB Programmcode). Bis 0.74.5 stand im Kurzbericht trotzdem „ja“.
     */
    fun isTranslated(filter: String, reason: String?): Boolean =
        filter !in setOf("assume-verified", "extract", "verify", "quicken") && !(filter == "speed-profile" && reason == "install")

    fun describe(filter: String, reason: String?): String = when {
        !isTranslated(filter, reason) ->
            "noch nicht – passiert von selbst, wenn die App eine Weile nicht benutzt wird ($filter)"
        else -> "ja, " + when (reason) {
            "install-dm" -> "beim Update"
            "bg-dexopt" -> "im Ruhezustand"
            // So nennt Android 11 eine Übersetzung auf Anfrage (siehe [SelfCompile]).
            "unknown", "cmdline" -> "von der App selbst angestoßen"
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

    private const val HEAD_BYTES = 256L * 1024
}
