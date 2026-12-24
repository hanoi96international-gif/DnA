package de.ayutv.player.dna.engine

/** Kennungen aus AVI (und MKV mit „V_MS/VFW/FOURCC“): Welches Format steckt dahinter? */
internal object AviFormats {
    private val VIDEO = HashMap<String, Codec>().apply {
        fun all(codec: Codec, vararg names: String) = names.forEach { put(it, codec) }
        all(Codec.MPEG4_VIDEO, "XVID", "DIVX", "DX50", "FMP4", "MP4V", "MP4S", "M4S2", "3IV1", "3IV2", "3IVX", "3IVD", "XVIX", "DIV1", "DIVF",
            "RMP4", "SEDG", "UMP4", "WV1F", "FVFW", "DXGM", "SMP4", "NDIG", "BLZ0", "PM4V", "GEOX", "HDX4", "DMK2", "DIGI", "INMC", "EPHV", "EM4A",
            "M4CC", "VIDM", "G264", "SIPP", "LMP4", "DM4V", "ZMP4", "TMPG")
        all(Codec.MSMPEG4V3, "DIV3", "DIV4", "DIV5", "DIV6", "MP43", "MPG3", "AP41", "COL0", "COL1", "DVX3")
        all(Codec.MSMPEG4V2, "MP42", "DIV2")
        all(Codec.MSMPEG4V1, "MPG4", "MP41")
        all(Codec.H264, "H264", "X264", "AVC1", "DAVC", "VSSH", "Q264", "V264", "GAVC", "UMSV", "SMV2")
        all(Codec.HEVC, "HEVC", "H265", "X265", "HVC1", "HEV1")
        all(Codec.MPEG1_VIDEO, "MPG1", "PIM1", "MP1V", "MPEG")
        all(Codec.MPEG2_VIDEO, "MPG2", "MP2V", "PIM2", "HDV1", "HDV2", "HDV3", "DVR ", "EM2V", "MMES")
        all(Codec.WMV1, "WMV1")
        all(Codec.WMV2, "WMV2", "GXVE")
        all(Codec.WMV3, "WMV3")
        all(Codec.VC1, "WVC1", "WMVA")
        all(Codec.MJPEG, "MJPG", "JPEG", "AVRN", "LJPG", "JPGL", "MJPA", "DMB1", "ADJV", "AVDJ", "SLMJ", "CJPG", "IJPG")
        all(Codec.H263, "H263", "X263", "U263", "S263", "D263", "T263", "M263", "VX1K", "ZYGO", "VIVO", "L263", "VDOW")
        all(Codec.FLV1, "FLV1", "S263F")
        all(Codec.VP8, "VP80", "VP8 ")
        all(Codec.VP9, "VP90", "VP9 ")
        all(Codec.AV1, "AV01")
    }

    fun video(fourCc: String): Codec? {
        VIDEO[fourCc.uppercase()]?.let { return it }
        // Als Zahl statt Buchstaben: MPEG-1 (1), MPEG-2 (2), MPEG-4 (4).
        if (fourCc.length == 4 && fourCc[1].code == 0 && fourCc[2].code == 0) return when (fourCc[0].code) {
            1 -> Codec.MPEG1_VIDEO
            2 -> Codec.MPEG2_VIDEO
            4 -> Codec.MPEG4_VIDEO
            else -> null
        }
        return null
    }

    /** Ton nach der Kennung in WAVEFORMATEX. */
    fun audio(tag: Int, extra: ByteArray): Codec? = when (tag) {
        0x0001, 0x0003 -> Codec.PCM
        0x0050, 0x0055 -> Codec.MPEG_AUDIO
        0x2000, 0x0092 -> Codec.AC3
        0x2001 -> Codec.DTS
        // AAC: mit Kopfdaten roh, ohne im ADTS-Format.
        0x00FF, 0x706D, 0x4143, 0xA106 -> if (extra.size >= 2) Codec.AAC else Codec.AAC_ADTS
        0x1600 -> Codec.AAC_ADTS
        0x1601, 0x1602 -> Codec.AAC_LATM
        else -> null
    }
}

/** Art eines Bildes, soweit sie am Anfang der Daten steht. */
internal enum class VideoFrameType {
    KEY, REFERENCE, B, UNKNOWN;

