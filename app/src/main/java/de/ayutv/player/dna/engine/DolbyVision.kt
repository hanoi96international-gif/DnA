package de.ayutv.player.dna.engine

/**
 * Dolby Vision in HEVC-Strömen (Annex B): Metadaten-NAL (RPU, Typ 62) und Erweiterungsebene (EL, Typ 63).
 *
 * Profil 5 hat kein normales Grundbild: Die Farben sind in IPT kodiert und ergeben erst mit den Angaben im RPU ein richtiges
 * Bild. Ein normaler HEVC-Decoder zeigt es grün und lila – genau das sah man bei 4K-Filmen (Kurzbericht Fire TV 12.12.:
 * „zeigt grün oder violett“, Handy 26.12.). Ohne Dolby-Vision-Decoder rechnet die App die Farben selbst um ([DvColor]). Profil 8 (HDR10- oder SDR-Grundbild) und 7 (HDR10-Grundbild plus
 * Erweiterungsebene) zeigt jeder HEVC-Decoder richtig, solange er die Erweiterungsebene nicht bekommt.
 */
object DolbyVision {
    const val MIME = "video/dolby-vision"
    const val NAL_RPU = 62
    const val NAL_EL = 63

    /** Profil 5 braucht den Dolby-Vision-Decoder oder die Umrechnung ([DvColor]); sonst sind die Farben falsch. */
    fun needsDvDecoder(profile: Int) = profile == 5

    /** MediaCodecInfo.CodecProfileLevel für das Profil (DolbyVisionProfileDvhe…); 0, wenn unbekannt. */
    fun codecProfile(profile: Int): Int = when (profile) {
        4 -> 0x10 // DvheDtr
        5 -> 0x20 // DvheStn
        7 -> 0x80 // DvheDtb
        8 -> 0x100 // DvheSt
        9 -> 0x200 // DvavSe
        else -> 0
    }

    /**
     * Dolby-Vision-Profil aus dem ersten RPU im Bild (wie dovi_tool: vdr_rpu_profile, voller Wertebereich,
     * Erweiterungsebene). null: kein RPU – kein Dolby Vision. 0: RPU da, Profil nicht bestimmbar.
     */
    fun profileOf(annexB: ByteArray): Int? {
        var found: Int? = null
        forEachNal(annexB) { start, end ->
            if (nalType(annexB, start) == NAL_RPU) {
                found = runCatching { rpuProfile(annexB.copyOfRange(start + 2, end)) }.getOrDefault(0)
                false
            } else true
        }
        return found
    }

    /**
     * Inhalt des RPU im Bild (ohne NAL-Kopf und Emulationsschutz), null = keins; siehe [DvColorReader]. Es steht hinter den
     * Bilddaten: von hinten gesucht, sonst liefe die Suche bei jedem Bild durch einige hundert Kilobyte.
     */
    internal fun rpuPayload(annexB: ByteArray): ByteArray? {
        var end = annexB.size
        var i = end - 3
        while (i >= 0) {
            if (annexB[i + 2].toInt() == 1 && annexB[i + 1].toInt() == 0 && annexB[i].toInt() == 0) {
                val type = nalType(annexB, i + 3)
                if (type == NAL_RPU && i + 5 < end) return unescape(annexB.copyOfRange(i + 5, end))
                if (type in 0..31) return null
                end = if (i > 0 && annexB[i - 1].toInt() == 0) i - 1 else i
            }
            i--
        }
        return null
    }

    /** Enthält das Bild Dolby-Vision-NALs (RPU oder Erweiterungsebene)? */
    fun hasDvNals(annexB: ByteArray): Boolean {
        var found = false
        forEachNal(annexB) { start, _ ->
            val type = nalType(annexB, start)
            if (type == NAL_RPU || type == NAL_EL) {
                found = true
                false
            } else true
        }
        return found
    }

    /**
     * Ohne RPU und Erweiterungsebene (für normale HEVC-Decoder): Typ 62/63 ist dort „nicht festgelegt“. Manche Decoder
     * übergehen ihn, der MediaTek-Decoder bekommt so aber auch keine doppelte Bildmenge der Erweiterungsebene.
     */
    fun strip(annexB: ByteArray): ByteArray {
        if (!hasDvNals(annexB)) return annexB
        val out = java.io.ByteArrayOutputStream(annexB.size)
        forEachNal(annexB) { start, end ->
            val type = nalType(annexB, start)
            if (type != NAL_RPU && type != NAL_EL) {
                out.write(START, 0, START.size)
                out.write(annexB, start, end - start)
            }
            true
        }
        return out.toByteArray()
    }

