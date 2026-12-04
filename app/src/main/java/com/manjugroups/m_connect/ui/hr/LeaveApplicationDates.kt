package com.manjugroups.m_connect.ui.hr

import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone

/** A picker value represents its displayed calendar day, not an instant to convert to IST. */
internal class LeaveApplicationDates(
    pickerZone: TimeZone = TimeZone.getDefault(),
    private val pickerLocale: Locale = Locale.getDefault(),
) {
    private val zone = pickerZone.clone() as TimeZone

    fun calendar(millis: Long = System.currentTimeMillis()): Calendar =
        Calendar.getInstance(zone, pickerLocale).apply { timeInMillis = millis }

    fun clearTime(calendar: Calendar) {
        calendar.set(Calendar.HOUR_OF_DAY, 0)
        calendar.set(Calendar.MINUTE, 0)
        calendar.set(Calendar.SECOND, 0)
        calendar.set(Calendar.MILLISECOND, 0)
    }

    fun displayFormatter(pattern: String) = SimpleDateFormat(pattern, pickerLocale).apply {
        timeZone = zone
    }

    private fun wireFormatter(timeZone: TimeZone) = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
        calendar = GregorianCalendar(timeZone, Locale.US)
        isLenient = false
    }

    fun wireDay(millis: Long): String = wireFormatter(zone).format(millis)

    fun parseWireDay(day: String): Long? {
        if (!day.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}"))) return null
        val position = ParsePosition(0)
        // A valid local day can start after 00:00 during a DST transition.
        // Normalize that time only; the exact day round-trip still rejects
        // calendar overflow, year zero and any skipped local calendar day.
        val parsed = wireFormatter(zone).apply { isLenient = true }.parse(day, position) ?: return null
        return parsed.time.takeIf { position.index == day.length && wireDay(it) == day }
    }

    fun todayIst(now: Long = System.currentTimeMillis()): String =
        wireFormatter(TimeZone.getTimeZone("Asia/Kolkata")).format(now)

    fun startOfToday(now: Long = System.currentTimeMillis()): Long =
        checkNotNull(parseWireDay(todayIst(now)))

    fun isPastDay(millis: Long, now: Long = System.currentTimeMillis()) = wireDay(millis) < todayIst(now)
    fun isToday(millis: Long, now: Long = System.currentTimeMillis()) = wireDay(millis) == todayIst(now)
    fun sameDay(first: Long, second: Long) = wireDay(first) == wireDay(second)

    data class WireRange(val fromDate: String, val toDate: String)

    fun wireRange(from: Long, to: Long, isHalfDay: Boolean): WireRange {
        val first = wireDay(from)
        val last = wireDay(to)
        require(last >= first) { "To date must be on or after from date" }
        return WireRange(first, if (isHalfDay) first else last)
    }
}
