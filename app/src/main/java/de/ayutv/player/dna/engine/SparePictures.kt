package de.ayutv.player.dna.engine

/**
 * Welche Bilder dürfen wegfallen, ohne dass ein anderes darunter leidet? Nur die, auf die sich keines bezieht.
 *
 * H.264 und MPEG-2 sagen es am Bild selbst. HEVC sagt nur „kein Bild derselben Ebene bezieht sich darauf“: Entbehrlich ist es dann, wenn es
 * keine höhere Ebene gibt. Die höchste wird im Strom beobachtet ([note]). Bis 0.80.5 ging das Auslassen nur bei H.264.
 *
 * Reine Logik ohne Android, nicht synchronisiert.
 */
internal class SparePictures(mime: String) {
    private val h264 = mime == Codec.H264.mime
    private val hevc = mime == Codec.HEVC.mime
    private val mpeg2 = mime == Codec.MPEG2_VIDEO.mime

    // HEVC: höchste zeitliche Ebene, und ob der Strom lange genug beobachtet ist.
    private var topLayer = 0
    private var pictures = 0

    /** Jede Probe des Stroms, der Reihe nach. */
    fun note(data: ByteArray, keyframe: Boolean) {
        if (!hevc) return
        val at = firstPicture(data)
        if (at < 0) return
        topLayer = maxOf(topLayer, layer(data, at))
        if (pictures < WATCH || keyframe) pictures++
    }

    /** Ist schon zu sagen, was entbehrlich ist? */
    val sure: Boolean get() = !hevc || pictures >= WATCH

    /** Bezieht sich kein anderes Bild auf dieses? Im Zweifel nein. */
    fun spare(data: ByteArray): Boolean = when {
        h264 -> h264(data)
        hevc -> hevc(data)
        mpeg2 -> mpeg2(data)
        else -> false
    }

    /** Alle Bildteile (auch das zweite Halbbild in derselben Probe) mit nal_ref_idc 0. */
    private fun h264(data: ByteArray): Boolean {
        var slices = 0
        startCodes(data) { at ->
            val header = data[at].toInt()
            val type = header and 0x1F
            if (type == 5) return false
            if (type == 1) {
                if ((header shr 5) and 3 != 0) return false
                slices++
            }
        }
        return slices > 0
    }

    private fun hevc(data: ByteArray): Boolean {
        if (pictures < WATCH) return false
        val at = firstPicture(data)
        if (at < 0) return false
        val type = (data[at].toInt() shr 1) and 0x3F
        // Gerade Typen unter 16: „sub-layer non-reference picture“.
        return type < 16 && type % 2 == 0 && layer(data, at) >= topLayer
    }

    /** B-Bilder: Auf sie bezieht sich bei MPEG-2 nie etwas. */
    private fun mpeg2(data: ByteArray): Boolean {
        var found = false
        startCodes(data) { at ->
            if (data[at].toInt() == 0 && at + 2 < data.size) {
                if ((data[at + 2].toInt() shr 3) and 7 != 3) return false
                found = true
            }
        }
        return found
    }

    /** HEVC: Stelle des ersten Bildteils, -1 = keiner. */
    private fun firstPicture(data: ByteArray): Int {
        startCodes(data) { at -> if ((data[at].toInt() shr 1) and 0x3F <= 31 && at + 1 < data.size) return at }
        return -1
    }

    private fun layer(data: ByteArray, at: Int): Int = ((data[at + 1].toInt() and 7) - 1).coerceAtLeast(0)

    /** Ruft [each] mit der Stelle nach jedem Startcode (00 00 01) auf. */
    private inline fun startCodes(data: ByteArray, each: (Int) -> Unit) {
        var i = 0
        while (i + 3 < data.size) {
            // Drittes Byte größer als 1: Hier beginnt frühestens zwei Stellen später der nächste.
            if (data[i + 2].toInt() and 0xFF > 1) i += 3
            else if (data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() == 1) {
                each(i + 3)
                i += 3
            } else i++
        }
    }

    companion object {
        /** So viele Bilder lang wird beobachtet, bevor ein HEVC-Bild als entbehrlich gilt (mehrere Bildgruppen). */
        private const val WATCH = 48

        /** Lässt sich bei diesem Format überhaupt erkennen, was entbehrlich ist? */
        fun knows(mime: String): Boolean = mime == Codec.H264.mime || mime == Codec.HEVC.mime || mime == Codec.MPEG2_VIDEO.mime
    }
}
