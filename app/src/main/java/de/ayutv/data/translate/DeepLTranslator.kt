package de.ayutv.data.translate

import de.ayutv.data.net.textUpTo
import de.ayutv.data.Languages
import de.ayutv.data.repo.Translator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Übersetzung über DeepL (Internet): in Sekundenbruchteilen und in besserer Qualität als auf dem Gerät, der Fire TV
 * rechnet dabei nichts. Braucht einen eigenen API-Schlüssel (DeepL API Free: 500.000 Zeichen im Monat kostenlos),
 * der nur verschlüsselt auf dem Gerät liegt. Die Zeiten kommen weiter aus den eingebetteten Untertiteln.
 *
 * Geht es über DeepL nicht (Kontingent aufgebraucht, Schlüssel falsch, kein Netz, Sprache fehlt), übernimmt
 * [fallback] (der Übersetzer auf dem Gerät), damit der Film nicht ohne Übersetzung bleibt; [problem] sagt, warum.
 * Ist das Kontingent leer, wird DeepL eine Weile gar nicht mehr gefragt ([DeepLUsage]), sondern gleich das Gerät.
 * [purpose]: wofür übersetzt wird (Filme oder Sender) – Sender lassen einen Rest des Kontingents für Filme übrig.
 */
class DeepLTranslator(
    private val http: OkHttpClient,
    private val key: String,
    private val fallback: Translator?,
    /** Nur für Tests: andere Adresse statt DeepL. */
    private val baseUrl: String? = null,
    private val purpose: DeepLUsage.Purpose = DeepLUsage.Purpose.FILM,
) : Translator {
    override val name: String = "DeepL"

    /** Eigene Zeitgrenze je Anfrage: Hängt DeepL, soll nicht jede Zeile 30 s warten. */
    private val client: OkHttpClient by lazy { http.newBuilder().callTimeout(REQUEST_TIMEOUT_S, TimeUnit.SECONDS).build() }

    override fun supports(language: String): Boolean = targetCode(language) != null || fallback?.supports(language) == true

    /** Wer übersetzt, wenn DeepL nicht kann (für das Menü), null = niemand. */
    val fallbackName: String? get() = fallback?.name

    /**
     * Übersetzt gerade wirklich DeepL nach [target] (schnell, viele Zeilen je Anfrage)? Nein, wenn das Kontingent leer
     * ist, der Rest für Filme bleibt (Sender), DeepL kurz nicht erreichbar war oder die Sprache fehlt – dann rechnet das
     * Gerät, und der Player muss mit kleinen Schritten arbeiten.
     */
    override fun online(target: String): Boolean = offlineReason(target) == null

    /** Warum gerade nicht DeepL nach [target] übersetzt (null = DeepL übersetzt). */
    fun offlineReason(target: String): String? {
        if (key.isBlank()) return "kein DeepL-Schlüssel"
        if (targetCode(target) == null) return "DeepL kann ${Languages.label(target)} nicht"
        DeepLUsage.select(key)
        if (DeepLUsage.onHold()) return QUOTA_USED
        if (!DeepLUsage.allows(purpose)) return LIVE_RESERVED
        if (System.currentTimeMillis() < pauseUntil) return problem ?: "DeepL nicht erreichbar"
        return null
    }

    /**
     * Derselbe Übersetzer ohne Ausweichen aufs Gerät: Geht es über DeepL nicht, scheitert der Aufruf. Für große Blöcke
     * im Player – das Gerät soll nie 40 Zeilen auf einmal übersetzen müssen (Minuten ohne Untertitel), sondern danach
     * Zeile für Zeile weitermachen.
     */
    fun alone(): DeepLTranslator = DeepLTranslator(http, key, null, baseUrl, purpose)

    override suspend fun translate(texts: List<String>, target: String): List<String> = translate(texts, target, null, null)

    override suspend fun translate(texts: List<String>, target: String, source: String?): List<String> = translate(texts, target, source, null)

    override suspend fun translate(texts: List<String>, target: String, source: String?, context: String?): List<String> {
        if (texts.isEmpty()) return emptyList()
        val code = targetCode(target)
        if (code == null || key.isBlank()) return viaFallback(texts, target, source, offlineReason(target) ?: "DeepL nicht nutzbar")
        DeepLUsage.select(key)
        refreshUsage()
        offlineReason(target)?.let { return viaFallback(texts, target, source, it) }
        return try {
            request(texts, code, source?.let(::sourceCode), context)
        } catch (e: IOException) {
            viaFallback(texts, target, source, e.message ?: "DeepL nicht erreichbar")
        }
    }

    /**
     * Stand bei DeepL nachsehen (kostet keine Zeichen): nach Ablauf der Sperre, ob das Kontingent wieder frei ist, sonst
     * höchstens einmal je Stunde (für die Reserve der Filme und den Kurzbericht). Scheitert es, nicht bei jeder Zeile neu.
     */
    private suspend fun refreshUsage() {
        val now = System.currentTimeMillis()
        if (DeepLUsage.onHold(now) || !DeepLUsage.stale(now) || now - usageTriedAt < USAGE_RETRY_MS) return
        usageTriedAt = now
        runCatching { usage() }
    }

    private suspend fun viaFallback(texts: List<String>, target: String, source: String?, reason: String): List<String> {
        problem = reason
        val other = fallback ?: throw IOException(reason)
        return other.translate(texts, target, source)
    }

    /** DeepL antwortet mit einem Fehler-Status (nicht: Netz weg). */
    private class Refused(val code: Int) : IOException(explain(code))

    private suspend fun request(texts: List<String>, target: String, source: String?, context: String?): List<String> = withContext(Dispatchers.IO) {
        val extra = context?.trim()?.takeIf { it.isNotEmpty() && contextAccepted }?.takeLast(MAX_CONTEXT)
        try {
            send(texts, target, source, extra)
        } catch (e: Refused) {
            // Zusammenhang abgelehnt (alte Schnittstelle, unbekannter Parameter): ohne ihn noch einmal, und ab jetzt ohne.
            if (e.code != 400 || extra == null) throw e
            contextAccepted = false
            send(texts, target, source, null)
        }
    }

    private suspend fun send(texts: List<String>, target: String, source: String?, context: String?): List<String> {
        val body = buildJsonObject {
            put("text", JsonArray(texts.map { JsonPrimitive(it) }))
            put("target_lang", target)
            source?.let { put("source_lang", it) }
            // Text davor (wird nicht übersetzt und nicht berechnet): Kurze Zeilen wie „Ja.“ oder „Er?“ brauchten
            // dafür sonst eine zweite, bezahlte Übersetzung zusammen mit dem Satz davor.
            context?.let { put("context", it) }
            // Zeilenumbrüche in Untertiteln sind kein Satzende.
            put("split_sentences", "nonewlines")
            put("preserve_formatting", true)
        }.toString().toRequestBody(JSON)
        var attempt = 0
        while (true) {
            val call = Request.Builder().url("${baseUrl ?: base(key)}/v2/translate").post(body)
                .header("Authorization", "DeepL-Auth-Key $key").build()
            val response = try {
                client.newCall(call).execute()
            } catch (e: IOException) {
                // Netz weg oder Zeitüberschreitung: eine Minute lang gleich auf dem Gerät, statt bei jeder Zeile zu warten.
                pauseUntil = System.currentTimeMillis() + NETWORK_PAUSE_MS
                throw IOException("DeepL nicht erreichbar (${de.ayutv.data.net.NetError.tell(e)})", e)
            }
            response.use {
                val text = response.body.textUpTo()
                when (response.code) {
                    200 -> {
                        // Eine Anmeldeseite (Hotel-WLAN) antwortet auch mit 200: wie „unvollständig“ behandeln, damit das Gerät einspringt.
                        val out = runCatching {
                            Json.parseToJsonElement(text).jsonObject["translations"]?.jsonArray
                                ?.map { it.jsonObject["text"]?.jsonPrimitive?.content.orEmpty() }
                        }.getOrNull().orEmpty()
                        if (out.size != texts.size) throw IOException("DeepL: unvollständige Antwort")
                        problem = null
                        DeepLUsage.record(purpose, texts.sumOf { it.length }.toLong())
                        return out
                    }
                    // Monatskontingent leer: DeepL eine Weile gar nicht mehr fragen (DeepLUsage), gleich das Gerät.
                    456 -> {
                        DeepLUsage.exhausted()
                        throw Refused(456)
                    }
                    // Schlüssel ungültig: nicht bei jeder Zeile neu fragen.
                    401, 403 -> {
                        pauseUntil = System.currentTimeMillis() + KEY_PAUSE_MS
                        throw Refused(response.code)
                    }
                    // Zu viele Anfragen kurz hintereinander: kurz warten und noch einmal.
                    429, 503 -> if (attempt++ >= 2) {
                        pauseUntil = System.currentTimeMillis() + BUSY_PAUSE_MS
                        throw IOException("DeepL ist gerade überlastet")
                    }
                    else -> throw Refused(response.code)
                }
            }
            delay(800L * attempt)
        }
    }

    data class Usage(val used: Long, val limit: Long)

    /** Verbrauch im laufenden Monat (für die Einstellungen und die Prüfung beim Speichern). Kostet keine Zeichen. */
    suspend fun usage(): Usage = withContext(Dispatchers.IO) {
        if (key.isBlank()) throw IOException("kein DeepL-Schlüssel")
        val call = Request.Builder().url("${baseUrl ?: base(key)}/v2/usage").header("Authorization", "DeepL-Auth-Key $key").build()
        client.newCall(call).execute().use { response ->
            if (response.code != 200) throw IOException(explain(response.code))
            val json = Json.parseToJsonElement(response.body.textUpTo()).jsonObject
            Usage(
                json["character_count"]?.jsonPrimitive?.longOrNull ?: 0L,
                json["character_limit"]?.jsonPrimitive?.longOrNull ?: 0L,
            ).also {
                DeepLUsage.select(key)
                DeepLUsage.noteUsage(it.used, it.limit)
            }
        }
    }

    companion object {
        private val JSON = "application/json".toMediaType()

        const val QUOTA_USED = "DeepL: Monatskontingent aufgebraucht"
        const val LIVE_RESERVED = "DeepL: Rest des Kontingents bleibt für Filme und Serien"

        private const val REQUEST_TIMEOUT_S = 15L
        private const val NETWORK_PAUSE_MS = 60_000L
        private const val BUSY_PAUSE_MS = 30_000L
        private const val KEY_PAUSE_MS = 10 * 60_000L
        private const val USAGE_RETRY_MS = 10 * 60_000L
        /** Zusammenhang höchstens so lang (Zeichen, vom Ende her): reicht für die letzten Sätze einer Szene. */
        private const val MAX_CONTEXT = 1_500

        /** Warum es zuletzt nicht über DeepL ging (null = lief). */
        @Volatile var problem: String? = null
            private set

        /** Bis dahin gleich auf dem Gerät übersetzen (Netz weg, Schlüssel abgelehnt, DeepL überlastet). */
        @Volatile private var pauseUntil = 0L

        @Volatile private var usageTriedAt = 0L

        /** DeepL nimmt den Parameter „context“ an (sonst ab dem ersten 400 ohne ihn). */
        @Volatile private var contextAccepted = true

        /** Nur für Tests: Zustand zwischen zwei Tests zurücksetzen. */
        fun resetForTests() {
            problem = null
            pauseUntil = 0L
            usageTriedAt = 0L
            contextAccepted = true
        }

        /** Kostenlose Schlüssel enden auf „:fx“ und haben eine eigene Adresse. */
        fun base(key: String): String = if (key.trim().endsWith(":fx")) "https://api-free.deepl.com" else "https://api.deepl.com"

        fun explain(code: Int): String = when (code) {
            401, 403 -> "DeepL: Schlüssel ungültig"
            456 -> QUOTA_USED
            413, 414 -> "DeepL: Anfrage zu groß"
            else -> "DeepL: Fehler (HTTP $code)"
        }

        /** Zielsprachen, die DeepL kann (ISO 639-1 → DeepL-Kennung). */
        private val TARGETS = mapOf(
            "ar" to "AR", "bg" to "BG", "cs" to "CS", "da" to "DA", "de" to "DE", "el" to "EL", "en" to "EN-GB", "es" to "ES",
            "et" to "ET", "fi" to "FI", "fr" to "FR", "hu" to "HU", "id" to "ID", "it" to "IT", "ja" to "JA", "ko" to "KO",
            "lt" to "LT", "lv" to "LV", "no" to "NB", "nb" to "NB", "nl" to "NL", "pl" to "PL", "pt" to "PT-PT", "ro" to "RO",
            "ru" to "RU", "sk" to "SK", "sl" to "SL", "sv" to "SV", "tr" to "TR", "uk" to "UK", "zh" to "ZH-HANS",
        )

        fun targetCode(language: String): String? = Languages.normalize(language)?.let(TARGETS::get)

        /** Ausgangssprache (DeepL kennt dort keine Varianten wie EN-GB). */
        fun sourceCode(language: String): String? = targetCode(language)?.substringBefore('-')
    }
}
