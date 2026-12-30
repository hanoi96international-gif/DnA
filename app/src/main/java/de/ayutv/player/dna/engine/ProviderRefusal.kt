package de.ayutv.player.dna.engine

/**
 * Anbieter lehnt die Verbindung ab – meist, weil das Limit (oft nur eine Verbindung) noch von der vorigen belegt ist:
 * Sie bleibt beim Anbieter noch Sekunden offen, über einen Proxy-Weg oft länger. Sofortiges Neuverbinden verlängert das
 * nur. Kurzbericht Fire TV 12.12.: RTL – 28× „HTTP 460“ in unter einer Minute, der Sender kam nie; SYFY – „HTTP 407“
 * (den schickt dieser Anbieter ebenfalls, ohne dass ein HTTP-Proxy im Spiel ist).
 */
object ProviderRefusal {
    /** Ablehnungen, nach denen sich Warten lohnt (nicht 404/410: das gibt es nicht). */
    private val CODES = setOf(401, 403, 407, 429, 451, 456, 458, 460, 461, 509, 511)
    /** Die gelten der Adresse, von der die Anfrage kommt (VPN, Proxy, Land), nicht einem belegten Zugang. */
    private val BY_ADDRESS = setOf(451, 511)
    private val HTTP_CODE = Regex("""HTTP\D{0,20}?(\d{3})""")

    fun isRefusal(code: Int): Boolean = code in CODES

    fun byAddress(code: Int): Boolean = code in BY_ADDRESS

    /** HTTP-Code der Ablehnung aus einer Fehlermeldung („HTTP 460“, OkHttp: „Received HTTP_PROXY_AUTH (407) …“); null, wenn keine. */
    fun codeOf(message: String?): Int? {
        val text = message ?: return null
        if ("(407)" in text) return 407
        return HTTP_CODE.find(text)?.groupValues?.get(1)?.toIntOrNull()?.takeIf(::isRefusal)
    }

    /** Wartezeit vor dem nächsten Versuch nach der [n]-ten Ablehnung in Folge (ab 1): 1,5 s, 3 s, 5 s, 8 s, dann 10 s. */
    fun waitMs(n: Int): Long = when {
        n <= 1 -> 1_500L
        n == 2 -> 3_000L
        n == 3 -> 5_000L
        n == 4 -> 8_000L
        else -> 10_000L
    }

    /**
     * Der Anbieter nimmt an, beendet die Verbindung aber gleich wieder, zum [n]. Mal in Folge – oft mit einem kurzen Ersatzfilm statt
     * des Senders (Kurzbericht 24.12.: neunmal in 20 s, alle 1–2 s ein neuer Versuch). Ab dem dritten Mal länger warten, solange der
     * Vorrat [reserveMs] das hergibt: Ein Zugang mit nur einer Verbindung kommt sonst nie zur Ruhe.
     */
    fun waitAfterShortMs(n: Int, reserveMs: Long): Long {
        val base = minOf(300L * n, 2_000L)
        if (n < 3) return base
        return minOf(1_500L * n, 10_000L, reserveMs - KEEP_MS).coerceAtLeast(base)
    }

    /** So viel Vorrat bleibt beim Warten übrig: genug, um rechtzeitig neu zu verbinden. */
    private const val KEEP_MS = 8_000L

    /** Für Protokoll und Anzeige. */
    fun describe(code: Int, waitMs: Long): String {
        val seconds = if (waitMs % 1000 == 0L) "${waitMs / 1000}" else "${waitMs / 1000},${waitMs % 1000 / 100}"
        val why = if (byAddress(code)) "er lässt die Adresse wohl nicht zu, von der du kommst (VPN, Proxy oder Land)" else "Verbindungslimit, die vorige Verbindung ist wohl noch offen"
        return "Anbieter lehnt ab (HTTP $code – $why) – neuer Versuch in $seconds s"
    }
}
