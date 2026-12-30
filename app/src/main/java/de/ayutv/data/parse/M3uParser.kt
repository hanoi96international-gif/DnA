package de.ayutv.data.parse

import java.io.BufferedReader

data class M3uHeader(val epgUrls: List<String>)

data class M3uEntry(
    val name: String,
    val url: String,
    val attributes: Map<String, String>,
    val group: String?,
    val userAgent: String?,
) {
    val tvgId: String? get() = attributes["tvg-id"]?.takeIf { it.isNotBlank() }
    val logo: String? get() = attributes["tvg-logo"]?.takeIf { it.isNotBlank() }
    val groupTitle: String get() = attributes["group-title"]?.takeIf { it.isNotBlank() } ?: group ?: ""
    val number: Int? get() = (attributes["tvg-chno"] ?: attributes["channel-number"])?.trim()?.toIntOrNull()
    val catchupDays: Int get() = (attributes["catchup-days"] ?: attributes["timeshift"] ?: attributes["tvg-rec"])?.trim()?.toIntOrNull() ?: 0
    val catchupType: String? get() = (attributes["catchup"] ?: attributes["catchup-type"])?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
    val catchupSource: String? get() = attributes["catchup-source"]?.trim()?.takeIf { it.isNotEmpty() }

    /** Filme und Serien-Episoden erkennt man bei den meisten Anbietern am Pfad oder an der Dateiendung. */
    val isVod: Boolean
        get() {
            val path = url.substringBefore('?').lowercase()
            return "/movie/" in path || "/series/" in path || VOD_EXTENSIONS.any { path.endsWith(it) }
        }

    private companion object {
        val VOD_EXTENSIONS = listOf(".mp4", ".mkv", ".avi", ".mov", ".m4v", ".wmv", ".flv")
    }
}

/**
 * Liest M3U zeilenweise und gibt jeden Eintrag sofort weiter, statt die ganze Liste
 * im Speicher zu halten. Große Playlists mit 100k Einträgen bleiben so auf dem Fire TV Stick handhabbar.
 */
object M3uParser {
    /**
     * Alle Angaben „Name=Wert“ der Reihe nach. Werte in doppelten, einfachen oder ganz ohne Anführungszeichen (tvg-id=ard.de) –
     * alles kommt in Playlists vor. Von Hand gesucht statt mit einem regulären Ausdruck: Der brauchte auf Android den größten Teil
     * der Zeit, die das Einlesen einer großen Playlist dauert.
     */
    internal inline fun attributes(text: String, onAttribute: (name: String, value: String) -> Unit) {
        var i = 0
        while (i < text.length) {
            if (!isNameChar(text[i])) { i++; continue }
            val start = i
            while (i < text.length && isNameChar(text[i])) i++
            val end = i
            var at = skipSpace(text, i)
            if (at >= text.length || text[at] != '=') continue
            at = skipSpace(text, at + 1)
            if (at >= text.length) return
            val from: Int
            val to: Int
            val quote = text[at]
            if (quote == '"' || quote == '\'') {
                from = at + 1
                to = text.indexOf(quote, from)
                if (to < 0) continue
                i = to + 1
            } else {
                from = at
                while (at < text.length && !text[at].isWhitespace() && text[at] != '"' && text[at] != ',' && text[at] != '\'') at++
                if (at == from) continue
                to = at
                i = at
            }
            onAttribute(text.substring(start, end).lowercase(), text.substring(from, to))
        }
    }

