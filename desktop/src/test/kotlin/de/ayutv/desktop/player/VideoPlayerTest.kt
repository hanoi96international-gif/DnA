package de.ayutv.desktop.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class VideoPlayerTest {
    private fun waitFor(ms: Long, condition: () -> Boolean): Boolean {
        val until = System.currentTimeMillis() + ms
        while (!condition() && System.currentTimeMillis() < until) Thread.sleep(20)
        return condition()
    }

    /** „Untertitel starten von selbst mit“: die ganze Spur in der gewünschten Sprache, nicht die erzwungene. */
    @Test
    fun picksTheSubtitleTrackInTheWantedLanguage() {
        fun track(id: Int, language: String?, label: String? = null, forced: Boolean = false) =
            de.ayutv.player.dna.engine.Track(id, de.ayutv.player.dna.engine.Codec.SRT, language, label, forced = forced)
        val tracks = listOf(track(1, "eng"), track(2, "ger", forced = true), track(3, "deu", "Deutsch (SDH)"), track(4, "de-DE"), track(5, null))
        assertEquals(4, VideoPlayer.pickSubtitle(tracks, "de")?.id)
        assertEquals(3, VideoPlayer.pickSubtitle(tracks - tracks[3], "de")?.id)
        assertEquals(1, VideoPlayer.pickSubtitle(tracks, "en")?.id)
        assertEquals(null, VideoPlayer.pickSubtitle(tracks, "fr"))
    }

    /** Eine Sendung aus dem Archiv endet auf „.ts“ wie ein Sender: spulen muss trotzdem gehen, und am Ende ist Schluss. */
    @Test
    fun archiveIsAFilmAndNotALiveChannel() {
        val bytes = File(media("h264_aac.ts")).readBytes()
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = java.util.concurrent.Executors.newCachedThreadPool { r -> Thread(r).apply { isDaemon = true } }
            createContext("/") { x ->
                val from = x.requestHeaders.getFirst("Range")?.removePrefix("bytes=")?.substringBefore('-')?.toIntOrNull() ?: 0
                x.responseHeaders.add("Accept-Ranges", "bytes")
                if (from >= bytes.size) x.sendResponseHeaders(416, -1) else {
                    if (from > 0) x.responseHeaders.add("Content-Range", "bytes $from-${bytes.size - 1}/${bytes.size}")
                    x.sendResponseHeaders(if (from > 0) 206 else 200, (bytes.size - from).toLong())
                    runCatching { x.responseBody.use { it.write(bytes, from, bytes.size - from) } }
                }
                x.close()
            }
            start()
        }
        de.ayutv.data.net.AppProxy.configure(de.ayutv.data.net.ProxyConfig(), emptySet())
        val player = VideoPlayer()
        player.muted = true
        var finished = 0
        player.onFinished = { finished++ }
        try {
            player.play("http://127.0.0.1:${server.address.port}/timeshift/2026-12-24/7.ts", live = false)
            assertTrue("spult nicht: ${player.error}", waitFor(10_000) { player.seekable })
            assertTrue("kein Ende: ${player.error}", waitFor(15_000) { finished == 1 })
        } finally {
            player.release()
            server.stop(0)
        }
    }

    /** „Ende“ des vorigen Films steckt noch in der Warteschlange der Oberfläche: Es gilt nicht für den neuen. */
    @Test
    fun lateMessagesOfThePreviousFilmDoNotCount() {
        val player = VideoPlayer()
        player.muted = true
        var finished = 0
        player.onFinished = { finished++ }
        val gate = java.util.concurrent.CountDownLatch(1)
        try {
            player.play(media("faststart.mp4"))
            javax.swing.SwingUtilities.invokeAndWait {}
            // Oberfläche beschäftigt, der Film läuft derweil bis zum Ende.
            javax.swing.SwingUtilities.invokeLater { gate.await(30, java.util.concurrent.TimeUnit.SECONDS) }
            Thread.sleep(4_000)
            player.play(media("h264_aac_srt.mkv"))
            gate.countDown()
            javax.swing.SwingUtilities.invokeAndWait {}
            assertEquals(0, finished)
            assertTrue("Ende des neuen Films fehlt", waitFor(10_000) { finished == 1 })
        } finally {
            gate.countDown()
            player.release()
        }
    }

    private fun media(name: String) = File("../app/src/test/resources/dna/$name").absoluteFile.also { assertTrue(it.isFile) }.path

    @Test
    fun reconnectingKeepsTheLoadedSubtitles() {
        val player = VideoPlayer()
        player.muted = true
        val srt = "1\n00:00:00,500 --> 00:00:01,500\nHallo\n"
        try {
            player.play(media("h264_aac_srt.mkv"))
            player.addSubtitles(srt)
            // Wie der Watchdog nach einem Abbruch: dieselbe Adresse noch einmal, an der letzten Stelle.
            player.play(media("h264_aac_srt.mkv"), startMs = 500)
            assertEquals(VideoPlayer.EXTERNAL, player.subtitleTrack)
            // Anderer Film: ohne die Untertitel des vorigen.
            player.play(media("faststart.mp4"))
            assertEquals(-1, player.subtitleTrack)
            // Beendet und neu geöffnet: ebenfalls von vorn.
            player.addSubtitles(srt)
            player.stop()
            player.play(media("faststart.mp4"))
            assertEquals(-1, player.subtitleTrack)
        } finally {
            player.release()
        }
    }
}
