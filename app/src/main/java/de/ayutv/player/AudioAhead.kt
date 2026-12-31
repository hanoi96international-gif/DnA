@file:OptIn(UnstableApi::class)

package de.ayutv.player

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import de.ayutv.Log
import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.util.MediaFormatUtil
import androidx.media3.common.util.UnstableApi
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * Ton nebenbei selbst dekodieren, nur um ihn auszuwerten (Lautstärke je 100 ms in [levels]). Nötig, wenn der Ton als
 * Dolby/DTS an Soundbar oder Receiver geht: Dann sieht die App ihn sonst nie ([SpeechTapProcessor] bekommt nichts) und
 * kann das Intro nicht am Ton erkennen. Gefüttert wird mit den Samples, die der Player gerade lädt, also 20–30 s vor dem
 * Bild. Läuft auf einem eigenen Thread; ein Fehler hier stört die Wiedergabe nie (dann gibt es eben keine Werte).
 */
class AudioAhead(val levels: SpeechActivity) {
    private class Sample(val format: Format, val timeUs: Long, val data: ByteArray)

    /** Nur dann Samples annehmen (sonst kostet es nichts). */
    @Volatile var active = false
    /** Nur Ton aus diesem Abschnitt des Films auswerten (ms). */
    @Volatile var untilMs = Long.MAX_VALUE

    private val queue = SoundQueue<Sample>(QUEUE_BYTES, QUEUE_ITEMS, { it.timeUs }, { it.data.size })
    @Volatile private var trackId: String? = null
    @Volatile private var generation = 0
    @Volatile private var thread: Thread? = null
    /**
     * Decoder-Zustand nur unter dieser Sperre: Nach [release] (Player neu aufgebaut) startet das nächste [offer] einen neuen
     * Thread, während der alte noch ein Sample dekodiert und danach im finally schließt. Beide griffen auf denselben
     * eigenen Decoder zu – doppelt freigegeben, Absturz der App (CI-Rundgang 28.11.: SIGABRT „Scudo ERROR: invalid chunk
     * state when deallocating“ in DnA-AudioAhead).
     */
    private val decodeLock = Any()

    // Nur unter [decodeLock] benutzt.
    private var codec: MediaCodec? = null
    /** Eigener Decoder der DNA Engine: erste Wahl, siehe [decode]. */
    private var native: de.ayutv.player.dna.engine.NativeAudio.Decoder? = null
    private val nativePcm = de.ayutv.player.dna.engine.NativeAudio.Pcm()
    /** Dieses Format hat der eigene Decoder nicht geschafft: dafür den des Geräts nehmen. */
    private var nativeFailed: String? = null
    /** Seit dieser Stelle im Film kam aus dem eigenen Decoder kein Ton. */
    private var silentSinceUs = Long.MIN_VALUE
    private var codecFormat: Format? = null
    private var unsupported: String? = null
    private var expectedUs = Long.MIN_VALUE
    private var outRate = 0
    private var outChannels = 0
    private var outFloat = false
    private var nextOutUs = Long.MIN_VALUE
    private var mono = FloatArray(0)
    private var seenGeneration = 0

    /** Vom Lade-Thread des Players: Will die Auswertung dieses Sample haben? */
    fun wants(format: Format, timeUs: Long): Boolean {
        if (!active || timeUs / 1000 > untilMs) return false
        val id = trackId ?: return true
        return id == key(format)
    }

    /** Vom Lade-Thread des Players: Sample (fertige Bytes) übergeben. Wartet nie; ist der Thread weit im Rückstand, wird verworfen. */
    fun offer(format: Format, timeUs: Long, data: ByteArray) {
        if (trackId == null) trackId = key(format)
        if (!queue.offer(Sample(format, timeUs, data))) return
        ensureThread()
    }

    /** Ein Paket, das der Player schon geladen, aber noch nicht gespielt hat. */
    class Loaded(val format: Format, val timeUs: Long, val data: ByteArray)

