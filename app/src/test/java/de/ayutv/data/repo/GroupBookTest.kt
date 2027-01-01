package de.ayutv.data.repo

import de.ayutv.data.db.GroupKind
import de.ayutv.data.db.GroupSize
import de.ayutv.data.db.GroupToggle
import de.ayutv.data.db.TableChanges
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Gruppen und Länder ein- und ausblenden (Rückmeldung 31.12.2026: bei 17.831 Sendern „nicht ausführbar, da so langsam“): Das Häkchen wechselt
 * sofort, gezählt wird nur, wenn sich die Listen ändern, und gespeichert ist am Ende genau das, was zuletzt gewählt war.
 */
class GroupBookTest {
    private val changes = TableChanges()
    private val database = MutableSharedFlow<Set<String>>(extraBufferCapacity = 64)
    private val counted = AtomicInteger()
    private val saves = AtomicInteger()
    @Volatile private var hidden = emptySet<GroupKey>()
    @Volatile private var locked = emptySet<GroupKey>()
    @Volatile private var enabled = setOf(1L, 2L)
    /** Schreibt gerade ein Abgleich, wartet das Speichern so lange. */
    @Volatile private var import: CompletableDeferred<Unit>? = null
    @Volatile private var broken = false
    /** So lange dauert das Zählen der Sender. */
    @Volatile private var countingChannels: CompletableDeferred<Unit>? = null

    private val lists = mapOf(
        GroupKind.LIVE to listOf(
            GroupSize(2, "UK| NEWS", 30, 900), GroupSize(1, "DE| SPORT", 10, 5), GroupSize(1, "Kinder", 4, 9), GroupSize(2, "DE| SPORT", 20, 800),
            GroupSize(2, "FR| KINO", 7, 950), GroupSize(1, "UK| NEWS", 3, 7), GroupSize(3, "IT| SPORT", 99, 1),
        ),
        GroupKind.VOD to listOf(GroupSize(2, "FR| FILME", 500, 3), GroupSize(2, "DE| FILME", 700, 2)),
        GroupKind.SERIES to listOf(GroupSize(1, "UK| SERIEN", 40, 1)),
    )

    private val book = GroupBook(object : GroupBook.Source {
        override suspend fun sizes(kind: GroupKind) = lists.getValue(kind).also { counted.incrementAndGet(); if (kind == GroupKind.LIVE) countingChannels?.await() }
        override suspend fun enabledPlaylists() = enabled
        override suspend fun hidden() = hidden
        override suspend fun locked() = locked
        override suspend fun save(hide: List<GroupKey>, show: List<GroupKey>) {
            import?.await()
            if (broken) throw java.io.IOException("Speicher voll")
            hidden = hidden + hide - show.toSet()
            saves.incrementAndGet()
            database.emit(setOf("hidden_groups"))
        }
    }, changes)

    private fun watched(block: suspend CoroutineScope.() -> Unit) = runBlocking(Dispatchers.Default) {
        val watching = launch { changes.watch(database) }
        while (database.subscriptionCount.value == 0) delay(1)
        database.emit(setOf("channels", "vod", "series", "playlists", "hidden_groups", "locked_groups"))
        try { withTimeout(10_000, block) } finally { watching.cancelAndJoin() }
    }

    /** Zweimal schnell gedrückt: wieder wie vorher, auch wenn die Seite dazwischen nicht zum Zeichnen kam und ein Abgleich gerade schreibt. */
    @Test
    fun everyPressSwitchesWhatIsTrueNow() = watched {
        val kinder = live(1, "Kinder")
        import = CompletableDeferred()
        // Die Seite steht noch auf dem ersten Stand und fragt nicht nach.
        val presses = List(2) { launch { book.toggle(kinder) } }
        while (!presses.all { it.isActive } || book.toggles(1, GroupKind.LIVE).first().isHidden("Kinder")) delay(1)
        import!!.complete(Unit)
        presses.joinAll()
        assertFalse("nach zweimal", kinder in hidden)
        book.toggle(kinder)
        assertTrue("nach dreimal", kinder in hidden)
        List(50) { launch { book.toggle(kinder) } }.joinAll()
        assertTrue("nach 50 mal mehr", kinder in hidden)

        // Ein Land: sichtbar, solange eine Gruppe zu sehen ist.
        suspend fun german() = book.countries.first().first { it.code == "DE" }.visible
        assertTrue(german())
        List(2) { launch { book.toggleCountry("DE") } }.joinAll()
        assertTrue("Land nach zweimal", german())
        book.toggleCountry("DE")
        assertFalse("Land nach dreimal", german())
        assertTrue(live(1, "DE| SPORT") in hidden && live(2, "DE| SPORT") in hidden)
        book.toggleCountry("DE")
        assertTrue(german())
        assertTrue("andere Gruppen unberührt", kinder in hidden && live(1, "UK| NEWS") !in hidden)
    }

