package de.ayutv.data.parse

import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.SequenceInputStream

data class XmltvProgramme(
    val channelId: String,
    val start: Long,
    val stop: Long,
    val title: String,
    val description: String?,
    val category: String?,
    val subtitle: String? = null,
    val icon: String? = null,
    /** de.ayutv.data.db.ProgrammeFlags */
    val flags: Int = 0,
)

/**
 * Streaming-Parser für XMLTV. [wanted] filtert Programme früh heraus (unbekannte Sender,
 * Zeitraum außerhalb des Fensters), damit nur das in die Datenbank kommt, was angezeigt wird.
 */
class XmltvParser(private val parser: XmlPullParser) {
    private companion object {
        val ENTITY = Regex("&(#\\d{1,6}|#[xX][0-9a-fA-F]{1,5}|amp|quot|apos|lt|gt|nbsp);")
        val NAMED = mapOf("amp" to '&'.code, "quot" to '"'.code, "apos" to '\''.code, "lt" to '<'.code, "gt" to '>'.code, "nbsp" to ' '.code)
        // Gleiche Werte wie de.ayutv.data.db.ProgrammeFlags (der Parser bleibt ohne Datenbank-Abhängigkeit).
        const val REPEAT = 1
        const val LIVE = 2
        const val PREMIERE = 4
        /** Mehr kaputte Stellen: Das ist kein TV-Guide mehr. */
        const val MAX_SKIPPED = 500
    }

