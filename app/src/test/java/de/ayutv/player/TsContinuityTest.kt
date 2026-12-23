package de.ayutv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

/** Aufnahme eines Senders, dessen Uhr zwischendurch von vorn beginnt: Die Zeiten in der Datei laufen trotzdem weiter. */
class TsContinuityTest {
    private val video = 0x100
    private val audio = 0x101
    private val second = 90_000L

    private fun time(prefix: Int, t: Long) = intArrayOf(
        prefix or (((t shr 30) and 7).toInt() shl 1) or 1, ((t shr 22) and 0xFF).toInt(), (((t shr 15) and 0x7F).toInt() shl 1) or 1,
        ((t shr 7) and 0xFF).toInt(), ((t and 0x7F).toInt() shl 1) or 1,
    )

    /** Paket mit PCR (nur Bild), PTS und DTS. */
    private fun packet(pid: Int, pts: Long): ByteArray {
        val p = ByteArray(188) { 0x11 }
        p[0] = 0x47
        p[1] = (0x40 or (pid shr 8)).toByte()
        p[2] = pid.toByte()
        var at = 4
        if (pid == video) {
            p[3] = 0x30
            val pcr = pts - 9_000 and (1L shl 33) - 1
            intArrayOf(7, 0x10, (pcr shr 25).toInt(), (pcr shr 17).toInt(), (pcr shr 9).toInt(), (pcr shr 1).toInt(), ((pcr and 1).toInt() shl 7) or 0x7E, 0)
                .forEach { p[at++] = it.toByte() }
        } else p[3] = 0x10
        val header = intArrayOf(0, 0, 1, if (pid == video) 0xE0 else 0xC0, 0, 0, 0x80, 0xC0, 10) + time(0x30, pts) + time(0x10, pts - 3_600)
        header.forEach { p[at++] = it.toByte() }
        return p
    }

    /** 25 Bilder je Sekunde mit Ton, Uhr ab [base]. */
    private fun stream(seconds: Int, base: Long): ByteArray {
        val out = ByteArrayOutputStream()
        for (f in 0 until seconds * 25) {
            out.write(packet(video, base + f * 3_600L and (1L shl 33) - 1))
            out.write(packet(audio, base + f * 3_600L + 500 and (1L shl 33) - 1))
        }
        return out.toByteArray()
    }

    private fun run(vararg parts: ByteArray, continuity: TsContinuity = TsContinuity()): ByteArray {
        val out = ByteArrayOutputStream()
        for (part in parts) for (i in part.indices step 188 * 7) continuity.process(part.copyOf(), i, minOf(188 * 7, part.size - i)) { b, o, l -> out.write(b, o, l) }
        continuity.flush { b, o, l -> out.write(b, o, l) }
        return out.toByteArray()
    }

    private fun times(data: ByteArray, pid: Int, dts: Boolean = false) = data.indices.step(188)
        .filter { data[it + 2] == pid.toByte() && data[it + 1].toInt() and 0x1F == pid shr 8 }
        .map { TsReplayFilter.time(data, TsReplayFilter.pesStart(data, it) + if (dts) 14 else 9) }

    private fun assertContinuous(data: ByteArray, frames: Int) {
        for (pid in listOf(video, audio)) for (dts in listOf(false, true)) {
            val t = times(data, pid, dts)
            assertEquals(frames, t.size)
            t.zipWithNext().forEach { (a, b) -> assertTrue("$a → $b", TsReplayFilter.diff(b, a) in 1..9_000) }
        }
        val pcr = data.indices.step(188).filter { data[it + 3].toInt() and 0x20 != 0 }.map { i ->
            (0..3).fold(0L) { v, k -> (v shl 8) or (data[i + 6 + k].toLong() and 0xFF) } shl 1 or (data[i + 10].toLong() and 0x80 shr 7)
        }
        assertEquals(times(data, video).map { TsReplayFilter.diff(it, 9_000) and (1L shl 33) - 1 }, pcr)
    }

    @Test
    fun untouchedWithoutAJump() {
        val data = stream(20, 126_000)
        assertEquals(data.toList(), run(data).toList())
    }

    @Test
    fun restartsContinueWithoutAGap() {
        assertContinuous(run(stream(58, 126_000), stream(30, 126_000), stream(4, 126_000), stream(10, 5_000_000_000)), 102 * 25)
    }

    @Test
    fun clockOverflowIsNoRestart() {
        val data = stream(20, (1L shl 33) - 10 * second)
        assertEquals(data.toList(), run(data).toList())
    }

    @Test
    fun singleBrokenTimestampChangesNothing() {
        val data = stream(10, 126_000)
        packet(video, 7_000_000_000).copyInto(data, 200 * 188)
        assertEquals(data.toList(), run(data).toList())
    }

    @Test
    fun continuesAnEarlierRecording() {
        val file = File.createTempFile("aufnahme", ".ts").apply { deleteOnExit() }
        val first = run(stream(40, 126_000), stream(30, 126_000))
        file.writeBytes(first)
        val second = TsContinuity().apply { resume(file) }
        assertContinuous(first + run(stream(20, 126_000), continuity = second), 90 * 25)
    }
}
