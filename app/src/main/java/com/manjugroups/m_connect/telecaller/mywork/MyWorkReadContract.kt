package com.manjugroups.m_connect.telecaller.mywork

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import java.time.LocalDate

/** Safe presentation of API failures; never displays raw server/customer diagnostics. */
class MyWorkReadFailure(val kind: Kind, val retryAtMs: Long? = null) : Exception(when (kind) {
    Kind.AUTHENTICATION -> "Couldn't verify My Work access. Please refresh."
    Kind.FORBIDDEN -> "My Work isn't available for your account. Contact your administrator."
    Kind.RATE_LIMITED -> "Too many requests. Please wait before trying again."
    Kind.UNAVAILABLE -> "My Work is temporarily unavailable. Please try again."
}) {
    enum class Kind { AUTHENTICATION, FORBIDDEN, RATE_LIMITED, UNAVAILABLE }
    companion object {
        fun from(status: Int?, code: String?, message: String?, retryAfter: String?, nowMs: Long): MyWorkReadFailure {
            val knownCode = code?.uppercase(java.util.Locale.ROOT)
            val legacy = message?.trim()?.lowercase(java.util.Locale.ROOT)
            val kind = when {
                status == 401 || knownCode == "UNAUTHORIZED" || legacy == "unauthorized" -> Kind.AUTHENTICATION
                status == 403 || knownCode == "FORBIDDEN" || legacy == "forbidden" || legacy?.startsWith("forbidden:") == true -> Kind.FORBIDDEN
                status == 429 || knownCode == "RATE_LIMITED" || legacy == "rate limit exceeded" -> Kind.RATE_LIMITED
                else -> Kind.UNAVAILABLE
            }
            val value = retryAfter?.trim()
            val seconds = value?.toLongOrNull()?.takeIf { it >= 0 }
            val retryAt = if (seconds != null) {
                try { Math.addExact(nowMs, Math.multiplyExact(seconds, 1000L)) } catch (_: ArithmeticException) { Long.MAX_VALUE }
            } else if (value != null) {
                runCatching { java.time.ZonedDateTime.parse(value, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }.getOrNull()
            } else null
            return MyWorkReadFailure(kind, retryAt?.coerceAtLeast(nowMs))
        }
    }
}

/** MMS registered read arguments. Viewer identity always comes from the server JWT. */
data class MyWorkReadQuery(
    val startDayKey: String,
    val endDayKey: String,
    val stage: String = "yet_to_call",
    val queue: String = "all",
) {
    init {
        require(startDayKey.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")))
        require(endDayKey.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")))
        val start = runCatching { LocalDate.parse(startDayKey) }.getOrNull()
        val end = runCatching { LocalDate.parse(endDayKey) }.getOrNull()
        require(start != null && end != null && !start.isAfter(end))
        require(java.time.temporal.ChronoUnit.DAYS.between(start, end) < 92)
        require(stage in setOf("yet_to_call", "ai_processing", "outcome_pending", "completed"))
        require(queue in setOf("all", "facebook", "first_contact", "followup", "abandoned", "mobile_missed", "call_review"))
    }

    fun mission(page: Int, nowMs: Long): Map<String, Any> {
        require(page > 0 && nowMs >= 0)
        return mapOf("startDayKey" to startDayKey, "endDayKey" to endDayKey,
            "stage" to stage, "queueFilter" to queue, "page" to page, "pageSize" to 30,
            "now" to nowMs, "includeCounts" to true, "includeStaffOptions" to false)
    }

    fun summary(): Map<String, Any> = mapOf("startDayKey" to startDayKey, "endDayKey" to endDayKey)
}

/** Correlation IDs are distinct; no display name/phone is used as an ownership ID. */
data class MyWorkReadItem(
    val id: String,
    val clientName: String?,
    val title: String?,
    val workState: String?,
    val leadId: String?,
    val coreLeadId: String?,
    val workItemId: String?,
    val callId: String?,
    val coreCallId: String?,
    val callEntryId: String?,
    val coreCallEntryId: String?,
    val followupId: String?,
    val coreFollowupId: String?,
)

data class MyWorkReadPage(
    val items: List<MyWorkReadItem>,
    val page: Int,
    val pageSize: Int,
    val totalItems: Int,
    val totalPages: Int,
    val sourceComplete: Boolean,
    val stageCounts: Map<String, Int>?,
    val itemsCapped: Boolean,
    val projectionPending: Boolean,
    val rollupRefreshing: Boolean,
)

data class MyWorkReadSummary(val pending: Int, val completed: Int, val total: Int,
    val toCall: Int, val aiReview: Int, val outcomePending: Int, val ready: Boolean, val capped: Boolean)

/** Reject malformed required data instead of painting a misleading empty/zero result. */
object MyWorkReadContract {
    /** Menu visibility only. Core remains the authority for every read and resolved scope. */
    fun canOpen(effectiveAdmin: Boolean, permissions: Set<String>): Boolean =
        effectiveAdmin || "telecaller.externalLeads.viewOwn" in permissions
    private fun text(obj: JsonObject, name: String): String? {
        val value = obj.get(name) ?: return null
        if (value.isJsonNull) return null
        require(value.isJsonPrimitive && value.asJsonPrimitive.isString) { "My Work data is unavailable" }
        return value.asString
    }

    private fun number(obj: JsonObject, name: String): Int {
        val value = obj.get(name)
        require(value != null && value.isJsonPrimitive && value.asJsonPrimitive.isNumber) { "My Work data is unavailable" }
        val decimal = value.asBigDecimal
        return try { decimal.intValueExact().also { require(it >= 0) } }
        catch (e: ArithmeticException) { throw IllegalArgumentException("My Work data is unavailable", e) }
    }

    private fun flag(obj: JsonObject, name: String): Boolean {
        val value = obj.get(name)
        require(value != null && value.isJsonPrimitive && value.asJsonPrimitive.isBoolean) { "My Work data is unavailable" }
        return value.asBoolean
    }

    fun search(payload: JsonElement): List<MyWorkReadItem> {
        require(payload.isJsonArray) { "My Work data is unavailable" }
        return payload.asJsonArray.map { row ->
            require(row.isJsonObject) { "My Work data is unavailable" }
            val obj = row.asJsonObject
            val id = text(obj, "id")
            require(!id.isNullOrBlank()) { "My Work data is unavailable" }
            MyWorkReadItem(id, text(obj, "clientName"), text(obj, "title"), text(obj, "workState"),
                text(obj, "leadId"), text(obj, "coreLeadId"), text(obj, "workItemId"),
                text(obj, "callId"), text(obj, "coreCallId"), text(obj, "callEntryId"),
                text(obj, "coreCallEntryId"), text(obj, "followupId"), text(obj, "coreFollowupId"))
        }
    }

    fun page(payload: JsonElement): MyWorkReadPage {
        require(payload.isJsonObject) { "My Work data is unavailable" }
        val obj = payload.asJsonObject
        val page = number(obj, "page")
        val size = number(obj, "pageSize")
        require(page >= 1 && size in 1..30)
        val counts = if (flag(obj, "countsAvailable")) {
            val raw = obj.get("stageCounts")
            require(raw?.isJsonObject == true) { "My Work counts are unavailable" }
            listOf("yet_to_call", "ai_processing", "outcome_pending", "completed")
                .associateWith { number(raw!!.asJsonObject, it) }
        } else null
        val rows = obj.get("items")
        require(rows != null) { "My Work data is unavailable" }
        return MyWorkReadPage(search(rows), page, size, number(obj, "totalItems"),
            number(obj, "totalPages"), flag(obj, "sourceComplete"), counts,
            flag(obj, "itemsCapped"), flag(obj, "projectionPending"), flag(obj, "rollupRefreshing"))
    }

    fun summary(payload: JsonElement): MyWorkReadSummary {
        require(payload.isJsonObject) { "My Work summary is unavailable" }
        val obj = payload.asJsonObject
        return MyWorkReadSummary(number(obj, "pending"), number(obj, "completed"), number(obj, "total"),
            number(obj, "toCall"), number(obj, "aiReview"), number(obj, "outcomePending"),
            flag(obj, "ready"), flag(obj, "capped"))
    }
}
