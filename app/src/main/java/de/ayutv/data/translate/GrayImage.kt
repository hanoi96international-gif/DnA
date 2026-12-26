package de.ayutv.data.translate

/** Graustufen-Bild einer Bild-Untertitel-Einblendung (für die Texterkennung): hell = Schrift, dunkel = Rand/Hintergrund. */
class GrayImage(val width: Int, val height: Int, val pixels: ByteArray) {
    companion object {
        /** Helligkeit × Deckkraft: Schrift hell, Rand und Hintergrund dunkel. */
        fun gray(argb: Int): Byte {
            val a = argb ushr 24
            val luma = (299 * (argb shr 16 and 0xFF) + 587 * (argb shr 8 and 0xFF) + 114 * (argb and 0xFF)) / 1000
            return (luma * a / 255).toByte()
        }
    }
}
