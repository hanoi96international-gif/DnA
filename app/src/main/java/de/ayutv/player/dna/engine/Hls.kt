package de.ayutv.player.dna.engine

import de.ayutv.data.net.bytesUpTo
import de.ayutv.data.net.AnswerLimit
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** HLS-Wiedergabelisten (RFC 8216): Übersicht der Fassungen und Abschnittslisten. */
object HlsPlaylist {
    class Variant(val url: String, val bandwidth: Long, val width: Int, val height: Int, val codecs: String?, val audioGroup: String?)

    class Rendition(val type: String, val groupId: String?, val language: String?, val name: String?, val url: String?, val isDefault: Boolean,
        /** Mit Beschreibung des Bildes (Hörfilm). */
        val described: Boolean = false,
    )

    class Master(val variants: List<Variant>, val renditions: List<Rendition>)

    class Segment(
        val url: String,
        val durationUs: Long,
        /** Laufende Nummer (EXT-X-MEDIA-SEQUENCE + Index). */
        val sequence: Long,
        val startUs: Long,
        val keyUrl: String?,
        val keyIv: ByteArray?,
        val initUrl: String?,
        val discontinuity: Boolean,
        /** EXT-X-BYTERANGE: (Länge, Start). */
        val byteRange: Pair<Long, Long>?,
        /** Teil von [initUrl], in dem der Kopf steht (alles in einer Datei); null = die ganze Datei. */
        val initRange: Pair<Long, Long>? = null,
    )

    class Media(val segments: List<Segment>, val targetDurationUs: Long, val ended: Boolean, val mediaSequence: Long) {
        val durationUs: Long get() = segments.sumOf { it.durationUs }
    }

    fun isMaster(text: String) = text.contains("#EXT-X-STREAM-INF")