    /** Gibt höchstens 2 KB auf einmal heraus: Was der XML-Leser schon geholt hat, geht an einer kaputten Stelle verloren. */
    private class SmallReads(input: InputStream) : FilterInputStream(input) {
        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, minOf(len, 2048))
        override fun available() = 0
    }

    /** Sender des EPGs (Kennung → Anzeigenamen), um Sender der Playlist zuzuordnen ([EpgMatcher]). */
    val channels = LinkedHashMap<String, MutableList<String>>()

    /** Senderlogo laut EPG (`<channel><icon src>`), für Sender, deren Playlist kein Logo hat. */
    val channelIcons = HashMap<String, String>()

    /** So viele kaputte Stellen wurden übersprungen. */
    var skipped = 0
        private set

    /**
     * Liest den ganzen TV-Guide. Eine kaputte Stelle (loses „<“ im Text, verdrehte Zeichen) kostet nur die Sendungen gleich
     * dahinter: Es geht beim nächsten Eintrag weiter. Vorher verwarf sie die ganze Datei, bei jedem Abgleich aufs Neue. Fehler
     * beim Laden kommen beim Aufrufer an, nachdem er alles bekommen hat, was bis dahin geladen war.
     */
    fun parse(
        input: InputStream,
        wanted: (channelId: String, start: Long, stop: Long) -> Boolean,
        onProgramme: (XmltvProgramme) -> Unit,
    ) {
        // Fehler aus den Aufrufen des Imports (Abbruch, Datenbank) sind keine kaputte Stelle.
        var foreign: Throwable? = null
        fun <T> outside(block: () -> T): T = try { block() } catch (e: Throwable) { foreign = e; throw e }
        val source = ProgrammeSieve(input) { id, start, stop -> outside { wanted(id, start, stop) } }
        var part: InputStream = source
        var encoding: String? = null
        while (true) {
            try {
                return parsePart(part, encoding, { id, start, stop -> outside { wanted(id, start, stop) } }) { outside { onProgramme(it) } }
            } catch (e: Exception) {
                if (foreign != null || e is IOException) throw e
                encoding = encoding ?: runCatching { parser.inputEncoding }.getOrNull() ?: "UTF-8"
                val next = if (skipped < MAX_SKIPPED) nextEntry(source) else null
                if (next == null) throw if (e is XmlPullParserException) e else IOException("TV-Guide unlesbar", e)
                skipped++
                part = SequenceInputStream("<tv>$next".byteInputStream(), source)
            }
        }
    }

    /** Bis zum nächsten Sender oder zur nächsten Sendung lesen; liefert den Anfang des Elements, null am Ende der Datei. */
    private fun nextEntry(source: InputStream): String? {
        val tag = StringBuilder(12)
        var open = false
        while (true) {
            val b = source.read()
            when {
                b < 0 -> return null
                b == '<'.code -> { tag.setLength(0); open = true }
                !open -> Unit
                b <= ' '.code -> {
                    val name = tag.toString()
                    if (name == "programme" || name == "channel") return "<$name "
                    open = false
                }
                tag.length >= 9 -> open = false
                else -> tag.append(b.toChar())
            }
        }
    }

    private fun parsePart(
        input: InputStream,
        encoding: String?,
        wanted: (channelId: String, start: Long, stop: Long) -> Boolean,
        onProgramme: (XmltvProgramme) -> Unit,
    ) {
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        // Viele EPGs enthalten "&nbsp;" oder ein loses "&": tolerant lesen statt den ganzen Import abzubrechen.
        runCatching { parser.setFeature("http://xmlpull.org/v1/doc/features.html#relaxed", true) }
        parser.setInput(SmallReads(input), encoding)

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                when (parser.name) {
                    "channel" -> readChannel()
                    "programme" -> readProgramme(wanted)?.let(onProgramme)
                }
            }
            event = parser.next()
        }
    }

    /**
     * Nächstes Teil innerhalb eines Eintrags. Beginnt darin ein neuer Eintrag, ist die Verschachtelung kaputt (loses „<“ im Text:
     * Der Leser von Android hält es für ein Element und meldet nichts) – sonst schluckte dieser Eintrag den ganzen Rest der Datei.
     */
    private fun inner(): Int = parser.next().also {
        if (it == XmlPullParser.START_TAG && (parser.name == "programme" || parser.name == "channel")) {
            throw XmlPullParserException("${parser.name} in einem anderen Eintrag")
        }
    }

    private fun readChannel() {
        val id = parser.getAttributeValue(null, "id")?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val names = channels.getOrPut(id) { ArrayList(2) }
        val depth = parser.depth
        while (true) {
            val event = inner()
            if (event == XmlPullParser.END_DOCUMENT) return
            if (event == XmlPullParser.END_TAG && parser.depth == depth) return
            if (event == XmlPullParser.START_TAG && parser.name == "display-name") {
                val name = readText()
                if (name.isNotBlank()) names += name.trim()
            } else if (event == XmlPullParser.START_TAG && parser.name == "icon" && id !in channelIcons) {
                parser.getAttributeValue(null, "src")?.trim()?.takeIf { it.startsWith("http") }?.let { channelIcons[id] = it }
            }
        }
    }

    private fun readProgramme(wanted: (String, Long, Long) -> Boolean): XmltvProgramme? {
        val channel = parser.getAttributeValue(null, "channel")?.trim()
        val start = parser.getAttributeValue(null, "start")?.let(XmltvTime::parse)
        val stop = parser.getAttributeValue(null, "stop")?.let(XmltvTime::parse)
        if (channel == null || start == null || stop == null || !wanted(channel, start, stop)) {
            skipElement()
            return null
        }

        var title: String? = null
        var subtitle: String? = null
        var icon: String? = null
        var flags = 0
        var description: String? = null
        var category: String? = null
        val depth = parser.depth
        while (true) {
            val event = inner()
            if (event == XmlPullParser.END_DOCUMENT) break
            if (event == XmlPullParser.END_TAG && parser.depth == depth) break
            if (event == XmlPullParser.START_TAG) {
                when (parser.name) {
                    "title" -> if (title == null) title = readText()
                    "sub-title" -> if (subtitle == null) subtitle = readText()
                    "icon" -> {
                        if (icon == null) icon = parser.getAttributeValue(null, "src")?.trim()?.takeIf { it.startsWith("http") }
                        skipElement()
                    }
                    "previously-shown" -> { flags = flags or REPEAT; skipElement() }
                    "live" -> { flags = flags or LIVE; skipElement() }
                    "premiere", "new" -> { flags = flags or PREMIERE; skipElement() }
                    "desc" -> if (description == null) description = readText()
                    "category" -> if (category == null) category = readText()
                    else -> skipElement()
                }
            }
        }
        return XmltvProgramme(
            channel, start, stop, title?.let(::readable)?.trim().orEmpty(), description?.let(::readable)?.trim(), category?.trim(),
            subtitle?.let(::readable)?.trim()?.takeIf { it.isNotEmpty() },
            icon,
            flags,
        )
    }

    /** Manche Listen verschlüsseln Zeichen doppelt: Im Guide stand dann „Let&#039;s go“ statt „Let's go“. */
    private fun readable(text: String): String = if ('&' !in text) text else ENTITY.replace(text) { found ->
        val name = found.groupValues[1]
        val code = when {
            name.startsWith("#x", ignoreCase = true) -> name.drop(2).toInt(16)
            name.startsWith("#") -> name.drop(1).toInt()
            else -> NAMED.getValue(name)
        }
        if (code >= 0x20 && Character.isValidCodePoint(code)) String(Character.toChars(code)) else found.value
    }

    /** Liest den Text eines Elements und steht danach auf dessen END_TAG. */
    private fun readText(): String {
        val builder = StringBuilder()
        val depth = parser.depth
        while (true) {
            when (inner()) {
                XmlPullParser.TEXT, XmlPullParser.CDSECT -> builder.append(parser.text)
                XmlPullParser.END_TAG -> if (parser.depth == depth) return builder.toString()
                XmlPullParser.END_DOCUMENT -> return builder.toString()
            }
        }
    }

    private fun skipElement() {
        val depth = parser.depth
        while (true) {
            val event = inner()
            if (event == XmlPullParser.END_DOCUMENT) return
            if (event == XmlPullParser.END_TAG && parser.depth == depth) return
        }
    }
}

