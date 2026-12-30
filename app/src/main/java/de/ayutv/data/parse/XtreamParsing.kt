package de.ayutv.data.parse

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.DecodeSequenceMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.decodeToSequence
import java.io.InputStream

data class XtreamLive(
    val streamId: String,
    val name: String,
    val icon: String?,
    val epgId: String?,
    val categoryId: String?,
    val number: Int?,
    val archiveDays: Int,
)

data class XtreamVod(
    val streamId: String,
    val name: String,
    val icon: String?,
    val categoryId: String?,
    val rating: String?,
    val added: Long,
    val extension: String,
)

data class XtreamSeries(
    val seriesId: String,
    val name: String,
    val cover: String?,
    val categoryId: String?,
    val plot: String?,
    val rating: String?,
    val added: Long,
)

data class XtreamEpisode(
    val id: String,
    val season: Int,
    val episode: Int,
    val title: String,
    val extension: String,
    val image: String?,
    val plot: String?,
    val durationSeconds: Long,
)

/** Angaben zu einem Film (get_vod_info). Alles optional: Panels füllen sehr unterschiedlich viel aus. */
data class XtreamMovieInfo(
    val plot: String? = null,
    val cast: String? = null,
    val director: String? = null,
    val genre: String? = null,
    val year: Int? = null,
    val durationMinutes: Int? = null,
    val rating: String? = null,
    /** Streaming-App des Trailers. */
    val trailer: String? = null,
    val backdrop: String? = null,
    val poster: String? = null,
)

data class XtreamAccount(val status: String?, val expiresAt: Long?, val maxConnections: Int?, val timezone: String? = null, val httpsPort: Int? = null,
    /** So viele Verbindungen zählt der Anbieter gerade. */
    val activeConnections: Int? = null)

/**
 * Xtream-Panels liefern Zahlen mal als String, mal als Zahl, mal als null. Deshalb wird hier
 * bewusst auf JsonObject-Ebene gelesen statt mit starren Datenklassen.
 * Große Listen werden elementweise gestreamt, damit 100k Filme nicht auf einmal im Speicher landen.
 */
@OptIn(ExperimentalSerializationApi::class)
object XtreamParsing {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun account(input: InputStream): XtreamAccount? {
        val root = json.decodeFromStream<JsonElement>(input) as? JsonObject ?: return null
        val user = root["user_info"] as? JsonObject ?: return null
        if (user.int("auth") == 0) return null
        val server = root["server_info"] as? JsonObject
        return XtreamAccount(user.str("status"), user.long("exp_date")?.times(1000), user.int("max_connections"), server?.str("timezone"), server?.int("https_port"), user.int("active_cons"))
    }

    fun categories(input: InputStream): Map<String, String> {
        // Manche Panels schicken statt der Liste ein Objekt ({"0": {…}, "2": {…}}): Sonst stünde alles unter „Ohne Gruppe“.
        val entries = when (val root = json.decodeFromStream<JsonElement>(input)) {
            is JsonArray -> root
            is JsonObject -> root.values
            else -> return emptyMap()
        }
        return entries.filterIsInstance<JsonObject>().mapNotNull { obj ->
            val id = obj.str("category_id") ?: return@mapNotNull null
            id to (obj.str("category_name") ?: id)
        }.toMap()
    }

    fun liveStreams(input: InputStream, onItem: (XtreamLive) -> Unit) = objects(input) { obj ->
        val id = obj.str("stream_id") ?: return@objects
        onItem(
            XtreamLive(
                streamId = id,
                name = obj.str("name") ?: id,
                icon = obj.str("stream_icon"),
                epgId = obj.str("epg_channel_id"),
                categoryId = obj.str("category_id"),
                number = obj.int("num"),
                archiveDays = if (obj.int("tv_archive") == 1) obj.int("tv_archive_duration") ?: 0 else 0,
            )
        )
    }

    fun vodStreams(input: InputStream, onItem: (XtreamVod) -> Unit) = objects(input) { obj ->
        val id = obj.str("stream_id") ?: return@objects
        onItem(
            XtreamVod(
                streamId = id,
                name = obj.str("name") ?: id,
                icon = obj.str("stream_icon"),
                categoryId = obj.str("category_id"),
                rating = obj.str("rating")?.takeUnless { it == "0" },
                added = obj.long("added") ?: 0L,
                extension = obj.str("container_extension") ?: "mp4",
            )
        )
    }

    fun series(input: InputStream, onItem: (XtreamSeries) -> Unit) = objects(input) { obj ->
        val id = obj.str("series_id") ?: return@objects
        onItem(
            XtreamSeries(
                seriesId = id,
                name = obj.str("name") ?: id,
                cover = obj.str("cover"),
                categoryId = obj.str("category_id"),
                plot = obj.str("plot"),
                rating = obj.str("rating")?.takeUnless { it == "0" },
                added = obj.long("last_modified") ?: 0L,
            )
        )
    }

