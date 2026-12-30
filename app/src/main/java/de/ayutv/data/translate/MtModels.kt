package de.ayutv.data.translate

import de.ayutv.data.net.upTo
import de.ayutv.data.Languages
import de.ayutv.data.parse.Hid
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException

/**
 * Die Sprachmodelle des Übersetzers (OPUS-MT, Universität Helsinki, Lizenz CC BY 4.0): welche es gibt, über welche Schritte es von
 * einer Sprache in die andere geht, und woher die Dateien kommen. Gemeinsam für Fire TV, Handy und Windows.
 */
object MtModels {
    const val CONFIG = "config.json"
    const val TOKENIZER = "tokenizer.json"
    const val ENCODER = "encoder.onnx"
    const val DECODER = "decoder.onnx"

    /** Ungefähre Größe eines Modells (für Fortschritt und Hinweise). */
    const val TOTAL_BYTES_ESTIMATE = 115_000_000L
    const val MIN_FREE_BYTES = 200L * 1024 * 1024
    private const val BASE = "https://huggingface.co/Xenova"

    /** Ein Schritt: Modell [pair] („en-de“), bei Modellen mit mehreren Zielsprachen mit deren Kennung [token]. */
    data class Hop(val pair: String, val token: String? = null)

    fun url(pair: String, local: String): String = "$BASE/opus-mt-$pair/resolve/main/${FILES.getValue(local)}"

    /** Lokaler Dateiname → Datei im Modell-Repository (int8-quantisiert, Decoder mit KV-Cache). */
    val FILES = linkedMapOf(
        CONFIG to "config.json",
        TOKENIZER to "tokenizer.json",
        ENCODER to "onnx/encoder_model_quantized.onnx",
        DECODER to "onnx/decoder_model_merged_quantized.onnx",
    )

    /** Direkte Sprachrichtungen (OPUS-MT als ONNX). */
    private val DIRECT = setOf(
        "af-en", "ar-en", "cs-en", "da-de", "da-en", "de-en", "de-es", "de-fr", "en-af", "en-ar", "en-cs", "en-da",
        "en-de", "en-es", "en-fi", "en-fr", "en-hi", "en-hu", "en-id", "en-it", "en-nl", "en-ro", "en-ru", "en-sv",
        "en-uk", "en-vi", "en-zh", "es-de", "es-en", "es-fr", "es-it", "es-ru", "et-en", "fi-de", "fi-en", "fr-de",
        "fr-en", "fr-es", "fr-ro", "fr-ru", "hi-en", "hu-en", "id-en", "it-en", "it-es", "it-fr", "ja-en", "ko-en",
        "nl-en", "nl-fr", "no-de", "pl-en", "ro-fr", "ru-en", "ru-es", "ru-fr", "ru-uk", "sv-en", "th-en", "tr-en",
        "uk-en", "uk-ru", "vi-en", "zh-en",
    )

    /** Romanische Zielsprachen im Modell en-ROMANCE. */
    private val ROMANCE = mapOf("pt" to ">>pt<<", "ca" to ">>ca<<", "gl" to ">>gl<<")

    /** Weitere Zielsprachen über das Mehrsprachen-Modell en-mul (Kennung nach ISO 639-3). */
    private val MUL = mapOf(
        "pl" to "pol", "tr" to "tur", "el" to "ell", "sl" to "slv", "bg" to "bul", Hid.s("LBw=") to "hrv", Hid.s("Nxw=") to "srp_Latn",
        "bs" to "bos_Latn", "sq" to "sqi", "no" to "nob", "et" to "est", "lv" to "lav", "lt" to "lit", "he" to "heb",
        "fa" to "pes", "ku" to "kur_Latn", "ur" to "urd", "th" to "tha", "ja" to "jpn",
    ).mapValues { ">>${it.value}<<" }

    private val ROMANCE_SOURCES = setOf("pt", "ca", "gl")

    fun route(from: String, to: String): List<Hop>? {
        if (from == to) return emptyList()
        if ("$from-$to" in DIRECT) return listOf(Hop("$from-$to"))
        if (from != "en" && to != "en") {
            val first = route(from, "en") ?: return null
            val second = route("en", to) ?: return null
            return first + second
        }
        if (from == "en") {
            ROMANCE[to]?.let { return listOf(Hop("en-ROMANCE", it)) }
            MUL[to]?.let { return listOf(Hop("en-mul", it)) }
            return null
        }
        // Ziel Englisch ohne direktes Modell
        return listOf(Hop(if (from in ROMANCE_SOURCES) "ROMANCE-en" else "mul-en"))
    }

    fun describe(pair: String): String {
        val (a, b) = pair.split('-', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
        fun name(code: String) = when (code) {
            "mul" -> "Mehrsprachig"
            "ROMANCE" -> "Romanisch"
            else -> Languages.label(code)
        }
        return "${name(a)} → ${name(b)}"
    }

    private val TAGS = Regex("""<[^>]+>|\{\\[^}]*\}""")

    /**
     * Eine Einblendung übersetzen: Dialog („- Hallo.\n- Hi.“) Zeile für Zeile, sonst den ganzen Satz über Zeilenumbrüche hinweg.
     * [sentence] übersetzt einen Satz.
     */
    fun translateCue(text: String, sentence: (String) -> String): String {
        val lines = text.replace(TAGS, "").lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) return text
        val dialog = lines.size > 1 && lines.all { it.startsWith("-") || it.startsWith("–") }
        val segments = if (dialog) lines.map { it.trimStart('-', '–', ' ') } else listOf(lines.joinToString(" "))
        val translated = segments.map { if (it.none(Char::isLetter)) it else sentence(it) }
        return if (dialog) translated.joinToString("\n") { "- $it" } else SubtitleSentences.wrap(translated.single())
    }

    /** Eine Datei laden, nach einem Abbruch fortsetzen; vollständig erst nach dem Umbenennen. [progress]: geladene Bytes seit dem letzten Aufruf. */
    fun fetch(http: OkHttpClient, url: String, target: File, progress: (Long) -> Unit) {
        val part = File(target.path + ".part")
        // Nach einem WLAN-Abbruch dort weitermachen, wo der Download aufgehört hat.
        val have = part.length()
        val request = Request.Builder().url(url)
            .apply { if (have > 0) header("Range", "bytes=$have-") }
            .build()
        http.newCall(request).execute().use { response ->
            // Hinter dem Ende gefragt: Die Teildatei ist schon vollständig oder unbrauchbar (App im falschen Moment beendet).
            // Neu anfangen, sonst scheiterte jeder weitere Versuch genauso.
            if (response.code == 416) part.delete()
            if (!response.isSuccessful) throw IOException("Übersetzungsmodell nicht erreichbar (HTTP ${response.code})")
            val append = response.code == 206
            if (append) progress(have)
            // Erwartete Gesamtgröße, um abgebrochene oder verstümmelte Downloads zu erkennen.
            val expected = response.body.contentLength().takeIf { it > 0 }?.let { if (append) it + have else it }
            response.body.byteStream().upTo().use { input ->
                java.io.FileOutputStream(part, append).use { output ->
                    val buffer = ByteArray(256 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        progress(n.toLong())
                    }
                }
            }
            // Verbindung mittendrin abgerissen: Teil behalten (wird beim nächsten Mal fortgesetzt), aber nicht verwenden.
            if (expected != null && part.length() != expected) {
                throw IOException("Download des Übersetzungsmodells unvollständig, bitte erneut versuchen")
            }
        }
        if (!part.renameTo(target)) throw IOException("Übersetzungsmodell konnte nicht gespeichert werden")
    }
}
