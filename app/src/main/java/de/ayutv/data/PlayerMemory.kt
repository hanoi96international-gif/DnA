package de.ayutv.data

import android.content.Context

/** Bildformat im Player: ganz zeigen, füllen (Ränder abschneiden) oder auf den Bildschirm strecken. */
enum class AspectMode(val label: String) {
    FIT("Ganzes Bild"),
    ZOOM("Füllen (Ränder abschneiden)"),
    STRETCH("Strecken (4:3 auf 16:9)"),
}

/**
 * Was im Player zuletzt gewählt wurde, je Sender, Serie oder Film: Tonsprache, Untertitel (Sprache oder aus)
 * und Bildformat. Beim nächsten Mal stellt der Player es wieder so ein.
 */
class PlayerMemory(context: Context) {
    private val prefs = context.getSharedPreferences("player_memory", Context.MODE_PRIVATE)

    /**
     * [load]: Untertitel, die von außen kamen (OpenSubtitles, Übersetzung) – bei einer Serie lädt die nächste
     * Folge sie von selbst wieder, auch wenn „Untertitel automatisch an“ aus ist.
     */
    data class Choice(val audio: String? = null, val text: String? = null, val aspect: AspectMode? = null, val load: String? = null) {
        /** Untertitel bewusst ausgeschaltet. */
        val textOff: Boolean get() = text == OFF
    }

    fun get(key: String): Choice = decode(prefs.getString(key, null))

    fun update(key: String, transform: (Choice) -> Choice) {
        val next = transform(get(key))
        prefs.edit().putString(key, encode(next)).apply()
    }

    private val sources = context.getSharedPreferences("subtitle_source", Context.MODE_PRIVATE)

    /**
     * Woher die Untertitel kommen sollen: [SOURCE_FILE] (OpenSubtitles) oder [SOURCE_TRANSLATE] (Spur des Films
     * übersetzen). Von Hand gewählt je Film oder Serie; automatisch entschieden je Film oder Folge ([autoKey]).
     */
    fun subtitleSource(key: String): String? = sources.getString(key, null)

    fun setSubtitleSource(key: String, source: String?) {
        sources.edit().apply { if (source == null) remove(key) else putString(key, source) }.apply()
    }

    private val avSync = context.getSharedPreferences("av_sync", Context.MODE_PRIVATE)

    /**
     * Ton-Bild-Abgleich je Sender bzw. Film/Serie (ms, positiv: Ton später), zusätzlich zum Wert für das Gerät. Manche
     * Anbieter rechnen Sender neu um (etwa „RTL HEVC“: AAC mono 44,1 kHz) und versetzen dabei Ton und Bild fest
     * gegeneinander – das gilt dann nur für diesen Sender. Einmal eingestellt, wendet der Player ihn immer selbst an.
     */
    fun avSync(key: String): Int = avSync.getInt(key, 0)

    fun setAvSync(key: String, ms: Int) {
        avSync.edit().apply { if (ms == 0) remove(key) else putInt(key, ms) }.apply()
    }

    /** Wie viele Sender/Filme einen eigenen Abgleich haben (Kurzbericht). */
    val avSyncCount: Int get() = avSync.all.size

    /** Alle eigenen Abgleiche je Sender/Film löschen (die Engine gleicht selbst ab). */
    fun clearAvSync() {
        avSync.edit().clear().apply()
    }

    private val rates = context.getSharedPreferences("frame_rates", Context.MODE_PRIVATE)

    /**
     * Bildrate, die bei [key] zuletzt gemessen oder gemeldet wurde (0 = unbekannt). Damit schaltet der Fernseher
     * beim nächsten Start schon während des Ladens um, statt mitten im laufenden Bild schwarz zu werden.
     */
    fun frameRate(key: String): Float = rates.getFloat(key, 0f)

    /** Zuletzt bei einem Sender gesehene Bildrate (nur noch fürs Protokoll; geschätzt wird damit nicht mehr). */
    val lastLiveFrameRate: Float get() = rates.getFloat(LAST_LIVE, 0f)

    /**
     * Live-Rate des Fernsehers: die Familie (50 oder 60 Hz), zu der die meisten bisher geschauten Sender gehören. Live-TV
     * bleibt fest dabei, statt bei jedem Sender zwischen 50 und 60 Hz umzuschalten. Ohne Mehrheit für 60: 50 Hz.
     */
    val liveHome: de.ayutv.player.FrameRatePolicy.Family
        get() = if (rates.getFloat(VOTES_NTSC, 0f) > rates.getFloat(VOTES_PAL, 0f)) de.ayutv.player.FrameRatePolicy.Family.NTSC
            else de.ayutv.player.FrameRatePolicy.Family.PAL

    fun rememberFrameRate(key: String, fps: Float, live: Boolean) {
        val before = rates.getFloat(key, 0f)
        if (fps <= 0f || (before == fps && (!live || lastLiveFrameRate == fps))) return
        rates.edit().putFloat(key, fps).apply {
            if (!live) return@apply
            putFloat(LAST_LIVE, fps)
            // Jeder Sender zählt einmal für seine Familie (beim ersten Mal).
            if (before == 0f) when (de.ayutv.player.FrameRatePolicy.familyOf(fps)) {
                de.ayutv.player.FrameRatePolicy.Family.PAL -> putFloat(VOTES_PAL, rates.getFloat(VOTES_PAL, 0f) + 1f)
                de.ayutv.player.FrameRatePolicy.Family.NTSC -> putFloat(VOTES_NTSC, rates.getFloat(VOTES_NTSC, 0f) + 1f)
                else -> Unit
            }
        }.apply()
    }

    companion object {
        const val OFF = "-"
        const val SOURCE_FILE = "os"
        const val SOURCE_TRANSLATE = "tr"
        /** Neuer Name seit 0.74.9: Vorher entschied die Automatik oft für die Übersetzung, ohne alle Dateien von OpenSubtitles zu prüfen. */
        fun autoKey(key: String) = "auto2:$key"
        private const val LAST_LIVE = "~live"
        private const val VOTES_PAL = "~votes50"
        private const val VOTES_NTSC = "~votes60"

        fun encode(c: Choice): String = listOf(c.audio.orEmpty(), c.text.orEmpty(), c.aspect?.name.orEmpty(), c.load.orEmpty()).joinToString("|")

        fun decode(raw: String?): Choice {
            if (raw.isNullOrEmpty()) return Choice()
            val parts = raw.split('|')
            return Choice(
                audio = parts.getOrNull(0)?.takeIf { it.isNotEmpty() },
                text = parts.getOrNull(1)?.takeIf { it.isNotEmpty() },
                aspect = parts.getOrNull(2)?.let { name -> AspectMode.entries.firstOrNull { it.name == name } },
                load = parts.getOrNull(3)?.takeIf { it.isNotEmpty() },
            )
        }
    }
}