    fun parseMaster(text: String, base: String): Master {
        val variants = ArrayList<Variant>()
        val renditions = ArrayList<Rendition>()
        val lines = text.lines().map { it.trim() }
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            when {
                line.startsWith("#EXT-X-STREAM-INF:") -> {
                    val a = attributes(line.substringAfter(':'))
                    var j = i + 1
                    while (j < lines.size && (lines[j].isEmpty() || lines[j].startsWith("#"))) j++
                    if (j < lines.size) {
                        val res = a["RESOLUTION"]?.split('x')
                        variants += Variant(
                            resolve(base, lines[j]),
                            a["BANDWIDTH"]?.toLongOrNull() ?: a["AVERAGE-BANDWIDTH"]?.toLongOrNull() ?: 0,
                            res?.getOrNull(0)?.toIntOrNull() ?: 0,
                            res?.getOrNull(1)?.toIntOrNull() ?: 0,
                            a["CODECS"],
                            a["AUDIO"],
                        )
                    }
                    i = j
                }
                line.startsWith("#EXT-X-MEDIA:") -> {
                    val a = attributes(line.substringAfter(':'))
                    renditions += Rendition(
                        a["TYPE"] ?: "", a["GROUP-ID"], a["LANGUAGE"] ?: languageFromName(a["NAME"]), a["NAME"], a["URI"]?.let { resolve(base, it) }, a["DEFAULT"] == "YES",
                        described = a["CHARACTERISTICS"].orEmpty().contains("describes-video"),
                    )
                }
            }
            i++
        }
        return Master(variants, renditions)
    }

    fun parseMedia(text: String, base: String): Media {
        val segments = ArrayList<Segment>()
        var target = 6_000_000L
        var sequence = 0L
        var ended = false
        var duration = 0L
        var keyUrl: String? = null
        var keyIv: ByteArray? = null
        var initUrl: String? = null
        var initRange: Pair<Long, Long>? = null
        var discontinuity = false
        var start = 0L
        var range: Pair<Long, Long>? = null
        var nextRangeStart = 0L
        var index = 0L
        for (raw in text.lines()) {
            val line = raw.trim()
            when {
                line.isEmpty() -> Unit
                line.startsWith("#EXT-X-TARGETDURATION:") -> target = (line.substringAfter(':').toDoubleOrNull() ?: 6.0).times(1_000_000).toLong()
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> sequence = line.substringAfter(':').trim().toLongOrNull() ?: 0
                line.startsWith("#EXT-X-ENDLIST") -> ended = true
                line.startsWith("#EXTINF:") -> duration = (line.substringAfter(':').substringBefore(',').toDoubleOrNull() ?: 0.0).times(1_000_000).toLong()
                line.startsWith("#EXT-X-DISCONTINUITY") && !line.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE") -> discontinuity = true
                line.startsWith("#EXT-X-KEY:") -> {
                    val a = attributes(line.substringAfter(':'))
                    if (a["METHOD"] == "AES-128") {
                        keyUrl = a["URI"]?.let { resolve(base, it) }
                        keyIv = a["IV"]?.let(::hexIv)
                    } else {
                        keyUrl = null
                        keyIv = null
                    }
                }
                line.startsWith("#EXT-X-MAP:") -> {
                    val a = attributes(line.substringAfter(':'))
                    initUrl = a["URI"]?.let { resolve(base, it) }
                    initRange = a["BYTERANGE"]?.let { v -> v.substringBefore('@').toLongOrNull()?.let { it to (v.substringAfter('@', "0").toLongOrNull() ?: 0L) } }
                }
                line.startsWith("#EXT-X-BYTERANGE:") -> {
                    val v = line.substringAfter(':')
                    val length = v.substringBefore('@').toLongOrNull() ?: 0
                    val offset = if ('@' in v) v.substringAfter('@').toLongOrNull() ?: 0 else nextRangeStart
                    range = length to offset
                    nextRangeStart = offset + length
                }
                line.startsWith("#") -> Unit
                else -> {
                    segments += Segment(resolve(base, line), duration, sequence + index, start, keyUrl, keyIv, initUrl, discontinuity, range, initRange)
                    start += duration
                    index++
                    discontinuity = false
                    range = null
                }
            }
        }
        return Media(segments, target, ended, sequence)
    }

    /** Attribute einer Zeile, auch mit Anführungszeichen und Kommas darin. */
    fun attributes(text: String): Map<String, String> {
        val out = HashMap<String, String>()
        var i = 0
        while (i < text.length) {
            val eq = text.indexOf('=', i)
            if (eq < 0) break
            val key = text.substring(i, eq).trim().trimStart(',')
            var j = eq + 1
            val value: String
            if (j < text.length && text[j] == '"') {
                val close = text.indexOf('"', j + 1).let { if (it < 0) text.length else it }
                value = text.substring(j + 1, close)
                j = close + 1
            } else {
                val comma = text.indexOf(',', j).let { if (it < 0) text.length else it }
                value = text.substring(j, comma)
                j = comma
            }
            out[key.trim()] = value
            i = j + 1
        }
        return out
    }

    fun resolve(base: String, ref: String): String =
        if (ref.startsWith("http://") || ref.startsWith("https://")) ref
        else base.toHttpUrlOrNull()?.resolve(ref)?.toString() ?: ref

    private fun hexIv(hex: String): ByteArray? {
        val h = hex.removePrefix("0x").removePrefix("0X").padStart(32, '0')
        return runCatching { ByteArray(16) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() } }.getOrNull()
    }

    fun sequenceIv(sequence: Long): ByteArray = ByteArray(16).also { iv -> for (k in 0 until 8) iv[15 - k] = ((sequence shr (8 * k)) and 0xFF).toByte() }

    /**
     * Fassung wählen: die beste, die das Gerät flüssig dekodiert ([maxHeight]) und die die Leitung trägt ([maxBandwidth]);
     * ohne Angaben die höchste.
     */
    fun choose(variants: List<Variant>, maxHeight: Int, maxBandwidth: Long): Variant? {
        if (variants.isEmpty()) return null
        val fitting = variants.filter { (it.height == 0 || it.height <= maxHeight) && (maxBandwidth <= 0 || it.bandwidth <= maxBandwidth) }
        return (fitting.ifEmpty { listOf(variants.minBy { it.bandwidth }) }).maxBy { it.bandwidth * 10_000L + it.height }
    }

    /**
     * Eigene Tonliste zu [variant]: in der Sprache [language], sonst die als Standard markierte. Null = der Ton steckt in den
     * Abschnitten der Fassung selbst (keine Gruppe, oder der gewählte Eintrag hat keine eigene Adresse).
     */
    fun audioFor(master: Master, variant: Variant, language: String?): Rendition? {
        val group = master.renditions.filter { it.type == "AUDIO" && variant.audioGroup != null && it.groupId == variant.audioGroup }
        // Hörfilm-Fassungen nie von selbst, außer es gibt nichts anderes.
        val usual = group.filterNot { it.described }.ifEmpty { group }
        val wanted = usual.filter { language != null && sameLanguage(it.language, language) }.ifEmpty { usual }
        return (wanted.firstOrNull { it.isDefault } ?: wanted.firstOrNull())?.takeIf { it.url != null }
    }

    /** „de“, „de-DE“, „deu“ und „ger“ sind dieselbe Sprache. */
    internal fun sameLanguage(a: String?, b: String): Boolean {
        fun code(s: String) = s.lowercase().substringBefore('-').substringBefore('_').let { c ->
            runCatching { java.util.Locale.forLanguageTag(c).isO3Language }.getOrNull()?.ifEmpty { null } ?: c
        }.let { OLD_CODES[it] ?: it }
        return a != null && code(a) == code(b)
    }

    private val OLD_CODES = mapOf("ger" to "deu", "fre" to "fra", "dut" to "nld", "cze" to "ces", "gre" to "ell", "rum" to "ron", "slo" to "slk", "per" to "fas", "chi" to "zho")
}