    private fun live(playlist: Long, name: String) = GroupKey(playlist, GroupKind.LIVE, name)
    private suspend fun shownLive() = shown.first().map { it.name to it.count }
    private val shown = book.shown(GroupKind.LIVE)
    private fun List<GroupToggle>.isHidden(name: String) = first { it.name == name }.hidden

    @Test fun listsShowGroupsInTheOrderOfTheProvider() = watched {
        assertEquals(listOf("DE| SPORT" to 10, "UK| NEWS" to 3, "Kinder" to 4), book.toggles(1, GroupKind.LIVE).first().map { it.name to it.count })
        // Gleichnamige aus zwei Playlists zusammen, die ausgeschaltete dritte gar nicht.
        assertEquals(listOf("DE| SPORT" to 30, "UK| NEWS" to 33, "Kinder" to 4, "FR| KINO" to 7), shownLive())
        locked = setOf(live(2, "DE| SPORT")); database.emit(setOf("locked_groups")); changes.touch("locked_groups")
        assertEquals("nur die Gruppe der einen Playlist ist gesperrt", "DE| SPORT" to 10, shownLive().first())
    }

    /** Sind die Filme zuerst gezählt, darf die Seite nicht mit „Filme“ aufgehen: Es gibt erst dann etwas, wenn auch die Sender da sind. */
    @Test fun thePageGetsAllKindsAtOnce() = watched {
        val counting = CompletableDeferred<Unit>().also { countingChannels = it }
        val page = async { book.toggles(2).first() }
        assertEquals("Filme", 2, book.toggles(2, GroupKind.VOD).first().size)
        delay(200)
        assertFalse("die Seite bekam die Filme schon ohne die Sender", page.isCompleted)
        counting.complete(Unit)
        assertEquals(mapOf(GroupKind.LIVE to 3, GroupKind.VOD to 2, GroupKind.SERIES to 0), page.await().mapValues { it.value.size })
    }

    @Test fun theTickChangesWhileAnImportStillWrites() = watched {
        val importing = CompletableDeferred<Unit>().also { import = it }
        val toggles = book.toggles(2, GroupKind.LIVE)
        toggles.first(); shown.first()
        val jobs = listOf(launch { book.set(mapOf(live(2, "UK| NEWS") to true)) })
        withTimeout(1_000) { toggles.first { it.isHidden("UK| NEWS") } }
        assertTrue("noch nicht gespeichert", hidden.isEmpty())
        // Ausgeblendet verschwindet sie sofort aus der Senderliste, bleibt aber in der anderen Playlist.
        withTimeout(1_000) { shown.first { list -> list.first { it.name == "UK| NEWS" }.count == 3 } }
        // Es kommt noch mehr dazu, darunter ein Irrtum, der zurückgenommen wird.
        val more = listOf("FR| KINO" to true, "DE| SPORT" to true, "DE| SPORT" to false).map { (name, hide) ->
            launch { book.set(mapOf(live(2, name) to hide)) }.also { toggles.first { list -> list.isHidden(name) == hide } }
        }
        importing.complete(Unit)
        (jobs + more).joinAll()
        assertEquals(setOf(live(2, "UK| NEWS"), live(2, "FR| KINO")), hidden)
        assertTrue("jede Änderung wartete für sich (${saves.get()} Mal)", saves.get() <= 2)
        assertEquals(listOf(false, true, true), toggles.first().sortedBy { it.name }.map { it.hidden })
        assertEquals("fürs Umschalten neu gezählt", 1, counted.get())
    }

