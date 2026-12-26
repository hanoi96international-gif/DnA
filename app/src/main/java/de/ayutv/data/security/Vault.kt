package de.ayutv.data.security

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import de.ayutv.Log
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Tresor der App: Dateien, Merkwerte und Einstellungen liegen nur verschlüsselt auf dem Gerät (AES-256-GCM). Der Hauptschlüssel
 * ([DatabaseKey]) ist mit dem Android-Keystore versiegelt; wer den Speicher ausliest oder kopiert, sieht nur Zufallszeichen.
 */
object Vault {
    private const val TAG = "AyuVault"

    @Volatile private var context: Context? = null
    @Volatile private var opened: Seal? = null
    private val prefs = ConcurrentHashMap<String, SecurePrefs>()

    /** Vor allem anderen beim Start (jeder Prozess). Der Schlüssel wird erst beim ersten Gebrauch geholt. */
    fun install(context: Context) {
        this.context = context.applicationContext ?: context
        SealedStore.provider = { SealedFiles(seal) }
    }

    private val seal: Seal
        get() = opened ?: synchronized(this) {
            opened ?: run {
                val c = context ?: error("Vault.install fehlt")
                Seal(DatabaseKey.obtain(c, create = isMainProcess(c)).key).also { opened = it }
            }
        }

    /** Ist der Schlüssel da? false: Der Schlüsselspeicher des Geräts antwortet nicht. Dann nichts lesen und vor allem nichts schreiben. */
    fun ready(): Boolean = try {
        seal
        true
    } catch (e: DatabaseKey.Silent) {
        Log.w(TAG, "Schlüsselspeicher stumm", e)
        false
    }

    val files: SealedFiles get() = SealedStore.files

    fun keyFor(purpose: String): ByteArray = seal.keyFor(purpose)

    internal fun sealFor(context: Context): Seal {
        if (this.context == null) install(context)
        return seal
    }

    /** Verschlüsselter Ersatz für `getSharedPreferences`: je Name genau einer. Alte, lesbare Werte zieht er beim ersten Öffnen um. */
    fun prefs(context: Context, name: String): SharedPreferences = prefs.getOrPut(name) {
        synchronized(prefs) {
            prefs[name] ?: run {
                if (this.context == null) install(context)
                val app = this.context!!
                SecurePrefs(File(File(app.filesDir, "prefs"), name), files, old = {
                    if (File(app.dataDir(), "shared_prefs/$name.xml").isFile) app.getSharedPreferences(name, Context.MODE_PRIVATE).all else null
                }, forget = {
                    runCatching {
                        // Erst leeren: Löschen allein ließe die Werte im Speicher dieses Prozesses stehen.
                        app.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
                        app.deleteSharedPreferences(name)
                    }.onFailure { Log.w(TAG, "Alte Werte $name", it) }
                })
            }
        }
    }

    /** Alles Geschriebene liegt auf dem Speicher (vor dem Beenden des eigenen Prozesses aufrufen). */
    fun flush() = prefs.values.forEach { it.flush() }

    /**
     * Alles, was ältere Versionen lesbar abgelegt haben, verschlüsseln oder löschen. Einmal nach dem Update nötig, danach findet es
     * nichts mehr. Nicht im Hauptthread. [started]: Beginn dieses Prozesses – was älter ist, benutzt niemand mehr.
     */
    fun protectLeftovers(context: Context, started: Long) {
        val old = File(context.dataDir(), "shared_prefs").listFiles().orEmpty().map { it.name.removeSuffix(".xml") }
        for (name in old) if (name in OWN_PREFS || OWN_PREFIXES.any(name::startsWith)) prefs(context, name).all
        val own = OWN_FILES.map { File(context.filesDir, it) } +
            File(context.filesDir, "profiles").listFiles().orEmpty() + File(context.cacheDir, "epg-status").listFiles().orEmpty()
        var done = 0
        for (file in own) {
            if (!file.isFile) continue
            // Halb Geschriebenes von früher: Das Ganze liegt daneben.
            if (HALF.any { file.name.endsWith(it) }) {
                if (file.lastModified() < started) file.delete()
                continue
            }
            runCatching { if (files.protect(file)) done++ }.onFailure { Log.w(TAG, "Verschlüsseln von ${file.name}", it) }
        }
        // Reste abgebrochener Downloads und der Live-Pause eines beendeten Players, Bilder früherer Versionen: weg damit.
        for (name in listOf("import", "timeshift")) {
            for (file in File(context.cacheDir, name).listFiles().orEmpty()) if (file.lastModified() < started) file.deleteRecursively()
        }
        for (name in listOf("images", "playback_beacon.txt.tmp")) {
            File(context.cacheDir, name).deleteRecursively()
            File(context.filesDir, name).deleteRecursively()
        }
        // Beiseitegelegte Datenbank einer Version, die sie noch gar nicht verschlüsselte.
        val shelved = shelvedDatabases(context)
        if (shelved.any(::isPlainDatabase)) shelved.forEach { it.delete() }
        // Nutzungsdaten, die der Baustein für Chromecast in früheren Versionen für Google gesammelt hat.
        context.deleteDatabase("com.google.android.datatransport.events")
        if (done > 0) Log.i(TAG, "$done Dateien verschlüsselt")
    }

