package de.ayutv.data.parse

import de.ayutv.data.Redaction
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Welche Sender aufgingen, wie schnell, und welche nicht, mit den Gründen. Für den Kurzbericht.
 *
 * Kurzbericht 31.12. zu „Manchmal können Sender nicht geöffnet werden“: Darin stand „Player-Fehler: 0“. [WatchLog] zählt einen Sender erst ab 30 s, und
 * wer auf ein schwarzes Bild schaut, schaltet vorher um. Höchstens [MAX] Einträge der letzten 48 Stunden, nur auf dem Gerät, ohne Adressen und Zugangsdaten.
 */
object OpenLog {
    data class Entry(
        /** Als der Zuschauer den Sender wählte (Unix-Zeit, ms). */
        val at: Long,
        val channel: String,
        /** So lange bis zum ersten Bild (Radio: bis zum Ton), oder bis er nicht mehr wartete. */
        val waitedMs: Long,
        val opened: Boolean,
        /** Lief am Ende eine andere Fassung oder wurde sie zuletzt versucht: deren Name. */
        val via: String = "",
        /** Was im Weg stand, und wie oft. */
        val reasons: Map<String, Int> = emptyMap(),
        val route: String = "",
    )

    /** Ein Sender, auf dessen Bild der Zuschauer gerade wartet. [now] ist die laufende Uhr des Geräts. */
    class Opening(private val channel: String, private val at: Long, private val startedAt: Long) {
        private val reasons = LinkedHashMap<String, Int>()
        private var readyAt = 0L

        fun note(reason: String) { Redaction.apply(reason).trim().takeIf { it.isNotEmpty() }?.let { reasons.merge(it, 1, Int::plus) } }
        /** Etwas, das eine Weile dauert, statt mehrmals zu geschehen. */
        fun noteOnce(reason: String) { reasons.putIfAbsent(reason, 1) }
        /** Der Player hat genug zum Abspielen. */
        fun ready(now: Long) { if (readyAt == 0L) readyAt = now }

        /**
         * Das Bild ist da ([picture]), oder der Zuschauer wartet nicht länger. [sound]: Der Sender spielt und hat gar kein Bild (Radio). [shown]: Name der Fassung,
         * die gerade lief. null: So kurz gewartet, dass es nur ein Weiterschalten war.
         */
        fun close(now: Long, picture: Boolean, sound: Boolean, shown: String, route: String): Entry? {
            val opened = picture || sound
            val waited = (if (!picture && sound && readyAt > 0) readyAt else now) - startedAt
            if (!opened && waited < PASSING_MS) return null
            if (!opened && readyAt > 0) noteOnce("Daten kamen, aber kein Bild")
            return Entry(at, channel, waited, opened, shown.takeIf { it != channel }.orEmpty(), reasons.toMap(), route)
        }
    }

    const val MAX = 200
    private const val PASSING_MS = 3_000L
    private const val SLOW_MS = 8_000L

    private fun clean(text: String) = text.replace(Regex("[\\t\\n;=]"), " ").trim()

    fun encode(e: Entry): String = listOf(
        "1", e.at, clean(e.channel), e.waitedMs, if (e.opened) 1 else 0, clean(e.via),
        e.reasons.entries.joinToString(";") { "${clean(it.key).take(140)}=${it.value}" }, clean(e.route),
    ).joinToString("\t")

    fun decode(line: String): Entry? = runCatching {
        val f = line.split('\t')
        if (f.size < 8 || f[0] != "1") return null
        Entry(
            f[1].toLong(), f[2], f[3].toLong(), f[4] == "1", f[5],
            f[6].split(';').filter { '=' in it }.associate { it.substringBeforeLast('=') to it.substringAfterLast('=').toInt() }, f[7],
        )
    }.getOrNull()

    /** Neuen Eintrag anhängen, Altes (über 48 h, mehr als [MAX]) verwerfen. */
    fun append(lines: List<String>, entry: Entry, now: Long): List<String> =
        (lines.mapNotNull(::decode) + entry).filter { now - it.at <= WatchLog.KEEP_MS }.takeLast(MAX).map(::encode)

    fun summary(entries: List<Entry>, now: Long): String {
        val recent = entries.filter { now - it.at <= WatchLog.KEEP_MS }
        if (recent.isEmpty()) return "Noch keinen Sender geöffnet.\n"
        val (opened, failed) = recent.partition { it.opened }
        val out = StringBuilder("Geöffnet: ${opened.size} von ${recent.size}")
        if (opened.isNotEmpty()) {
            val slowest = opened.maxBy { it.waitedMs }
            out.append(", Bild nach ${seconds(opened.map { it.waitedMs }.sorted()[opened.size / 2])} (Mitte), langsamster ${seconds(slowest.waitedMs)} (${slowest.channel}, ${time(slowest.at)})")
        }
        out.append('\n')
        opened.count { it.via.isNotEmpty() }.takeIf { it > 0 }?.let { out.append("Erst über eine andere Fassung: $it\n") }
        val reasons = recent.flatMap { it.reasons.entries }.groupBy({ it.key }, { it.value }).mapValues { it.value.sum() }
        if (reasons.isNotEmpty()) out.append("Gründe: ${list(reasons, 8)}\n")
        if (failed.isNotEmpty()) out.append("Nicht geöffnet:\n" + failed.takeLast(20).joinToString("") { "  ${line(it)}\n" })
        val slow = opened.filter { it.waitedMs >= SLOW_MS }
        if (slow.isNotEmpty()) out.append("Erst nach ${SLOW_MS / 1000} s oder mehr:\n" + slow.takeLast(10).joinToString("") { "  ${line(it)}\n" })
        return out.toString()
    }

    fun line(e: Entry): String = buildString {
        append("${time(e.at)} ${e.channel} · ")
        append(if (e.opened) "Bild nach ${seconds(e.waitedMs)}" else "${seconds(e.waitedMs)} gewartet, kein Bild")
        if (e.via.isNotEmpty()) append(if (e.opened) " über ${e.via}" else ", zuletzt mit ${e.via}")
        append(" · ${if (e.reasons.isEmpty()) "kein Grund bekannt" else list(e.reasons, 4)}")
        if (e.route.isNotEmpty()) append(" · ${e.route}")
    }

    private fun list(reasons: Map<String, Int>, most: Int) = reasons.entries.sortedByDescending { it.value }.take(most).joinToString { "${it.key} (${it.value}×)" }
    private fun seconds(ms: Long) = String.format(Locale.GERMANY, "%.1f s", ms / 1000f)
    private fun time(at: Long) = SimpleDateFormat("dd.MM. HH:mm", Locale.GERMANY).format(Date(at))
}
