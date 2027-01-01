package de.ayutv.desktop.data

import de.ayutv.data.parse.Hid

import de.ayutv.desktop.opened
import de.ayutv.desktop.sealWith
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.Test
import java.nio.file.Files

class StoreTest {
    private fun store() = Store(Files.createTempDirectory(Hid.s("IAAgACcieCim")).toFile())

    private fun channel(id: Int, group: String, playlist: Long = 1) =
        Channel("$playlist:c:$id", playlist, "${Hid.s("FwsvSTEkNw==")}$id", group, url = "${Hid.s("LBo1XW55OCLs")}$id${Hid.s("ahoy")}", number = id)

    private fun Store.withChannels(vararg channels: Channel): Store {
        savePlaylist(Playlist(1, Hid.s("EAsyWQ=="), PlaylistType.XTREAM, Hid.s("LBo1XW55OCI=")))
        setContent(1, Store.Content(channels.toList()))
        return this
    }

    @Test
    fun hiddenGroupKeepsChannelsInFavoritesAndCustomGroups() {
        val s = store().withChannels(channel(1, Hid.s("Fx4uXyA=")), channel(2, Hid.s("Fx4uXyA=")), channel(3, Hid.s("Cgs2Xg==")))
        s.toggleFavorite("1:c:1")
        val group = s.createGroup(Hid.s("CQsoQzE="), listOf("1:c:2"))
        s.hideGroup(Hid.s("Fx4uXyA="))
        assertEquals(listOf(Hid.s("Cgs2Xg==")), s.liveGroups().map { it.first })
        assertEquals(listOf("1:c:1"), s.favorites().map { it.key })
        assertEquals(listOf("1:c:2"), s.inCustom(group).map { it.key })
        assertEquals(listOf("1:c:3"), s.allVisible().map { it.key })
    }

    /** Favoriten hängen an der Nummer der Playlist: Ein anderer Anbieter darf nie die eines gelöschten bekommen. */
    @Test
    fun deletedPlaylistNumberComesBackOnlyForTheSameAccess() {
        val dir = Files.createTempDirectory("dna-nummern").toFile()
        val s = Store(dir)
        assertEquals(1, s.playlistIdFor(PlaylistType.XTREAM, "http://a.example:8080", "anna"))
        s.savePlaylist(Playlist(1, "A", PlaylistType.XTREAM, "http://a.example:8080", "anna", "geheim"))
        s.savePlaylist(Playlist(2, "B", PlaylistType.M3U, "http://b.example/liste.m3u?token=abc"))
        s.deletePlaylist(2)
        s.deletePlaylist(1)
        // Auch nach einem Neustart; gemerkt wird weder Adresse noch Benutzername.
        val again = Store(dir)
        val saved = dir.walk().filter { it.isFile }.joinToString { it.opened() }
        assertTrue(saved, listOf("a.example", "b.example", "anna", "geheim", "abc").none { it in saved })
        assertEquals(3, again.playlistIdFor(PlaylistType.XTREAM, "http://c.example", "anna"))
        assertEquals(3, again.playlistIdFor(PlaylistType.XTREAM, "http://a.example:8080", "bert"))
        assertEquals(1, again.playlistIdFor(PlaylistType.XTREAM, "http://A.example:8080/", " anna "))
        assertEquals(2, again.playlistIdFor(PlaylistType.M3U, "http://b.example/liste.m3u?token=abc", null))
        // Wieder eingetragen: Die Nummer ist vergeben, ein zweiter gleicher Zugang bekäme eine neue.
        again.savePlaylist(Playlist(1, "A", PlaylistType.XTREAM, "http://a.example:8080", "anna", "geheim"))
        assertEquals(3, again.playlistIdFor(PlaylistType.XTREAM, "http://a.example:8080", "anna"))
    }

