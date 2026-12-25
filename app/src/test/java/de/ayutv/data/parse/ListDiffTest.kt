package de.ayutv.data.parse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class ListDiffTest {
    private data class Row(val key: String, val name: String)

    /** Eine Tabelle wie in der Datenbank: Nummer und Schlüssel sind je eindeutig, Schreiben ersetzt beide. */
    private class Table(val playlist: Long = 3) {
        val rows = sortedMapOf<Long, Row>()
        var fewest = Int.MAX_VALUE

        fun put(id: Long, row: Row) {
            assertNotEquals(0L, id)
            rows.entries.removeAll { it.value.key == row.key }
            rows[id] = row
        }

        fun sync(list: List<Row>): ListDiff.Plan {
            val diff = ListDiff(playlist)
            for ((id, row) in rows) diff.stored(row.key, ListDiff.hash(row.name), id)
            for (row in list) diff.loaded(row.key, ListDiff.hash(row.name))
            val plan = diff.plan()
            list.forEachIndexed { i, row -> if (plan.write[i] != 0L) { put(plan.write[i], row); fewest = minOf(fewest, rows.size) } }
            plan.delete.forEach { assertTrue("Zeile $it gibt es nicht", rows.remove(it) != null) }
            assertEquals(plan.writes, plan.write.count { it != 0L })
            assertEquals(list.distinctBy { it.key }, rows.values.toList())
            assertTrue(rows.keys.all { it in ListDiff.slot(playlist) })
            return plan
        }
    }

    private fun list(vararg keys: String) = keys.map { Row(it, "Film $it") }

    @Test
    fun `unveraendert ist nichts zu tun`() {
        val table = Table()
        assertEquals(3, table.sync(list("a", "b", "c")).writes)
        assertTrue(table.sync(list("a", "b", "c")).nothing)
    }

    @Test
    fun `neue Filme kommen an ihren Platz, die uebrigen bleiben unberuehrt`() {
        val table = Table()
        table.sync(list("b", "d"))
        assertEquals(1, table.sync(list("a", "b", "d")).writes)
        assertEquals(1, table.sync(list("a", "b", "c", "d")).writes)
        assertEquals(2, table.sync(list("a", "b", "c", "d", "e", "f")).writes)
    }

    @Test
    fun `entfernt, umbenannt, verschoben`() {
        val table = Table()
        table.sync(list("a", "b", "c", "d", "e"))
        table.sync(list("a", "c", "d", "e")).let { assertEquals(0, it.writes); assertEquals(1, it.delete.size) }
        assertEquals(1, table.sync(listOf(Row("a", "Film a"), Row("c", "neuer Name"), Row("d", "Film d"), Row("e", "Film e"))).writes)
        table.sync(list("a", "c", "d", "e"))
        table.sync(list("e", "a", "c", "d")).let { assertEquals("nur der verschobene", 1, it.writes); assertEquals(0, it.delete.size) }
    }

    @Test
    fun `doppelte Schluessel zaehlen einmal, der erste gilt`() {
        val table = Table()
        table.sync(listOf(Row("a", "erster"), Row("b", "x"), Row("a", "zweiter")))
        assertTrue(table.sync(listOf(Row("a", "erster"), Row("b", "x"), Row("a", "zweiter"), Row("b", "y"))).nothing)
    }

    @Test
    fun `leere Liste raeumt auf`() {
        val table = Table()
        table.sync(list("a", "b"))
        assertEquals(2, table.sync(emptyList()).delete.size)
        assertTrue(table.sync(emptyList()).nothing)
    }

    @Test
    fun `alte fortlaufende Nummern werden einmal ersetzt`() {
        val table = Table()
        list("a", "b", "c").forEachIndexed { i, row -> table.put(i + 1L, row) }
        assertEquals(3, table.sync(list("a", "b", "c")).writes)
        assertEquals("Während der Umstellung fehlte etwas", 3, table.fewest)
        assertTrue(table.sync(list("a", "b", "c")).nothing)
    }

    /** Der Anbieter stellt Neues immer an dieselbe Stelle: Irgendwann ist kein Platz mehr, dann wird neu nummeriert. */
    @Test
    fun `immer an derselben Stelle einfuegen`() {
        val table = Table()
        var keys = listOf("anfang", "ende")
        table.sync(keys.map { Row(it, it) })
        var renumbered = 0
        repeat(200) { n ->
            keys = listOf("anfang", "neu$n") + keys.drop(1)
            if (table.sync(keys.map { Row(it, it) }).writes > 1) renumbered++
        }
        assertTrue("$renumbered-mal neu nummeriert", renumbered in 1..12)
    }

    /** Beliebige Änderungen, viele Runden: Am Ende steht immer genau die geladene Liste da, in ihrer Reihenfolge. */
    @Test
    fun `beliebige Aenderungen`() {
        for (seed in 1L..40L) {
            val random = Random(seed)
            val table = Table(playlist = 1 + seed % 5)
            var list = List(random.nextInt(60)) { Row("k$it", "n$it") }
            if (seed % 4 == 0L) list.shuffled(random).forEachIndexed { i, row -> table.put(5L + i * 2, row) }
            repeat(40) { round ->
                val next = list.toMutableList()
                repeat(random.nextInt(8)) {
                    when (random.nextInt(6)) {
                        0, 1 -> next.add(random.nextInt(next.size + 1), Row("k${random.nextInt(400)}", "n$round"))
                        2 -> if (next.isNotEmpty()) next.removeAt(random.nextInt(next.size))
                        3 -> if (next.isNotEmpty()) random.nextInt(next.size).let { next[it] = next[it].copy(name = "u$round") }
                        4 -> if (next.isNotEmpty()) next.add(random.nextInt(next.size), next.removeAt(random.nextInt(next.size)))
                        5 -> if (random.nextInt(10) == 0) next.shuffle(random)
                    }
                }
                table.sync(next)
                list = next
            }
        }
    }

    @Test
    fun `grosse Liste geht schnell`() {
        val names = List(120_000) { "4:v:$it" }
        val diff = ListDiff(4)
        // Wie beim ersten Eintragen nummeriert (ab der Mitte des Bereichs).
        val first = ListDiff(4).apply { names.forEachIndexed { i, key -> loaded(key, i.toLong()) } }.plan()
        assertEquals(names.size, first.writes)
        val start = System.nanoTime()
        names.forEachIndexed { i, key -> diff.stored(key, i.toLong(), first.write[i]) }
        // Neueste zuerst, dazu ein Film weiter hinten entfernt.
        diff.loaded("4:v:neu", 1)
        names.forEachIndexed { i, key -> if (i != 90_000) diff.loaded(key, i.toLong()) }
        val plan = diff.plan()
        val took = (System.nanoTime() - start) / 1_000_000
        assertEquals(1, plan.writes)
        assertEquals(1, plan.delete.size)
        assertTrue("$took ms", took < 3_000)
    }

    @Test
    fun `Pruefsumme unterscheidet leer, fehlend und verschobene Angaben`() {
        val all = listOf(
            ListDiff.hash("a", null), ListDiff.hash("a", ""), ListDiff.hash("", "a"), ListDiff.hash("a"), ListDiff.hash("ab", "c"),
            ListDiff.hash("a", "bc"), ListDiff.hash("a", 1L), ListDiff.hash("a", 0L),
        )
        assertEquals(all.size, all.toSet().size)
        assertEquals(ListDiff.hash("a", null, 5L), ListDiff.hash("a", null, 5L))
    }
}
