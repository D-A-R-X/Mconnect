package com.manjugroups.m_connect.ui.hr

import com.manjugroups.m_connect.network.ApiService
import com.manjugroups.m_connect.network.DaySessionsResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.security.MessageDigest
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/** Read-only detail for an already authorized attendance row; never infer its owner. */
internal object AttendancePunchLogRead {
    data class Target internal constructor(val staffId: String, val date: String)

    fun target(staffId: String?, date: String?): Target? {
        if (staffId == null || !staffId.matches(Regex("[A-Za-z0-9:_-]{1,256}"))) return null
        if (date == null || !date.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}"))) return null
        val format = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            isLenient = false
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val position = ParsePosition(0)
        if (format.parse(date, position) == null || position.index != date.length) return null
        return Target(staffId, date)
    }

    // A sheet can be restored by FragmentManager. Store only a one-way stamp,
    // never the bearer, and reject a restored sheet from a different session.
    fun viewerStamp(staffId: String?, token: String?, backend: String): String? {
        if (staffId.isNullOrBlank() || token.isNullOrBlank()) return null
        val value = listOf(staffId, token, backend).joinToString("") { "${it.length}:$it" }
        return MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    suspend fun load(api: ApiService, bearer: String, target: Target, isCurrent: () -> Boolean): DaySessionsResponse =
        read(target, isCurrent) { api.getDaySessions(bearer, it.date, it.staffId) }

    internal suspend fun read(target: Target, isCurrent: () -> Boolean,
                              fetch: suspend (Target) -> DaySessionsResponse): DaySessionsResponse {
        currentCoroutineContext().ensureActive()
        if (!isCurrent()) throw CancellationException("Attendance selection changed")
        val response = fetch(target)
        currentCoroutineContext().ensureActive()
        if (!isCurrent()) throw CancellationException("Attendance selection changed")
        if (!response.success) throw IOException("Unable to load punch logs. Please try again.")
        return response
    }
}
