package de.ayutv.desktop.translate

import de.ayutv.data.Languages
import de.ayutv.data.repo.Translator
import de.ayutv.data.translate.DeepLTranslator
import de.ayutv.data.translate.GrayImage
import de.ayutv.data.translate.SubtitleSentences
import de.ayutv.data.translate.SubtitleTranslator
import de.ayutv.data.translate.TranslationNames
import de.ayutv.desktop.Log
import de.ayutv.player.SubtitleLines
import de.ayutv.player.dna.engine.SubtitleImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.util.concurrent.ConcurrentHashMap

/**
 * Eine Einblendung der Vorlage: [text] oder [images]. [key] steht für den Inhalt (Text, bei Bildern ihre Prüfsumme), [endMs] = null:
 * Sie steht, bis die nächste kommt.
 */
class SourceCue(val startMs: Long, val endMs: Long?, val key: String, val text: String?, val images: List<SubtitleImage> = emptyList()) {
    val end: Long get() = endMs ?: (startMs + ASSUMED_MS)

    companion object {
        private const val ASSUMED_MS = 3_000L
    }
}

/**
 * Übersetzt die Untertitel des laufenden Senders oder Films in [target], während sie gelesen werden: Der Player liest voraus, so ist eine
 * Zeile meist übersetzt, bevor sie zu sehen ist, und erscheint genau zu ihrer Zeit. Mit DeepL gehen mehrere Zeilen auf einmal hinaus,
 * auf dem PC eine nach der anderen. Bild-Untertitel (Blu-ray, DVB) liest vorher die Texterkennung.
 *
 * Gemerkt wird nach dem Inhalt, nicht nach der Zeit: Eine wiederholte Zeile (Videotext schickt sie mehrmals), ein Neustart des
 * Senders oder eine neu ausgerichtete Datei brauchen keine zweite Übersetzung.
 */
