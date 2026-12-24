package de.ayutv.player

import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Wie das Bild aussieht, das in der Bildfläche liegt: Mittel und Streuung je Farbe, daraus „mit Inhalt“, „schwarz“,
 * „einfarbig lila“ … Reine Rechnung (ohne Android), damit sie sich testen lässt.
 */
object FrameLook {
    enum class Kind(val label: String) {
        CONTENT("mit Inhalt"),
        BLACK("schwarz"),
        /** Gleichmäßig lila/magenta: Farbebenen voll, Helligkeit niedrig (kaputte oder leere Decoder-Puffer). */
        PURPLE("einfarbig lila"),
        /** Gleichmäßig grün: alle Ebenen 0 (leerer YUV-Puffer). */
        GREEN("einfarbig grün"),
        FLAT("einfarbig"),
        /** Bild mit Inhalt, aber im Ganzen lila verfärbt (Farbumrechnung vertauscht). */
        PURPLE_TINT("lila verfärbt"),
    }

    data class Look(val r: Int, val g: Int, val b: Int, val spread: Int, val kind: Kind) {
        /** Fläche in einer Farbe, die kein Sender zeigt, sondern ein Decoder, der nichts Brauchbares schreibt. */
        val colorFault: Boolean get() = kind == Kind.PURPLE || kind == Kind.GREEN
        /**
         * Leerer Decoder-Puffer: Helligkeit und Farbe genau 0. Als RGB kein Rot, kein Blau, ein festes Grün (je nach Farbraum
         * 77 bis 135) ohne jede Streuung – im erlaubten Wertebereich eines Fernsehbilds gibt es das nicht.
         */
        val empty: Boolean get() = kind == Kind.GREEN && r == 0 && b == 0 && spread <= 1 && g in 70..145
        fun describe(): String = "${kind.label} (Ø R $r G $g B $b, Streuung $spread)"
    }

    /** Höchstens so viel Streuung (0–255) gilt als eine Fläche ohne Inhalt. */
    const val FLAT_SPREAD = 6
    /** So weit muss die eine Farbe über bzw. unter den anderen liegen (0–255). */
    private const val CAST = 40

    /** [pixels]: ARGB wie Bitmap.getPixels. */
    fun classify(pixels: IntArray): Look {
        if (pixels.isEmpty()) return Look(0, 0, 0, 0, Kind.BLACK)
        var sr = 0.0; var sg = 0.0; var sb = 0.0
        var qr = 0.0; var qg = 0.0; var qb = 0.0
        for (p in pixels) {
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            sr += r; sg += g; sb += b
            qr += r * r; qg += g * g; qb += b * b
        }
        val n = pixels.size.toDouble()
        val mr = sr / n; val mg = sg / n; val mb = sb / n
        fun sd(q: Double, m: Double) = sqrt((q / n - m * m).coerceAtLeast(0.0))
        val spread = maxOf(sd(qr, mr), sd(qg, mg), sd(qb, mb)).roundToInt()
        val r = mr.roundToInt(); val g = mg.roundToInt(); val b = mb.roundToInt()
        val flat = spread <= FLAT_SPREAD
        val kind = when {
            flat && maxOf(r, g, b) < 28 -> Kind.BLACK
            flat && r - g > CAST && b - g > CAST -> Kind.PURPLE
            flat && g - r > CAST && g - b > CAST -> Kind.GREEN
            flat -> Kind.FLAT
            // Deutlich stärker als jede Szene: im Mittel über das ganze Bild Rot und Blau weit über Grün.
            r - g > 60 && b - g > 60 -> Kind.PURPLE_TINT
            else -> Kind.CONTENT
        }
        return Look(r, g, b, spread, kind)
    }
}