    companion object {
        /** Lässt sich am Bild erkennen, ob es ein Schlüsselbild ist? */
        fun known(codec: Codec): Boolean = codec in setOf(
            Codec.MPEG4_VIDEO, Codec.MPEG1_VIDEO, Codec.MPEG2_VIDEO, Codec.MSMPEG4V2, Codec.MSMPEG4V3, Codec.WMV1, Codec.WMV2, Codec.MJPEG,
            Codec.H264, Codec.HEVC, Codec.VP8,
        )

        fun of(codec: Codec, d: ByteArray, nalLengthSize: Int = 0): VideoFrameType {
            if (d.isEmpty()) return UNKNOWN
            val first = d[0].toInt() and 0xFF
            return when (codec) {
                Codec.MPEG4_VIDEO -> Mpeg4.vopAt(d, 0).let { if (it < 0 || it + 4 >= d.size) UNKNOWN else when ((d[it + 4].toInt() and 0xFF) shr 6) {
                    0 -> KEY
                    2 -> B
                    else -> REFERENCE
                } }
                // picture_start_code, 10 Bit Nummer, 3 Bit Art.
                Codec.MPEG1_VIDEO, Codec.MPEG2_VIDEO -> Mpeg4.startCode(d, 0, 0x00..0x00).let { if (it < 0 || it + 5 >= d.size) UNKNOWN else when ((d[it + 5].toInt() shr 3) and 7) {
                    1 -> KEY
                    3 -> B
                    else -> REFERENCE
                } }
                Codec.MSMPEG4V2, Codec.MSMPEG4V3, Codec.WMV1 -> if (first shr 6 == 0) KEY else REFERENCE
                Codec.WMV2 -> if (first shr 7 == 0) KEY else REFERENCE
                Codec.VP8 -> if (first and 1 == 0) KEY else REFERENCE
                Codec.MJPEG -> KEY
                Codec.H264, Codec.HEVC -> {
                    val annexB = if (nalLengthSize > 0) NalUnits.toAnnexB(d.copyOf(), nalLengthSize) else d
                    if (NalUnits.isKeyframe(codec, annexB)) KEY else UNKNOWN
                }
                else -> UNKNOWN
            }
        }
    }
}

internal object Mpeg4 {
    /** Nächster Startcode 00 00 01 xx mit xx in [codes] ab [from], -1 = keiner. */
    fun startCode(d: ByteArray, from: Int, codes: IntRange): Int {
        var i = from
        while (i + 3 < d.size) {
            val third = d[i + 2].toInt()
            if (third > 1 || third < 0) { i += 3; continue }
            if (third == 1 && d[i].toInt() == 0 && d[i + 1].toInt() == 0) {
                if ((d[i + 3].toInt() and 0xFF) in codes) return i
                i += 4
            } else i++
        }
        return -1
    }

    /**
     * Breite zu Höhe der Bildpunkte aus den Kopfdaten (VOL, ISO 14496-2, 6.2.3); null = hier steht keiner. DVD-Filme als XviD sind
     * oft so gespeichert, wie sie auf der DVD lagen.
     */
    fun pixelAspect(d: ByteArray): Float? {
        val at = startCode(d, 0, 0x20..0x2F)
        if (at < 0 || at + 9 >= d.size) return null
        var bit = (at + 4) * 8
        fun bits(n: Int): Int {
            var v = 0
            repeat(n) {
                v = (v shl 1) or (if (bit / 8 < d.size) (d[bit / 8].toInt() shr (7 - bit % 8)) and 1 else 0)
                bit++
            }
            return v
        }
        bits(9) // random_accessible_vol, Art
        if (bits(1) == 1) bits(7) // Version, Priorität
        return when (bits(4)) {
            2 -> 12f / 11
            3 -> 10f / 11
            4 -> 16f / 11
            5 -> 40f / 33
            15 -> {
                val w = bits(8)
                val h = bits(8)
                if (w > 0 && h > 0) w.toFloat() / h else 1f
            }
            else -> 1f
        }
    }

    /** Beginn des nächsten Bildes (VOP). */
    fun vopAt(d: ByteArray, from: Int): Int = startCode(d, from, 0xB6..0xB6)
}

/**
 * „Packed bitstream“ (DivX, XviD): Ein Block trägt ein Bild und das B-Bild danach, der folgende Block ist nur ein Platzhalter.
 * Hier kommt je Block genau ein Bild heraus, wie es der Decoder braucht.
 */
internal class PackedFrames {
    private var held: ByteArray? = null

    fun reset() { held = null }

    /** Bild zu diesem Block; leer = keines. */
    fun next(data: ByteArray): ByteArray {
        val vop = Mpeg4.vopAt(data, 0)
        if (vop < 0) return (if (data.size <= PLACEHOLDER_BYTES) held?.also { held = null } else null) ?: data
        val follow = Mpeg4.startCode(data, vop + 4, 0..0xFF)
        val second = if (follow < 0) -1 else Mpeg4.vopAt(data, follow)
        if (second >= 0) {
            held = data.copyOfRange(follow, data.size)
            return data.copyOfRange(0, follow)
        }
        val waiting = held ?: return data
        // Platzhalter: Jetzt ist das zurückgehaltene Bild dran. Sonst rücken alle eins weiter.
        held = if (data.size <= PLACEHOLDER_BYTES) null else data
        return waiting
    }

    companion object { private const val PLACEHOLDER_BYTES = 19 }
}