    fun episodes(input: InputStream): List<XtreamEpisode> {
        val root = json.decodeFromStream<JsonElement>(input) as? JsonObject ?: return emptyList()
        // Je nach Panel ein Objekt {"1": [...]} oder eine Liste [[...]].
        val seasons: List<Pair<Int?, JsonElement>> = when (val episodes = root["episodes"]) {
            is JsonObject -> episodes.map { (number, list) -> number.toIntOrNull() to list }
            is JsonArray -> episodes.map { null to it }
            else -> emptyList()
        }
        return seasons.flatMap { (number, season) -> (season as? JsonArray).orEmpty().filterIsInstance<JsonObject>().map { number to it } }
            .mapNotNull { (number, obj) ->
                val id = obj.str("id") ?: return@mapNotNull null
                val info = obj["info"] as? JsonObject
                XtreamEpisode(
                    id = id,
                    // Ohne eigene Angabe zählt die Staffel, unter der die Folge steht.
                    season = obj.int("season") ?: number ?: 1,
                    episode = obj.int("episode_num") ?: 0,
                    title = obj.str("title") ?: "Episode ${obj.int("episode_num") ?: ""}",
                    extension = obj.str("container_extension") ?: "mp4",
                    image = info?.str("movie_image"),
                    plot = info?.str("plot"),
                    durationSeconds = info?.long("duration_secs") ?: 0L,
                )
            }
            // Manche Panels führen eine Folge doppelt; die Liste braucht eindeutige Kennungen (sonst Absturz der Seite).
            .distinctBy { it.id }
            .sortedWith(compareBy({ it.season }, { it.episode }))
    }

    fun movieInfo(input: InputStream): XtreamMovieInfo? {
        val root = json.decodeFromStream<JsonElement>(input) as? JsonObject ?: return null
        val info = root["info"] as? JsonObject ?: return null
        fun text(vararg keys: String) = keys.firstNotNullOfOrNull { k -> info.str(k)?.takeIf { it != "0" && it != "N/A" } }
        val backdrop = when (val b = info["backdrop_path"]) {
            is JsonArray -> (b.firstOrNull() as? JsonPrimitive)?.content
            is JsonPrimitive -> b.content
            else -> null
        }?.trim()?.takeIf { it.startsWith("http") }
        val minutes = info.long("duration_secs")?.takeIf { it > 0 }?.let { (it / 60).toInt() }
            ?: text("duration")?.let(::parseMinutes)
            ?: text("episode_run_time")?.toIntOrNull()
        return XtreamMovieInfo(
            plot = text("plot", "description"),
            cast = text("cast", "actors"),
            director = text("director"),
            genre = text("genre"),
            year = text("releasedate", "release_date", "year")?.let { YEAR.find(it)?.value?.toInt() },
            durationMinutes = minutes,
            rating = text("rating", "rating_5based")?.let(::formatRating),
            trailer = text(Hid.s("PQE0WSE0cgW3eyUHLUgm"), "trailer")?.let(::trailerId),
            backdrop = backdrop,
            poster = text("movie_image", "cover_big"),
        )
    }

    /** „01:52:03“, „1:52“ oder „112 min“ in Minuten; „45:30“ sind Minuten und Sekunden (45 Stunden dauert nichts). */
    fun parseMinutes(raw: String): Int? {
        val parts = raw.trim().split(':').map { it.trim().toIntOrNull() ?: return DIGITS.find(raw)?.value?.toIntOrNull() }
        return when (parts.size) {
            3 -> parts[0] * 60 + parts[1]
            2 -> if (parts[0] >= 10) parts[0] else parts[0] * 60 + parts[1]
            else -> parts.firstOrNull()
        }?.takeIf { it > 0 }
    }

    /** Bewertung auf eine Nachkommastelle („7.8“); 0 zählt nicht. */
    fun formatRating(raw: String): String? {
        val value = raw.replace(',', '.').toDoubleOrNull() ?: return null
        if (value <= 0) return null
        return String.format(java.util.Locale.ROOT, "%.1f", value)
    }

    /** Streaming-App aus einer Kennung oder Adresse (watch?v=, youtu.be/, embed/). */
    fun trailerId(raw: String): String? {
        val s = raw.trim()
        if (YOUTUBE_ID.matches(s)) return s
        return YOUTUBE_LINK.find(s)?.groupValues?.get(1)
    }

    private inline fun objects(input: InputStream, crossinline block: (JsonObject) -> Unit) {
        for (element in json.decodeToSequence(input, JsonElement.serializer(), DecodeSequenceMode.AUTO_DETECT)) {
            when (element) {
                // Als Objekt statt Liste ({"0": {…}, "2": {…}}): die Einträge darin. Sonst hieße es „keine Sender“.
                is JsonObject -> if (element.isNotEmpty() && element.values.all { it is JsonObject }) element.values.forEach { block(it as JsonObject) }
                else block(element)
                is JsonArray -> element.forEach { (it as? JsonObject)?.let(block) }
                else -> Unit
            }
        }
    }

    private fun JsonObject.str(key: String): String? {
        val value = this[key] as? JsonPrimitive ?: return null
        if (value is JsonNull) return null
        return value.content.trim().takeIf { it.isNotEmpty() && it != "null" }
    }

    private fun JsonObject.long(key: String): Long? = str(key)?.toDoubleOrNull()?.toLong()
    private fun JsonObject.int(key: String): Int? = long(key)?.toInt()
}

private val YEAR = Regex("""(19|20)\d\d""")
private val DIGITS = Regex("""\d+""")
private val YOUTUBE_ID = Regex("""^[A-Za-z0-9_-]{11}$""")
private val YOUTUBE_LINK = Regex("""(?:v=|youtu\.be/|embed/|shorts/)([A-Za-z0-9_-]{11})""")
