package de.ayutv.player.dna.engine

import android.media.AudioTrack

/**
 * Laufzeit der Tonausgabe: vom Abspielkopf (was sie geholt hat) bis zum Lautsprecher, ohne ihren eigenen Puffer (µs, 0 = unbekannt).
 *
 * Gebraucht wird sie nur, solange das Gerät keine Zeitstempel liefert – manche nie. Bis 0.80.5 fehlte sie dort, die Uhr lief dem Ton um
 * 50 bis 300 ms voraus. Android gibt den Wert nur über „getLatency“ heraus, das nicht zur öffentlichen Schnittstelle gehört; Media3 nimmt
 * denselben Weg.
 */
internal object OutputLatency {
    private val getLatency by lazy { runCatching { AudioTrack::class.java.getMethod("getLatency") }.getOrNull() }
    @Volatile private var asked: java.lang.ref.WeakReference<AudioTrack>? = null
    @Volatile private var askedNs = 0L
    @Volatile private var lastUs = 0L

    fun us(track: AudioTrack, rate: Int): Long {
        val now = System.nanoTime()
        // Ein Systemaufruf: nicht bei jeder Abfrage der Uhr.
        if (asked?.get() === track && now - askedNs < 500_000_000L) return lastUs
        val totalMs = runCatching { getLatency?.invoke(track) as? Int }.getOrNull()
        val buffer = runCatching {
            if (android.os.Build.VERSION.SDK_INT >= 24) track.bufferCapacityInFrames else track.bufferSizeInFrames
        }.getOrDefault(0)
        lastUs = beyondBuffer(totalMs, buffer, rate)
        askedNs = now
        asked = java.lang.ref.WeakReference(track)
        return lastUs
    }

    /** [totalMs] = Laufzeit samt Puffer, wie Android sie meldet (null = gar nicht), [bufferFrames] = so viel fasst der Puffer. */
    fun beyondBuffer(totalMs: Int?, bufferFrames: Int, rate: Int): Long {
        if (totalMs == null || rate <= 0) return 0L
        val us = totalMs * 1000L - bufferFrames * 1_000_000L / rate
        return if (us in 0..MAX_US) us else 0L
    }

    /** Mehr ist keine Laufzeit, sondern eine falsche Angabe. */
    private const val MAX_US = 1_000_000L
}