    /** Kein Häkchen springt auf dem Weg vom Tastendruck bis zum Gespeicherten noch einmal zurück. */
    @Test fun theTickNeverJumpsBack() = watched {
        val seen = java.util.concurrent.LinkedBlockingQueue<Boolean>()
        val page = launch { book.toggles(2, GroupKind.LIVE).collect { seen += it.isHidden("FR| KINO") } }
        while (seen.isEmpty()) delay(1)
        repeat(200) { round ->
            val hide = round % 2 == 0
            book.set(mapOf(live(2, "FR| KINO") to hide))
            assertEquals(hide, live(2, "FR| KINO") in hidden)
        }
        while (seen.last()) delay(1)
        delay(50)
        page.cancelAndJoin()
        // Die Seite darf Zwischenstände überspringen, aber jeder gezeigte Wechsel gehört zu einem Tastendruck.
        assertTrue("${seen.size} Bilder für 200 Tastendrücke", seen.size <= 201)
        assertEquals("zweimal dasselbe Bild", seen.size - 1, seen.zipWithNext().count { (a, b) -> a != b })
    }

    @Test fun showingAGroupCountsOnlyWhenItIsSaved() = watched {
        hidden = setOf(live(2, "FR| KINO")); changes.touch("hidden_groups")
        val importing = CompletableDeferred<Unit>().also { import = it }
        val job = launch { book.set(mapOf(live(2, "FR| KINO") to false)) }
        book.toggles(2, GroupKind.LIVE).first { !it.isHidden("FR| KINO") }
        assertFalse("Gruppe steht schon in der Liste, ihre Sender aber noch nicht", shownLive().any { it.first == "FR| KINO" })
        importing.complete(Unit); job.join()
        assertTrue(shownLive().any { it.first == "FR| KINO" })
    }

    @Test fun aFailedSaveShowsWhatReallyApplies() = watched {
        broken = true
        assertTrue(runCatching { book.set(mapOf(live(1, "Kinder") to true)) }.exceptionOrNull() is java.io.IOException)
        assertFalse(book.toggles(1, GroupKind.LIVE).first().isHidden("Kinder"))
        broken = false
        book.set(mapOf(live(1, "Kinder") to true))
        assertTrue(book.toggles(1, GroupKind.LIVE).first().isHidden("Kinder"))
    }

    @Test fun onlyGermanSpeakingCountriesInOneStep() = watched {
        val before = book.countries.first()
        assertEquals(listOf("DE", "FR", "UK", ""), before.map { it.code })
        assertEquals(CountryChoice("DE", before.first().label, groups = 3, items = 730, visible = true), before.first())
        book.setCountries(before.associate { it.code to (it.code.isEmpty() || it.code == "DE") })
        assertEquals("in einem Schritt gespeichert", 1, saves.get())
        assertEquals(listOf("DE" to true, "FR" to false, "UK" to false, "" to true), book.countries.first().map { it.code to it.visible })
        assertEquals(listOf("DE| SPORT", "Kinder"), shownLive().map { it.first })
        assertTrue("Filme und Serien auch", GroupKey(2, GroupKind.VOD, "FR| FILME") in hidden && GroupKey(1, GroupKind.SERIES, "UK| SERIEN") in hidden)
        assertFalse("Gruppen einer ausgeschalteten Playlist bleiben, wie sie sind", live(3, "IT| SPORT") in hidden)
        book.setCountries(mapOf("UK" to true, "FR" to true))
        assertTrue(hidden.isEmpty())
        assertEquals("fürs Umschalten neu gezählt", 3, counted.get())
        book.setCountries(mapOf("UK" to true))
        assertEquals("nichts zu ändern, nichts gespeichert", 2, saves.get())
    }

    @Test fun hidingFromAListAffectsEveryPlaylist() = watched {
        book.hideEverywhere(GroupKind.LIVE, "UK| NEWS")
        assertEquals(setOf(live(1, "UK| NEWS"), live(2, "UK| NEWS")), hidden)
    }

    /** Gelöscht, abgeglichen mit einem anderen Gerät, Sicherung eingespielt: Es zählt, was in der Datenbank steht. */
    @Test fun changesFromElsewhereArrive() = watched {
        val seen = async { book.toggles(1, GroupKind.LIVE).first { it.isHidden("Kinder") } }
        delay(50)
        hidden = setOf(live(1, "Kinder")); database.emit(setOf("hidden_groups"))
        seen.await()
        enabled = setOf(1L); database.emit(setOf("playlists")); changes.touch("playlists")
        assertEquals(listOf("DE| SPORT" to 10, "UK| NEWS" to 3), shownLive())
    }
}