    private val START = byteArrayOf(0, 0, 0, 1)

    private fun nalType(data: ByteArray, start: Int): Int = if (start < data.size) (data[start].toInt() shr 1) and 0x3F else -1

    /** Je NAL (ohne Startcode, [start] bis [end] exklusiv); [block] gibt false zurück, um aufzuhören. */
    private inline fun forEachNal(data: ByteArray, block: (start: Int, end: Int) -> Boolean) {
        var i = nextStart(data, 0)
        while (i >= 0) {
            val start = i
            val next = nextStart(data, start)
            var end = if (next < 0) data.size else next - 3
            // Vierer-Startcode (00 00 00 01): die führende Null gehört nicht zum NAL davor.
            if (next >= 0 && end > start && data[end - 1].toInt() == 0) end--
            if (end > start && !block(start, end)) return
            i = next
        }
    }

    /** Index des ersten Bytes nach dem nächsten Startcode (00 00 01) ab [from]; -1, wenn keiner. */
    private fun nextStart(data: ByteArray, from: Int): Int {
        var i = from
        while (i + 2 < data.size) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() == 1) return i + 3
            i++
        }
        return -1
    }

    /** RPU-Kopf (nach dem zweibytigen NAL-Kopf) lesen und das Profil daraus ableiten. */
    internal fun rpuProfile(payload: ByteArray): Int {
        val r = Bits(unescape(payload))
        if (r.u(8) != 0x19) return 0 // rpu_nal_prefix
        val rpuType = r.u(6)
        val rpuFormat = r.u(11)
        if (rpuType != 2) return 0
        val vdrRpuProfile = r.u(4)
        r.u(4) // vdr_rpu_level
        if (r.u(1) == 0) return 0 // vdr_seq_info_present_flag
        r.u(1) // chroma_resampling_explicit_filter_flag
        val coefficientDataType = r.u(2)
        if (coefficientDataType == 0) r.ue() // coefficient_log2_denom
        r.u(2) // vdr_rpu_normalized_idc
        val blFullRange = r.u(1) == 1
        var vdrBitDepthMinus8 = 0
        var elSpatialResampling = false
        var disableResidual = true
        if (rpuFormat and 0x700 == 0) {
            r.ue() // bl_bit_depth_minus8
            r.ue() // el_bit_depth_minus8
            vdrBitDepthMinus8 = r.ue()
            r.u(1) // spatial_resampling_filter_flag
            r.u(3) // reserved_zero_3bits
            elSpatialResampling = r.u(1) == 1
            disableResidual = r.u(1) == 1
        }
        return when (vdrRpuProfile) {
            0 -> if (blFullRange) 5 else 8
            1 -> if (elSpatialResampling && !disableResidual) (if (vdrBitDepthMinus8 == 4) 7 else 4) else 8
            else -> 0
        }
    }

    private fun unescape(nal: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream(nal.size)
        var zeros = 0
        for (b in nal) {
            val v = b.toInt() and 0xFF
            if (zeros >= 2 && v == 3) {
                zeros = 0
                continue
            }
            out.write(v)
            zeros = if (v == 0) zeros + 1 else 0
        }
        return out.toByteArray()
    }

    /** Liest Bits; hinter dem Ende wirft es (kaputtes RPU). */
    internal class Bits(private val data: ByteArray) {
        private var pos = 0
        fun u(n: Int): Int {
            var v = 0
            repeat(n) {
                val byte = data[pos shr 3].toInt()
                v = (v shl 1) or ((byte shr (7 - (pos and 7))) and 1)
                pos++
            }
            return v
        }
        fun ue(): Int {
            var zeros = 0
            while (u(1) == 0) if (++zeros > 31) error("ue zu lang")
            return if (zeros == 0) 0 else (1 shl zeros) - 1 + u(zeros)
        }
        fun se(): Int = ue().let { if (it and 1 == 1) (it + 1) / 2 else -(it / 2) }
        fun align() { pos = (pos + 7) / 8 * 8 }
    }
}