class LiveTranslation(
    val target: String,
    /** Sprache der Vorlage, null = an den Zeilen erkennen. */
    private var source: String?,
    private val translator: Translator,
    private val recognize: suspend (GrayImage) -> String,
    /** Einblendungen, die ab einer Stelle (ms) noch zu sehen sind, nach Zeit sortiert: höchstens so viele. */
    private val cues: (fromMs: Long, max: Int) -> List<SourceCue>,
    private val positionMs: () -> Long,
    /** Schon übersetzte Zeilen dieses Films, null = nichts aufheben (Sender). */
    private val memory: Memory? = null,
    /** Die Vorlage ist schon in [target]: Übersetzen überflüssig. */
    private val onSameLanguage: () -> Unit = {},
    /** Es geht nicht (Grund): Die Vorlage bleibt zu sehen. */
    private val onFailed: (String) -> Unit = {},
) {
    /** Was von einem Film bleibt: Zeilen (Inhalt → Übersetzung) und die Namen, die in der Serie vorkommen. */
    interface Memory {
        fun lines(): Map<String, String>
        fun save(lines: Map<String, String>)
        fun names(): Set<String>
        fun save(names: Set<String>)
    }

    sealed interface Shown {
        class Text(val text: String) : Shown
        /** Vorlage zeigen (Übersetzung kommt nicht oder dauert). */
        data object Original : Shown
        /** Gleich da: so lange nichts zeigen, statt erst die Vorlage und dann die Übersetzung. */
        data object Wait : Shown
    }

    private val lines = ConcurrentHashMap<String, String>()
    /** Ging nicht: im Original zeigen. */
    private val skipped = ConcurrentHashMap.newKeySet<String>()
    /** Hat schon einmal übersetzt: Dann lohnt es, auf eine Zeile kurz zu warten (nicht, solange das Modell noch lädt). */
    @Volatile private var warm = false

    /** Anzeige zur Einblendung [key], die bei [startMs] begann; jetzt ist [atMs]. */
    fun shown(key: String, startMs: Long, atMs: Long): Shown {
        lines[key]?.let { return Shown.Text(it) }
        if (key in skipped) return Shown.Original
        val online = translator.online(target)
        val hold = if (online) HOLD_ONLINE_MS else if (warm) HOLD_MS else 0
        return if (atMs - startMs < hold) Shown.Wait else Shown.Original
    }

    /** Womit gerade übersetzt wird (für das Menü). */
    val via: String get() = if (translator.online(target)) "DeepL" else "auf dem PC"

    val sourceLanguage: String? get() = source

    private fun open(cue: SourceCue) = cue.key.isNotBlank() && !lines.containsKey(cue.key) && cue.key !in skipped

    private class Line(val source: String, val text: String, val end: Long)

    suspend fun run() {
        memory?.lines()?.let(lines::putAll)
        var names = memory?.names().orEmpty()
        var smart = SubtitleTranslator(translator, names)
        // Blöcke nur über DeepL selbst: Klappt es nicht, soll der PC nicht 40 Zeilen auf einmal rechnen.
        val alone = (translator as? DeepLTranslator)?.alone()
        var blocks = alone?.let { SubtitleTranslator(it, names) }
        var blocksFrom = 0L
        val seen = ArrayList<String>()
        var learnAt = LEARN_EVERY
        var last: Line? = null
        var lineMs = 0L
        var done = 0
        var failures = 0
        var unsaved = 0
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                if (source == null) {
                    source = Languages.recognize(seen + cues(positionMs() - BEHIND_MS, SCAN).mapNotNull { it.text })
                    source?.let { Log.info("Untertitel erkannt als ${Languages.label(it)}") }
                }
                if (source == target) return onSameLanguage()
                val position = positionMs()
                val ahead = cues(position - BEHIND_MS, SCAN).filter { it.startMs <= position + AHEAD_MS }
                val waiting = ahead.filter(::open)
                // Was vorbei wäre, bevor es übersetzt ist, auslassen: lieber die nächste Zeile rechtzeitig als alle zu spät.
                val next = waiting.firstOrNull { lineMs == 0L || it.end > position + lineMs }
                if (next == null) {
                    if (waiting.isNotEmpty()) lineMs = lineMs * 9 / 10
                    delay(IDLE_MS)
                    continue
                }
                val now = System.currentTimeMillis()
                val block = blocks
                if (block != null && now >= blocksFrom && translator.online(target)) {
                    val batch = waiting.filter { !it.text.isNullOrBlank() }.distinctBy { it.key }.take(BATCH)
                    if (batch.size > 1) try {
                        last = translateBlock(batch, block, last)
                        batch.forEach { seen += it.text!! }
                        unsaved += batch.size
                        warm = true
                        failures = 0
                        if (unsaved >= SAVE_EVERY) { save(); unsaved = 0 }
                        continue
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // DeepL geht gerade nicht: Zeile für Zeile weiter (auf dem PC, solange DeepL nicht kann).
                        blocksFrom = now + BLOCK_RETRY_MS
                        Log.warn("Übersetzung mit DeepL: ${e.message}")
                    }
                }
                try {
                    val started = System.nanoTime()
                    val text = (next.text ?: recognize(gray(next.images))).trim()
                    if (text.none(Char::isLetter)) {
                        // Nur Zeichen (♪, …) oder nichts erkannt: Die Vorlage ist so gut wie jede Übersetzung.
                        skipped += next.key
                        continue
                    }
                    if (next.text == null && source == null) source = Languages.recognize(seen)
                    val before = last?.takeIf { next.startMs - it.end in 0..CONTEXT_GAP_MS }?.let { it.source to it.text }
                    val chain = if (next.text == null) emptyList() else sentenceAfter(ahead, next)
                    if (chain.isEmpty()) {
                        val result = smart.translate(listOf(text), target, source, before).first()
                        lines[next.key] = SubtitleLines.dedupe(result)
                        last = Line(text, result, next.end)
                    } else {
                        // Der Satz geht in den nächsten Einblendungen weiter: zusammen übersetzen und wieder aufteilen.
                        val all = listOf(next) + chain
                        val texts = all.map { it.text!! }
                        val sentence = smart.translate(listOf(texts.joinToString(" ") { SubtitleSentences.plain(it) }), target, source, before).first()
                        val parts = SubtitleSentences.split(sentence, texts.map { it.length })
                        all.forEachIndexed { k, cue -> lines[cue.key] = SubtitleSentences.wrap(parts[k]) }
                        last = Line(texts.joinToString(" "), sentence, all.last().end)
                    }
                    seen += text
                    unsaved += 1 + chain.size
                    warm = true
                    failures = 0
                    // Die erste Zeile zählt nicht: Da wird das Modell geladen.
                    val took = (System.nanoTime() - started) / 1_000_000
                    if (done++ > 0) lineMs = if (lineMs == 0L) took else (lineMs * 3 + took) / 4
                    if (done == 20) Log.info("Übersetzung $via: ${lineMs} ms je Zeile")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.warn("Übersetzung: ${e.message ?: e}")
                    skipped += next.key
                    failures++
                    // Kein Internet beim Laden, Sprache fehlt: nicht jede Zeile neu versuchen. Vorher ein paar Mal, mit Pausen.
                    if (failures >= GIVE_UP) return onFailed(de.ayutv.data.net.NetError.tell(e))
                    delay(RETRY_MS)
                }
                if (unsaved >= SAVE_EVERY) { save(); unsaved = 0 }
                if (seen.size >= learnAt) {
                    val learned = names + TranslationNames.learn(seen)
                    if (seen.size > 2_000) seen.subList(0, 1_000).clear()
                    learnAt = seen.size + LEARN_EVERY
                    if (learned != names) {
                        names = learned
                        memory?.save(names)
                        smart = SubtitleTranslator(translator, names)
                        blocks = alone?.let { SubtitleTranslator(it, names) }
                    }
                }
                // Sender laufen Tage: Nur die letzten Zeilen behalten.
                if (memory == null && lines.size + skipped.size > KEEP) {
                    val needed = ahead.mapTo(HashSet()) { it.key }
                    lines.keys.retainAll(needed)
                    skipped.retainAll(needed)
                }
            }
        } finally {
            if (unsaved > 0) save()
        }
    }

    private fun save() {
        val to = memory ?: return
        runCatching { to.save(HashMap(lines)) }.onFailure { Log.warn("Übersetzte Zeilen nicht gespeichert: $it") }
    }

    /** Mehrere Zeilen in einem Aufruf (DeepL): satzweise zusammengefasst und wieder auf die Einblendungen verteilt. */
    private suspend fun translateBlock(batch: List<SourceCue>, smart: SubtitleTranslator, last: Line?): Line {
        val list = batch.map { SubtitleSentences.Cue(it.startMs, it.end, it.text!!) }
        val groups = SubtitleSentences.groups(list)
        val texts = groups.map { SubtitleSentences.joined(list, it) }
        val result = smart.translate(texts, target, source, last?.let { it.source to it.text })
        groups.forEachIndexed { k, range ->
            val sentence = result.getOrNull(k) ?: return@forEachIndexed
            val parts = SubtitleSentences.split(sentence, range.map { SubtitleSentences.plain(list[it].text).length })
            range.forEachIndexed { j, index -> lines[batch[index].key] = SubtitleLines.dedupe(SubtitleSentences.wrap(parts[j])) }
        }
        return Line(texts.last(), result.last(), list.last().endMs)
    }

    /** Folgende Einblendungen, in denen der Satz von [first] weitergeht (höchstens zwei, noch nicht übersetzt). */
    private fun sentenceAfter(ahead: List<SourceCue>, first: SourceCue): List<SourceCue> {
        val chain = ArrayList<SourceCue>()
        var previous = first
        for (cue in ahead.dropWhile { it.startMs <= first.startMs }.take(2)) {
            val text = cue.text ?: break
            if (!open(cue) || cue.startMs - previous.end > 1_500 || !SubtitleSentences.continues(previous.text!!, text)) break
            chain += cue
            previous = cue
        }
        return chain
    }

    companion object {
        private const val BEHIND_MS = 2_000L
        /** So weit im Voraus: reicht für Spulen, ohne bei DeepL einen ganzen Film zu verbrauchen, den niemand zu Ende schaut. */
        private const val AHEAD_MS = 5 * 60_000L
        private const val SCAN = 200
        private const val BATCH = 40
        private const val IDLE_MS = 150L
        private const val HOLD_ONLINE_MS = 1_500L
        private const val HOLD_MS = 1_000L
        private const val CONTEXT_GAP_MS = 3_000L
        private const val BLOCK_RETRY_MS = 60_000L
        private const val RETRY_MS = 3_000L
        private const val GIVE_UP = 4
        private const val SAVE_EVERY = 20
        private const val LEARN_EVERY = 25
        private const val KEEP = 2_000

        private const val MAX_HEIGHT = 110

        /** Alle Bilder einer Einblendung untereinander als Graustufen; große verkleinert (rund 60 Punkte je Zeile genügen). */
        fun gray(images: List<SubtitleImage>): GrayImage {
            val parts = images.sortedBy { it.y }.map(::small)
            val width = parts.maxOfOrNull { it.width } ?: 0
            val gap = 12
            val pixels = ByteArray(width * (parts.sumOf { it.height + gap }))
            var top = 0
            for (part in parts) {
                for (y in 0 until part.height) part.pixels.copyInto(pixels, (top + y) * width, y * part.width, (y + 1) * part.width)
                top += part.height + gap
            }
            return GrayImage(width, top, pixels)
        }

        private fun small(image: SubtitleImage): GrayImage {
            val factor = maxOf(1f, image.height.toFloat() / MAX_HEIGHT)
            val width = (image.width / factor).toInt().coerceAtLeast(1)
            val height = (image.height / factor).toInt().coerceAtLeast(1)
            val out = ByteArray(width * height)
            for (y in 0 until height) {
                val y0 = (y * factor).toInt()
                val y1 = ((y + 1) * factor).toInt().coerceIn(y0 + 1, image.height)
                for (x in 0 until width) {
                    val x0 = (x * factor).toInt()
                    val x1 = ((x + 1) * factor).toInt().coerceIn(x0 + 1, image.width)
                    var sum = 0
                    for (sy in y0 until y1) for (sx in x0 until x1) sum += GrayImage.gray(image.pixels[sy * image.width + sx]).toInt() and 0xFF
                    out[y * width + x] = (sum / ((y1 - y0) * (x1 - x0))).toByte()
                }
            }
            return GrayImage(width, height, out)
        }
    }
}