    @Test
    fun orderSurvivesReloadAndNewChannelsGoLast() {
        val dir = Files.createTempDirectory(Hid.s("IAAgACcieCim")).toFile()
        val s = Store(dir).withChannels(channel(1, Hid.s("Fx4uXyA=")), channel(2, Hid.s("Fx4uXyA=")), channel(3, Hid.s("Fx4uXyA=")))
        s.saveOrder(GroupRef.Provider(Hid.s("Fx4uXyA=")), listOf("1:c:3", "1:c:1"))
        val again = Store(dir)
        again.setContent(1, Store.Content(listOf(channel(1, Hid.s("Fx4uXyA=")), channel(2, Hid.s("Fx4uXyA=")), channel(3, Hid.s("Fx4uXyA=")), channel(4, Hid.s("Fx4uXyA=")))))
        assertEquals(listOf("1:c:3", "1:c:1", "1:c:2", "1:c:4"), again.inGroup(Hid.s("Fx4uXyA=")).map { it.key })
    }

    @Test
    fun customGroupsAndFavoritesKeepManualOrder() {
        val s = store().withChannels(channel(1, "A"), channel(2, "A"), channel(3, "A"))
        s.addFavorites(listOf("1:c:1", "1:c:2", "1:c:3"))
        s.saveOrder(GroupRef.Favorites, listOf("1:c:3", "1:c:1", "1:c:2"))
        assertEquals(listOf("1:c:3", "1:c:1", "1:c:2"), s.favorites().map { it.key })
        val id = s.createGroup("G")
        assertEquals(2, s.addToGroup(id, listOf("1:c:2", "1:c:1", "1:c:2")))
        s.saveOrder(GroupRef.Custom(id), listOf("1:c:1", "1:c:2"))
        assertEquals(listOf("1:c:1", "1:c:2"), s.inCustom(id).map { it.key })
        s.removeFromGroup(id, listOf("1:c:1"))
        assertEquals(listOf("1:c:2"), s.inCustom(id).map { it.key })
    }

    /** Derselbe Sender in zwei Gruppen und doppelt in einer: Listen brauchen eindeutige Schlüssel (sonst Absturz beim Anzeigen). */
    @Test
    fun repeatedChannelsGetKeysOfTheirOwn() {
        val dir = Files.createTempDirectory("dna-store").toFile()
        val s = Store(dir).withChannels(channel(1, "A"), channel(2, "A"), channel(1, "B"), channel(1, "A"), channel(1, "B"))
        s.updateUser { it.copy(mergeVariants = false) }
        assertEquals(listOf("1:c:1", "1:c:2", "1:c:1@B"), s.allVisible().map { it.key })
        assertEquals(listOf("1:c:1@B"), s.inGroup("B").map { it.key })
        assertEquals(listOf("1:c:1", "1:c:2", "1:c:1@B"), Store(dir).channels().map { it.key })
        // Dieselbe Adresse ist keine Ausweich-Fassung.
        assertTrue(s.alternatives(s.channel("1:c:1")!!).none { it.url == s.channel("1:c:1")!!.url })
        val movies = List(3) { Movie("1:v:x", 1, "Film", if (it == 1) "Neu" else "Alt", url = "http://x/film.mkv") }
        s.setContent(1, Store.Content(movies = movies))
        assertEquals(listOf("1:v:x", "1:v:x@Neu"), s.allMovies().map { it.key })
    }

    /** Zwei Änderungen zugleich: In der Datei steht am Ende auch die neueste. */
    @Test
    fun parallelChangesAreAllSaved() {
        val dir = Files.createTempDirectory("dna-store").toFile()
        val s = Store(dir)
        val threads = List(4) { t -> Thread { repeat(40) { n -> s.savePosition("$t:$n", 1_000L + n, 10_000) } }.apply { start() } }
        threads.forEach { it.join() }
        assertEquals(160, Store(dir).user.value.positions.size)
    }

    @Test
    fun disabledPlaylistHidesItsChannels() {
        val s = store().withChannels(channel(1, "A"))
        s.savePlaylist(s.playlists.value.first().copy(enabled = false))
        assertTrue(s.channels().isEmpty())
    }

    private fun named(id: Int, name: String, group: String) =
        Channel("1:c:$id", 1, name, group, url = "${Hid.s("LBo1XW55OCLs")}$id${Hid.s("ahoy")}", number = id)

