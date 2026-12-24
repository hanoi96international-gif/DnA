package de.ayutv.data.record

import org.junit.Assert.assertEquals
import org.junit.Test

class RecordingTest {
    @Test
    fun liveRecordingHasPadding() {
        val r = Recording("rec-1", Recording.Kind.RECORDING, "Tatort", url = "http://x/1.ts", userAgent = "ua", start = 1_000_000, stop = 2_000_000)
        assertEquals(1_000_000 - Recording.PAD_BEFORE, r.from)
        assertEquals(2_000_000 + Recording.PAD_AFTER, r.until)
        val d = r.copy(kind = Recording.Kind.DOWNLOAD)
        assertEquals(1_000_000, d.from)
        assertEquals(Long.MAX_VALUE, d.until)
    }

    @Test
    fun fileExtensionFromUrl() {
        assertEquals(".mkv", Recordings.extensionOf("http://h/movie/u/p/12.mkv"))
        assertEquals(".mp4", Recordings.extensionOf("http://h/series/u/p/12.mp4?token=1"))
        assertEquals(".mp4", Recordings.extensionOf("http://h/play/12"))
    }

    /** Ein Druck zu viel auf „Aufnehmen“ löschte bisher auch die fertige Aufnahme. */
    @Test
    fun secondPressNeverDeletesWhatIsRecorded() {
        val r = Recording("rec-1", Recording.Kind.RECORDING, "Tatort", url = "http://x/1.ts", userAgent = "ua", start = 1_000_000, stop = 2_000_000)
        assertEquals(Recordings.Toggled.ADDED, Recordings.toggled(null))
        assertEquals(Recordings.Toggled.ADDED, Recordings.toggled(r.copy(state = Recording.State.FAILED)))
        assertEquals(Recordings.Toggled.REMOVED, Recordings.toggled(r.copy(state = Recording.State.SCHEDULED)))
        assertEquals(Recordings.Toggled.REMOVED, Recordings.toggled(r.copy(state = Recording.State.RUNNING, bytes = 0)))
        assertEquals(Recordings.Toggled.ENDED, Recordings.toggled(r.copy(state = Recording.State.RUNNING, bytes = 5_000)))
        assertEquals(Recordings.Toggled.KEPT, Recordings.toggled(r.copy(state = Recording.State.DONE, bytes = 5_000)))
    }

    /** Ein Sender, der erst kurz nach dem Anstoß einschaltet, darf die Aufnahme nicht vorher verlieren. */
    @Test
    fun waitsForLateChannels() {
        val start = 10_000_000L
        assertEquals(false, Recordings.givesUp(Recordings.MAX_FAILURES + 5, empty = true, start, now = start + 5 * 60_000))
        assertEquals(true, Recordings.givesUp(Recordings.MAX_FAILURES + 5, empty = true, start, now = start + 21 * 60_000))
        assertEquals(false, Recordings.givesUp(3, empty = true, start, now = start + 60 * 60_000))
        // Läuft die Aufnahme schon, wird nie aufgegeben.
        assertEquals(false, Recordings.givesUp(500, empty = false, start, now = start + 60 * 60_000))
    }

    /** Hinter einer HLS-Adresse steht nur eine Liste: weder Aufnahme noch Download. */
    @Test
    fun hlsIsRecognized() {
        assertEquals(true, Recordings.isHls("http://h/movie/u/p/12.m3u8?token=1"))
        assertEquals(true, Recordings.isHls("http://h/live/u/p/12.M3U8"))
        assertEquals(false, Recordings.isHls("http://h/movie/u/p/12.mkv"))
    }
}