    /**
     * Beim Einschalten: den schon geladenen Ton zuerst auswerten. Früher zählte nur, was danach gelesen wurde – bei vollem Vorrat
     * also ein Paket je gespieltem Paket: Die Lage der Untertitel stand erst nach einer Dreiviertelminute fest, obwohl
     * anderthalb Minuten Ton längst im Speicher lagen. Schon ausgewerteter Ton am Anfang wird übersprungen.
     */
    fun catchUp(loaded: List<Loaded>) {
        val id = trackId ?: loaded.firstOrNull()?.let { key(it.format) } ?: return
        val fresh = loaded.filter { key(it.format) == id }.dropWhile { levels.heardAt(it.timeUs / 1000) }
        if (fresh.isEmpty()) return
        trackId = id
        queue.catchUp(fresh.map { Sample(it.format, it.timeUs, it.data) })
        ensureThread()
    }

    /** Anderer Film oder anderer Ton: alles zurücksetzen. */
    fun reset() {
        active = false
        untilMs = Long.MAX_VALUE
        trackId = null
        queue.clear()
        generation++
        levels.clear()
    }

    fun release() {
        active = false
        queue.clear()
        thread?.interrupt()
        thread = null
    }

    @Synchronized
    private fun ensureThread() {
        if (thread?.isAlive == true) return
        // Erst merken, dann starten: Der Thread prüft gleich zu Beginn, ob er der aktuelle ist.
        val created = Thread({ loop() }, "DnA-AudioAhead").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
        thread = created
        created.start()
    }

    private fun loop() {
        try {
            while (!Thread.currentThread().isInterrupted) {
                val sample = queue.take(IDLE_MS) ?: break
                // Inzwischen ersetzt (release, neuer Thread): nichts mehr anfassen.
                if (thread !== Thread.currentThread()) break
                synchronized(decodeLock) {
                    if (seenGeneration != generation) {
                        seenGeneration = generation
                        closeCodec()
                        unsupported = null
                        nativeFailed = null
                    }
                    runCatching { decode(sample) }.onFailure {
                        Log.w(TAG, "Ton nicht auswertbar: ${it.message}")
                        // Eigener Decoder versagt: der des Geräts; versagt auch der, bleibt es ohne Auswertung.
                        if (native != null) nativeFailed = sample.format.sampleMimeType else unsupported = sample.format.sampleMimeType
                        closeCodec()
                    }
                }
            }
        } catch (_: InterruptedException) {
        } finally {
            synchronized(decodeLock) { closeCodec() }
        }
    }

    /**
     * Zuerst mit dem eigenen Decoder (FFmpeg in der App): Er rechnet jedes Paket sofort durch. Der Decoder des Geräts läuft in einem
     * anderen Prozess und gab den Ton in manchen Testläufen nur so schnell heraus, wie der Film läuft – vier Minuten Ton lagen im
     * Speicher, die Untertitel saßen trotzdem erst nach 40 s (25.12.). Außerdem belegt die Auswertung so keinen zweiten Decoder
     * des Geräts neben dem der Wiedergabe.
     */
    private fun decode(sample: Sample) {
        if (sample.format.sampleMimeType == unsupported) return
        native?.takeIf { codecFormat?.sampleMimeType == sample.format.sampleMimeType && codecFormat?.sampleRate == sample.format.sampleRate }
            ?.let { return decodeNative(it, sample) }
        val current = codec?.takeIf { codecFormat?.sampleMimeType == sample.format.sampleMimeType && codecFormat?.sampleRate == sample.format.sampleRate }
            ?: run {
                closeCodec()
                if (sample.format.sampleMimeType != nativeFailed) openNative(sample.format)?.let { return decodeNative(it, sample) }
                open(sample.format) ?: return
            }
        // Sprung im Film (Spulen): Decoder leeren, die Lautstärke beginnt an der neuen Stelle.
        if (expectedUs != Long.MIN_VALUE && abs(sample.timeUs - expectedUs) > JUMP_US) {
            current.flush()
            nextOutUs = Long.MIN_VALUE
        }
        expectedUs = sample.timeUs + FRAME_GUESS_US
        var input = -1
        // Nie auf einen Eingang warten, solange fertiger Ton abzuholen ist: Der Decoder gibt den nächsten Eingang erst frei, wenn seine
        // Ausgänge geleert sind. Früher vergingen so bei fast jedem Paket 20 ms (so lang wie das Paket selbst) – die Auswertung kam
        // kaum schneller voran als der Film (Gerätetest 25.12.: 11 s Ton in 10 s, die Spracherkennung brauchte davon 0,1 s).
        val giveUp = System.nanoTime() + INPUT_GIVE_UP_NS
        while (input < 0) {
            input = current.dequeueInputBuffer(0)
            if (input >= 0) break
            drain(current, WAIT_US)
            if (System.nanoTime() > giveUp) break
        }
        if (input >= 0) {
            val buffer = current.getInputBuffer(input) ?: return
            buffer.clear()
            val size = minOf(sample.data.size, buffer.remaining())
            buffer.put(sample.data, 0, size)
            current.queueInputBuffer(input, 0, size, sample.timeUs, 0)
        }
        drain(current)
    }

