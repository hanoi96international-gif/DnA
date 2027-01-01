package de.ayutv.player.dna.engine

import android.media.MediaCodec
import android.media.MediaFormat
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong

/**
 * Der Ton-Decoder des Geräts, und wie lange der Ton-Faden bisher mit ihm zu tun hatte ([TimeSpent]).
 *
 * Er rechnet in einem anderen Prozess. Jeder Aufruf geht in einen anderen Faden und zurück, und auf einem ausgelasteten Gerät wartet er dort, bis ein Kern frei ist.
 * Bis 0.80.5 zählte nur das vergebliche Warten auf einen freien Eingang. Auf einem stark gebremsten Gerät spielte der Ton deshalb über 13 s lang mit einem Drittel der
 * echten Zeit, und [AudioDecoderWatch] löste ihn nicht ab: Die übrigen Aufrufe galten als Arbeit der App (Gerätetest 01.01., bild3). Der eigene Decoder braucht
 * keinen davon.
 */
internal class DeviceSoundDecoder(private val codec: MediaCodec, private val spent: TimeSpent) {
    private val info = MediaCodec.BufferInfo()

    /** Zeit und Länge des Tons, den [output] lieferte. */
    val timeUs: Long get() = info.presentationTimeUs
    val size: Int get() = info.size
    val format: MediaFormat get() = codec.outputFormat

    /** Gibt ihm ein Paket. false = gerade kein Eingang frei. */
    fun input(data: ByteArray, timeUs: Long): Boolean = spent.on {
        val index = codec.dequeueInputBuffer(WAIT_US)
        if (index < 0) return@on false
        val buffer = codec.getInputBuffer(index)!!
        buffer.clear()
        val fits = data.size <= buffer.capacity()
        if (fits) buffer.put(data)
        codec.queueInputBuffer(index, 0, if (fits) data.size else 0, timeUs, 0)
        if (slowMs > 0) Thread.sleep(slowMs)
        true
    }

    /** Was ist fertig? Ein Puffer (≥ 0), ein neues Format ([MediaCodec.INFO_OUTPUT_FORMAT_CHANGED]) oder nichts. */
    fun output(): Int = spent.on { codec.dequeueOutputBuffer(info, 0) }

    fun pcm(index: Int): ByteBuffer = spent.on {
        codec.getOutputBuffer(index)!!.apply {
            position(info.offset)
            limit(info.offset + info.size)
        }
    }

    fun done(index: Int) = spent.on { codec.releaseOutputBuffer(index, false) }

    fun release() {
        runCatching { codec.stop() }
        runCatching { codec.release() }
    }

    companion object {
        private const val WAIT_US = 5_000L

        /** Für den Gerätetest: So viel länger dauert jedes Paket, und zwar im Aufruf, wie auf einem ausgelasteten Gerät. */
        @Volatile var slowMs = 0L

        fun open(name: String, format: MediaFormat, spent: TimeSpent): DeviceSoundDecoder {
            val codec = MediaCodec.createByCodecName(name)
            try {
                codec.configure(format, null, null, 0)
                codec.start()
            } catch (e: Exception) {
                codec.release()
                throw e
            }
            return DeviceSoundDecoder(codec, spent)
        }
    }
}

/** Zählt zusammen, wie lange etwas dauerte. Beim Umschalten schreibt der alte Ton-Faden vielleicht noch, während der neue beginnt. */
internal class TimeSpent(private val nanos: () -> Long = System::nanoTime) {
    private val totalNs = AtomicLong()
    val ms: Long get() = totalNs.get() / 1_000_000

    fun <T> on(work: () -> T): T {
        val from = nanos()
        try {
            return work()
        } finally {
            // Auch wenn es schiefging: Gedauert hat es trotzdem.
            totalNs.addAndGet(nanos() - from)
        }
    }
}
