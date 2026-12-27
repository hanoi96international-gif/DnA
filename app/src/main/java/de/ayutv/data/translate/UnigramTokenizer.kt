package de.ayutv.data.translate

import java.io.File

/** Teilstücke mit ihrer Wahrscheinlichkeit aus tokenizer.json ([readVocabulary]). [unkId]: Kennung für Unbekanntes laut Datei. */
class Vocabulary(val pieces: List<String>, val scores: List<Float>, val unkId: Int)

/**
 * SentencePiece-Unigram-Tokenizer der OPUS-MT-Modelle (aus tokenizer.json im Hugging-Face-Format).
 * Zerlegt jedes Wort ("▁wort") per Viterbi in die Teilstücke mit der höchsten Gesamtwahrscheinlichkeit,
 * genau wie die Referenz-Implementierung.
 */
class UnigramTokenizer private constructor(
    private val pieces: Array<String>,
    private val scores: FloatArray,
    private val unkId: Int,
) {
    private val index = HashMap<String, Int>(pieces.size * 2).apply {
        pieces.forEachIndexed { i, piece -> putIfAbsent(piece, i) }
    }
    private val maxPieceLength = pieces.maxOf { it.length }

    fun id(piece: String): Int? = index[piece]

    fun encode(text: String): IntArray {
        val out = ArrayList<Int>()
        for (word in text.split(WHITESPACE)) {
            if (word.isNotEmpty()) encodeWord(SPACE + word, out)
        }
        return out.toIntArray()
    }

    private fun encodeWord(word: String, out: MutableList<Int>) {
        val n = word.length
        val best = DoubleArray(n + 1) { Double.NEGATIVE_INFINITY }
        val from = IntArray(n + 1) { -1 }
        val pieceAt = IntArray(n + 1) { -1 }
        best[0] = 0.0
        for (i in 0 until n) {
            if (best[i] == Double.NEGATIVE_INFINITY) continue
            var found = false
            for (j in i + 1..minOf(n, i + maxPieceLength)) {
                val id = index[word.substring(i, j)] ?: continue
                found = true
                val score = best[i] + scores[id]
                if (score > best[j]) {
                    best[j] = score
                    from[j] = i
                    pieceAt[j] = id
                }
            }
            // Zeichen ohne passendes Teilstück: als <unk> überspringen (mit Strafe).
            if (!found && best[i] - UNK_PENALTY > best[i + 1]) {
                best[i + 1] = best[i] - UNK_PENALTY
                from[i + 1] = i
                pieceAt[i + 1] = unkId
            }
        }
        val ids = ArrayList<Int>()
        var k = n
        while (k > 0 && from[k] >= 0) {
            ids += pieceAt[k]
            k = from[k]
        }
        for (i in ids.indices.reversed()) out += ids[i]
    }

    /** Ids zurück in Text; Sonderzeichen (Ende, Füllzeichen, Unbekannt) fallen weg. */
    fun decode(ids: IntArray, skip: Set<Int>): String = buildString {
        for (id in ids) if (id !in skip && id != unkId && id in pieces.indices) append(pieces[id])
    }.replace(SPACE, ' ').trim()

    companion object {
        private const val SPACE = '▁'
        private const val UNK_PENALTY = 10.0
        private val WHITESPACE = Regex("\\s+")

        fun load(file: File): UnigramTokenizer = of(readVocabulary(file))

        fun of(vocabulary: Vocabulary): UnigramTokenizer {
            val pieces = vocabulary.pieces
            require(pieces.isNotEmpty()) { "Tokenizer ohne Vokabular" }
            // Die konvertierten Dateien nennen teils eine falsche unk_id; maßgeblich ist das Stück "<unk>".
            val unkId = pieces.indexOf("<unk>").takeIf { it >= 0 } ?: vocabulary.unkId
            return UnigramTokenizer(pieces.toTypedArray(), vocabulary.scores.toFloatArray(), unkId)
        }
    }
}
