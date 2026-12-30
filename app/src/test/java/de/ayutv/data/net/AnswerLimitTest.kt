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
}
