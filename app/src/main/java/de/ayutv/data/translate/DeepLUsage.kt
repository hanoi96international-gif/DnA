package de.ayutv.data.translate

import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Wofür das DeepL-Kontingent draufgeht und ob es gerade leer ist (Kurzbericht 04.12.: „DeepL: Monatskontingent
 * aufgebraucht“ schon am 4. des Monats, danach liefen Übersetzungen kaum noch).
 *
 * - Kontingent leer (HTTP 456): [HOLD_MS] lang nicht mehr bei DeepL anfragen. Vorher ging jede Zeile erst an DeepL,
 *   bekam die Absage und wurde dann doch auf dem Gerät übersetzt – mit DeepL-Blockgrößen, die das Gerät nicht schafft.
 *   Nach der Sperre wird einmal kostenlos nachgesehen (/v2/usage), ob es ein neues Kontingent gibt.
 * - Zeichen je Bereich (Filme/Serien, Sender) im laufenden Monat, damit der Kurzbericht zeigt, wohin es ging.
 * - Sender (Live-TV, automatisch für jeden Sender) nehmen DeepL nur, solange mehr als [LIVE_RESERVE] des Kontingents
 *   übrig ist: Der Rest bleibt für Filme und Serien.
 *
 * Alles gilt je DeepL-Schlüssel: Ein neuer Schlüssel beginnt ohne Sperre.
 */
object DeepLUsage {
    enum class Purpose(val label: String) {
        FILM("Filme/Serien"),
        LIVE("Sender"),
    }

    /** Stand laut DeepL (/v2/usage) zum Zeitpunkt [at]. */
    data class Usage(val used: Long, val limit: Long, val at: Long)

    /** Nach „Kontingent aufgebraucht“ so lange nicht anfragen, dann einmal nachsehen, ob es wieder frei ist. */
    const val HOLD_MS = 6 * 3_600_000L

    /** Stand bei DeepL höchstens so alt, sonst vor der nächsten Anfrage neu holen (kostet keine Zeichen). */
    const val REFRESH_MS = 3_600_000L

    /** Anteil des Kontingents, den Sender nicht anrühren (für Filme und Serien). */
    const val LIVE_RESERVE = 0.3

    private const val PREFS = "deepl_usage"

    /** Gezählte Zeichen höchstens so oft speichern (bei Sendern kommt jede Zeile einzeln). */
    private const val SAVE_EVERY_MS = 30_000L

    @Volatile private var prefs: android.content.SharedPreferences? = null

    /** Für welchen Schlüssel der Stand gilt (Prüfsumme, nie der Schlüssel selbst). */
    private var keyTag = ""
    private var holdUntil = 0L
    private var last: Usage? = null
    /** Seit [last] gesendete Zeichen (DeepL zählt sie schon, die Abfrage ist aber älter). */
    private var sinceLast = 0L
    private var month = ""
    private val counts = LinkedHashMap<Purpose, Long>()
    private var savedAt = 0L

    /** Beim Start der App: gemerkten Stand laden (Sperre gilt auch nach einem Neustart). */
    fun init(context: android.content.Context) {
        val p = context.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
        synchronized(this) {
            prefs = p
            keyTag = p.getString("key", "").orEmpty()
            holdUntil = p.getLong("hold", 0L)
            val at = p.getLong("usage_at", 0L)
            last = if (at > 0) Usage(p.getLong("used", 0L), p.getLong("limit", 0L), at) else null
            sinceLast = p.getLong("since", 0L)
            month = p.getString("month", "").orEmpty()
            counts.clear()
            Purpose.entries.forEach { purpose -> p.getLong("count_${purpose.name}", 0L).takeIf { it > 0 }?.let { counts[purpose] = it } }
        }
    }

    /** Nur für Tests: alles vergessen. */
    @Synchronized fun reset() {
        keyTag = ""
        holdUntil = 0L
        last = null
        sinceLast = 0L
        month = ""
        counts.clear()
        save()
    }

    /** Stand gehört zu [key]; ein anderer Schlüssel beginnt von vorn (ohne Sperre, ohne alten Verbrauch). */
    @Synchronized fun select(key: String) {
        val tag = tagOf(key)
        if (tag == keyTag) return
        keyTag = tag
        holdUntil = 0L
        last = null
        sinceLast = 0L
        save()
    }

    /** [chars] Zeichen wurden für [purpose] an DeepL geschickt (und übersetzt). */
    @Synchronized fun record(purpose: Purpose, chars: Long, now: Long = System.currentTimeMillis()) {
        if (chars <= 0) return
        rollMonth(now)
        counts[purpose] = (counts[purpose] ?: 0L) + chars
        sinceLast += chars
        // Nicht bei jeder Zeile schreiben: Viele ausstehende Schreibvorgänge lassen Android beim Verlassen des Players
        // warten (Hauptthread). Sperre und Stand von DeepL werden dagegen immer sofort gespeichert.
        if (now - savedAt >= SAVE_EVERY_MS) save(now)
    }

    /** DeepL meldet „Kontingent aufgebraucht“: eine Weile nicht mehr anfragen. */
    @Synchronized fun exhausted(now: Long = System.currentTimeMillis()) {
        holdUntil = now + HOLD_MS
        last?.let { if (it.limit > 0) last = it.copy(used = it.limit, at = now) }
        sinceLast = 0L
        save()
    }

    /** Antwort von /v2/usage: Stand übernehmen; ist wieder etwas frei, endet die Sperre sofort. */
    @Synchronized fun noteUsage(used: Long, limit: Long, now: Long = System.currentTimeMillis()) {
        last = Usage(used, limit, now)
        sinceLast = 0L
        holdUntil = if (limit > 0 && used >= limit) maxOf(holdUntil, now + HOLD_MS) else 0L
        save()
    }