/**
 * Lädt die Abschnitte einer HLS-Liste nacheinander und gibt ihre Bytes bzw. Proben weiter. Live: hält Abstand zum Ende
 * (drei Abschnitte) und lädt die Liste nach; Filme: von der gewünschten Stelle an. AES-128 wird entschlüsselt. TS-Abschnitte
 * gehen als Strom an den TS-Leser, fMP4-Abschnitte (mit EXT-X-MAP) an den MP4-Leser.
 */
internal class HlsLoader(
    private val http: OkHttpClient,
    private val userAgent: String?,
    @Volatile var running: () -> Boolean,
    private val maxHeight: Int,
    private val maxBandwidth: Long,
    /** Gewünschte Sprache, falls der Ton in eigenen Listen liegt. */
    private val audioLanguage: () -> String? = { null },
) {
    /** Eigene Tonliste zur gewählten Fassung und ihr Lader; null = der Ton steckt im Bild-Strom. */
    var audioRendition: HlsPlaylist.Rendition? = null
        private set
    var audio: HlsLoader? = null
        private set
    var media: HlsPlaylist.Media? = null
        private set
    var mediaUrl: String? = null
        private set
    var live = true
        private set
    private var lastSequence = -1L
    /** Die Adresse des Senders, solange noch offen ist, ob er selbst kommt oder ein Ersatzfilm ([SenderCheck]). */
    private var unproven: String? = null
    private val keys = HashMap<String, ByteArray>()
    private val inits = HashMap<String, ByteArray>()
    @Volatile private var call: okhttp3.Call? = null

    /** Laufenden Abruf abbrechen (Spulen, Stopp), ohne zu warten. */
    fun abort() {
        call?.cancel()
        call = null
        audio?.abort()
    }

    private fun fetch(request: Request): ByteArray {
        val current = http.newCall(request)
        call = current
        if (!running()) throw IOException("abgebrochen")
        current.execute().use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
            return r.body.bytesUpTo(AnswerLimit.PIECE)
        }
    }

    fun get(url: String): ByteArray =
        fetch(Request.Builder().url(url).apply { userAgent?.let { header("User-Agent", it) } }.build())

    private fun getRange(url: String, range: Pair<Long, Long>?): ByteArray {
        if (range == null) return get(url)
        return fetch(
            Request.Builder().url(url).header("Range", "bytes=${range.second}-${range.second + range.first - 1}")
                .apply { userAgent?.let { header("User-Agent", it) } }.build(),
        )
    }

    /** Übersicht bzw. Abschnittsliste laden und eine Fassung wählen. */
    fun open(url: String) {
        unproven = url
        val text = String(get(url), Charsets.UTF_8)
        if (HlsPlaylist.isMaster(text)) {
            val master = HlsPlaylist.parseMaster(text, url)
            val variant = HlsPlaylist.choose(master.variants, maxHeight, maxBandwidth) ?: throw IOException("HLS ohne Fassung")
            DnaLog.i(TAG, "HLS: ${variant.width}×${variant.height} ${variant.bandwidth / 1000} kbit/s von ${master.variants.size}")
            mediaUrl = variant.url
            audioRendition = HlsPlaylist.audioFor(master, variant, audioLanguage())
            audio = audioRendition?.let { sound ->
                DnaLog.i(TAG, "HLS: Ton in eigener Liste (${sound.language ?: "?"}, ${sound.name ?: "ohne Namen"})")
                HlsLoader(http, userAgent, { running() }, maxHeight, maxBandwidth).also { it.mediaUrl = sound.url }
            }
            reload()
        } else {
            mediaUrl = url
            media = HlsPlaylist.parseMedia(text, url)
        }
        live = media?.ended != true
    }

    fun reload() {
        val url = mediaUrl ?: return
        media = HlsPlaylist.parseMedia(String(get(url), Charsets.UTF_8), url)
        live = media?.ended != true
    }

    /** Erster Abschnitt: Live drei vor dem Ende, sonst der, in dem [startUs] liegt. */
    fun firstSegment(startUs: Long): HlsPlaylist.Segment? {
        val m = media ?: return null
        val s = if (live) m.segments.getOrNull((m.segments.size - 3).coerceAtLeast(0))
        else m.segments.lastOrNull { it.startUs <= startUs } ?: m.segments.firstOrNull()
        // Dieser Abschnitt ist damit vergeben. Früher lieferte ihn [nextSegment] gleich noch einmal: Filme als HLS spielten ihren
        // Anfang doppelt, Aufnahmen begannen zweimal.
        lastSequence = s?.sequence ?: -1
        return s
    }

    /** Eigene Tonliste: der Abschnitt, der spätestens mit [picture] aus [list] beginnt (davor Liegendes fällt später weg). */
    fun firstSegmentFor(picture: HlsPlaylist.Segment, list: HlsPlaylist.Media): HlsPlaylist.Segment? {
        val m = media ?: return null
        val at = if (!live) m.segments.indexOfLast { it.startUs <= picture.startUs }
        else {
            // Live zählen beide Listen vom Ende her. Die Tonliste kam später und kann schon einen Abschnitt weiter sein.
            val fromEndUs = list.durationUs - picture.startUs
            m.segments.indexOfLast { m.durationUs - it.startUs >= fromEndUs } - 1
        }
        val s = m.segments.getOrNull(at.coerceAtLeast(0))
        lastSequence = s?.sequence ?: -1
        return s
    }

    /** Nächster Abschnitt; Live wird die Liste nachgeladen, bis es einen gibt. Null = Ende. */
    fun nextSegment(): HlsPlaylist.Segment? {
        while (running()) {
            val m = media ?: return null
            take(m)?.let { return it }
            if (!live) return null
            Thread.sleep((m.targetDurationUs / 2000).coerceIn(500, 5_000))
            refresh()
        }
        return null
    }

    /** Wie [nextSegment], fragt aber sofort nach und wartet höchstens [maxWaitMs]. Null = (noch) keiner da. */
    fun nextSegmentSoon(maxWaitMs: Long): HlsPlaylist.Segment? {
        val until = System.nanoTime() / 1_000_000 + maxWaitMs
        while (running()) {
            media?.let { m -> take(m)?.let { return it } }
            if (media != null && !live) return null
            refresh()
            media?.let { m -> take(m)?.let { return it } }
            if (System.nanoTime() / 1_000_000 + ASK_AGAIN_MS > until) return null
            Thread.sleep(ASK_AGAIN_MS)
        }
        return null
    }

    /** So oft hintereinander ließ sich die Liste nicht mehr nachladen (Zugang abgelaufen, Störung). */
    @Volatile var listFailures = 0
        private set

    /** Nach dem erneuten [open] dort weiter, wo Nummer [sequence] endete. */
    fun resumeAfter(sequence: Long) {
        lastSequence = sequence
        catchUp()
    }

    /** Neue Uhr im Bild: Was in dieser Liste noch davor liegt, überspringen (falls sie den Wechsel auch kennt). */
    fun skipToDiscontinuity() {
        media?.segments?.firstOrNull { it.sequence > lastSequence && it.discontinuity }?.let { lastSequence = it.sequence - 1 }
    }

    private fun take(m: HlsPlaylist.Media): HlsPlaylist.Segment? =
        m.segments.firstOrNull { it.sequence > lastSequence }?.also { lastSequence = it.sequence }

    private fun refresh() {
        runCatching { reload() }.onSuccess { listFailures = 0 }.onFailure {
            listFailures++
            DnaLog.i(TAG, "HLS-Liste: ${it.message}")
        }
        catchUp()
    }

    /** Passt [lastSequence] nicht mehr zur Liste, dorthin gehen, wo es weitergeht. */
    private fun catchUp() {
        val now = media?.segments?.takeIf { it.isNotEmpty() } ?: return
        when {
            // Zu weit zurückgefallen (Liste ist weitergerückt): beim ältesten noch vorhandenen weiter.
            lastSequence < now.first().sequence - 1 -> lastSequence = now.first().sequence - 1
            // Der Sender zählt nach einem Neustart wieder von vorn: Auf die alte Nummer zu warten hieße, dass nie mehr etwas kommt.
            // (Ein, zwei Nummern zurück sind nur eine etwas ältere Kopie der Liste.)
            lastSequence > now.last().sequence + now.size + 2 -> {
                DnaLog.i(TAG, "HLS-Liste beginnt neu (Nummer $lastSequence → ${now.last().sequence})")
                lastSequence = now[(now.size - 3).coerceAtLeast(0)].sequence - 1
            }
        }
    }

    /** Abschnitt laden (entschlüsselt). */
    fun load(segment: HlsPlaylist.Segment): ByteArray {
        var data = getRange(segment.url, segment.byteRange)
        val keyUrl = segment.keyUrl
        if (keyUrl != null) {
            val key = keys.getOrPut(keyUrl) { get(keyUrl) }
            val iv = segment.keyIv ?: HlsPlaylist.sequenceIv(segment.sequence)
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            data = cipher.doFinal(data)
        }
        unproven?.let { if (!live || segment.initUrl != null || SenderCheck.admit(it, data)) unproven = null }
        return data
    }

    fun init(segment: HlsPlaylist.Segment): ByteArray? =
        segment.initUrl?.let { url -> inits.getOrPut("$url ${segment.initRange}") { getRange(url, segment.initRange) } }

    companion object {
        private const val TAG = "DnaHls"
        private const val ASK_AGAIN_MS = 500L
    }
}
