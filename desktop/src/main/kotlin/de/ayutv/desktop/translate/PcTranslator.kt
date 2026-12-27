package de.ayutv.desktop.translate

import de.ayutv.data.Languages
import de.ayutv.data.repo.Translator
import de.ayutv.data.translate.GrayImage
import de.ayutv.data.translate.KernMtModel
import de.ayutv.data.translate.KernRecognizer
import de.ayutv.data.translate.MtModels
import de.ayutv.data.translate.OcrFiles
import de.ayutv.data.translate.OcrReader
import de.ayutv.data.translate.Recognizer
import de.ayutv.data.translate.TranslationModel
import de.ayutv.desktop.Log
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors

/** Ein Thread mit wenig Vorrang (Bild und Ton gehen vor) und großem Stapel für die Rechenkerne. Die Helfer der Rechenkerne erben den Vorrang. */
private fun worker(name: String): ExecutorCoroutineDispatcher = Executors.newSingleThreadExecutor { runnable ->
    Thread(null, runnable, name, 16L * 1024 * 1024).apply {
        isDaemon = true
        priority = Thread.NORM_PRIORITY - 2
    }
}.asCoroutineDispatcher()

/** Die Hälfte der Kerne: genug für eine Zeile in Sekundenbruchteilen, ohne dem Bild etwas wegzunehmen. */
private val THREADS = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 6)

/**
 * Dateien eines Modells, das sich nicht laden ließ, wegwerfen. Windows löscht keine Datei, die noch eingeblendet ist – dann vormerken,
 * damit sie beim nächsten Mal nicht für vollständig gilt.
 */
private const val BROKEN = "defekt"
private fun discard(folder: File) {
    if (!folder.deleteRecursively()) runCatching { File(folder, BROKEN).writeText("") }
}

private fun clean(folder: File) {
    if (!File(folder, BROKEN).exists()) return
    if (!folder.deleteRecursively()) throw IOException("Beschädigte Dateien des Übersetzers lassen sich erst nach einem Neustart von DnA-TV ersetzen")
}

/**
 * Übersetzung direkt auf dem PC mit OPUS-MT (Universität Helsinki, Lizenz CC BY 4.0), wie auf dem Fire TV: kein Konto, kein
 * Schlüssel, keine Zeichengrenze, nach dem ersten Laden auch ohne Internet. Je Sprachrichtung wird einmal ein Modell geladen (rund
 * 110 MB, siehe [MtModels]); gerechnet wird mit dem DnA-Rechenkern (reines Kotlin, keine zusätzliche Bibliothek).
 */
class PcTranslator(private val dir: File, private val http: OkHttpClient) : Translator {
    override val name = "DnA-Übersetzer (auf dem PC)"

    /** Was gerade geladen wird (für die Anzeige), null = nichts. */
    @Volatile var onProgress: (String?) -> Unit = {}

    /** Höchstens zwei gleichzeitig (Brücke über Englisch). Nur auf [thread] angefasst. */
    private val loaded = LinkedHashMap<String, TranslationModel>()
    private val thread = worker("dna-translate")

    override fun supports(language: String): Boolean = MtModels.route("en", language.take(2).lowercase()) != null

    override suspend fun translate(texts: List<String>, target: String): List<String> = translate(texts, target, null)

    override suspend fun translate(texts: List<String>, target: String, source: String?): List<String> = withContext(thread) {
        val to = Languages.normalize(target) ?: target.take(2).lowercase()
        // Unbekannte Vorlage: Untertitel sind fast immer Englisch.
        val from = Languages.normalize(source) ?: Languages.guess(texts) ?: "en"
        val hops = MtModels.route(from, to) ?: throw IOException("${Languages.label(from)} → ${Languages.label(to)} geht auf dem PC nicht, nur mit DeepL")
        if (hops.isEmpty()) return@withContext texts
        val models = hops.map { it to model(it.pair) }
        texts.map { text ->
            ensureActive()
            MtModels.translateCue(text) { sentence ->
                models.fold(sentence) { current, (hop, model) -> model.translate(current, hop.token?.let(model.tokenizer::id)).ifBlank { current } }
            }
        }
    }