    @Test
    fun variantsAreMergedAndBecomeFallbacks() {
        val s = store().withChannels(
            named(1, Hid.s("ACt7DQYCW3qLTQ=="), Hid.s("ACthUXQAeDav")), named(2, Hid.s("ACt7DQYCW3r3Qg=="), Hid.s("ACthUXQAeDav")), named(3, Hid.s("FjoNDXwUdjmofDRH"), Hid.s("ACthUXQAeDav")), named(4, Hid.s("HioH"), Hid.s("ACthUXQAeDav")),
        )
        assertEquals(listOf(Hid.s("ACt7DQYCW3qLTQ=="), Hid.s("HioH")), s.allVisible().map { it.name })
        assertEquals(listOf(Hid.s("ACthUXQAeDav") to 2), s.liveGroups())
        assertEquals(listOf(Hid.s("ACt7DQYCW3r3Qg=="), Hid.s("FjoNDXwUdjmofDRH")), s.alternatives(s.allVisible().first()).map { it.name })
        s.updateUser { it.copy(mergeVariants = false) }
        assertEquals(4, s.allVisible().size)
    }

    @Test
    fun movieAndSeriesCategoriesCanBeHidden() {
        val s = store()
        s.savePlaylist(Playlist(1, Hid.s("EAsyWQ=="), PlaylistType.XTREAM, Hid.s("LBo1XW55OCI=")))
        s.setContent(1, Store.Content(
            movies = listOf(Movie("1:v:1", 1, Hid.s("AgctQHQX"), Hid.s("DwcvQg=="), url = "u"), Movie("1:v:2", 1, Hid.s("AgctQHQU"), Hid.s("DwclXg=="), url = "u")),
            series = listOf(Series("1:s:1", 1, "1", Hid.s("FwszRDE="), Hid.s("AAEqWA=="))),
        ))
        assertEquals("ohne Sender geht das Fenster „Gruppen“ mit den Filmen auf", GroupKind.MOVIES, s.firstKindOf(1))
        assertEquals("nichts geladen", GroupKind.LIVE, s.firstKindOf(2))
        s.hideMovieGroup(Hid.s("DwclXg=="), series = false)
        assertEquals(listOf(Hid.s("AgctQHQX")), s.movies().map { it.name })
        assertEquals(2, s.allMovies().size)
        s.setGroupsHidden(1, GroupKind.SERIES, listOf(Hid.s("AAEqWA==")), hide = true)
        assertTrue(s.series().isEmpty())
        assertEquals(listOf(Triple(Hid.s("AAEqWA=="), 1, true)), s.groupsOf(1, GroupKind.SERIES))
        s.setGroupsHidden(1, GroupKind.MOVIES, listOf(Hid.s("DwclXg==")), hide = false)
        assertEquals(2, s.movies().size)
        // Jeder Klick schaltet um, was jetzt gilt: zweimal schnell ist wieder wie vorher.
        for (kind in listOf(GroupKind.MOVIES, GroupKind.SERIES)) {
            val before = s.groupsOf(1, kind)
            val name = before.first().first
            s.toggleGroup(1, kind, name)
            assertEquals(!before.first().third, s.groupsOf(1, kind).first().third)
            s.toggleGroup(1, kind, name)
            assertEquals(before, s.groupsOf(1, kind))
        }
        assertEquals(listOf(false, true), List(2) { s.togglePlaylist(1) })
    }

    @Test
    fun countryChoiceHidesOtherCountriesButKeepsGroupsWithoutCountry() {
        val s = store().withChannels(channel(1, Hid.s("ACthUXQFZzWxfQ==")), channel(2, Hid.s("BTphUXQYci2w")), channel(3, Hid.s("ESVhUXQbeCyqbDc=")), channel(4, Hid.s("DwcvSTEk")))
        val codes = s.countries().map { it.code }.toSet()
        assertEquals(setOf(Hid.s("ACs="), Hid.s("BTo="), Hid.s("ESU=")), codes)
        s.keepCountries(setOf(Hid.s("ACs="), Hid.s("BTo="), Hid.s("ByY=")))
        assertEquals(listOf(Hid.s("ACthUXQFZzWxfQ=="), Hid.s("BTphUXQYci2w"), Hid.s("DwcvSTEk")), s.liveGroups().map { it.first })
        assertTrue(s.user.value.countriesAsked)
        assertEquals(false, s.countries().first { it.code == Hid.s("ESU=") }.visible)
        s.keepCountries(codes)
        assertEquals(4, s.liveGroups().size)
    }

