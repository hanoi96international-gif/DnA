package de.ayutv.data.setup

import de.ayutv.data.net.textUpTo
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** Prüft den OpenSubtitles-Zugang (Fire TV, Handy und Windows): stimmt er, und wie viele Downloads erlaubt er am Tag? */
class OpenSubtitlesCheck(private val http: OkHttpClient, version: String) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val agent = "DnATV v$version"

    /** [text] ist lesbar; [daily] = Downloads am Tag, wenn der Dienst sie nennt. */
    data class Answer(val ok: Boolean, val text: String, val daily: Int? = null)

    fun run(apiKey: String, userName: String, password: String): Answer {
        val key = apiKey.trim()
        if (key.isBlank()) return Answer(false, "OpenSubtitles: kein API-Key eingetragen")
        return runCatching {
            val base = "https://api.opensubtitles.com/api/v1"
            val user = userName.trim()
            if (user.isNotEmpty() && password.isNotEmpty()) {
                val body = buildJsonObject {
                    put("username", user)
                    put("password", password)
                }.toString().toRequestBody("application/json".toMediaType())
                val request = Request.Builder().url("$base/login").post(body)
                    .header("Api-Key", key).header("User-Agent", agent).header("Accept", "application/json").build()
                http.newCall(request).execute().use { response ->
                    val text = response.body.textUpTo()
                    when (response.code) {
                        200 -> {
                            val allowed = (json.parseToJsonElement(text) as? JsonObject)?.get("user")
                                ?.let { it as? JsonObject }?.get("allowed_downloads")?.let { (it as? JsonPrimitive)?.longOrNull }
                            Answer(true, "OpenSubtitles: angemeldet als $user" + (allowed?.let { " ($it Downloads pro Tag)" } ?: ""), allowed?.toInt())
                        }
                        401 -> Answer(false, "OpenSubtitles: Benutzername oder Passwort falsch")
                        403 -> Answer(false, "OpenSubtitles: API-Key ungültig")
                        else -> Answer(false, "OpenSubtitles: Anmeldung fehlgeschlagen (HTTP ${response.code})")
                    }
                }
            } else {
                val request = Request.Builder().url("$base/infos/formats")
                    .header("Api-Key", key).header("User-Agent", agent).header("Accept", "application/json").build()
                http.newCall(request).execute().use { response ->
                    when (response.code) {
                        200 -> Answer(true, "OpenSubtitles: API-Key gültig (ohne Anmeldung nur wenige Downloads pro Tag)")
                        401, 403 -> Answer(false, "OpenSubtitles: API-Key ungültig")
                        else -> Answer(false, "OpenSubtitles: nicht erreichbar (HTTP ${response.code})")
                    }
                }
            }
        }.getOrElse { Answer(false, "OpenSubtitles: ${de.ayutv.data.net.NetError.tell(it)}") }
    }
}
