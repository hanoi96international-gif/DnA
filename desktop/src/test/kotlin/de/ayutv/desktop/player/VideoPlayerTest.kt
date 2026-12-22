package de.ayutv.desktop.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class VideoPlayerTest {
    private fun media(name: String) = File("../app/src/test/resources/dna/$name").absoluteFile.also { assertTrue(it.isFile) }.path

    @Test
    fun reconnectingKeepsTheLoadedSubtitles() {
        val player = VideoPlayer()
        player.muted = true
        val srt = File.createTempFile("dna-", ".srt").apply {
            deleteOnExit()
            writeText("1\n00:00:00,500 --> 00:00:01,500\nHallo\n")
        }
        try {
            player.play(media("h264_aac_srt.mkv"))
            player.addSubtitleFile(srt)
            // Wie der Watchdog nach einem Abbruch: dieselbe Adresse noch einmal, an der letzten Stelle.
            player.play(media("h264_aac_srt.mkv"), startMs = 500)
            assertEquals(VideoPlayer.EXTERNAL, player.subtitleTrack)
            // Anderer Film: ohne die Untertitel des vorigen.
            player.play(media("faststart.mp4"))
            assertEquals(-1, player.subtitleTrack)
            // Beendet und neu geöffnet: ebenfalls von vorn.
            player.addSubtitleFile(srt)
            player.stop()
            player.play(media("faststart.mp4"))
            assertEquals(-1, player.subtitleTrack)
        } finally {
            player.release()
        }
    }
}