/**
 * Anzeigezeiten für Ströme mit höchstens einer Stufe B-Bildern (MPEG-1/-2/-4): B-Bilder kommen im Strom nach dem Bild, vor dem
 * sie gezeigt werden. Ein Bild wird an seinem Platz gezeigt; folgen B-Bilder, rücken diese einen Platz vor und es selbst auf
 * den Platz des letzten. Dafür wartet es, bis das nächste kommt, auf das sich andere beziehen. Platz ([Frame.unit]) ist die
 * Bildnummer oder eine Zeit.
 */
internal class FrameOrder {
    class Frame(val data: ByteArray, val unit: Long, val key: Boolean, val b: Boolean)

    private var reference: Frame? = null
    private val following = ArrayList<Frame>()

    fun reset() {
        reference = null
        following.clear()
    }

    fun add(frame: Frame, output: (Frame) -> Unit) {
        if (frame.b && reference != null) {
            following += frame
            // Kaputter Strom (nie wieder ein Bezugsbild): nicht endlos sammeln.
            if (following.size >= MAX_B) flush(output)
            return
        }
        flush(output)
        if (frame.b) output(frame) else reference = frame
    }

    fun flush(output: (Frame) -> Unit) {
        val r = reference ?: return
        output(Frame(r.data, following.lastOrNull()?.unit ?: r.unit, r.key, false))
        // Jedes B-Bild auf den Platz davor.
        var place = r.unit
        following.forEach { output(Frame(it.data, place, false, true)); place = it.unit }
        reset()
    }

    companion object { private const val MAX_B = 32 }
}

/** MPEG-4 aus AVI, das in MKV umgepackt wurde („V_MS/VFW/FOURCC“): Auch dort steht nur die Reihenfolge des Decoders. */
internal class VfwFrames(private val track: Track) {
    private val packed = PackedFrames()
    private val order = FrameOrder()

    fun reset() {
        packed.reset()
        order.reset()
    }

    fun add(data: ByteArray, timeUs: Long, key: Boolean, output: (Sample) -> Unit) {
        val single = packed.next(data)
        if (single.isEmpty()) return
        order.add(FrameOrder.Frame(single, timeUs, key, VideoFrameType.of(track.codec, single) == VideoFrameType.B)) { output(sample(it)) }
    }

    fun flush(output: (Sample) -> Unit) = order.flush { output(sample(it)) }

    private fun sample(f: FrameOrder.Frame) = Sample(track, f.data, f.unit, f.key)
}

/**
 * Anzeigeplatz von H.264-Bildern ohne Zeitstempel: aus der Bildzählung im Bildkopf (pic_order_cnt_lsb, ISO 14496-10, 8.2.1.1).
 * Ab jedem IDR beginnt sie neu; ein Vollbild zählt um zwei weiter.
 */
internal class H264Order(csd: ByteArray?) {
    private var sps: H264Sps.Info? = null
    private var baseUnit = 0L
    /** Zählung des letzten Bildes, auf das sich andere beziehen. */
    private var previousLsb = 0
    private var previousMsb = 0
    private var known = false

    init {
        csd?.let(::readSps)
    }

    fun reset() { known = false }

    private fun readSps(annexB: ByteArray) {
        VideoConfig.nalUnits(annexB).firstOrNull { it.isNotEmpty() && it[0].toInt() and 0x1F == 7 }
            ?.let { nal -> runCatching { H264Sps.info(nal) }.getOrNull() }?.let { sps = it }
    }

    /** Anzeigeplatz des Bildes [annexB], das im Strom an Stelle [unit] steht. */
    fun display(annexB: ByteArray, unit: Long): Long {
        val nals = VideoConfig.nalUnits(annexB)
        if (nals.any { it.isNotEmpty() && it[0].toInt() and 0x1F == 7 }) readSps(annexB)
        val info = sps ?: return unit
        val slice = nals.firstOrNull { it.isNotEmpty() && (it[0].toInt() and 0x1F).let { t -> t == 1 || t == 5 } } ?: return unit
        // Andere Zählweisen (Art 1, 2) kommen ohne Umsortierung aus.
        val lsb = runCatching { H264Sps.pictureOrderLsb(slice, info) }.getOrNull() ?: return unit
        if (slice[0].toInt() and 0x1F == 5 || !known) {
            known = true
            previousMsb = 0
            previousLsb = lsb
            baseUnit = unit - lsb / 2
            return unit
        }
        val range = 1 shl info.pocLsbBits
        val msb = when {
            lsb < previousLsb && previousLsb - lsb >= range / 2 -> previousMsb + range
            lsb > previousLsb && lsb - previousLsb > range / 2 -> previousMsb - range
            else -> previousMsb
        }
        if ((slice[0].toInt() shr 5) and 3 != 0) {
            previousMsb = msb
            previousLsb = lsb
        }
        return baseUnit + (msb + lsb) / 2
    }
}