    @Test
    fun guideShiftAppliesAndSurvivesReload() {
        val dir = Files.createTempDirectory(Hid.s("IAAgACcieCim")).toFile()
        val s = Store(dir).withChannels(channel(1, "A"))
        val now = System.currentTimeMillis()
        s.setGuide(mapOf("1:c:1" to listOf(Programme(now, now + 3_600_000, Hid.s("FwYuWg==")))))
        s.setEpgShift(2)
        assertEquals(now + 2 * 3_600_000, s.guide.value.getValue("1:c:1").first().start)
        val again = Store(dir)
        assertEquals(now + 2 * 3_600_000, again.guide.value.getValue("1:c:1").first().start)
        again.setEpgShift(0)
        assertEquals(now, again.guide.value.getValue("1:c:1").first().start)
    }

    @Test
    fun sportAndSearchSeeCustomGroupsFromHiddenGroups() {
        // Sender in eine eigene Gruppe verschoben, danach die Gruppe des Anbieters ausgeblendet.
        val s = store().withChannels(channel(1, Hid.s("Fx4uXyA=")), channel(2, Hid.s("Fx4uXyA=")), channel(3, Hid.s("Cgs2Xg==")))
        s.createGroup(Hid.s("CQsoQ3QFZzWxfQ=="), listOf("1:c:2"))
        s.toggleFavorite("1:c:1")
        s.hideGroup(Hid.s("Fx4uXyA="))
        assertEquals(listOf("1:c:3"), s.allVisible().map { it.key })
        assertEquals(listOf("1:c:3", "1:c:1", "1:c:2"), s.listedChannels().map { it.key })
    }

    @Test
    fun remindersAndTeams() {
        val s = store().withChannels(channel(1, Hid.s("Fx4uXyA=")))
        val c = s.channels().first()
        val p = Programme(System.currentTimeMillis() + 3_600_000, System.currentTimeMillis() + 7_200_000, Hid.s("AAEzWTkjeT7j68T9YX43PnY2qGw="))
        assertTrue(s.toggleReminder(c, p))
        assertTrue(s.hasReminder(c, p.start))
        assertEquals(false, s.toggleReminder(c, p))
        assertTrue(s.user.value.reminders.isEmpty())
        assertTrue(s.toggleTeam(Hid.s("BgEzWCclfjvjTSscNUAhOHM=")))
        assertEquals(setOf(Hid.s("BgEzWCclfjvjTSscNUAhOHM=")), s.user.value.followedTeams)
        assertEquals(false, s.toggleTeam(Hid.s("BgEzWCclfjvjTSscNUAhOHM=")))
    }

    /** Bis 0.75.4 stand eine gelöschte Erinnerung an ein Spiel nach dem nächsten Laden des TV-Guides wieder da. */
    @Test
    fun deletedRemindersStayDeleted() {
        val s = store().withChannels(channel(1, "A"), channel(2, "A"))
        val (one, two) = s.channels()
        val at = System.currentTimeMillis() + 3_600_000
        fun found(c: Channel, start: Long = at) = Reminder(c.key, c.name, "Finale", start)
        s.addReminders(listOf(found(one), found(two), found(one, at + 1)))
        assertEquals("dieselbe Sendung nur einmal", listOf(one.key to at, one.key to at + 1), s.user.value.reminders.map { it.channelKey to it.start })
        s.addReminders(listOf(found(one), found(two)))
        assertEquals(2, s.user.value.reminders.size)
        s.removeReminder(s.user.value.reminders.first())
        s.addReminders(listOf(found(one), found(two)))
        assertEquals(listOf(at + 1), s.user.value.reminders.map { it.start })
        // Von Hand wieder gesetzt und später gelöscht.
        val show = Programme(at, at + 3_600_000, "Finale")
        assertTrue(s.toggleReminder(one, show))
        assertTrue(s.user.value.declinedReminders.isEmpty())
        assertFalse(s.toggleReminder(one, show))
        s.addReminders(listOf(found(one)))
        assertFalse(s.hasReminder(one, at))
    }

