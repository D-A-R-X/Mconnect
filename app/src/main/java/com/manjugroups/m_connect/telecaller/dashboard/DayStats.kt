package com.manjugroups.m_connect.telecaller.dashboard

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.manjugroups.m_connect.telecaller.mywork.MissionParser

/**
 * AX-243: the telecaller's day from core dashboard/overview (own scope,
 * today IST), as the web Telecaller dashboard header shows it.
 */
data class DayStats(
    val calls: Int,
    val answered: Int,
    val missed: Int,
    val outbound: Int,
    val inbound: Int,
    val followupsDueToday: Int,
    val followupsOverdue: Int,
    val followupsDoneToday: Int,
) {
    /** Answer rate in %, or null with no calls. */
    val answerRate: Int? get() = if (calls > 0) Math.round(answered * 100f / calls) else null
}

object DayStatsParser {
    fun request(dayKey: String): Map<String, Any?> = mapOf("date" to dayKey, "scope" to "own", "includeUniqueCallDirections" to false)

    fun parse(element: JsonElement?): DayStats? {
        val o = element?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        val calls = obj(o, "calls")
        val byStatus = calls?.let { obj(it, "byStatus") }
        val f = obj(o, "followups")
        if (calls == null && f == null) return null
        fun n(src: JsonObject?, key: String) = src?.let { MissionParser.int(it, key) } ?: 0
        return DayStats(
            calls = n(calls, "total"),
            answered = n(calls, "answered"),
            missed = n(calls, "abandoned") + n(calls, "noAnswer") + n(byStatus, "mobileMissed"),
            outbound = n(calls, "outbound"),
            inbound = n(calls, "inbound"),
            followupsDueToday = n(f, "todayPending"),
            followupsOverdue = n(f, "pendingOverdue"),
            followupsDoneToday = n(f, "completedToday") + n(f, "actionTakenToday"),
        )
    }

    private fun obj(o: JsonObject, key: String): JsonObject? = o.get(key)?.takeIf { it.isJsonObject }?.asJsonObject
}
