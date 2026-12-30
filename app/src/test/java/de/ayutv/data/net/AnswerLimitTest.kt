package de.ayutv.data.net

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AnswerLimitTest {
    /** Ein Server, der nie aufhört zu senden. */
    private class Endless : Source {
        var sent = 0L
        var closed = false
        override fun read(sink: Buffer, byteCount: Long): Long = minOf(byteCount, 8192L).also { sink.write(ByteArray(it.toInt())); sent += it }
        override fun timeout() = Timeout.NONE
        override fun close() { closed = true }
    }

    private fun body(source: Source, length: Long): ResponseBody = source.buffer().asResponseBody(null, length)

    @Test
    fun ordinaryAnswersComeThroughUnchanged() {
        assertEquals("Grüße", "Grüße".toByteArray(Charsets.ISO_8859_1).toResponseBody("text/plain; charset=iso-8859-1".toMediaType()).textUpTo())
        assertArrayEquals(ByteArray(1000) { it.toByte() }, ByteArray(1000) { it.toByte() }.toResponseBody().bytesUpTo(1000))
        assertEquals("", "".toResponseBody().textUpTo())
    }

    @Test
    fun anEndlessAnswerIsDroppedInsteadOfFillingTheMemory() {
        val endless = Endless()
        assertThrows(AnswerLimit.TooLarge::class.java) { body(endless, -1).textUpTo(100_000) }
        assertTrue("${endless.sent}", endless.sent < 200_000)
        assertTrue(endless.closed)
    }

    @Test
    fun anAnnouncedGiantIsNotEvenLoaded() {
        val endless = Endless()
        assertThrows(AnswerLimit.TooLarge::class.java) { body(endless, 5_000_000_000L).bytesUpTo(100_000) }
        assertEquals(0L, endless.sent)
        assertTrue(endless.closed)
    }

    private fun packed(bytes: ByteArray) = java.io.ByteArrayOutputStream().also { out -> java.util.zip.GZIPOutputStream(out).use { it.write(bytes) } }.toByteArray()

    /** Playlist, TV-Guide, Updates: Sie laufen Stück für Stück durch, aber nicht endlos. */
    @Test
    fun aStreamEndsAtItsLimit() {
        val data = ByteArray(100_000) { it.toByte() }
        assertArrayEquals(data, data.inputStream().upTo(100_000).readBytes())
        assertThrows(AnswerLimit.TooLarge::class.java) { data.inputStream().upTo(99_999).readBytes() }
        assertThrows(AnswerLimit.TooLarge::class.java) { data.inputStream().upTo(10).run { repeat(11) { read() } } }
        val endless = Endless()
        assertThrows(AnswerLimit.TooLarge::class.java) { body(endless, -1).byteStream().upTo(1_000_000).copyTo(java.io.OutputStream.nullOutputStream()) }
        assertTrue("${endless.sent}", endless.sent < 1_100_000)
    }

    /** Ob gepackt, zeigt der Inhalt. Wenige KB, die beim Entpacken riesig werden, füllen das Gerät nicht. */
    @Test
    fun packedFilesAreUnpackedWithinALimit() {
        val text = "<tv>".repeat(5_000).toByteArray()
        assertArrayEquals(text, packed(text).inputStream().unpacked().readBytes())
        assertArrayEquals(text, text.inputStream().unpacked().readBytes())
        assertArrayEquals(ByteArray(0), ByteArray(0).inputStream().unpacked().readBytes())
        assertArrayEquals(byteArrayOf(0x1f), byteArrayOf(0x1f).inputStream().unpacked().readBytes())
        val bomb = packed(ByteArray(20_000_000))
        assertTrue("${bomb.size}", bomb.size < 30_000)
        assertThrows(AnswerLimit.TooLarge::class.java) { bomb.inputStream().unpacked(1_000_000).copyTo(java.io.OutputStream.nullOutputStream()) }
    }

    /** Ein einziger riesiger Text in einer Liste: Die Liste ist unlesbar, die App läuft weiter. */
    @Test
    fun whatDoesNotFitInMemoryIsAnOrdinaryError() {
        val e = assertThrows(java.io.IOException::class.java) { withinMemory { IntArray(Int.MAX_VALUE).size } }
        assertTrue("${e.cause}", e.cause is OutOfMemoryError)
        assertEquals(7, withinMemory { 7 })
    }
}