    internal fun isNameChar(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '-' || c == '_'

    internal fun skipSpace(text: String, from: Int): Int {
        var i = from
        while (i < text.length && text[i].isWhitespace()) i++
        return i
    }

    /**
     * Zeilen wie [BufferedReader.readLine], aber nie länger als [max]: Was darüber hinausgeht, fällt weg. Eine Datei ganz ohne Zeilenende (kaputter
     * Server, Fehlerseite) käme sonst als Ganzes in den Arbeitsspeicher.
     */
    internal class Lines(private val reader: java.io.Reader, private val max: Int = 1_000_000) {
        private val buffer = CharArray(16 * 1024)
        private var at = 0
        private var end = 0
        private var afterReturn = false

        fun next(): String? {
            var long: StringBuilder? = null
            var any = false
            while (true) {
                if (at == end) {
                    end = reader.read(buffer).coerceAtLeast(0)
                    at = 0
                    if (end == 0) return if (any) long?.toString().orEmpty() else null
                }
                // „\r\n“ ist ein Zeilenende, nicht zwei.
                if (afterReturn) {
                    afterReturn = false
                    if (buffer[at] == '\n') { at++; continue }
                }
                any = true
                var i = at
                while (i < end && buffer[i] != '\n' && buffer[i] != '\r') i++
                val from = at
                val room = max - (long?.length ?: 0)
                if (i == end) {
                    long = (long ?: StringBuilder()).append(buffer, from, minOf(i - from, room))
                    at = end
                    continue
                }
                afterReturn = buffer[i] == '\r'
                at = i + 1
                return if (long == null) String(buffer, from, minOf(i - from, room)) else long.append(buffer, from, minOf(i - from, room)).toString()
            }
        }
    }

    fun parse(reader: BufferedReader, onEntry: (M3uEntry) -> Unit): M3uHeader {
        val lines = Lines(reader)
        val epgUrls = mutableListOf<String>()
        var pendingInfo: String? = null
        var pendingGroup: String? = null
        var pendingUserAgent: String? = null

        while (true) {
            val raw = lines.next() ?: break
            val line = raw.trim().removePrefix("\uFEFF")
            if (line.isEmpty()) continue

            when {
                line.startsWith("#EXTM3U", ignoreCase = true) -> {
                    attributes(line) { key, value ->
                        if (key == "url-tvg" || key == "x-tvg-url" || key == "tvg-url") {
                            value.split(',').map { it.trim() }.filter { it.isNotEmpty() }.forEach(epgUrls::add)
                        }
                    }
                }
                line.startsWith("#EXTINF", ignoreCase = true) -> {
                    pendingInfo = line
                    pendingGroup = null
                    pendingUserAgent = null
                }
                line.startsWith("#EXTGRP:", ignoreCase = true) -> pendingGroup = line.substring(8).trim()
                line.startsWith("#EXTVLCOPT:", ignoreCase = true) -> {
                    val option = line.substring(11).trim()
                    if (option.startsWith("http-user-agent=", ignoreCase = true)) {
                        pendingUserAgent = option.substringAfter('=').trim()
                    }
                }
                line.startsWith("#") -> Unit
                else -> {
                    val info = pendingInfo ?: continue
                    onEntry(parseEntry(info, line, pendingGroup, pendingUserAgent))
                    pendingInfo = null
                    pendingGroup = null
                    pendingUserAgent = null
                }
            }
        }
        return M3uHeader(epgUrls.distinct())
    }

    private fun parseEntry(info: String, line: String, group: String?, option: String?): M3uEntry {
        // Schreibweise von Kodi: „http://…/1.ts|User-Agent=Name&Referer=…“. Zur Adresse gehört nur der vordere Teil.
        val url = line.substringBefore('|').trim()
        val userAgent = option ?: line.substringAfter('|', "").split('&')
            .firstOrNull { it.trim().startsWith("user-agent=", ignoreCase = true) }?.substringAfter('=')?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
        val body = info.substringAfter(':', "")
        val commaIndex = commaOutsideQuotes(body)
        val attributePart = if (commaIndex >= 0) body.substring(0, commaIndex) else body
        val name = if (commaIndex >= 0) body.substring(commaIndex + 1).trim() else ""

        val attributes = HashMap<String, String>()
        attributes(attributePart) { key, value -> attributes[key] = value.trim() }
        val displayName = name.ifEmpty { attributes["tvg-name"].orEmpty() }.ifEmpty { url.substringAfterLast('/') }
        return M3uEntry(displayName, url, attributes, group, userAgent)
    }

    private fun commaOutsideQuotes(text: String): Int {
        var inQuotes = false
        for (i in text.indices) {
            when (text[i]) {
                '"' -> inQuotes = !inQuotes
                ',' -> if (!inQuotes) return i
            }
        }
        return -1
    }
}
