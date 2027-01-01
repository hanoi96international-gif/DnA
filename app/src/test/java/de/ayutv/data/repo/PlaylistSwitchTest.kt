package de.ayutv.data.repo

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/** Playlist ein- und ausschalten: Es gilt der letzte Druck, sofort, und gespeichert und aufgeräumt wird der Reihe nach. */
class PlaylistSwitchTest {
    private val stored = java.util.concurrent.ConcurrentHashMap(mapOf(1L to true, 2L to true))
    private val done = CopyOnWriteArrayList<String>()
    @Volatile private var busy: CompletableDeferred<Unit>? = null
    @Volatile private var clearing: CompletableDeferred<Unit>? = null
    @Volatile private var broken = false

    private val switch = PlaylistSwitch(object : PlaylistSwitch.Target {
        override suspend fun enabled(id: Long) = stored[id]
        override suspend fun store(id: Long, on: Boolean) {
            busy?.await()
            if (broken) throw java.io.IOException("Speicher voll")
            stored[id] = on
            done += "$id ${if (on) "an" else "aus"}"
        }
        override suspend fun leave(id: Long) {
            clearing?.await()
            done += "$id leer"
        }
    })

    private fun test(block: suspend kotlinx.coroutines.CoroutineScope.() -> Unit) = runBlocking(Dispatchers.Default) { withTimeout(10_000, block) }

    /** Was die Seite zeigt. */
    private fun shown(id: Long) = switch.wishes.value[id] ?: stored[id]

    @Test
    fun theSwitchFollowsThePressNotTheDatabase() = test {
        busy = CompletableDeferred()
        val off = async { switch.switch(1) { !it } }
        while (shown(1) != false) delay(1)
        assertEquals("schon gespeichert", true, stored[1])
        val on = async { switch.switch(1) { !it } }
        while (shown(1) != true) delay(1)
        busy!!.complete(Unit)
        assertEquals("der erste Druck gilt nicht mehr, der zweite lädt", listOf(false, true), listOf(off.await(), on.await()))
        assertEquals(true, stored[1])
        assertTrue("übrig: ${switch.wishes.value}", switch.wishes.value.isEmpty())
    }

    /** Wieder eingeschaltet, während das Programm noch entfernt wird: Erst danach darf neu geladen werden, sonst fehlte es. */
    @Test
    fun switchedOnAgainItWaitsUntilEverythingIsGone() = test {
        clearing = CompletableDeferred()
        val off = async { switch.switch(1) { false } }
        while ("1 aus" !in done) delay(1)
        val on = async { switch.switch(1) { !it } }
        while (shown(1) != true) delay(1)
        delay(50)
        assertTrue("lädt schon", on.isActive)
        clearing!!.complete(Unit)
        assertEquals(listOf(false, true), listOf(off, on).awaitAll())
        assertEquals(listOf("1 aus", "1 leer", "1 an"), done.toList())
    }

    @Test
    fun manyPressesEndWhereTheyShould() = test {
        repeat(50) { round ->
            val before = stored[1]
            val presses = 1 + round % 7
            List(presses) { async { switch.switch(1) { !it } } }.awaitAll()
            assertEquals("Runde $round, $presses mal", if (presses % 2 == 0) before else !before!!, stored[1])
            assertTrue(switch.wishes.value.isEmpty())
            if (stored[1] == false) assertEquals("aus, aber nicht aufgeräumt", "1 leer", done.last())
        }
        assertEquals("die andere blieb, wie sie war", true, stored[2])
    }

    @Test
    fun whatCannotBeStoredIsNotShown() = test {
        broken = true
        assertTrue(runCatching { switch.switch(1) { !it } }.isFailure)
        assertEquals(true, shown(1))
        assertEquals("gibt es nicht", false, switch.switch(9) { !it })
        assertTrue(switch.wishes.value.isEmpty())
    }
}
