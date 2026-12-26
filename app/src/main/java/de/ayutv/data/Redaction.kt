package de.ayutv.data

import de.ayutv.data.net.AppProxy
import java.util.concurrent.ConcurrentHashMap

/**
 * Für alles, was die App aufschreibt oder zeigt, wenn etwas schiefgeht (Systemprotokoll, Fehlerberichte, Absturzmeldungen): Nichts
 * darin führt zum Nutzer oder zu seinem Anbieter zurück. Aus Adressen werden Namen wie „Anbieter 1“, „Proxy 1“ oder „Server 3“,
 * aus IP-Adressen „IP“, Zugangsdaten verschwinden ganz. Öffentliche Dienste, die jede DnA-TV benutzt, bleiben lesbar.
 */
object Redaction {
    /** „http://Anbieter 1/…“ ist schon bearbeitet: Texte laufen oft zweimal hier durch (beim Merken und im Bericht). */
    private val URL = Regex("""(?i)\b([a-z][a-z0-9+.\-]{1,9})://(?![^/\n]{1,40}/…)(?:[^\s/@"'<>]+@)?(\[[0-9a-f:.]+]|[^\s/:?#"'<>)\]]+)(:\d+)?[^\s"'<>]*""")
    private val STREAM_PATH = Regex("""/(live|movie|series|timeshift)/[^/\s]+/[^/\s]+/\S*""")
    private val SECRET = Regex("""(?i)\b(password|passwort|pass|pwd|username|user|token|api[-_]?key|apikey|key|auth|authorization)(["']?\s*[=:]\s*["']?)[^\s&"',;]+""")
    private val LONG_ID = Regex("""\b[A-Za-z0-9_\-]{28,}\b""")
    private val MAIL = Regex("""[\w.+-]+@[\w-]+\.[\w.-]+""")
    private val MAC = Regex("""(?i)\b[0-9a-f]{2}([:-])[0-9a-f]{2}(?:\1[0-9a-f]{2}){4}\b""")
    private val IPV4 = Regex("""(?<![\d.])(\d{1,3}(?:\.\d{1,3}){3})(?![\d]|\.\d)(:\d{1,5})?""")
    /** Mindestens zwei Doppelpunkte, darunter „::“ oder sieben: Uhrzeiten („13:06:22“) sind keine Adressen. */
    private val IPV6 = Regex("""(?i)(?<![\w:])(?=[0-9a-f:]*(?:::|(?::[0-9a-f]{1,4}){7}))[0-9a-f]{0,4}(?::[0-9a-f]{0,4}){2,7}(?:%\w+)?(?![\w:])""")
    private val HOST = Regex("""(?<![\w.@$-])((?:[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?\.)+[A-Za-z]{2,})(?![\w-]|\.\w)(:\d{2,5}\b)?""")
    /** Geräte im Heimnetz heißen oft nach ihrem Besitzer. Ohne Punkt stehen sie in Fehlermeldungen des Systems nur an diesen Stellen. */
    private val DEVICE = Regex("""(?<=\bhost ")[^"\s]+(?=")|(?<![\w.$/-])[A-Za-z][\w-]*(?=/(?:IP|Heimnetz|Gerät)\b)""")
    private const val MIN_SECRET = 4
    private const val MAX_NAMES = 400

    /** Dienste, die jede DnA-TV benutzt: Sie verraten nichts über den Nutzer, und ohne sie wäre ein Bericht nicht zu deuten. */
    private val PUBLIC = setOf(
        "opensubtitles.com", "opensubtitles.org", "deepl.com", "github.com", "githubusercontent.com", "huggingface.co", "hf.co",
        "tmdb.org", "themoviedb.org", "openligadb.de", "epgshare01.online", "open-epg.com", "iptv-epg.org", "mjh.nz", "flagcdn.com",
        "wikimedia.org", "wikipedia.org", "cloudflare.com", "ovh.net", "ipwho.is", "country.is", "espn.com", "espncdn.com", "google.com", "example.com",
    )
    private val TLDS = setOf(
        "com", "net", "org", "tv", "me", "xyz", "cc", "io", "live", "top", "online", "site", "club", "pro", "info", "biz", "co", "de", "eu", "uk", "nl", "at",
        "ch", "fr", "es", "it", "pl", "ro", "se", "no", "dk", "ru", "to", "ws", "vip", "shop", "store", "stream", "link", "dev", "host", "one", "world", "sbs",
        "lol", "icu", "fun", "space", "website", "in", "su", "us", "ca", "cloud", "digital", "media", "network", "app", "pw", "is", "li", "lu", "be", "gg", "ink", "id",
        "box", "mom", "win", "bid", "click", "rocks", "ninja", "cfd", "cyou", "lat", "quest", "monster", "buzz", "ai", "nu", "im", "sx", "vc", "bz", "ie", "pt", "gr", "cz",
        "sk", "hu", "si", "hr", "rs", "bg", "ua", "tr", "ir", "ae", "vn", "jp", "cn", "au", "nz", "mx", "br", "za",
    )
    private val PACKAGES = listOf("de.ayutv", "com.", "org.", "net.", "io.", "java.", "javax.", "android.", "androidx.", "kotlin.", "kotlinx.", "okhttp3.", "okio.", "coil3.", "dalvik.", "libcore.", "sun.", "jdk.")