    @Test
    fun minimumQualityAndBrokenVersions() {
        val s = store().withChannels(named(901, "Eins SD", "A"), named(902, "Eins HD", "A"), named(903, "Eins UHD", "A"), named(904, "Zwei SD", "A"), named(905, "Drei", "A"))
        val quality = de.ayutv.data.parse.ChannelQuality
        fun shown() = s.allVisible().map { it.name }
        try {
            s.updateUser { it.copy(mergeVariants = false) }
            assertEquals(5, shown().size)
            s.updateUser { it.copy(minQuality = de.ayutv.data.MinQuality.HD) }
            assertEquals("Unbekanntes bleibt", listOf("Eins HD", "Eins UHD", "Drei"), shown())
            repeat(2) { quality.recordFailure("1:c:902") }
            s.updateUser { it.copy(hideBrokenChannels = true) }
            assertEquals(listOf("Eins UHD", "Drei"), shown())
            quality.recordWorks("1:c:902")
            s.updateUser { it.copy(mergeVariants = true, minQuality = de.ayutv.data.MinQuality.ALL, hideBrokenChannels = false) }
            assertEquals("Eins HD", shown().first())
            s.updateUser { it.copy(preferUhd = true) }
            assertEquals("Eins UHD", shown().first())
        } finally {
            quality.configure(0, preferUhd = false, hideBroken = false)
        }
    }

    @Test
    fun archiveUrlForXtream() {
        val s = store()
        s.savePlaylist(Playlist(1, "X", PlaylistType.XTREAM, Hid.s("LBo1XW55ODL5MXRWcQ=="), timezone = Hid.s("EToC")))
        val c = Channel("1:c:5", 1, Hid.s("FwsvSTEk"), "G", url = Hid.s("LBo1XW55ODL5MXRWcQI4P2E/7HxrHm4YeiJk"), catchupDays = 3)
        s.setContent(1, Store.Content(listOf(c)))
        val start = 1_704_139_200_000L
        assertEquals(Hid.s("LBo1XW55ODL5MXRWcQIgP3o/sGEtCDUCIXlndfU5a1xxH2B7J2vuOXVUcx15Zid19icwHQ=="), s.archiveUrl(c, start, start + 3_600_000, start + 7_200_000))
        assertEquals(null, s.archiveUrl(c.copy(catchupDays = 0), start, start + 3_600_000, start + 7_200_000))
    }

    @Test
    fun lockedGroupsDisappearEverywhereUntilUnlocked() {
        val s = store().withChannels(channel(1, Hid.s("ARw2TDc+ZD+tbA==")), channel(2, Hid.s("Cgs2Xg==")))
        s.toggleFavorite("1:c:1")
        s.createGroup(Hid.s("CQsoQzE="), listOf("1:c:1"))
        s.updateUser { it.copy(parentalPin = "1234") }
        s.setLocked(GroupKind.LIVE, Hid.s("ARw2TDc+ZD+tbA=="), lock = true)
        assertEquals(listOf("1:c:2"), s.allVisible().map { it.key })
        assertEquals(listOf("1:c:2"), s.listedChannels().map { it.key })
        assertTrue(s.favorites().isEmpty())
        assertEquals(listOf(Hid.s("Cgs2Xg==")), s.liveGroups().map { it.first })
        assertEquals(false, s.unlock("0000"))
        assertTrue(s.unlock("1234"))
        assertEquals(2, s.allVisible().size)
        s.relock()
        assertEquals(1, s.allVisible().size)
        // Die Entsperrung wird nicht gespeichert.
        assertTrue(Store.JSON.encodeToString(UserData.serializer(), s.user.value.copy(parentalUnlocked = true)).contains(Hid.s("NA8zSDoidjaWZygBIkYxMg==")).not())
    }