    /** Fertigen Ton abholen, bis keiner mehr da ist; auf den ersten höchstens [waitUs] warten. */
    private fun drain(current: MediaCodec, waitUs: Long = 0) {
        val info = MediaCodec.BufferInfo()
        var wait = waitUs
        while (true) {
            val index = current.dequeueOutputBuffer(info, wait)
            wait = 0
            when {
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val out = current.outputFormat
                    outRate = out.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    outChannels = out.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    outFloat = out.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                        out.getInteger(MediaFormat.KEY_PCM_ENCODING) == android.media.AudioFormat.ENCODING_PCM_FLOAT
                    nextOutUs = Long.MIN_VALUE
                }
                index >= 0 -> {
                    val buffer = current.getOutputBuffer(index)
                    if (buffer != null && info.size > 0 && outRate > 0 && outChannels > 0) {
                        val data = buffer.duplicate().order(ByteOrder.nativeOrder())
                        data.position(info.offset)
                        val bytes = if (outFloat) 4 else 2
                        val frames = info.size / (bytes * outChannels)
                        // Lücke oder Sprung: an der Zeit des Ausgabe-Puffers neu ansetzen.
                        if (nextOutUs == Long.MIN_VALUE || abs(info.presentationTimeUs - nextOutUs) > JUMP_US) {
                            levels.restart(info.presentationTimeUs / 1000, outRate)
                        }
                        nextOutUs = info.presentationTimeUs + frames * 1_000_000L / outRate
                        if (mono.size < frames) mono = FloatArray(frames)
                        val center = outChannels == 3 || outChannels >= 6
                        val base = info.offset
                        fun sample(frame: Int, channel: Int): Float {
                            val at = base + (frame * outChannels + channel) * bytes
                            return if (outFloat) data.getFloat(at) else data.getShort(at) / 32768f
                        }
                        for (i in 0 until frames) {
                            mono[i] = when {
                                center -> sample(i, 2)
                                outChannels >= 2 -> (sample(i, 0) + sample(i, 1)) * 0.5f
                                else -> sample(i, 0)
                            }
                        }
                        levels.add(mono, frames)
                    }
                    current.releaseOutputBuffer(index, false)
                }
                else -> return
            }
        }
    }

    private fun open(format: Format): MediaCodec? {
        val mediaFormat = MediaFormatUtil.createMediaFormatFromFormat(format)
        // Ausgabe als 16-Bit-PCM, höchstens Stereo + Center genügt; manche Decoder mischen auf Wunsch herunter.
        mediaFormat.setInteger(MediaFormat.KEY_PCM_ENCODING, android.media.AudioFormat.ENCODING_PCM_16BIT)
        val name = MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(mediaFormat)
        if (name == null) {
            Log.i(TAG, "Kein Decoder für ${format.sampleMimeType}: Auswertung nur mit Ton im Gerät")
            unsupported = format.sampleMimeType
            return null
        }
        val created = MediaCodec.createByCodecName(name)
        // Gleich merken: Lehnt der Decoder das Format ab, wird er so wieder freigegeben (sonst blieb er bis zum Ende der App liegen).
        codec = created
        created.configure(mediaFormat, null, null, 0)
        created.start()
        codecFormat = format
        expectedUs = Long.MIN_VALUE
        nextOutUs = Long.MIN_VALUE
        outRate = format.sampleRate.coerceAtLeast(0)
        outChannels = format.channelCount.coerceAtLeast(0)
        outFloat = false
        Log.i(TAG, "Werte Ton nebenbei aus: ${format.sampleMimeType} mit $name")
        return created
    }

    /** Der eigene Decoder der DNA Engine (FFmpeg), null = kann das Format nicht. */
    private fun openNative(format: Format): de.ayutv.player.dna.engine.NativeAudio.Decoder? {
        val engineCodec = when (format.sampleMimeType) {
            "audio/eac3", "audio/eac3-joc" -> de.ayutv.player.dna.engine.Codec.EAC3
            "audio/ac3" -> de.ayutv.player.dna.engine.Codec.AC3
            "audio/vnd.dts", "audio/vnd.dts.hd" -> de.ayutv.player.dna.engine.Codec.DTS
            "audio/true-hd" -> de.ayutv.player.dna.engine.Codec.TRUEHD
            "audio/mp4a-latm" -> de.ayutv.player.dna.engine.Codec.AAC
            "audio/mpeg", "audio/mpeg-L1", "audio/mpeg-L2" -> de.ayutv.player.dna.engine.Codec.MPEG_AUDIO
            "audio/flac" -> de.ayutv.player.dna.engine.Codec.FLAC
            "audio/opus" -> de.ayutv.player.dna.engine.Codec.OPUS
            else -> return null
        }
        val decoder = runCatching {
            de.ayutv.player.dna.engine.NativeAudio.open(engineCodec, format.sampleRate.coerceAtLeast(0), format.channelCount.coerceAtLeast(0),
                format.initializationData.firstOrNull(), if (format.sampleMimeType == "audio/mpeg") 3 else 2)
        }.getOrNull() ?: return null
        native = decoder
        codecFormat = format
        expectedUs = Long.MIN_VALUE
        nextOutUs = Long.MIN_VALUE
        Log.i(TAG, "Werte Ton nebenbei aus: ${format.sampleMimeType} mit eigenem Decoder")
        return decoder
    }

    private fun decodeNative(decoder: de.ayutv.player.dna.engine.NativeAudio.Decoder, sample: Sample) {
        val heard = decoder.decode(sample.data, sample.timeUs, nativePcm)
        val rate = decoder.sampleRate
        val channels = decoder.channels
        if (!heard || rate <= 0 || channels <= 0) {
            if (silentSinceUs == Long.MIN_VALUE || sample.timeUs < silentSinceUs) silentSinceUs = sample.timeUs
            else if (sample.timeUs - silentSinceUs > SILENT_US) error("eigener Decoder liefert keinen Ton")
            return
        }
        silentSinceUs = Long.MIN_VALUE
        val frames = nativePcm.length / (2 * channels)
        // Lücke oder Sprung (Spulen): an der Zeit dieses Tons neu ansetzen.
        val atUs = nativePcm.timeUs
        if (nextOutUs == Long.MIN_VALUE || abs(atUs - nextOutUs) > JUMP_US) levels.restart(atUs / 1000, rate)
        nextOutUs = atUs + frames * 1_000_000L / rate
        if (mono.size < frames) mono = FloatArray(frames)
        val data = java.nio.ByteBuffer.wrap(nativePcm.bytes).order(ByteOrder.LITTLE_ENDIAN)
        val center = channels == 3 || channels >= 6
        fun at(frame: Int, channel: Int): Float = data.getShort((frame * channels + channel) * 2) / 32768f
        for (i in 0 until frames) {
            mono[i] = when {
                center -> at(i, 2)
                channels >= 2 -> (at(i, 0) + at(i, 1)) * 0.5f
                else -> at(i, 0)
            }
        }
        levels.add(mono, frames)
    }

    private fun closeCodec() {
        codec?.let { runCatching { it.stop() }; runCatching { it.release() } }
        codec = null
        native?.let { runCatching { it.release() } }
        native = null
        silentSinceUs = Long.MIN_VALUE
        codecFormat = null
    }

    private fun key(format: Format) = format.id ?: format.sampleMimeType ?: "ton"

    private companion object {
        const val TAG = "DnAAudioAhead"
        /** Meist dieselben Daten, die auch der Player noch im Vorrat hat: AAC für viele Minuten, TrueHD für eine halbe. */
        const val QUEUE_BYTES = 16L * 1024 * 1024
        const val QUEUE_ITEMS = 40_000
        const val IDLE_MS = 30_000L
        const val WAIT_US = 5_000L
        /** Nimmt der Decoder so lange nichts an, fällt das Paket aus. */
        const val INPUT_GIVE_UP_NS = 300_000_000L
        const val JUMP_US = 500_000L
        /** So viel Film ohne einen einzigen Ton aus dem eigenen Decoder: Er kann das Format nicht. */
        const val SILENT_US = 3_000_000L
        /** Grobe Länge eines Ton-Pakets (Dolby: 32 ms); nur um Sprünge zu erkennen. */
        const val FRAME_GUESS_US = 32_000L
    }
}
