package de.ayutv.data.net

import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Der Anbieter kann HTTPS, schickt die Videos aber von einem anderen Server, der es nicht kann. Oft gibt es dieselben Videos trotzdem ganz
 * verschlüsselt: Der Hauptserver hat sie auch selbst (die andere Adresse ist nur sein direkter Eingang), oder die HLS-Fassung kommt von dort.
 * Ob es so ist, zeigt nur ein Versuch an einem echten Sender ([find]). Dabei geht nichts ohne HTTPS hinaus.
 *
 * [secure]: dieselbe Adresse mit HTTPS, null = dieser Server kann es nicht. [pauseMs]: So lange zwischen zwei Videos warten, denn mancher
 * Anbieter erlaubt nur eine Verbindung und merkt erst nach einem Augenblick, dass die vorige zu ist.
 */
internal class EncryptedVideo(http: OkHttpClient, private val agent: String?, private val pauseMs: Long, private val secure: (HttpUrl) -> HttpUrl?) {
    sealed interface Way
    /** Schon auf dem gewöhnlichen Weg. */
    data object Direct : Way
    /** Statt von [end] vom Hauptserver, unter derselben Adresse. */
    class Around(val end: HttpUrl) : Way
    /** Als HLS statt MPEG-TS. */
    data object Hls : Way
    /** Nur ohne HTTPS, von [end]. */
    class Plain(val end: HttpUrl) : Way

    private val calm = http.newBuilder().followRedirects(false).followSslRedirects(false)
        .connectTimeout(WAIT_S, TimeUnit.SECONDS).readTimeout(WAIT_S, TimeUnit.SECONDS).callTimeout(2 * WAIT_S, TimeUnit.SECONDS).build()

    /** [channel]: Adresse eines Senders beim Hauptserver, mit HTTPS. [hls]: auch diese Fassung versuchen. null: Dieser Sender läuft gerade nicht. */
    fun find(channel: HttpUrl, hls: Boolean): Way? {
        val target = try {
            ask(channel).use { response ->
                if (!response.isRedirect) return if (isVideo(response)) Direct else null
                response.header("Location")?.let(channel::resolve) ?: return null
            }
        } catch (_: IOException) {
            return null
        }
        val direct = secure(target)
        if (direct != null) return if (plays(direct)) Direct else null
        if (target.host != channel.host && plays(target.newBuilder().scheme("https").host(channel.host).port(channel.port).build())) return Around(target)
        if (hls) hlsForm(channel.toString())?.let(channel::resolve)?.let { if (playsHls(it)) return Hls }
        return Plain(target)
    }

    private fun ask(url: HttpUrl): Response {
        if (!url.isHttps) throw IOException("nur mit HTTPS")
        return calm.newCall(Request.Builder().url(url).apply { agent?.let { header("User-Agent", it) } }.build()).execute()
    }

    /** Folgt Umleitungen, solange es verschlüsselt weitergeht. */
    private fun open(url: HttpUrl): Response? {
        var next = url
        repeat(MAX_HOPS) {
            val response = ask(next)
            if (!response.isRedirect) return response
            val target = response.use { it.header("Location")?.let(next::resolve) } ?: return null
            next = secure(target) ?: return null
        }
        return null
    }

    private fun plays(url: HttpUrl): Boolean {
        Thread.sleep(pauseMs)
        return try { open(url)?.use(::isVideo) == true } catch (_: IOException) { false }
    }

    private fun playsHls(url: HttpUrl, depth: Int = 0): Boolean {
        if (depth == 0) Thread.sleep(pauseMs)
        return try {
            val (base, text) = open(url)?.use { it.request.url to if (it.isSuccessful) it.peekBody(MAX_LIST).string() else "" } ?: return false
            val entries = entries(text)
            // Das vorletzte Stück ist sicher fertig.
            val entry = (if (isMaster(text)) entries.firstOrNull() else entries.getOrNull(entries.size - 2) ?: entries.lastOrNull()) ?: return false
            val target = base.resolve(entry)?.let(secure) ?: return false
            when {
                isMaster(text) -> depth == 0 && playsHls(target, 1)
                // Mit eigenem Schlüssel verschlüsselte Stücke sehen nach nichts aus.
                "#EXT-X-KEY:METHOD=AES" in text -> open(target)?.use { it.isSuccessful && !isPage(it) } == true
                else -> open(target)?.use(::isVideo) == true
            }
        } catch (_: IOException) {
            false
        }
    }

    /** Kommt wirklich ein Video und nicht die Seite eines anderen Dienstes? Das zeigt nur sein Anfang. */
    private fun isVideo(response: Response): Boolean {
        if (!response.isSuccessful || isPage(response)) return false
        val source = response.body.source()
        if (!source.request(1)) return false
        source.request(HEAD_BYTES)
        val head = source.buffer.peek().let { it.readByteArray(minOf(HEAD_BYTES, source.buffer.size)) }
        return head[0] == TS_SYNC || head.size >= 8 && String(head, 4, 4, Charsets.ISO_8859_1) in BOXES || head.size >= 4 && head[0] == 0x1A.toByte() && head[1] == 0x45.toByte()
    }

    private fun isPage(response: Response) = response.header("Content-Type").orEmpty().startsWith("text/html", ignoreCase = true)

    companion object {
        /** HLS-Adresse eines Xtream-Senders („…/live/…/123.ts“ → „…/123.m3u8“), sonst null. */
        fun hlsForm(url: String): String? = url.takeIf { "/live/" in it && it.endsWith(".ts") }?.let { it.removeSuffix(".ts") + ".m3u8" }

        /** Eine HLS-Liste, nicht die Playlist eines Anbieters (beide beginnen mit #EXTM3U). */
        fun isHls(text: String) = text.trimStart('\uFEFF', ' ', '\r', '\n').startsWith("#EXTM3U") && "#EXT-X-" in text
        private fun isMaster(text: String) = "#EXT-X-STREAM-INF" in text
        /** Die Adressen darin, wie sie dastehen. */
        fun entries(text: String): List<String> = if (isHls(text)) text.lines().map(String::trim).filter { it.isNotEmpty() && !it.startsWith("#") } else emptyList()

        const val MAX_LIST = 256 * 1024L
        private const val WAIT_S = 12L
        private const val MAX_HOPS = 5
        private const val HEAD_BYTES = 12L
        private const val TS_SYNC: Byte = 0x47
        private val BOXES = setOf("ftyp", "styp", "moof", "moov", "sidx")
    }
}
