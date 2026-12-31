@file:OptIn(UnstableApi::class)

package de.ayutv.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Hört beim dekodierten Ton mit und reicht ihn unverändert weiter: Für [SpeechActivity] zählt nur die
 * Sprache, bei 5.1 also der Center-Kanal (dort liegen die Dialoge), sonst die Mitte aus links und rechts.
 * Media3 meldet vor jedem neuen Abschnitt (Start, Spulen) die Filmposition; so passt jede Probe zur Filmzeit.
 * Ton, der an Soundbar/Receiver durchgereicht wird (Dolby, DTS), kommt hier nicht vorbei.
 */
class SpeechTapProcessor(private val activity: SpeechActivity) : BaseAudioProcessor() {
    private var mono = FloatArray(0)
    private var shorts = ShortArray(0)
    private var floats = FloatArray(0)

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat =
        if (inputAudioFormat.encoding == C.ENCODING_PCM_16BIT || inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT) inputAudioFormat
        else AudioFormat.NOT_SET

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        activity.restart(streamMetadata.positionOffsetUs / 1000, inputAudioFormat.sampleRate)
    }

    override fun onReset() {
        activity.restart(0, 0)
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return
        val format = inputAudioFormat
        val channels = format.channelCount
        val frames = remaining / format.bytesPerFrame
        if (mono.size < frames) mono = FloatArray(frames)
        val data = inputBuffer.duplicate().order(ByteOrder.nativeOrder())
        // Kanalfolge bei Android: links, rechts, Center, Bass, …
        val center = channels == 3 || channels >= 6
        val first = if (center) 2 else 0
        val second = if (!center && channels >= 2) 1 else first
        // Erst alles auf einmal in ein Feld: Probe für Probe aus dem Puffer kostete auf einem langsamen Gerät ein Fünftel der Zeit (31.12.).
        if (format.encoding == C.ENCODING_PCM_FLOAT) {
            if (floats.size < frames * channels) floats = FloatArray(frames * channels)
            data.asFloatBuffer().get(floats, 0, frames * channels)
            var at = 0
            for (i in 0 until frames) {
                mono[i] = (floats[at + first] + floats[at + second]) * 0.5f
                at += channels
            }
        } else {
            if (shorts.size < frames * channels) shorts = ShortArray(frames * channels)
            data.asShortBuffer().get(shorts, 0, frames * channels)
            var at = 0
            for (i in 0 until frames) {
                mono[i] = (shorts[at + first] + shorts[at + second]) / 65536f
                at += channels
            }
        }
        activity.add(mono, frames)
        val out = replaceOutputBuffer(remaining)
        out.put(inputBuffer)
        out.flip()
    }
}
