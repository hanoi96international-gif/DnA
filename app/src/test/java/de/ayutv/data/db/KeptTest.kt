package de.ayutv.data.db

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** Listen im Speicher: nie veraltet, und nie öfter gelesen als nötig. */
class KeptTest {
    private val changes = TableChanges()
    private val database = MutableSharedFlow<Set<String>>(extraBufferCapacity = 64)
    private val reads = AtomicInteger()
    @Volatile private var stored = "a"
    private fun kept(vararg tables: String = arrayOf("channels", "playlists")) = Kept(changes, *tables) { reads.incrementAndGet(); listOf(stored) }

    /** [block], während die Beobachtung läuft (wie in der App vom Start an). */
    private fun watched(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        val watching = launch(Dispatchers.Default) { changes.watch(database) }
        while (database.subscriptionCount.value == 0) delay(1)
        database.emit(setOf("channels", "playlists", "favorites"))
        try { withTimeout(10_000, block) } finally { watching.cancelAndJoin() }
    }

    private suspend fun until(what: String, condition: () -> Boolean) {
        assertTrue(what, withTimeoutOrNull(5_000) { while (!condition()) delay(2); true } == true)
    }

    @Test
    fun readOnceWhileNothingChanges() = watched {
        val list = kept()
        val first = list.first()
        repeat(20) { assertSame(first, list.first()) }
        assertSame(first, list.now)
        assertEquals(1, reads.get())
    }

    @Test
    fun ownChangesAreVisibleAtOnce() = watched {
        val list = kept()
        for (next in listOf("b", "c", "d")) {
            list.first()
            stored = next
            changes.touch("channels")
            assertNull("alter Stand als gültig geliefert", list.now)
            assertEquals(listOf(next), list.first())
        }
        assertEquals(4, reads.get())
    }

    @Test
    fun openPagesFollowTheDatabase() = watched {
        val list = kept()
        val seen = async { list.take(3).toList().map { it.single() } }
        until("gelesen") { reads.get() == 1 }
        stored = "b"; database.emit(setOf("channels")); until("neu gelesen") { reads.get() == 2 }
        stored = "c"; database.emit(setOf("playlists"))
        assertEquals(listOf("a", "b", "c"), seen.await())
    }

    @Test
    fun otherTablesDoNotMatter() = watched {
        val list = kept()
        val first = list.first()
        database.emit(setOf("favorites")); changes.touch("history")
        delay(50)
        assertSame(first, list.now)
        assertSame(first, list.first())
        assertEquals(1, reads.get())
    }

    /** Ändert sich etwas, während gelesen wird, kommt danach der neue Stand – das Gelesene kann schon veraltet sein. */
    @Test
    fun aChangeWhileReadingIsNotLost() = watched {
        val started = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        val list = Kept(changes, "channels") { val old = stored; reads.incrementAndGet(); started.complete(Unit); go.await(); listOf(old) }
        val seen = async { list.first { it.single() == "neu" } }
        started.await()
        stored = "neu"
        changes.touch("channels")
        go.complete(Unit)
        assertEquals(listOf("neu"), seen.await())
        assertEquals(listOf("neu"), list.first())
    }

    /** Wer die Seite sofort wieder verlässt, hat beim nächsten Öffnen trotzdem die fertige Liste. */
    @Test
    fun leavingThePageKeepsTheResult() = watched {
        val started = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        val list = Kept(changes, "channels") { reads.incrementAndGet(); started.complete(Unit); go.await(); listOf(stored) }
        val page = launch { list.first() }
        started.await()
        page.cancel()
        go.complete(Unit)
        page.join()
        assertEquals(listOf("a"), list.now)
        assertEquals(1, reads.get())
    }

    @Test
    fun severalPagesShareOneRead() = watched {
        val list = Kept(changes, "channels") { reads.incrementAndGet(); delay(30); listOf(stored) }
        coroutineScope { List(8) { async(Dispatchers.Default) { list.first() } }.awaitAll() }.forEach { assertEquals(listOf("a"), it) }
        assertEquals(1, reads.get())
    }

    /** Ein Abgleich trägt Zeile um Zeile ein: Die offene Seite liest nur ab und zu neu, zeigt am Ende aber den letzten Stand. */
    @Test
    fun manyChangesAreReadWithPauses() = watched {
        val list = Kept(changes, "channels") { reads.incrementAndGet(); val now = stored; delay(20); listOf(now) }
        var shown = ""
        val page = launch { list.collect { shown = it.single() } }
        repeat(100) { stored = "$it"; changes.touch("channels"); delay(2) }
        until("letzter Stand") { shown == "99" }
        assertTrue("${reads.get()} Mal gelesen", reads.get() in 2..12)
        page.cancelAndJoin()
    }

    /** Solange nicht feststeht, dass Änderungen gemeldet werden, gibt es keine Liste – sie könnte schon veraltet sein. */
    @Test
    fun nothingBeforeTheWatchStands() = runBlocking {
        val list = kept()
        changes.touch("channels")
        assertNull(withTimeoutOrNull(50) { list.first() })
        assertNull(list.now)
        assertEquals(0, reads.get())
    }

    @Test
    fun forgottenListsAreReadAgain() = watched {
        val list = kept()
        list.first()
        list.forget()
        assertNull(list.now)
        assertEquals(listOf("a"), list.first())
        assertEquals(2, reads.get())
    }

    /** „Läuft gerade“ hängt auch an der Uhr: Ein Stand von eben genügt, ein älterer nicht. */
    @Test
    fun listsForATimeAreReadAgainWhenTooOld() = watched {
        val list = kept()
        val before = System.currentTimeMillis()
        assertEquals(listOf("a"), list.since(before))
        assertEquals(listOf("a"), list.since(before))
        assertEquals(1, reads.get())
        while (System.currentTimeMillis() <= before + 20) delay(5)
        val later = System.currentTimeMillis()
        stored = "b"
        assertEquals(listOf("a"), list.now) // bis der neue Stand da ist
        assertEquals(listOf("b"), list.since(later))
        assertEquals(listOf("b"), list.now)
        assertEquals(2, reads.get())
    }

    @Test
    fun onlyTheLatestGroupsStay() = watched {
        val groups = KeptGroups(2) { name -> Kept(changes, "channels") { reads.incrementAndGet(); listOf(name) } }
        assertEquals(listOf("A"), groups["A"].first())
        assertEquals(listOf("B"), groups["B"].first())
        assertSame(groups["A"], groups["A"])
        groups["C"].first() // B war am längsten nicht mehr offen
        assertEquals(listOf("A"), groups["A"].now)
        assertNull(groups["B"].now)
        assertEquals(3, reads.get())
    }
}
