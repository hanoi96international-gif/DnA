package de.ayutv.desktop.player

import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.SourceDataLine

/** Ein Tonausgang für 16 Bit Stereo. Schreiben, anhalten und schließen darf nur der Ton-Thread, [position] fragt jeder. */
interface SoundLine {
    /** So viele Proben waren schon zu hören, gezählt seit dem Öffnen. */
    val position: Long
    val running: Boolean
    /** Er spielt nichts mehr (abgezogen), oder Windows spielt inzwischen woanders: neu öffnen. */
    val gone: Boolean get() = false
    /** Liefert, wie viele Bytes er nahm. 0 = gerade kein Platz (gleich noch einmal), auf Dauer = er nimmt nichts mehr an. */
    fun write(data: ByteArray, offset: Int, length: Int): Int
    fun start()
    fun stop()
    fun close()

    companion object {
        /** Der Puffer des Ausgangs. */
        const val BUFFER_MS = 200

        /** Der Ausgang des Systems: unter Windows [WasapiLine], sonst (und wenn der sich nicht öffnen lässt) Java Sound. */
        fun open(rate: Int): SoundLine = WasapiLine.open(rate) ?: JavaSoundLine.open(rate)
    }
}

/**
 * Java Sound. Unter Windows ist das DirectSound, seit Vista nur noch ein Nachbau: Seine Stelle geht in Schritten, und was dahinter noch bis zum
 * Lautsprecher vergeht, kommt darin nicht vor. Dort nur, wenn [WasapiLine] nicht geht.
 */
internal class JavaSoundLine(private val line: SourceDataLine) : SoundLine {
    override val position: Long get() = line.longFramePosition
    override val running: Boolean get() = line.isRunning
    /**
     * Nur so viel, wie gerade Platz hat: Verschwindet das Gerät, wartet Java Sound sonst für immer darauf, dass der Rest hineinpasst, und der
     * Film steht (Windows, Tongerät aus- und wieder eingeschaltet).
     */
    override fun write(data: ByteArray, offset: Int, length: Int): Int {
        val room = minOf(length, line.available()) / 4 * 4
        return if (room <= 0) 0 else line.write(data, offset, room)
    }
    override fun start() = line.start()
    override fun stop() = line.stop()
    override fun close() = line.close()

    companion object {
        fun open(rate: Int): JavaSoundLine {
            val format = AudioFormat(rate.toFloat(), 16, 2, true, false)
            return JavaSoundLine(AudioSystem.getSourceDataLine(format).apply {
                open(format, rate * 4 / 1000 * SoundLine.BUFFER_MS)
                start()
            })
        }
    }
}
