package de.ayutv.desktop.remote

import de.ayutv.data.net.DlnaCast
import de.ayutv.desktop.data.FireTvLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import java.io.IOException

/** Fernseher, auf den Windows übertragen kann. */
sealed interface CastTarget {
    val name: String

    /** LG, Samsung, Sony, Philips … über DLNA. */
    data class Dlna(val renderer: DlnaCast.Renderer) : CastTarget {
        override val name get() = renderer.name
    }

    /** Fire TV (oder anderer Fernseher) mit DnA-TV, über dessen Fernbedienungs-Schnittstelle (gekoppelt über den Abgleich). */
    data class FireTv(override val name: String) : CastTarget
}

/**
 * „Auf Fernseher abspielen“ für Windows, wie auf dem Handy: Fernseher im Netz suchen (DLNA) und den Fire TV mit DnA-TV
 * (Adresse und PIN aus Einstellungen → Abgleich) anbieten; Sender oder Film dorthin schicken.
 */
class TvCast(private val http: OkHttpClient, private val link: FireTvLink) {
    /** Fernseher suchen; der Fire TV steht dabei, wenn er für den Abgleich eingetragen ist. */
    suspend fun discover(): List<CastTarget> = coroutineScope {
        val dlna = async { runCatching { DlnaCast.discover(http, 2_500) }.getOrDefault(emptyList()) }
        val fire = if (link.ready) CastTarget.FireTv("Fire TV (DnA-TV)") else null
        listOfNotNull(fire) + dlna.await().map { CastTarget.Dlna(it) }
    }

    /**
     * Auf dem Fire TV mit DnA-TV abspielen (verschlüsselt, wie beim Abgleich). Der Fire TV holt den Stream
     * selbst. Liefert null bei Erfolg, sonst den Grund.
     */
    suspend fun playOnFireTv(live: Boolean, url: String, title: String, key: String, positionMs: Long, userAgent: String?): String? =
        withContext(Dispatchers.IO) {
            runCatching {
                val body = JsonObject(
                    buildMap {
                        put("live", JsonPrimitive(live))
                        put("url", JsonPrimitive(url))
                        put("title", JsonPrimitive(title))
                        put("key", JsonPrimitive(if (live) "" else key))
                        put("kind", JsonPrimitive("VOD"))
                        put("position", JsonPrimitive(positionMs))
                        userAgent?.let { put("agent", JsonPrimitive(it)) }
                    },
                ).toString()
                val answer = link.call("/play", body)
                if (answer.code !in 200..299) throw IOException("Fire TV antwortet mit ${answer.code}: ${answer.text.take(120)}")
            }.exceptionOrNull()?.let { it.message ?: "Fire TV nicht erreichbar" }
        }
}
