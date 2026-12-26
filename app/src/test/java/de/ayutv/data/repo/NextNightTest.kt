package de.ayutv.data.repo

import org.junit.Assert.assertEquals
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Untertitel vorbereiten: jede Nacht zur selben Zeit, egal wann (oder ob) es zuletzt lief. */
class NextNightTest {
    private val zone = TimeZone.getTimeZone("Europe/Berlin")
    private val format = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.GERMANY).apply { timeZone = zone }

    private fun next(now: String): String = format.format(Date(PretranslateWorker.nextNight(Calendar.getInstance(zone).apply { time = format.parse(now)!! })))

    @Test fun alwaysHalfPastTwo() {
        assertEquals("vor der Zeit", "26.12.2026 02:30", next("26.12.2026 01:10"))
        assertEquals("gerade fertig geworden", "27.12.2026 02:30", next("26.12.2026 05:40"))
        assertEquals("abends nachgeholt, weil der Stick nachts aus war", "27.12.2026 02:30", next("26.12.2026 20:15"))
        assertEquals("genau jetzt: erst morgen wieder", "27.12.2026 02:30", next("26.12.2026 02:30"))
        assertEquals("Jahreswechsel", "01.01.2027 02:30", next("31.12.2026 23:59"))
    }

    /** Sommerzeit: 2:30 Uhr gibt es in dieser Nacht nicht, dann eben eine Stunde später – aber nur dieses eine Mal. */
    @Test fun theNightTheClockChanges() {
        assertEquals("28.03.2027 03:30", next("27.03.2027 12:00"))
        assertEquals("29.03.2027 02:30", next("28.03.2027 03:40"))
        assertEquals("Winterzeit", "31.10.2027 02:30", next("30.10.2027 12:00"))
    }
}