    /**
     * Ging der Schlüssel verloren (Schlüsselspeicher des Geräts zurückgesetzt), ist alles mit ihm Verschlüsselte für immer unlesbar: löschen.
     * Sonst fehlten Untertitel und Logos, für die es noch eine alte Datei gibt, und alte Aufnahmen belegten den Speicher. Einmal je
     * Schlüssel, nicht im Hauptthread. [rest]: Bilder und Aufnahmen.
     */
    fun dropLost(context: Context, rest: () -> Unit) {
        val mark = File(context.filesDir, MARK)
        val id = keyFor("mark v1").take(8).joinToString("") { "%02x".format(it) }
        val before = runCatching { mark.readText() }.getOrNull()
        if (before == id) return
        val own = (FOLDERS.flatMap { File(context.filesDir, it).listFiles().orEmpty().toList() } + OWN_FILES.map { File(context.filesDir, it) } +
            File(context.filesDir, "recordings.dna") + File(context.cacheDir, "epg-status").listFiles().orEmpty()).filter { it.isFile }.sortedBy { it.lastModified() }
        var fine = 0
        var gone = 0
        for (file in own) {
            // Noch nie vermerkt (Update von einer früheren Version): Lassen sich die ältesten öffnen, gilt das für alle.
            if (before == null && gone == 0 && fine >= SAMPLE) break
            if (files.dropIfLost(file)) gone++ else fine++
        }
        if (before != null || gone > 0) {
            Log.w(TAG, "Schlüssel ging verloren: $gone Dateien waren nicht mehr zu lesen")
            shelvedDatabases(context).forEach { it.delete() }
            rest()
        }
        mark.writeText(id)
    }

    /** Eine beschädigte Datenbank, von der sich nichts retten ließ (siehe EncryptedOpenHelperFactory). */
    fun shelvedDatabases(context: Context): List<File> =
        File(context.dataDir(), "databases").listFiles().orEmpty().filter { ".unlesbar" in it.name }

    private fun isPlainDatabase(file: File): Boolean = runCatching {
        file.inputStream().use { input -> ByteArray(15).also { input.read(it) }.toString(Charsets.US_ASCII) == "SQLite format 3" }
    }.getOrDefault(false)

    /** Ein Satz für den Bericht: wo der Schlüssel liegt. */
    fun describe(): String = when {
        !DatabaseKey.sealed -> "verschlüsselt, der Schlüsselspeicher des Geräts arbeitet aber nicht (Schlüssel liegt ungeschützt)"
        Credentials.inHardware() -> "verschlüsselt (AES-256), Schlüssel in der Hardware des Geräts"
        else -> "verschlüsselt (AES-256), Schlüssel im Schlüsselspeicher des Systems"
    }

    private fun Context.dataDir(): File = File(applicationInfo.dataDir)

    private fun isMainProcess(context: Context): Boolean {
        val name = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) android.app.Application.getProcessName()
        else runCatching { File("/proc/self/cmdline").readText().trimEnd('\u0000') }.getOrDefault(context.packageName)
        return ':' !in name
    }

    /** Namen aller Merkwerte früherer Versionen (alles andere in shared_prefs gehört Bibliotheken). */
    private val OWN_PREFS = setOf(
        "crash_report", "ui_performance", "profiles", "translation_names", "intros", "channel_check", "embedded_prep", "pretranslate",
        "remote_client", "remote", "player_memory", "subtitle_source", "av_sync", "frame_rates", "channel_numbers", "account_limits",
        "epg_overrides", "epg_learned", "decoder_quarantine", "app_restart", "live_subtitle_variants", "cast", "lg_webos", "migrations",
        "self_compile", "update_trace", "deepl_usage", "opensubtitles_quota", "multiview", "decoder", "selftest",
    )
    private val OWN_PREFIXES = listOf("dna_decoders_")
    /** Eigene Dateien, die frühere Versionen lesbar geschrieben haben (Modelle und Merker des Übersetzers enthalten nichts vom Nutzer). */
    private val OWN_FILES = listOf(
        "last_crash.txt", "native_crash2.txt", "player_session.txt", "last_selftest.txt", "last_crash_report.txt", "decoder_hang.txt",
        "cast_session.txt", "watch_log.tsv", "playback_beacon.txt", "crests2.tsv", "channel_quality.tsv",
    )
    private val HALF = listOf(".neu", ".tmp", ".part")
    /** Ordner, in denen nur Dateien aus [SealedFiles] liegen. */
    private val FOLDERS = listOf("prefs", "profiles", "subtitles", "subtitle-lines", "embedded-lines")
    /** Kennzeichen des Schlüssels, mit dem hier zuletzt geschrieben wurde (verrät nichts über ihn). */
    private const val MARK = "key.id"
    private const val SAMPLE = 20
}

/** Verschlüsselte Merkwerte (siehe [Vault.prefs]). */
fun Context.securePrefs(name: String): SharedPreferences = Vault.prefs(this, name)
