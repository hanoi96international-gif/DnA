package de.ayutv.desktop

import de.ayutv.data.Redaction
import de.ayutv.data.security.Seal
import de.ayutv.data.security.SealedStore
import de.ayutv.data.security.readSealed
import de.ayutv.data.security.writeSealed
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * Protokoll im Datenordner (`%APPDATA%\DnA-TV\logs\dna-tv.log`): Start, Fehler, Abstürze, Stream-Probleme.
 * Wird bei 2 MB umbenannt (eine ältere Datei bleibt). Jede Zeile ist verschlüsselt, und auch darin stehen weder Adressen noch
 * Zugangsdaten ([Redaction]). Lesbar bekommt man es nur in der App (Einstellungen → „Protokoll kopieren“).
 */
object Log {
    private const val MAX_BYTES = 2_000_000L
    private val TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")
    @Volatile private var file: File? = null

    val current: File? get() = file

    fun init(dataDir: File) {
        val dir = File(dataDir, "logs").apply { mkdirs() }
        val target = File(dir, "dna-tv.log")
        if (target.length() > MAX_BYTES) {
            val old = File(dir, "dna-tv.1.log")
            old.delete()
            target.renameTo(old)
        }
        // Protokolle früherer Versionen waren lesbar.
        for (name in listOf("dna-tv.log", "dna-tv.1.log")) runCatching { protect(File(dir, name)) }
        file = File(dir, "dna-tv.log")
        Thread.setDefaultUncaughtExceptionHandler { thread, error -> error("Absturz in ${thread.name}", error) }
        info("Start ${System.getProperty("os.name")} ${System.getProperty("os.version")}, Java ${Runtime.version().feature()}")
        runCatching { collectCrashFiles(dir) }
    }

    /**
     * Harte Abstürze (Java selbst oder VLC) landen nicht im Protokoll, sondern als „hs_err_pid….log“ im Temp- oder
     * Programmordner. Beim nächsten Start in den Protokollordner holen (höchstens die letzten 3), damit sie im
     * Fehlerbericht mitkommen.
     */
    fun collectCrashFiles(dir: File, now: Long = System.currentTimeMillis()) {
        val places = listOfNotNull(System.getProperty("java.io.tmpdir"), System.getProperty("user.dir")).map(::File)
        val found = places.flatMap { place -> place.listFiles { f -> f.isFile && f.name.startsWith("hs_err_pid") && f.name.endsWith(".log") }.orEmpty().toList() }
            .filter { now - it.lastModified() < 14 * 24 * 3_600_000L }
        for (crash in found) {
            val name = "absturz-" + java.time.Instant.ofEpochMilli(crash.lastModified()).atZone(java.time.ZoneId.systemDefault())
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")) + ".log"
            val target = File(dir, name)
            // Darin stehen auch Umgebung und Benutzername des PCs: verschlüsselt und ohne Kennungen aufheben, das Original löschen.
            val text = runCatching { crash.readText() }.getOrNull() ?: continue
            if (runCatching { target.writeSealed(redact(text)); crash.delete() }.isSuccess) {
                // Erste Zeilen sagen, wo es passiert ist (z. B. „libvlc.dll“).
                val where = text.lineSequence().firstOrNull { "Problematic frame" in it || it.startsWith("# C ") || it.startsWith("# j ") }
                warn("Programmabsturz beim letzten Mal (${target.name})${where?.let { ": " + it.removePrefix("#").trim() } ?: ""}")
            }
        }
        dir.listFiles { f -> f.name.startsWith("absturz-") }.orEmpty().sortedByDescending { it.name }.drop(3).forEach { it.delete() }
    }

    fun info(message: String) = write("INFO", message, null)
    fun warn(message: String, error: Throwable? = null) = write("WARN", message, error)
    fun error(message: String, error: Throwable? = null) = write("FEHLER", message, error)

    @Synchronized
    private fun write(level: String, message: String, error: Throwable?) {
        val target = file ?: return
        val line = buildString {
            append(LocalDateTime.now().format(TIME)).append(' ').append(level).append(' ').append(redact(message))
            if (error != null) {
                append('\n')
                val trace = StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString()
                append(redact(trace.lines().take(40).joinToString("\n")))
            }
            append('\n')
        }
        runCatching { target.appendText(seal(line)) }
    }

    private const val NAME = "protokoll"
    private fun seal(text: String): String =
        java.util.Base64.getEncoder().encodeToString(SealedStore.files.seal.seal(NAME, text.toByteArray())) + "\n"

    /** Lesbare Zeilen einer früheren Version verschlüsseln. Zeilen, deren Schlüssel verloren ging, entfallen. */
    private fun protect(log: File) {
        if (!log.isFile) return
        val lines = log.readLines()
        if (lines.none { it.isNotEmpty() && open(it) == null }) return
        val sealed = StringBuilder()
        val plain = StringBuilder()
        for (line in lines) {
            if (open(line) == null) {
                if (!isLost(line)) plain.append(redact(line)).append('\n')
            } else {
                if (plain.isNotEmpty()) sealed.append(seal(plain.toString()))
                plain.setLength(0)
                sealed.append(line).append('\n')
            }
        }
        if (plain.isNotEmpty()) sealed.append(seal(plain.toString()))
        log.writeText(sealed.toString())
    }

    private fun raw(line: String): ByteArray? = runCatching { java.util.Base64.getDecoder().decode(line.trim()) }.getOrNull()

    private fun open(line: String): String? = raw(line)?.let { SealedStore.files.seal.open(NAME, it) }?.toString(Charsets.UTF_8)

    /** Verschlüsselt, aber nicht mit dem jetzigen Schlüssel. */
    private fun isLost(line: String): Boolean = raw(line)?.let { Seal.isSealed(it) && SealedStore.files.seal.open(NAME, it) == null } ?: false

    /** Das Protokoll zum Weitergeben: die letzten [max] Zeilen, dazu der letzte harte Absturz (Anfang). */
    @Synchronized
    fun text(max: Int = 1_500): String {
        val log = file ?: return ""
        val lines = listOf(File(log.parentFile, "dna-tv.1.log"), log).filter { it.isFile }
            .flatMap { f -> runCatching { f.readLines() }.getOrDefault(emptyList()) }.mapNotNull(::open).flatMap { it.trimEnd().lines() }
        val crash = log.parentFile.listFiles { f -> f.name.startsWith("absturz-") }.orEmpty().maxByOrNull { it.name }
            ?.let { f -> runCatching { "\n== ${f.name} ==\n" + f.readSealed().lines().take(60).joinToString("\n") }.getOrNull() }.orEmpty()
        return redact(lines.takeLast(max).joinToString("\n") + crash)
    }

    /** Beim Schließen: alles weg, was die App mitgeschrieben hat. Was danach noch käme (Threads, die gerade enden), schreibt nichts mehr. */
    @Synchronized
    fun wipe() {
        val dir = file?.parentFile ?: return
        file = null
        dir.listFiles().orEmpty().filter { it.isFile && (it.name.startsWith("dna-tv") || it.name.startsWith("absturz-")) }.forEach { it.delete() }
    }

    /** Ohne Adressen, Zugangsdaten und den Namen des Windows-Kontos (steht in jedem Pfad). */
    fun redact(text: String): String {
        val account = System.getProperty("user.name").orEmpty()
        val clean = Redaction.apply(text)
        return if (account.length < 3) clean else clean.replace(Regex("""(?i)([\\/](?:Users|home)[\\/])${Regex.escape(account)}"""), "$1…")
    }
}