    /** Bis 0.80.5 stand die PIN lesbar in der (verschlüsselten) Datei, und Raten ging ohne Pause. */
    @Test
    fun guessingThePinIsStoppedAndAnOldPinIsStoredAnew() {
        val s = store()
        s.updateUser { it.copy(parentalPin = "1234") }
        assertTrue(s.unlock("1234"))
        assertTrue("1234" !in s.user.value.parentalPin)
        s.relock()
        repeat(5) { assertEquals(false, s.unlock("000$it")) }
        assertEquals(false, s.unlock("1234"))
        assertTrue(s.pinRefusal(), "warten" in s.pinRefusal())
        assertEquals(false, s.removePin("1234"))
        s.updateUser { it.copy(parentalTries = "5:0") }
        assertTrue(s.unlock("1234"))
        assertEquals("", s.user.value.parentalTries)
        assertTrue(s.removePin("1234"))
        assertEquals("", s.user.value.parentalPin)
    }

    /** Bis 0.80.5 ließ sich die PIN eines Profils aus jedem anderen heraus entfernen, ohne sie zu kennen. */
    @Test
    fun aProfilePinCanOnlyBeRemovedWithThePin() {
        val s = store()
        val parents = s.createProfile("Eltern", pin = "4711")
        assertEquals(false, s.removeProfilePin(parents.id, ""))
        assertEquals(false, s.removeProfilePin(parents.id, "0000"))
        s.setProfilePin(parents.id, "0000")
        assertEquals(false, s.switchProfile(parents.id, "0000"))
        assertEquals(false, s.switchProfile(parents.id))
        assertTrue(s.removeProfilePin(parents.id, "4711"))
        assertTrue(s.switchProfile(parents.id))
    }

    @Test
    fun profilesKeepOwnFavoritesAndSurviveRestart() {
        val dir = Files.createTempDirectory(Hid.s("IAAgACcieCim")).toFile()
        val s = Store(dir).withChannels(channel(1, "A"), channel(2, "A"))
        s.toggleFavorite("1:c:1")
        s.updateUser { it.copy(deeplKey = Hid.s("IwspSD07")) }
        val kids = s.createProfile(Hid.s("DwcvSTEk"), pin = "")
        val parents = s.createProfile(Hid.s("AQI1SCY4"), pin = "4711")
        assertTrue(s.switchProfile(kids.id))
        assertTrue(s.favorites().isEmpty())
        assertEquals(Hid.s("IwspSD07"), s.user.value.deeplKey)
        s.toggleFavorite("1:c:2")
        assertEquals(false, s.switchProfile(parents.id, "0000"))
        assertTrue(s.switchProfile(0))
        assertEquals(listOf("1:c:1"), s.favorites().map { it.key })
        assertTrue(s.switchProfile(kids.id))
        // Nach einem Neustart: dasselbe Profil, dieselben Favoriten.
        val again = Store(dir)
        assertEquals(kids.id, again.profile.value)
        assertEquals(listOf("1:c:2"), again.user.value.favorites)
        assertEquals(3, again.profiles.value.size)
    }

    @Test
    fun customGroupsSurviveNewStreamAddresses() {
        val s = store()
        s.savePlaylist(Playlist(1, "M3U", PlaylistType.M3U, Hid.s("LBo1XW55OCI=")))
        fun ch(id: String, token: String, name: String) = Channel("1:c:$id${Hid.s("fgY1WSRsOHWiJg==")}$id${Hid.s("ahoyEiBr")}$token", 1, name, Hid.s("ACthUXQFZzWxfQ=="), url = "${Hid.s("LBo1XW55ODvs")}$id${Hid.s("ahoyEiBr")}$token", epgId = id)
        s.setContent(1, Store.Content(listOf(ch(Hid.s("IA87Q2U="), Hid.s("JQI1"), Hid.s("AC8bY3RnNxKH")), ch(Hid.s("NwU4"), Hid.s("JQI1"), Hid.s("FwU4DQcmeCi3KXU=")))))
        val group = s.createGroup(Hid.s("CQsoQ3QFZzWxfQ=="), listOf(Hid.s("dVQiFzA3bTTyMywaNV1ueTg77G0lFC8ceiJkZbc0JQI1")))
        s.toggleFavorite(Hid.s("dVQiFyc9bmCrfTAeewJ7NzgpqHBqGjISIGt2Nrc="))
        // Neu geladen: der Anbieter hat die Tokens geändert.
        s.setContent(1, Store.Content(listOf(ch(Hid.s("IA87Q2U="), Hid.s("Kgs0"), Hid.s("AC8bY3RnNxKH")), ch(Hid.s("NwU4"), Hid.s("Kgs0"), Hid.s("FwU4DQcmeCi3KXU=")))))
        assertEquals(listOf(Hid.s("AC8bY3RnNxKH")), s.inCustom(group).map { it.name })
        assertEquals(listOf(Hid.s("FwU4DQcmeCi3KXU=")), s.favorites().map { it.name })
    }

