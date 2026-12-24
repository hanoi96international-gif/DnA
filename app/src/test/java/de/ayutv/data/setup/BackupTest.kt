package de.ayutv.data.setup

import de.ayutv.data.parse.Hid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BackupTest {
    @Test
    fun favoriteKeysFollowNewPlaylistNumbers() {
        val ids = mapOf(3L to 1L, 5L to 7L)
        assertEquals("1:c:1234", Backup.remapKey("3:c:1234", ids))
        assertEquals(Hid.s("c1QiFxATOQiXRX4GNVkkbDh1uyYlVCM="), Backup.remapKey(Hid.s("cVQiFxATOQiXRX4GNVkkbDh1uyYlVCM="), ids))
        assertNull(Backup.remapKey("9:c:1", ids))
        assertNull(Backup.remapKey(Hid.s("Lw8xWCAi"), ids))
    }

    @Test
    fun settingsFollowNewPlaylistNumbers() {
        val ids = mapOf(3L to 1L, 5L to 7L)
        val reminders = """[{"channelKey":"3:c:12","channelName":"Eins","title":"Film","start":99},{"channelKey":"9:c:1","channelName":"Weg","title":"X","start":5}]"""
        val moved = Backup.remapSettings(
            mapOf(
                "stringSets" to mapOf("proxy_playlists" to setOf("3", "9"), "followed_teams" to setOf("3")),
                "strings" to mapOf("reminders" to reminders, "user_agent" to "3"),
            ),
            ids,
        )
        assertEquals(setOf("1"), moved.getValue("stringSets")["proxy_playlists"])
        assertEquals(setOf("3"), moved.getValue("stringSets")["followed_teams"])
        assertEquals("3", moved.getValue("strings")["user_agent"])
        val text = moved.getValue("strings")["reminders"] as String
        assertEquals(true, "\"1:c:12\"" in text && "Eins" in text && "Weg" !in text)
    }

    @Test
    fun brokenRemindersInBackupBecomeEmpty() {
        assertEquals("[]", de.ayutv.data.reminders.Reminders.remap("kaputt") { it })
    }
}
