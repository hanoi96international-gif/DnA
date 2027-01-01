package de.ayutv.player.dna.engine

/**
 * Wie viel fertiger Ton in der Tonausgabe liegt. Android spielt erst los, wenn sie voll ist: Für einen schnellen Start muss sie klein sein.
 * Danach zählt das Gegenteil – kommt der Ton-Faden auf einem langsamen Gerät kurz nicht an die Reihe, spielt sie aus dem Vorrat weiter. Mit
 * 250 ms lief sie bei einem TrueHD-Film 50-mal in 10 s leer, obwohl der Faden ein Fünftel der Zeit nichts zu tun hatte (Rundgang 31.12.).
 * Deshalb beginnt sie klein und wird größer, sobald sie spielt, aber nach und nach ([growFrames]). Ohne Android-Klassen.
 */
internal object OutputReserve {
    /** Messung im Gerätetest: wie bisher auf einen Schlag. */
    @Volatile var atOnce = false

    /** Größe zum Start (Proben): 250 ms, mindestens das Vierfache dessen, was das Gerät verlangt ([minFrames]). */
    fun startFrames(rate: Int, minFrames: Int): Int = maxOf(minFrames * 4, rate / 4)

    /** Größe, sobald der Ton läuft (Proben): 750 ms. */
    fun deepFrames(rate: Int, minFrames: Int): Int = maxOf(startFrames(rate, minFrames), rate * 3 / 4)

    /**
     * So groß darf sie sein, wenn sie seit [playedMs] spielt: von [start] bis [deep] Proben. Sie füllt sich so mit dem Anderthalbfachen dessen, was sie spielt.
     *
     * Auf einen Schlag war der Ton-Faden mit seinem hohen Vorrang 100 bis 200 ms lang nur damit beschäftigt, eine halbe Sekunde Ton zu dekodieren, und zwar genau
     * dann, wenn der Bild-Decoder nach dem Umschalten am wenigsten Vorlauf hat.
     */
    fun growFrames(start: Int, deep: Int, playedMs: Long, rate: Int): Int =
        (start + playedMs.coerceAtLeast(0) * rate / 1000 / 2).coerceAtMost(maxOf(start, deep).toLong()).toInt()

    /**
     * Die Tonausgabe ist voll: So lange schläft der Ton-Faden, bis er wieder nachsieht. Ein Achtel ihres Vorrats, dann ist immer noch fast
     * alles da. Bis 0.80.5 waren es feste 5 ms, also 200 Blicke je Sekunde mit dem höchsten Vorrang, bei jedem Sender und jedem Film.
     */
    fun pauseMs(frames: Int, rate: Int, speed: Float): Long {
        if (frames <= 0 || rate <= 0) return MIN_MS
        return (frames * 1000L / rate / 8 / speed.coerceAtLeast(0.25f)).toLong().coerceIn(MIN_MS, MAX_MS)
    }

    /**
     * Seit [emptyMs] kommt kein Ton mehr nach: Muss jetzt angehalten werden? Erst, wenn auch die Tonausgabe fast leer ist ([leftMs], null =
     * unbekannt) – was sie noch hat, überbrückt die Lücke. Kurz davor, damit sie nicht hörbar abreißt. Meldet sie Unsinn, zählt die Zeit.
     */
    fun ranDry(emptyMs: Long, leftMs: Long?): Boolean =
        emptyMs >= GRACE_MS && (leftMs == null || leftMs <= NEARLY_EMPTY_MS || emptyMs >= GIVE_UP_MS)

    /** So lange darf kein Ton nachkommen, bevor überhaupt angehalten wird. */
    const val GRACE_MS = 200L
    private const val NEARLY_EMPTY_MS = 60L
    private const val GIVE_UP_MS = 1_000L
    /** Durchreichen (Dolby, DTS): Ihre Größe zählt in Bytes, die Dauer steht nicht fest; sie fasst mindestens 300 ms. */
    const val PASSTHROUGH_PAUSE_MS = 20L
    /** Angehalten oder beim Puffern: Es eilt nichts. */
    const val HELD_PAUSE_MS = 20L
    private const val MIN_MS = 5L
    private const val MAX_MS = 40L
}