    @Test
    fun plannedRecordingRemindersAndNumbersSurviveNewStreamAddresses() {
        val s = store()
        s.savePlaylist(Playlist(1, "M3U", PlaylistType.M3U, "http://x.invalid"))
        fun ch(token: String) = Channel("1:c:eins:http://x.invalid/1?t=$token", 1, "Eins HD", "Alle", url = "http://x.invalid/1?t=$token", epgId = "eins")
        val old = ch("alt")
        s.setContent(1, Store.Content(listOf(old)))
        s.setChannelNumber(old.key, 7)
        s.updateUser {
            it.copy(
                reminders = listOf(Reminder(old.key, old.name, "Film", 1_000)),
                recordings = listOf(Recording(1, old.key, old.name, "Film", 1_000, 2_000, "film.ts")),
            )
        }
        val new = ch("neu")
        s.setContent(1, Store.Content(listOf(new)))
        val u = s.user.value
        assertEquals(mapOf(new.key to 7), u.channelNumbers)
        assertEquals(new.key, u.reminders.single().channelKey)
        assertEquals("Eins HD", s.channel(u.recordings.single().channelKey)?.name)
    }

    @Test
    fun unreadableSettingsAreKeptAside() {
        val dir = Files.createTempDirectory("dna-store").toFile()
        Store(dir).toggleFavorite("1:c:1")
        val file = java.io.File(dir, "user.json")
        val broken = file.opened().dropLast(5)
        file.sealWith(broken)
        // Startet mit leeren Einstellungen und speichert – der alte Stand liegt noch daneben.
        Store(dir).toggleFavorite("1:c:2")
        assertEquals(broken, java.io.File(dir, "user.json.defekt").opened())
        assertEquals(listOf("1:c:2"), Store(dir).user.value.favorites)
    }

    @Test
    fun unreadableSettingsComeBackFromTheLastStart() {
        val dir = Files.createTempDirectory("dna-store").toFile()
        Store(dir).toggleFavorite("1:c:1")
        // Beim nächsten Start gelesen: Dieser Stand ist gesichert.
        Store(dir).toggleFavorite("1:c:2")
        for (broken in listOf("", "\u0000\u0000\u0000", "{\"favorites\":[")) {
            java.io.File(dir, "user.json").writeText(broken)
            assertEquals(listOf("1:c:1"), Store(dir).user.value.favorites)
        }
    }

    @Test
    fun fileThatCouldNotBeReplacedIsReadFromItsCopy() {
        val dir = Files.createTempDirectory("dna-store").toFile()
        val s = Store(dir)
        s.toggleFavorite("1:c:1")
        val file = java.io.File(dir, "user.json")
        val temp = java.io.File(dir, "user.json.tmp")
        // Zustand nach einem gescheiterten Ersetzen: die neue Fassung liegt fertig daneben.
        s.toggleFavorite("1:c:2")
        file.copyTo(temp)
        file.sealWith(file.opened().replace("1:c:2", "1:c:9"))
        temp.setLastModified(file.lastModified() + 1_000)
        assertEquals(listOf("1:c:1", "1:c:2"), Store(dir).user.value.favorites)
        // Nur halb geschrieben (Absturz beim Speichern): die alte Fassung gilt weiter.
        temp.writeBytes(temp.readBytes().dropLast(5).toByteArray())
        temp.setLastModified(file.lastModified() + 1_000)
        assertEquals(listOf("1:c:1", "1:c:9"), Store(dir).user.value.favorites)
    }

