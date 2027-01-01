package de.ayutv.player.dna.engine

/**
 * Eigener Ton-Decoder der DNA Engine (app/src/main/cpp/remux/dnaaudio.c, FFmpeg in der App-eigenen Bibliothek):
 * DTS, Dolby TrueHD und – wo das Gerät keinen Decoder hat – AC-3, E-AC-3, MP2, MP3, FLAC, Opus, AAC. Ausgabe PCM 16 Bit.
 */
internal object NativeAudio {
    val available: Boolean by lazy {
        runCatching {
            System.loadLibrary("dnaremux")
            nativeVersion() >= 3
        }.getOrDefault(false)
    }

    /** FFmpeg-Decoder für eine Spur, null = nicht möglich. */
    fun decoderFor(codec: Codec, mpegLayer: Int = 3): String? = when (codec) {
        Codec.DTS -> "dca"
        Codec.TRUEHD -> "truehd"
        Codec.AC3 -> "ac3"
        Codec.EAC3 -> "eac3"
        Codec.MPEG_AUDIO -> if (mpegLayer == 3) "mp3" else "mp2"
        Codec.FLAC -> "flac"
        Codec.OPUS -> "opus"
        Codec.AAC, Codec.AAC_ADTS, Codec.AAC_LATM -> "aac"
        else -> null
    }

    fun supports(codec: Codec): Boolean = available && decoderFor(codec) != null

    /** Der Decoder trennt Rahmen selbst (Parser): mehrere Pakete dürfen auf einmal kommen (wie dnaaudio.c). */
    fun parsesFrames(codec: Codec): Boolean = when (codec) {
        Codec.DTS, Codec.TRUEHD, Codec.AC3, Codec.EAC3, Codec.MPEG_AUDIO -> true
        // AAC kommt ohne ADTS-Kopf (roh), FLAC/Opus je Paket ein Rahmen: kein Parser.
        else -> false
    }

    class Decoder internal constructor(private var handle: Long) {
        /**
         * Paket, das bei [timeUs] beginnt, als PCM 16 Bit verschachtelt, immer in dasselbe Feld ([Pcm.bytes]): So entsteht je Paket kein
         * Speichermüll. false = (noch) nichts.
         */
        // Synchronisiert: Freigeben auf einem Thread, während ein anderer noch dekodiert, gab den Speicher frei, den
        // FFmpeg gerade benutzte (Absturz statt Fehler). So wartet release, und danach liefert decode nur noch false.
        @Synchronized fun decode(data: ByteArray, timeUs: Long, into: Pcm): Boolean {
            into.length = if (handle == 0L) 0 else nativeDecodeLength(handle, data, data.size, timeUs)
            if (into.length <= 0) return false
            into.timeUs = nativeTime(handle).takeIf { it != Long.MIN_VALUE } ?: timeUs
            into.earlyUs = nativeEarly(handle)
            if (into.bytes.size < into.length) into.bytes = ByteArray(into.length)
            nativeCopy(handle, into.bytes, into.length)
            return true
        }
        val sampleRate: Int @Synchronized get() = if (handle == 0L) 0 else nativeRate(handle)
        val channels: Int @Synchronized get() = if (handle == 0L) 0 else nativeChannels(handle)
        @Synchronized fun release() {
            if (handle != 0L) nativeClose(handle)
            handle = 0
        }
    }

    /** Dekodierter Ton in einem wiederverwendeten Feld; gültig sind die ersten [length] Bytes. */
    class Pcm {
        var bytes = ByteArray(0)
        var length = 0
        /** Hier beginnt dieser Ton (µs). Nicht immer beim letzten Paket: Bei Dolby und DTS kommt mit jedem der Rahmen davor heraus. */
        var timeUs = 0L
        /** So viel (µs) früher als sein Paket beginnt dieser Ton (HE-AAC), in [timeUs] schon abgezogen. */
        var earlyUs = 0L
    }

    fun open(codec: Codec, sampleRate: Int, channels: Int, extra: ByteArray?, mpegLayer: Int = 3): Decoder? {
        if (!available) return null
        val name = decoderFor(codec, mpegLayer) ?: return null
        val handle = runCatching { nativeOpen(name, sampleRate, channels, extra) }.getOrDefault(0L)
        return if (handle == 0L) null else Decoder(handle)
    }

    @JvmStatic private external fun nativeVersion(): Int
    @JvmStatic private external fun nativeOpen(codec: String, rate: Int, channels: Int, extra: ByteArray?): Long
    @JvmStatic private external fun nativeDecodeLength(handle: Long, data: ByteArray, len: Int, timeUs: Long): Int
    @JvmStatic private external fun nativeTime(handle: Long): Long
    @JvmStatic private external fun nativeEarly(handle: Long): Long
    @JvmStatic private external fun nativeCopy(handle: Long, out: ByteArray, len: Int)
    @JvmStatic private external fun nativeRate(handle: Long): Int
    @JvmStatic private external fun nativeChannels(handle: Long): Int
    @JvmStatic private external fun nativeClose(handle: Long)
}
