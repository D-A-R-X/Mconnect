package com.manjugroups.m_connect.ui.hr

import java.util.Calendar
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone
import org.junit.Assert.*
import org.junit.Test

class LeaveApplicationDatesTest {
    private fun dates(zone: String = "Asia/Kolkata", locale: Locale = Locale.US) =
        LeaveApplicationDates(TimeZone.getTimeZone(zone), locale)

    private fun pick(dates: LeaveApplicationDates, year: Int, month: Int, day: Int): Long =
        dates.calendar(0).apply {
            clear()
            set(year, month - 1, day)
            dates.clearTime(this)
        }.timeInMillis

    private fun utc(year: Int, month: Int, day: Int, hour: Int, minute: Int = 0): Long =
        GregorianCalendar(TimeZone.getTimeZone("UTC"), Locale.US).apply {
            clear(); set(year, month - 1, day, hour, minute)
        }.timeInMillis

    @Test fun arabicPickerStillSendsAsciiGregorianDay() {
        val dates = dates(locale = Locale("ar", "EG"))
        assertEquals("2026-11-28", dates.wireDay(pick(dates, 2026, 11, 28)))
        assertTrue(dates.wireDay(pick(dates, 2026, 11, 28)).matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")))
    }

    @Test fun thaiDisplayedYearMapsToGregorianWithoutChangingSelectedDay() {
        val dates = dates(locale = Locale("th", "TH"))
        val selected = pick(dates, 2569, 11, 28)
        assertEquals(2569, dates.calendar(selected).get(Calendar.YEAR))
        assertEquals("2026-11-28", dates.wireDay(selected))
        assertEquals(selected, dates.parseWireDay("2026-11-28"))
    }

    @Test fun tokyoPickerMidnightMustNotBecomePreviousIstDay() {
        val dates = dates("Asia/Tokyo")
        val selected = pick(dates, 2026, 11, 29)
        assertEquals("2026-11-29", dates.wireDay(selected))
        assertEquals("2026-11-28", dates.todayIst(selected))
    }

    @Test fun deviceBehindIstUsesServerTodayForSelectableCellAndMinimum() {
        val dates = dates("America/New_York")
        val now = utc(2026, 11, 27, 20)
        assertEquals("2026-11-28", dates.todayIst(now))
        assertTrue(dates.isPastDay(pick(dates, 2026, 11, 27), now))
        assertFalse(dates.isPastDay(pick(dates, 2026, 11, 28), now))
        assertEquals("2026-11-28", dates.wireDay(dates.startOfToday(now)))
        assertTrue(dates.isToday(pick(dates, 2026, 11, 28), now))
    }

    @Test fun deviceAheadOfIstDoesNotDisableServerToday() {
        val dates = dates("Asia/Tokyo")
        val now = utc(2026, 11, 27, 17)
        assertEquals("2026-11-27", dates.todayIst(now))
        assertFalse(dates.isPastDay(pick(dates, 2026, 11, 27), now))
        assertEquals("2026-11-27", dates.wireDay(dates.startOfToday(now)))
    }

    @Test fun istMidnightAndYearBoundaryAreExact() {
        val dates = dates("Pacific/Auckland")
        val boundary = utc(2026, 12, 31, 18, 30)
        assertEquals("2026-12-31", dates.todayIst(boundary - 1))
        assertEquals("2027-01-01", dates.todayIst(boundary))
        assertTrue(dates.isPastDay(pick(dates, 2026, 12, 31), boundary))
        assertFalse(dates.isPastDay(pick(dates, 2027, 1, 1), boundary))
    }

    @Test fun strictCreditDateParserNeverRollsInvalidOrLocalizedInput() {
        val dates = dates("Asia/Tokyo", Locale("th", "TH"))
        for (invalid in listOf("2026-02-30", "2026-1-02", "2026-11-28extra", "٢٠٢٦-١١-٢٨", "", "0000-01-01")) {
            assertNull(invalid, dates.parseWireDay(invalid))
        }
        val parsed = dates.parseWireDay("2026-11-28")!!
        assertEquals("2026-11-28", dates.wireDay(parsed))
        assertEquals(2569, dates.calendar(parsed).get(Calendar.YEAR))
    }

    @Test fun validMidnightGapResolvesWithinSelectedCalendarDay() {
        val dates = dates("America/Santiago")
        val parsed = dates.parseWireDay("2026-09-06")!!
        assertEquals("2026-09-06", dates.wireDay(parsed))
        assertEquals("2026-09-06", dates.wireDay(dates.startOfToday(utc(2026, 9, 6, 12))))
        assertFalse(dates.isPastDay(parsed, utc(2026, 9, 6, 12)))
    }

    @Test fun actualCalendarClearAndMonthNavigationPreserveDateCells() {
        val dates = dates("America/New_York")
        val calendar = dates.calendar(pick(dates, 2026, 10, 31))
        calendar.set(Calendar.DAY_OF_MONTH, 1)
        calendar.add(Calendar.MONTH, 1)
        dates.clearTime(calendar)
        assertEquals("2026-11-01", dates.wireDay(calendar.timeInMillis))
        calendar.add(Calendar.DAY_OF_MONTH, 1) // DST ends, but calendar-day selection is still one day.
        dates.clearTime(calendar)
        assertEquals("2026-11-02", dates.wireDay(calendar.timeInMillis))
        assertEquals(0, calendar.get(Calendar.HOUR_OF_DAY))
        assertEquals(0, calendar.get(Calendar.MILLISECOND))
    }

    @Test fun fullAndHalfDayRangesUseSameProductionMappingAsForm() {
        val dates = dates("Asia/Tokyo")
        val from = pick(dates, 2026, 11, 28)
        val to = pick(dates, 2026, 11, 30)
        assertEquals(LeaveApplicationDates.WireRange("2026-11-28", "2026-11-30"), dates.wireRange(from, to, false))
        assertEquals(LeaveApplicationDates.WireRange("2026-11-28", "2026-11-28"), dates.wireRange(from, to, true))
        assertTrue(dates.sameDay(from, from + 60_000))
        assertFalse(dates.sameDay(from, to))
    }

    @Test fun reversedRangeRemainsARefusal() {
        val dates = dates()
        try {
            dates.wireRange(pick(dates, 2026, 11, 30), pick(dates, 2026, 11, 28), false)
            fail("Must reject reversed range")
        } catch (_: IllegalArgumentException) { }
    }
}
