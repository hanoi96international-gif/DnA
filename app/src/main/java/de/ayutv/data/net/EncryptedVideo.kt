package de.ayutv.data.net

import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Der Anbieter kann HTTPS, schickt die Videos aber von anderen Servern, die es nicht alle können. Oft gibt es dieselben Videos trotzdem ganz
 * verschlüsselt: Der Hauptserver oder ein anderer Server des Anbieters hat sie unter derselben Adresse auch, oder die HLS-Fassung kommt von
 * dort. Ob es so ist, zeigt nur ein Versuch an echten Sendern. Dabei geht nichts ohne HTTPS hinaus.
 *
 * [secure]: dieselbe Adresse mit HTTPS, null = dieser Server kann es nicht. [pauseMs]: So lange zwischen zwei Videos warten, denn mancher
 * Anbieter erlaubt nur eine Verbindung und merkt erst nach einem Augenblick, dass die vorige zu ist. [stop] beendet alles sofort: Der Nutzer
 * will etwas anschauen.
 */
internal class EncryptedVideo(http: OkHttpClient, private val agent: String?, private val pauseMs: Long, private val secure: (HttpUrl) -> HttpUrl?) {
    /** Ein anderer Weg zum selben Video: von [server] statt von dem ohne HTTPS, oder (null) als HLS. */
    class Way(val server: HttpUrl?)

    /** So eine Anfrage fragt, wohin der Anbieter wirklich schickt: [ProviderTls] nimmt für sie keinen Umweg und zieht keine Schlüsse aus ihr. */
    object AsIs

    private val calm = http.newBuilder().followRedirects(false).followSslRedirects(false)
        .connectTimeout(WAIT_S, TimeUnit.SECONDS).readTimeout(WAIT_S, TimeUnit.SECONDS).callTimeout(2 * WAIT_S, TimeUnit.SECONDS).build()

    @Volatile var stopped = false
        private set
    @Volatile private var current: okhttp3.Call? = null

    fun stop() {
        stopped = true
        current?.cancel()
    }

    /**
     * Woher ein Sender oder Film kommt ([channel]: seine Adresse beim Hauptserver, mit HTTPS). Geholt wird nur die Weiterleitung, nicht das
     * Video. Dieselbe Adresse: Der Hauptserver schickt es selbst. null: Es läuft gerade nicht.
     */
    fun source(channel: HttpUrl): HttpUrl? = try {
        ask(channel).use { response ->
            if (response.isRedirect) response.header("Location")?.let(channel::resolve) else channel.takeIf { isVideo(response) }
        }
    } catch (_: IOException) {
        null
    }

    /** Das Video [channel] kommt von [source], einem Server ohne HTTPS. Gibt es das auch von einem der Server [others], oder als HLS ([hls])? */
    fun around(channel: HttpUrl, source: HttpUrl, others: List<HttpUrl>, hls: Boolean): Way? {
        for (other in others) if (plays(source.newBuilder().scheme("https").host(other.host).port(other.port).build())) return Way(other)
        if (hls) hlsForm(channel.toString())?.let(channel::resolve)?.let { if (playsHls(it)) return Way(null) }
        return null
    }

    private fun ask(url: HttpUrl): Response {
        if (!url.isHttps) throw IOException("nur mit HTTPS")
        val call = calm.newCall(Request.Builder().url(url).tag(AsIs::class.java, AsIs).apply { agent?.let { header("User-Agent", it) } }.build())
        current = call
        if (stopped) throw IOException("beendet")
        return call.execute()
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

    /** Kommt von [url] (mit HTTPS) wirklich ein Video? */
    fun plays(url: HttpUrl): Boolean {
        pause()
        return try { open(url)?.use(::isVideo) == true } catch (_: IOException) { false }
    }

    private fun pause() {
        val until = System.nanoTime() + pauseMs * 1_000_000
        while (!stopped && System.nanoTime() < until) Thread.sleep(minOf(pauseMs, 100))
    }

    private fun playsHls(url: HttpUrl, depth: Int = 0): Boolean {
        if (depth == 0) pause()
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
        return head[0] == TS_SYNC || head.size >= 8 && String(head, 4, 4, Charsets.ISO_8859_1) in BOXES || String(head, Charsets.ISO_8859_1).startsWith("RIFF") || head.size >= 4 && head[0] == 0x1A.toByte() && head[1] == 0x45.toByte()
    }

    private fun isPage(response: Response) = response.header("Content-Type").orEmpty().startsWith("text/html", ignoreCase = true)

    companion object {
        /** HLS-Adresse eines Xtream-Senders („…/live/…/123.ts“ → „…/123.m3u8“), sonst null. */
        fun hlsForm(url: String): String? = url.takeIf { "/live/" in it && it.endsWith(".ts") }?.let { it.removeSuffix(".ts") + ".m3u8" }

        /** Eine HLS-Liste, nicht die Playlist eines Anbieters (beide beginnen mit #EXTM3U). */
        fun isHls(text: String) = text.trimStart('\uFEFF', ' ', '\r', '\n').startsWith("#EXTM3U") && "#EXT-X-" in text
        fun isMaster(text: String) = "#EXT-X-STREAM-INF" in text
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
