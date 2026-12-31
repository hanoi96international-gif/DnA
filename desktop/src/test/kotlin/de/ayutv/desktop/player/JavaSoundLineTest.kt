package de.ayutv.desktop.player

import org.junit.Assert.assertEquals
import org.junit.Test
import java.lang.reflect.Proxy
import javax.sound.sampled.SourceDataLine

class JavaSoundLineTest {
    /** Ein Ausgang mit [room] Bytes Platz. Wie bei Java Sound kehrt „schreiben“ erst zurück, wenn alles hineinpasst. */
    private fun line(room: Int, taken: MutableList<Int>) = JavaSoundLine(
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SourceDataLine::class.java)) { _, method, args ->
            when (method.name) {
                "available" -> room
                "write" -> (args[2] as Int).also { check(it <= room) { "wartet für immer" }; taken += it }
                else -> error(method.name)
            }
        } as SourceDataLine,
    )

    @Test
    fun aDeadDeviceDoesNotHoldTheFilm() {
        val taken = ArrayList<Int>()
        assertEquals(0, line(0, taken).write(ByteArray(4_000), 0, 4_000))
        assertEquals(0, line(3, taken).write(ByteArray(4_000), 0, 4_000))
        assertEquals(1_000, line(1_002, taken).write(ByteArray(4_000), 0, 4_000))
        assertEquals(4_000, line(9_000, taken).write(ByteArray(4_000), 0, 4_000))
        assertEquals(listOf(1_000, 4_000), taken)
    }
}
