package de.ayutv.player.dna.engine

/**
 * Nach einem Sprung ([LateSkip]) geht es beim Schlüsselbild nahtlos weiter: Der Decoder arbeitet ab, was er hat, und nimmt zugleich schon das Neue an.
 *
 * Bis 0.80.5 gab er erst alles heraus, stand dann leer und fing neu an. Mit 16 Threads verging dabei die Zeit von bis zu 16 Bildern, in der nichts Neues
 * begann, und von einem zu langsamen Film waren bis zu 6 Prozentpunkte weniger Bilder zu sehen. Nötig ist das nur, wenn der Decoder sonst nicht merkt, dass
 * etwas fehlt: Er rechnete die Reihenfolge und die Bezüge über die Lücke hinweg weiter.
 */
internal object Splice {
    /**
     * Das Schlüsselbild so, dass der Decoder es als neuen Anfang nimmt, obwohl davor etwas fehlt. null = das geht nicht, er ist vorher zu leeren.
     *
     * H.264: Ein IDR-Bild ist immer ein Anfang. Sender schicken oft nur I-Bilder mit Wiederherstellungspunkt, die sind keiner.
     * HEVC: IDR und BLA ebenso. CRA (offene Bildgruppe, der Normalfall bei Filmen) wird zu BLA, so sieht es die Norm beim Schneiden vor: Der Kopf der
     * Scheiben ist derselbe, nur die Art des Bildes ändert sich.
     */
    fun start(mime: String, data: ByteArray): ByteArray? {
        var out: ByteArray? = null
        var found = false
        var i = 0
        while (i + 3 < data.size) {
            if (data[i].toInt() != 0 || data[i + 1].toInt() != 0 || data[i + 2].toInt() != 1) {
                i++
                continue
            }
            val head = data[i + 3].toInt()
            when (mime) {
                Codec.H264.mime -> when (head and 0x1F) {
                    5 -> return data
                    1 -> return null
                }
                Codec.HEVC.mime -> when (head shr 1 and 0x3F) {
                    in BLA_W_LP until CRA -> found = true
                    CRA -> {
                        found = true
                        out = (out ?: data.copyOf()).also { it[i + 3] = (head and 0x81 or (BLA_W_LP shl 1)).toByte() }
                    }
                    in 0 until BLA_W_LP -> return null
                }
                else -> return null
            }
            i += 4
        }
        return if (found) out ?: data else null
    }

    private const val BLA_W_LP = 16
    private const val CRA = 21
}
