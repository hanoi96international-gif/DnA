package de.ayutv.data.parse

import java.util.Arrays
import java.util.BitSet

/**
 * Vergleicht eine neu geladene Liste (Filme, Serien) mit der gespeicherten, damit nur die Unterschiede in die Datenbank müssen.
 * Bis 0.74.8 löschte der Abgleich die ganze Liste und schrieb sie neu, am Stück: Kamen drei Filme dazu, warteten Favoriten und
 * Verlauf, bis alle zehntausende wieder drinstanden.
 *
 * Die Zeilennummer ist die Reihenfolge des Anbieters (danach sortieren die Seiten). Zwischen zwei Einträgen bleiben deshalb Nummern
 * frei ([GAP]): Neues kommt an seinen Platz, ohne die übrigen anzufassen. Jede Playlist hat ihren eigenen Bereich ([slot]).
 *
 * Von beiden Listen bleiben nur Prüfsummen und Nummern im Speicher (rund 40 Byte je Eintrag), nie die Einträge selbst.
 */
class ListDiff(playlistId: Long) {
    private val slot = slot(playlistId)
    /** Prüfsumme des Schlüssels → Stelle in der gespeicherten Liste, oder [NEW]. */
    private val places = Places()
    private val ids = Longs()
    private val contents = Longs()
    private val kept = BitSet()
    /** Je geladenem Eintrag: Stelle in der gespeicherten Liste, [NEW] oder [DOUBLE]. */
    private val loaded = Ints()
    private val same = BitSet()

    /** Gespeicherter Eintrag, in der Reihenfolge der Zeilennummern. */
    fun stored(key: String, content: Long, id: Long) {
        places.put(hash(key), ids.size)
        ids.add(id)
        contents.add(content)
    }

    /**
     * Geladener Eintrag, in der Reihenfolge des Anbieters. Ein Schlüssel, der schon kam, zählt nicht noch einmal.
     * true = neu oder geändert, muss also auf jeden Fall geschrieben werden (sonst höchstens, weil er woanders steht).
     */
    fun loaded(key: String, content: Long): Boolean {
        val hash = hash(key)
        val place = places.get(hash)
        if (place == NONE) {
            places.put(hash, NEW)
            loaded.add(NEW)
            return true
        }
        if (place == NEW || kept.get(place)) {
            loaded.add(DOUBLE)
            return false
        }
        kept.set(place)
        val unchanged = contents[place] == content
        if (unchanged) same.set(loaded.size)
        loaded.add(place)
        return !unchanged
    }

    /**
     * Was zu tun ist. [write]: je geladenem Eintrag die Zeilennummer, unter der er zu schreiben ist; 0 = steht schon richtig da.
     * [delete]: Zeilennummern, die es danach nicht mehr geben soll – erst nach dem Schreiben löschen, die Seiten sind so nie leer.
     */
    class Plan(val write: LongArray, val writes: Int, val delete: LongArray) {
        val nothing get() = writes == 0 && delete.isEmpty()
    }

    fun plan(): Plan {
        val count = loaded.size
        val target = LongArray(count)
        if (!keepInPlace(target)) number(target)
        val write = LongArray(count)
        var writes = 0
        for (i in 0 until count) {
            val place = loaded[i]
            if (place == DOUBLE || (place >= 0 && same.get(i) && ids[place] == target[i])) continue
            write[i] = target[i]
            writes++
        }
        // Eine frei gewordene Nummer kann schon wieder vergeben sein: Beim Schreiben ist die alte Zeile dann schon ersetzt.
        val taken = write.copyOf().apply { sort() }
        val delete = Longs()
        for (place in 0 until ids.size) if (!kept.get(place) && Arrays.binarySearch(taken, ids[place]) < 0) delete.add(ids[place])
        return Plan(write, writes, delete.toArray())
    }

    /** Möglichst viele Zeilen behalten, Neues und Verschobenes dazwischen einordnen. false = geht nicht (kein Platz, alte Nummern). */
    private fun keepInPlace(target: LongArray): Boolean {
        val stay = longestRun()
        if (stay.isEmpty) return false
        var before = 0L // letzte vergebene Nummer (0 = noch keine: Nummern im eigenen Bereich sind nie 0)
        var i = 0
        while (i < target.size) {
            if (stay.get(i)) {
                before = ids[loaded[i]]
                target[i++] = before
                continue
            }
            val end = stay.nextSetBit(i).let { if (it < 0) target.size else it }
            val fresh = (i until end).count { loaded[it] != DOUBLE }
            val after = if (end < target.size) ids[loaded[end]] else 0L
            val step: Long
            var next: Long
            when {
                after == 0L -> { step = GAP; next = before + GAP; if ((slot.last - before) / GAP <= fresh) return false }
                before == 0L -> { step = GAP; next = after - fresh * GAP; if ((after - slot.first) / GAP <= fresh) return false }
                else -> { step = (after - before) / (fresh + 1); next = before + step; if (step < 1) return false }
            }
            while (i < end) {
                if (loaded[i] != DOUBLE) { target[i] = next; next += step }
                i++
            }
        }
        return true
    }