    /** Kontingent gerade als leer gemerkt (bis [holdEnds]). */
    @Synchronized fun onHold(now: Long = System.currentTimeMillis()): Boolean =
        // Weiter weg als eine Sperre lang sein kann: Die Uhr ging damals vor, sonst käme DeepL erst an dem Tag wieder.
        now < holdUntil && holdUntil - now <= HOLD_MS

    /** Ende der Sperre (0 = keine). */
    @Synchronized fun holdEnds(): Long = holdUntil

    /** Gemerkter Stand, null = noch nie abgefragt. */
    @Synchronized fun lastUsage(): Usage? = last

    /** Stand bei DeepL ist älter als [REFRESH_MS] (oder unbekannt): vor der nächsten Anfrage nachsehen. */
    @Synchronized fun stale(now: Long = System.currentTimeMillis()): Boolean = last.let { it == null || now - it.at > REFRESH_MS || it.at > now + HOLD_MS }

    /** Geschätzt noch frei: letzter Stand minus seither Gesendetes; null = unbekannt (oder ohne Grenze). */
    @Synchronized fun remaining(): Long? = last?.takeIf { it.limit > 0 }?.let { (it.limit - it.used - sinceLast).coerceAtLeast(0L) }

    /** Darf [purpose] jetzt DeepL nehmen? Nicht bei leerem Kontingent; Sender nur über der Reserve für Filme. */
    @Synchronized fun allows(purpose: Purpose, now: Long = System.currentTimeMillis()): Boolean {
        if (onHold(now)) return false
        if (purpose != Purpose.LIVE) return true
        val limit = last?.limit?.takeIf { it > 0 } ?: return true
        val left = remaining() ?: return true
        return left > limit * LIVE_RESERVE
    }

    /** Für Sender gerade gesperrt, weil der Rest für Filme bleibt (nicht wegen leerem Kontingent). */
    @Synchronized fun liveReserved(now: Long = System.currentTimeMillis()): Boolean = !onHold(now) && !allows(Purpose.LIVE, now)

    /** Zeichen je Bereich im laufenden Monat. */
    @Synchronized fun counts(now: Long = System.currentTimeMillis()): Map<Purpose, Long> {
        rollMonth(now)
        return LinkedHashMap(counts)
    }

    /**
     * Eine Zeile für Kurzbericht und Einstellungen, z. B. „412.300 von 500.000 Zeichen verbraucht (Stand 04.12. 18:40) ·
     * seit 01.12. von DnA-TV: Filme/Serien 98.000, Sender 12.400“.
     */
    @Synchronized fun summary(now: Long = System.currentTimeMillis()): String {
        rollMonth(now)
        val number = NumberFormat.getIntegerInstance(Locale.GERMANY)
        val time = SimpleDateFormat("dd.MM. HH:mm", Locale.GERMANY)
        val parts = ArrayList<String>()
        last?.let { u ->
            parts += if (u.limit > 0) "${number.format(u.used)} von ${number.format(u.limit)} Zeichen verbraucht (Stand ${time.format(Date(u.at))})"
            else "${number.format(u.used)} Zeichen verbraucht (Stand ${time.format(Date(u.at))})"
        }
        if (onHold(now)) parts += "Kontingent leer – übersetzt wird auf dem Gerät, nächste Prüfung ${time.format(Date(holdUntil))}"
        else if (!allows(Purpose.LIVE, now)) parts += "Sender ohne DeepL (Rest bleibt für Filme)"
        parts += sent(now)
        return parts.joinToString(" · ")
    }

    /** Was DnA-TV in diesem Monat geschickt hat, z. B. „seit 01.12. gesendet: Filme/Serien 98.000, Sender 12.400“. */
    @Synchronized fun sent(now: Long = System.currentTimeMillis()): String {
        rollMonth(now)
        val number = NumberFormat.getIntegerInstance(Locale.GERMANY)
        val sent = Purpose.entries.mapNotNull { p -> counts[p]?.takeIf { it > 0 }?.let { "${p.label} ${number.format(it)}" } }
        return if (sent.isEmpty()) "seit ${monthStart(now)} nichts gesendet" else "seit ${monthStart(now)} gesendet: ${sent.joinToString(", ")}"
    }

    private fun rollMonth(now: Long) {
        val current = SimpleDateFormat("yyyy-MM", Locale.ROOT).format(Date(now))
        if (current == month) return
        month = current
        counts.clear()
        save()
    }

    private fun monthStart(now: Long): String {
        val calendar = Calendar.getInstance().apply { timeInMillis = now }
        return String.format(Locale.GERMANY, "01.%02d.", calendar.get(Calendar.MONTH) + 1)
    }

    private fun tagOf(key: String): String = Integer.toHexString(key.trim().hashCode())

    private fun save(now: Long = System.currentTimeMillis()) {
        savedAt = now
        val p = prefs ?: return
        val editor = p.edit()
            .putString("key", keyTag)
            .putLong("hold", holdUntil)
            .putLong("since", sinceLast)
            .putString("month", month)
        val u = last
        if (u != null) editor.putLong("used", u.used).putLong("limit", u.limit).putLong("usage_at", u.at)
        else editor.remove("used").remove("limit").remove("usage_at")
        Purpose.entries.forEach { purpose -> editor.putLong("count_${purpose.name}", counts[purpose] ?: 0L) }
        editor.apply()
    }
}