    /** Eigene Zugangsdaten (Passwörter, Benutzernamen, Schlüssel): verschwinden überall wörtlich. */
    @Volatile var secrets: Collection<String> = emptyList()
        set(value) { field = value.map { it.trim() }.filter { it.length >= MIN_SECRET }.distinct().sortedByDescending { it.length } }

    /** Server → Name. Gilt nur bis zum Ende der App und steht nirgends geschrieben. */
    private val names = ConcurrentHashMap<String, String>()
    private val numbers = java.util.concurrent.atomic.AtomicInteger()

    /** Diesen Server ab jetzt [name] nennen („Anbieter 1“, „Proxy 1“). */
    fun name(host: String?, name: String) {
        val h = host?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return
        if (isIp(h) || kept(h).let { it == null || it == "Heimnetz" }) names[h] = name
    }

    /** Mit diesem Server spricht die App: Sein Name kann jederzeit in einer Fehlermeldung stehen. */
    fun saw(host: String?) {
        label(host ?: return)
    }

    /** Wie [host] in Protokollen und Berichten heißt. */
    fun label(host: String): String {
        val h = host.trim().trim('[', ']').trimEnd('.').lowercase()
        names[h]?.let { return it }
        kept(h)?.let { return it }
        if (isIp(h)) return "IP"
        if (names.size >= MAX_NAMES) return "Server"
        return names.getOrPut(h) { "Server ${numbers.incrementAndGet()}" }
    }

    /** Gerät selbst, Heimnetz und öffentliche Dienste: kein Name nötig. null = gehört verborgen. */
    private fun kept(h: String): String? = when {
        h == "localhost" || h.startsWith("127.") || h == "::1" -> "Gerät"
        h == "1.1.1.1" || h == "1.0.0.1" -> "Cloudflare"
        h == "8.8.8.8" || h == "8.8.4.4" -> "Google"
        AppProxy.isLocal(h) -> "Heimnetz"
        PUBLIC.any { h == it || h.endsWith(".$it") } -> h
        else -> null
    }

    private fun isIp(h: String) = ':' in h || h.isNotEmpty() && h.all { it.isDigit() || it == '.' }

    /** [text] ohne Zugangsdaten, Adressen und Kennungen; [own] zusätzlich zu [secrets]. */
    fun apply(text: String, own: Collection<String> = emptyList()): String {
        var t = text
        val words = if (own.isEmpty()) secrets else (secrets + own.map { it.trim() }.filter { it.length >= MIN_SECRET }).distinct().sortedByDescending { it.length }
        for (secret in words) if (secret in t) t = t.replace(secret, "***")
        // Die meisten Zeilen enthalten nichts davon: gleich weiter.
        if (t.none { it == '.' || it == ':' || it == '=' || it == '/' }) return if (t.length >= 28) t.replace(LONG_ID, "***") else t
        return t
            .replace(URL) { m -> "${m.groupValues[1]}://${label(m.groupValues[2])}/…" }
            .replace(STREAM_PATH) { m -> "/${m.groupValues[1]}/…" }
            .replace(SECRET) { m -> "${m.groupValues[1]}${m.groupValues[2]}***" }
            .replace(MAIL, "***@***")
            .replace(MAC, "Kennung")
            .replace(IPV6) { m -> if (m.value.count { it == ':' } < 2 || m.value.none { it != ':' }) m.value else label(m.value.substringBefore('%')) }
            .replace(IPV4) { m -> if (m.groupValues[1].split('.').any { it.toInt() > 255 }) m.value else label(m.groupValues[1]) }
            .replace(HOST) { m -> if (hidden(m.groupValues[1])) label(m.groupValues[1]) else m.value }
            .replace(DEVICE) { m -> label(m.value) }
            .replace(LONG_ID, "***")
    }

    /** Ist das ein Servername, der verborgen gehört (und keine Klasse, Datei oder Versionsnummer)? */
    private fun hidden(token: String): Boolean {
        val t = token.lowercase()
        if (names.containsKey(t)) return true
        if (PACKAGES.any { t.startsWith(it) }) return false
        if (AppProxy.isHomeName(t)) return true
        return token == t && kept(t) == null && t.substringAfterLast('.') in TLDS
    }

    /** Fehler mit denselben Stellen im Code, aber ohne Adressen in den Meldungen (für die Absturzmeldung des Systems). */
    fun clean(error: Throwable, depth: Int = 0): Throwable =
        RuntimeException(apply(error.toString())).also { copy ->
            copy.stackTrace = error.stackTrace
            if (depth < 5) error.cause?.takeIf { it !== error }?.let { copy.initCause(clean(it, depth + 1)) }
        }
}
