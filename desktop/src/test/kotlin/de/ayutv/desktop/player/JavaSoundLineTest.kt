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

    /** Was Java Sound zu früh als gespielt nennt, zählt noch nicht; vor dem ersten Ton gibt es keine Stelle davor. */
    @Test
    fun soundOnItsWayIsNotPlayedYet() {
        var at = 0L
        val line = JavaSoundLine(Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SourceDataLine::class.java)) { _, _, _ -> at } as SourceDataLine, 1_200)
        assertEquals(0, line.position)
        at = 1_000
        assertEquals(0, line.position)
        at = 48_000
        assertEquals(46_800, line.position)
    }
}