    /** Platte voll oder Ordner gesperrt: Der Klick wirkt trotzdem, und gespeichert bleibt der letzte Stand. */
    @Test
    fun savingMayFail() {
        val dir = Files.createTempDirectory("dna-store").toFile()
        val s = Store(dir)
        s.toggleFavorite("1:c:1")
        val blocked = java.io.File(dir, "user.json.tmp/belegt").apply { mkdirs() }
        s.toggleFavorite("1:c:2")
        assertEquals(listOf("1:c:1", "1:c:2"), s.user.value.favorites)
        assertEquals(listOf("1:c:1"), Store(dir).user.value.favorites)
        blocked.parentFile.deleteRecursively()
        s.toggleFavorite("1:c:3")
        assertEquals(listOf("1:c:1", "1:c:2", "1:c:3"), Store(dir).user.value.favorites)
    }

    @Test
    fun reorderPutsShownKeysFirst() {
        assertEquals(listOf("c", "a", "b", "d"), Ordering.reorder(listOf("a", "b", "c", "d"), listOf("c", "a", "b")))
        assertEquals(listOf("x", "y"), Ordering.apply(listOf("y", "x"), listOf("x")) { it })
    }

    /** Gelöscht, während das Laden seinen Stand einträgt: Weder die Playlist noch ihr Inhalt kommt zurück, auch nicht als Datei. */
    @Test
    fun whatIsDeletedStaysDeletedWhateverLoadingDoes() {
        val dir = Files.createTempDirectory("dna").toFile()
        val s = Store(dir)
        fun content() = dir.listFiles().orEmpty().map { it.name }.filter { it.startsWith("content-") }
        val list = Playlist(7, "Liste", PlaylistType.M3U, "http://a.example/liste.m3u")
        s.savePlaylist(list)
        assertTrue(s.contentLoaded(7, Store.Content(listOf(channel(1, "Eins")))))
        assertEquals(1, content().size)
        // Wer sieht, dass die Playlist weg ist, findet auch keinen Inhalt mehr.
        var left: Store.Content? = null
        val watch = CoroutineScope(Dispatchers.Unconfined).launch { s.playlists.collect { if (it.isEmpty()) left = s.content.value[7] } }
        s.deletePlaylist(7)
        watch.cancel()
        assertEquals(null, left)
        assertEquals(false, s.contentLoaded(7, Store.Content(listOf(channel(1, "Eins")))))
        assertEquals(false, s.updatePlaylist(7) { it.copy(lastSync = 1) })
        assertEquals(emptyList<Playlist>(), s.playlists.value)
        assertEquals(null, s.content.value[7])
        assertEquals(emptyList<String>(), content())
        // Gleichzeitig, viele Male: Am Ende ist immer alles weg.
        repeat(60) {
            s.savePlaylist(list)
            val loading = kotlin.concurrent.thread {
                s.contentLoaded(7, Store.Content(listOf(channel(1, "Eins"))))
                s.updatePlaylist(7) { it.copy(lastSync = 1) }
            }
            if (it % 3 > 0) Thread.sleep(it % 3L)
            s.deletePlaylist(7)
            loading.join()
            assertEquals("Runde $it", emptyList<Playlist>(), s.playlists.value)
            assertEquals("Runde $it", null, s.content.value[7])
            assertEquals("Runde $it", emptyList<String>(), content())
        }
    }

    /** Umbenannt, während das Laden seinen Stand einträgt: Beides gilt. */
    @Test
    fun renamingWhileLoadingIsKept() {
        val s = Store(Files.createTempDirectory("dna").toFile())
        s.savePlaylist(Playlist(7, "Alt", PlaylistType.M3U, "http://a.example/liste.m3u"))
        repeat(100) { n ->
            val loading = kotlin.concurrent.thread { s.updatePlaylist(7) { it.copy(lastSync = n + 1L) } }
            s.updatePlaylist(7) { it.copy(name = "Neu $n") }
            loading.join()
            assertEquals("Neu $n" to n + 1L, s.playlists.value.single().let { it.name to it.lastSync })
        }
    }
}