    /** Alles neu nummerieren: hinter die bisherigen Zeilen, damit bis zum Schluss nichts fehlt. */
    private fun number(target: LongArray) {
        val last = if (ids.size > 0) ids[ids.size - 1].takeIf { it in slot } else null
        var next = last?.plus(GAP)?.takeIf { (slot.last - it) / GAP > target.size } ?: (slot.first + SLOT / 2)
        for (i in target.indices) if (loaded[i] != DOUBLE) { target[i] = next; next += GAP }
    }

    /** Geladene Einträge, deren gespeicherte Zeilen schon in der richtigen Reihenfolge stehen (längste aufsteigende Folge). */
    private fun longestRun(): BitSet {
        val out = BitSet()
        val tails = IntArray(loaded.size) // Ende der besten Folge je Länge
        val previous = IntArray(loaded.size)
        var length = 0
        for (i in 0 until loaded.size) {
            val place = loaded[i]
            if (place < 0 || ids[place] !in slot) continue
            var low = 0
            var high = length
            while (low < high) {
                val mid = (low + high) ushr 1
                if (loaded[tails[mid]] < place) low = mid + 1 else high = mid
            }
            previous[i] = if (low > 0) tails[low - 1] else -1
            tails[low] = i
            if (low == length) length++
        }
        var i = if (length > 0) tails[length - 1] else -1
        while (i >= 0) { out.set(i); i = previous[i] }
        return out
    }

    private class Longs {
        private var values = LongArray(1024)
        var size = 0
            private set
        operator fun get(i: Int) = values[i]
        fun add(v: Long) { if (size == values.size) values = values.copyOf(size * 2); values[size++] = v }
        fun toArray(): LongArray = values.copyOf(size)
    }

    private class Ints {
        private var values = IntArray(1024)
        var size = 0
            private set
        operator fun get(i: Int) = values[i]
        fun add(v: Int) { if (size == values.size) values = values.copyOf(size * 2); values[size++] = v }
    }

    /** Kleine Hashtabelle ohne Objekte: Eine HashMap mit 100.000 Filmen belegte ein Vielfaches (Fire TV: 1,6 GB für alles). */
    private class Places {
        private var keys = LongArray(4096)
        private var values = IntArray(4096) { NONE }
        private var size = 0

        private fun slotOf(key: Long): Int {
            var i = (key xor (key ushr 32)).toInt() and (keys.size - 1)
            while (values[i] != NONE && keys[i] != key) i = (i + 1) and (keys.size - 1)
            return i
        }

        fun get(key: Long): Int = values[slotOf(key)]

        fun put(key: Long, value: Int) {
            if (size * 2 >= keys.size) {
                val oldKeys = keys
                val oldValues = values
                keys = LongArray(oldKeys.size * 2)
                values = IntArray(oldKeys.size * 2) { NONE }
                for (i in oldKeys.indices) if (oldValues[i] != NONE) slotOf(oldKeys[i]).let { keys[it] = oldKeys[i]; values[it] = oldValues[i] }
            }
            val i = slotOf(key)
            if (values[i] == NONE) size++
            keys[i] = key
            values[i] = value
        }
    }

    companion object {
        private const val NONE = Int.MIN_VALUE
        private const val NEW = -1
        private const val DOUBLE = -2

        /** Freie Nummern zwischen zwei Einträgen: reicht, um an derselben Stelle über 20-mal etwas einzufügen. */
        const val GAP = 1L shl 24
        private const val SLOT = 1L shl 46

        /** Zeilennummern einer Playlist. Frühere Versionen nummerierten fortlaufend ab 1: liegt immer davor. */
        fun slot(playlistId: Long): LongRange = playlistId * SLOT until (playlistId + 1) * SLOT

        /** Prüfsumme (64 Bit) über alle Angaben; null und leer sind verschieden. */
        fun hash(vararg parts: Any?): Long {
            var h = -0x340d631b7bdddcdbL
            for (part in parts) {
                if (part == null) h = (h xor 0x1F) * PRIME
                else for (c in part.toString()) h = (h xor c.code.toLong()) * PRIME
                h = (h xor 0x10001) * PRIME
            }
            return h xor (h ushr 29)
        }

        private const val PRIME = 0x100000001b3L
    }
}