    private fun model(pair: String): TranslationModel {
        loaded.remove(pair)?.let { model ->
            loaded[pair] = model
            return model
        }
        val folder = File(dir, pair)
        clean(folder)
        if (!installed(folder)) download(pair, folder)
        // Gebraucht: Beim Aufräumen fliegen nur Modelle, die lange niemand benutzt hat.
        de.ayutv.desktop.data.StorageCleaner.touch(folder)
        while (loaded.size >= 2) loaded.remove(loaded.keys.first())?.close()
        val started = System.nanoTime()
        val model = try {
            KernMtModel(folder, THREADS)
        } catch (e: Exception) {
            discard(folder)
            throw IOException("Übersetzungsmodell defekt, wird neu geladen: ${e.message}", e)
        }
        Log.info("Übersetzer ${MtModels.describe(pair)} gestartet (${(System.nanoTime() - started) / 1_000_000} ms, $THREADS Threads)")
        loaded[pair] = model
        return model
    }

    private fun installed(folder: File) = MtModels.FILES.keys.all { File(folder, it).length() > 0 } && !File(folder, BROKEN).exists()

    private fun download(pair: String, folder: File) {
        folder.mkdirs()
        if (folder.usableSpace < MtModels.MIN_FREE_BYTES) throw IOException("Zu wenig Platz für das Übersetzungsmodell (etwa 120 MB nötig)")
        val label = MtModels.describe(pair)
        var done = 0L
        var percent = -1
        fun report() {
            val now = (done * 100 / MtModels.TOTAL_BYTES_ESTIMATE).toInt().coerceAtMost(99)
            if (now == percent) return
            percent = now
            onProgress("Übersetzer $label wird geladen: $now % (einmalig etwa ${MtModels.TOTAL_BYTES_ESTIMATE / 1_000_000} MB)")
        }
        try {
            report()
            for (local in MtModels.FILES.keys) {
                if (File(folder, local).length() > 0) continue
                MtModels.fetch(http, MtModels.url(pair, local), File(folder, local)) { n -> done += n; report() }
            }
        } finally {
            onProgress(null)
        }
        Log.info("Übersetzer $label geladen: ${bytes(folder) / 1_000_000} MB")
    }

    private fun bytes(folder: File): Long = folder.walk().filter { it.isFile }.sumOf { it.length() }

    /** Geladene Sprachrichtungen („Englisch → Deutsch“) und ihr Platz auf der Festplatte. */
    fun installedModels(): List<String> = dir.listFiles().orEmpty().filter { it.isDirectory && installed(it) }.map { MtModels.describe(it.name) }.sorted()
    fun installedBytes(): Long = bytes(dir)

    /** Modelle löschen. false: Windows hält noch eine Datei fest (gerade benutzt), dann erst nach einem Neustart. */
    suspend fun deleteAll(): Boolean = withContext(thread) {
        free()
        // Eingeblendete Dateien gibt Java erst frei, wenn aufgeräumt wird.
        System.gc()
        dir.deleteRecursively() || !dir.exists()
    }

    /** Speicher freigeben (Wiedergabe beendet); die Dateien bleiben. */
    suspend fun release() = withContext(thread) { free() }

    private fun free() {
        loaded.values.forEach { it.close() }
        loaded.clear()
    }
}

/** Texterkennung für Bild-Untertitel (Blu-ray, DVB) auf dem PC, dieselbe wie auf dem Fire TV ([OcrReader]). Einmalig 8 MB. */
class PcOcr(private val dir: File, private val http: OkHttpClient) {
    @Volatile var onProgress: (String?) -> Unit = {}

    private var recognizer: Recognizer? = null
    private var reader: OcrReader? = null
    private val thread = worker("dna-ocr")

    /** Text einer Einblendung, Zeilen durch Zeilenumbruch getrennt („“ = nichts erkannt). */
    suspend fun recognize(image: GrayImage): String = withContext(thread) { reader().read(image) }

    private fun reader(): OcrReader {
        reader?.let { return it }
        clean(dir)
        if (!OcrFiles.installed(dir)) try {
            onProgress("Texterkennung für Bild-Untertitel wird geladen (einmalig etwa 8 MB) …")
            OcrFiles.download(http, dir)
        } finally {
            onProgress(null)
        }
        return try {
            val model = KernRecognizer(File(dir, OcrFiles.MODEL), THREADS)
            recognizer = model
            OcrReader(model, OcrFiles.alphabet(dir)).also { reader = it }
        } catch (e: Exception) {
            discard(dir)
            throw IOException("Texterkennung defekt, wird neu geladen: ${e.message}", e)
        }
    }

    suspend fun release() = withContext(thread) {
        recognizer?.close()
        recognizer = null
        reader = null
    }
}