/**
 * Lässt Sendungen, die niemand braucht ([wanted]), gar nicht erst zum XML-Leser: Er zerlegt sonst auch deren Titel und Beschreibung Zeichen
 * für Zeichen. In den Quellen stehen meist weit mehr Sender als in der Playlist, und bei großen Playlists sind es acht Quellen.
 *
 * Alles andere geht unverändert durch, auch Sendungen, bei denen sich das hier nicht sicher sagen lässt (Umlaute oder „&“ in der Kennung,
 * fehlende Zeiten): Über sie entscheidet danach der Parser. Vor der ersten Sendung endet ein Lesen, damit [wanted] erst gefragt wird,
 * wenn der Parser alles davor (die Sender) schon kennt. Bricht das Laden ab, kommt erst alles heraus, was schon da ist, dann der Fehler.
 */
internal class ProgrammeSieve(private val input: InputStream, private val wanted: (channelId: String, start: Long, stop: Long) -> Boolean) : InputStream() {
    private var buffer = ByteArray(64 * 1024)
    private var pos = 0
    private var limit = 0
    /** Bis hier darf alles hinaus. */
    private var open = 0
    /** Die erste Sendung ist erreicht: Ab jetzt darf ein Lesen auch mehrere umfassen. */
    private var asked = false
    /** Das Laden ist abgebrochen: gilt erst, wenn alles davor heraus ist. */
    private var failure: IOException? = null
    private val single = ByteArray(1)

    override fun available() = 0
    override fun close() = input.close()
    override fun read(): Int = if (read(single, 0, 1) < 0) -1 else single[0].toInt() and 0xff

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        var n = 0
        while (n < len) {
            if (open == pos) {
                if (n > 0 && !asked || !decide()) break
                continue
            }
            val part = minOf(len - n, open - pos)
            System.arraycopy(buffer, pos, b, off + n, part)
            pos += part
            n += part
        }
        if (n == 0 && len > 0) failure?.let { throw it }
        return if (n == 0 && len > 0) -1 else n
    }

    /** Mindestens [count] Bytes ab [pos] bereithalten; false = die Datei endet vorher oder das Laden ist abgebrochen. */
    private fun ensure(count: Int): Boolean {
        while (limit - pos < count) {
            if (pos > 0) {
                System.arraycopy(buffer, pos, buffer, 0, limit - pos)
                limit -= pos
                pos = 0
                open = 0
            }
            if (limit == buffer.size) buffer = buffer.copyOf(buffer.size * 2)
            if (failure != null) return false
            val n = try {
                input.read(buffer, limit, buffer.size - limit)
            } catch (e: IOException) {
                failure = e
                return false
            }
            if (n < 0) return false
            limit += n
        }
        return true
    }

    private fun startsWith(at: Int, text: ByteArray): Boolean {
        for (i in text.indices) if (buffer[at + i] != text[i]) return false
        return true
    }

    /** Beginnt bei [at] (vollständig im Puffer) eine Sendung? */
    private fun isProgramme(at: Int) = startsWith(at, PROGRAMME) && buffer[at + PROGRAMME.size] in 0..32

    /** Das nächste Stück freigeben oder überspringen; false = Ende der Datei. */
    private fun decide(): Boolean {
        if (!ensure(1)) return false
        // Alles bis zur nächsten Sendung.
        var i = pos
        while (i < limit) {
            if (buffer[i] != LESS) { i++; continue }
            if (limit - i < LOOK || isProgramme(i)) break
            i++
        }
        if (i > pos) { open = i; return true }
        if (!ensure(LOOK)) { open = limit; return true }
        if (!isProgramme(pos)) { open = pos + 1; return true }
        asked = true
        // Das ganze Anfangszeichen <programme …> mit seinen Angaben.
        var size = PROGRAMME.size
        var quote = 0
        var channelFrom = 0; var channelTo = 0
        var startFrom = 0; var startTo = 0
        var stopFrom = 0; var stopTo = 0
        var valueFrom = 0
        while (true) {
            if (size >= TAG_MAX || !ensure(size + 1)) { open = minOf(limit, pos + PROGRAMME.size); return true }
            val c = buffer[pos + size].toInt()
            if (quote != 0) {
                if (c == quote) {
                    when {
                        named(valueFrom - 1, CHANNEL) -> { channelFrom = valueFrom; channelTo = size }
                        named(valueFrom - 1, START) -> { startFrom = valueFrom; startTo = size }
                        named(valueFrom - 1, STOP) -> { stopFrom = valueFrom; stopTo = size }
                    }
                    quote = 0
                }
            } else if (c == '"'.code || c == '\''.code) {
                quote = c
                valueFrom = size + 1
            } else if (c == '>'.code) break
            else if (c == '<'.code) { open = pos + PROGRAMME.size; return true }
            size++
        }
        val closed = buffer[pos + size - 1] == SLASH
        val id = plain(channelFrom, channelTo)
        val start = plain(startFrom, startTo)?.let(XmltvTime::parse)
        val stop = plain(stopFrom, stopTo)?.let(XmltvTime::parse)
        if (id.isNullOrEmpty() || start == null || stop == null || wanted(id, start, stop)) {
            open = pos + size + 1
            return true
        }
        pos += size + 1
        open = pos
        if (!closed) skipToEnd()
        return true
    }

    /** Heißt die Angabe, deren Anführungszeichen [quoteAt] Bytes hinter [pos] steht, [name]? Auch mit Leerzeichen um das „=“. */
    private fun named(quoteAt: Int, name: ByteArray): Boolean {
        var i = pos + quoteAt - 1
        while (i > pos && buffer[i] in 0..32) i--
        if (buffer[i] != EQUALS) return false
        i--
        while (i > pos && buffer[i] in 0..32) i--
        val at = i - name.size + 1
        return at > pos && buffer[at - 1] in 0..32 && startsWith(at, name)
    }

    /** Der Wert zwischen zwei Stellen hinter [pos]; null, wenn er fehlt oder erst übersetzt werden müsste. */
    private fun plain(from: Int, to: Int): String? {
        if (to <= from) return null
        for (i in pos + from until pos + to) if (buffer[i] < 0 || buffer[i] == AMPERSAND) return null
        return String(buffer, pos + from, to - from, Charsets.ISO_8859_1).trim()
    }

    /** Hinter das Ende dieser Sendung. Fehlt es, bis zum nächsten Eintrag: Eine kaputte Stelle in ihr kostet dann keine andere. */
    private fun skipToEnd() {
        while (true) {
            while (pos < limit && buffer[pos] != LESS) pos++
            open = pos
            if (pos == limit) { if (ensure(1)) continue else return }
            if (!ensure(LOOK)) return
            if (startsWith(pos, END)) break
            if (isProgramme(pos) || startsWith(pos, CHANNEL_TAG) || startsWith(pos, END_OF_GUIDE)) return
            pos++
            open = pos
        }
        while (ensure(1) && buffer[pos++] != GREATER) open = pos
        open = pos
    }

    private companion object {
        /** So viel muss im Puffer stehen, um einen Eintrag zu erkennen. */
        const val LOOK = 12
        /** Längere Angaben hat keine Sendung: Das ist eine kaputte Stelle, um die sich der Parser kümmert. */
        const val TAG_MAX = 16 * 1024
        const val LESS = '<'.code.toByte()
        const val GREATER = '>'.code.toByte()
        const val SLASH = '/'.code.toByte()
        const val EQUALS = '='.code.toByte()
        const val AMPERSAND = '&'.code.toByte()
        val PROGRAMME = "<programme".toByteArray()
        val END = "</programme".toByteArray()
        val CHANNEL_TAG = "<channel ".toByteArray()
        val END_OF_GUIDE = "</tv>".toByteArray()
        val CHANNEL = "channel".toByteArray()
        val START = "start".toByteArray()
        val STOP = "stop".toByteArray()
    }
}

/** XMLTV-Zeitstempel wie "20240101203000 +0100" ohne java.time (nicht auf allen Fire-OS-Versionen da). */
object XmltvTime {
    fun parse(value: String): Long? {
        val text = value.trim()
        if (text.length < 12) return null
        val year = text.number(0, 4) ?: return null
        val month = text.number(4, 2) ?: return null
        val day = text.number(6, 2) ?: return null
        val hour = text.number(8, 2) ?: return null
        val minute = text.number(10, 2) ?: return null
        // Sekunden sind optional ("202401012030 +0100"); die Zeitzone folgt nach den Ziffern.
        var digits = 8
        while (digits < text.length && text[digits] in '0'..'9') digits++
        val second = if (digits >= 14) text.number(12, 2) ?: 0 else 0

        var offsetMinutes = 0
        val rest = text.substring(digits).trim()
        if (rest.length >= 3 && (rest[0] == '+' || rest[0] == '-')) {
            val hours = rest.number(1, 2) ?: 0
            // "+0100" und "+01:00"
            val minuteText = rest.substring(3).removePrefix(":")
            val minutes = if (minuteText.length >= 2) minuteText.number(0, 2) ?: 0 else 0
            offsetMinutes = (hours * 60 + minutes) * if (rest[0] == '-') -1 else 1
        }

        val days = daysFromCivil(year, month, day)
        val seconds = days * 86_400L + hour * 3600L + minute * 60L + second - offsetMinutes * 60L
        return seconds * 1000L
    }

    private fun String.number(start: Int, length: Int): Int? {
        if (start + length > this.length) return null
        var result = 0
        for (i in start until start + length) {
            val digit = this[i] - '0'
            if (digit !in 0..9) return null
            result = result * 10 + digit
        }
        return result
    }

    /** Tage seit 1970-01-01 (Algorithmus von Howard Hinnant). */
    private fun daysFromCivil(year: Int, month: Int, day: Int): Long {
        val y = if (month <= 2) year - 1 else year
        val era = (if (y >= 0) y else y - 399) / 400
        val yoe = y - era * 400
        val mp = (month + 9) % 12
        val doy = (153 * mp + 2) / 5 + day - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146_097L + doe - 719_468L
    }
}
