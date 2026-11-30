package com.manjugroups.m_connect.telecaller.mywork

import androidx.annotation.Keep
import com.google.gson.annotations.SerializedName
import com.google.gson.annotations.JsonAdapter

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject

/**
 * AX-235: My Work, the telecaller's queue, read from telecaller-core
 * `mywork/getMyMission` / `mywork/searchMyMission` exactly as the web My Work
 * page reads it (web features/telecaller/workspace/my-work-page.tsx).
 */

/** The four stage tabs. [wire] is core's `stage`. */
enum class WorkStage(val wire: String, val label: String, val workState: String) {
    TO_CALL("yet_to_call", "To call", "call_due"),
    AI_REVIEW("ai_processing", "AI review", "ai_processing"),
    OUTCOME("outcome_pending", "Outcome", "outcome_pending"),
    COMPLETED("completed", "Completed", "completed");

    companion object {
        fun fromWire(value: String?): WorkStage? = entries.firstOrNull { it.wire == value }
    }
}

/** Work type filter. [wire] is core's `queueFilter`. */
enum class WorkQueue(val wire: String, val label: String) {
    ALL("all", "All work"),
    FOLLOWUP("followup", "Follow-ups"),
    FIRST_CONTACT("first_contact", "Facebook new leads"),
    FACEBOOK("facebook", "All Facebook leads"),
    ABANDONED("abandoned", "Abandoned calls"),
    MOBILE_MISSED("mobile_missed", "Mobile missed calls"),
    CALL_REVIEW("call_review", "Call reviews");

    companion object {
        fun fromWire(value: String?): WorkQueue? = entries.firstOrNull { it.wire == value }
    }
}

/** Order. Core defaults to `desc` when missing, so it is always sent. */
enum class WorkSort(val wire: String, val label: String) {
    ROUND("round", "Round-robin order"),
    NEWEST("desc", "Newest call first"),
    OLDEST("asc", "Oldest call first"),
}

enum class WorkDatePreset(val label: String) { TODAY("Today"), YESTERDAY("Yesterday"), LAST_7_DAYS("Last 7 days"), CUSTOM("Custom") }

/** Lead status filter values (MMS web my-work-page.tsx queueStatusOptions). */
val WORK_LEAD_STATUSES: List<Pair<String, String>> = listOf(
    "all" to "All lead statuses",
    "pending" to "Pending",
    "hot" to "Hot",
    "warm" to "Warm",
    "cold" to "Cold",
    "follow_up" to "Follow-up",
    "not_interested" to "Not Interested",
    "no_response" to "No Response",
    "abandoned" to "Abandoned",
    "complaint" to "Complaint",
    "job_enquiry" to "Job Enquiry",
    "sv_fixed" to "SV Fixed",
    "cp_fixed" to "CP Fixed",
    "booking" to "Booking",
    "trash" to "Trash / Invalid",
)

/** The MMS web My Work page has no organisation-type or saved-outcome filter; the sheet hides both. */
const val MMS_SHOW_ORG_TYPE_FILTER = false
const val MMS_SHOW_OUTCOME_FILTER = false

/** Saved-outcome filter on the Completed tab (web OUTCOME_FILTER_OPTIONS for Aivida). */
val WORK_OUTCOMES: List<Pair<String, String>> = listOf(
    "all" to "All outcomes",
    "follow_up" to "Follow-up / Online meet",
    "client_place_visit" to "Field visit",
    "not_interested" to "Not interested",
    "complaint" to "Complaint",
    "support" to "Support",
    "other_topic" to "Other topic",
    "job_enquiry" to "Job enquiry",
    "invalid_lead" to "Invalid lead",
    "trash" to "Trash",
    "no_response" to "No response",
    "other" to "Other",
    "none" to "No outcome saved",
)

/**
 * AX-276: Organization-type filter values (core `organizationType`). The codes
 * are core's built-in list (telecaller-core internal/mywork/orgtype.go) with
 * the web labels (lib/client-types.ts CLIENT_TYPE_LABELS), in the order of
 * the web's DEFAULT_AIVIDA_ORGANIZATION_TYPE_OPTIONS. "all" sends nothing;
 * "other" is the web's "Others" (untyped / unknown / cards without a lead).
 * Only codes go to core: an unknown value is a core error.
 */
const val WORK_ORG_TYPE_ALL = "all"
const val WORK_ORG_TYPE_OTHER = "other"
val WORK_ORG_TYPES: List<Pair<String, String>> = listOf(
    WORK_ORG_TYPE_ALL to "All organization types",
    "hospital" to "Hospital",
    "clinic" to "Clinic",
    "pharmacy" to "Pharmacy / Medical store",
    "lab" to "Lab",
    "diagnostic_center" to "Diagnostic centre",
    "gym" to "Gym",
    "wellness_center" to "Wellness centre",
    "nursing_home" to "Nursing home",
    "physiotherapy" to "Physiotherapy",
    "dental_clinic" to "Dental clinic",
    "ayush" to "AYUSH",
    "individual_doctor" to "Individual doctor",
    "corporate" to "Corporate",
    "ybe" to "YBE",
    WORK_ORG_TYPE_OTHER to "Others",
)

/** One telecaller the viewer may look at (core MissionStaffOption). */
data class WorkStaffOption(
    val staffId: String,
    val name: String,
    val employeeId: String? = null,
    val designation: String? = null,
) {
    /** "EMP01 · Senior telecaller", or null when neither is known. */
    val sublabel: String?
        get() = listOfNotNull(employeeId?.takeIf { it.isNotBlank() }, designation?.takeIf { it.isNotBlank() })
            .joinToString(" · ").takeIf { it.isNotEmpty() }
}

/** `mywork/getMyMissionStaffDirectory`: who the viewer may pick (server-scoped). */
data class WorkStaffDirectory(
    val scope: String = "own",
    val canViewTeam: Boolean = false,
    val staffOptions: List<WorkStaffOption> = emptyList(),
)

@Keep
data class WorkOrgOption(@field:JsonAdapter(StrictWorkStringAdapter::class) @field:SerializedName("value") val value: String, @field:JsonAdapter(StrictWorkStringAdapter::class) @field:SerializedName("label") val label: String, @field:JsonAdapter(StrictWorkStringAdapter::class) @field:SerializedName("sublabel") val sublabel: String? = null)
@Keep
data class WorkFilterOptions(@field:SerializedName("organizationTypes") val organizationTypes: List<WorkOrgOption>? = null)
@Keep
data class WorkFilterOptionsResponse(@field:JsonAdapter(StrictWorkBooleanAdapter::class) @field:SerializedName("success") val success: Boolean, @field:SerializedName("data") val data: WorkFilterOptions? = null)

object WorkOrgCatalog {
    fun responseItems(response: WorkFilterOptionsResponse): List<WorkOrgOption> {
        val items = response.data?.organizationTypes
        if (!response.success || items == null || items.none { it.value == WORK_ORG_TYPE_ALL } ||
            items.any { it.label.isNullOrBlank() || (it.value != WORK_ORG_TYPE_ALL && MyWorkFormat.orgTypeParam(it.value) == null) }) {
            throw java.io.IOException("Organization types are unavailable")
        }
        return items
    }
    fun items(options: List<WorkOrgOption>, selected: String?, selectedLabel: String?): List<WorkOrgOption> {
        val valid = options.filter { it.value == WORK_ORG_TYPE_ALL || MyWorkFormat.orgTypeParam(it.value) != null }.distinctBy { it.value }
        val remembered = MyWorkFormat.orgTypeParam(selected)
        return if (remembered != null && valid.none { it.value == remembered }) {
            valid + WorkOrgOption(remembered, selectedLabel ?: MyWorkFormat.orgTypeLabel(remembered) ?: remembered)
        } else valid
    }
}

/** Everything the queue is filtered by. Defaults = the web's Reset. */
data class WorkFilters(
    val stage: WorkStage = WorkStage.TO_CALL,
    val queue: WorkQueue = WorkQueue.ALL,
    val datePreset: WorkDatePreset = WorkDatePreset.TODAY,
    /** IST `YYYY-MM-DD`; only read for [WorkDatePreset.CUSTOM]. */
    val customStart: String? = null,
    val customEnd: String? = null,
    val sort: WorkSort = WorkSort.ROUND,
    val leadStatus: String = "all",
    /** Completed tab only. */
    val outcome: String = "all",
    /**
     * AX-276: one telecaller's queue (core `selectedStaffId`); null = "All
     * telecallers" (param omitted). Core ignores an id outside the viewer's
     * scope and answers `selectionAdjusted`, so nothing is filtered here.
     */
    val selectedStaffId: String? = null,
    /** Display name for [selectedStaffId] (chips / picker label only). */
    val selectedStaffName: String? = null,
    /** AX-276: a [WORK_ORG_TYPES] code (core `organizationType`); null = all (omitted). */
    val organizationType: String? = null,
    val organizationTypeLabel: String? = null,
) {
    /** How many sheet filters differ from the defaults (stage/queue have their own controls). */
    val activeSheetFilters: Int
        get() = listOf(
            datePreset != WorkDatePreset.TODAY,
            sort != WorkSort.ROUND,
            leadStatus != "all",
            stage == WorkStage.COMPLETED && outcome != "all",
            selectedStaffId != null,
            organizationType != null,
        ).count { it }
}

/** One My Work row (core compat MissionItem). Only `id`, `kind`, `title` are guaranteed. */
data class MissionItem(
    val id: String,
    val kind: String,
    val status: String = "pending",
    val workState: String = "call_due",
    val title: String = "",
    val subtitle: String? = null,
    val clientName: String? = null,
    val organizationName: String? = null,
    val leadCode: String? = null,
    val leadSource: String? = null,
    val agentName: String? = null,
    val assignedToStaffId: String? = null,
    val callAt: Long? = null,
    val callDirection: String? = null,
    val missingDetails: List<String> = emptyList(),
    val agentScore: Double? = null,
    val aiSuggestedOutcome: String? = null,
    val aiConfidence: Double? = null,
    val outcomeResult: String? = null,
    val leadStatus: String? = null,
    val customerStageLabel: String? = null,
    val leadId: String? = null,
    val coreLeadId: String? = null,
    val workItemId: String? = null,
    val phone: String? = null,
    val followupId: String? = null,
    val coreFollowupId: String? = null,
    val callId: String? = null,
    val coreCallId: String? = null,
    val callEntryId: String? = null,
    val coreCallEntryId: String? = null,
    val reviewStatus: String? = null,
    val callStatus: String? = null,
    val priority: String? = null,
    val dueAt: Long? = null,
    val queueEnteredAt: Long? = null,
    val urgent: Boolean = false,
    val urgencyReason: String? = null,
    val completedAt: Long? = null,
    val repeatCount: Int? = null,
    val reassignedAt: Long? = null,
    val isAutomaticRetry: Boolean = false,
    val completionType: String? = null,
    val lastAttemptResult: String? = null,
    val lastAttemptAt: Long? = null,
    val autoRetryFollowupId: String? = null,
    val autoRetryDueAt: Long? = null,
)

/** One `getMyMission` page with its counters. */
data class MissionPage(
    val items: List<MissionItem> = emptyList(),
    val totalItems: Int = 0,
    val totalPages: Int = 0,
    val page: Int = 1,
    val goal: Int = 0,
    val completed: Int = 0,
    val pending: Int = 0,
    val progressPercent: Int = 0,
    val urgentCount: Int = 0,
    val stageCounts: Map<String, Int> = emptyMap(),
    val queueCounts: Map<String, Int> = emptyMap(),
    val queueStageCounts: Map<String, Map<String, Int>> = emptyMap(),
    val summaryCounts: Map<String, Int> = emptyMap(),
    val outcomeCounts: Map<String, Int> = emptyMap(),
    val scope: String = "own",
    val canViewTeam: Boolean = false,
    /** AX-276: core ignored an out-of-scope `selectedStaffId` (the reply is the default scope). */
    val selectionAdjusted: Boolean = false,
    /** Only filled when `includeStaffOptions` is sent (the app sends false); a fallback for the picker. */
    val staffOptions: List<WorkStaffOption> = emptyList(),
) {
    fun stageCount(stage: WorkStage): Int = stageCounts[stage.wire] ?: 0
    fun queueCount(queue: WorkQueue): Int = queueCounts[queue.wire] ?: 0
}

/**
 * Field-by-field reader (never Gson reflection), so one odd field costs only
 * that field and never the whole list (see the Gson parse traps note).
 */
object MissionParser {

    fun page(element: JsonElement?): MissionPage? {
        val o = element?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        return MissionPage(
            items = items(o.get("items")),
            totalItems = int(o, "totalItems") ?: 0,
            totalPages = int(o, "totalPages") ?: 0,
            page = int(o, "page") ?: 1,
            goal = int(o, "goal") ?: 0,
            completed = int(o, "completed") ?: 0,
            pending = int(o, "pending") ?: 0,
            progressPercent = int(o, "progressPercent") ?: 0,
            urgentCount = int(o, "urgentCount") ?: 0,
            stageCounts = counts(o.get("stageCounts")),
            queueCounts = counts(o.get("queueCounts")),
            queueStageCounts = o.get("queueStageCounts")?.takeIf { it.isJsonObject }?.asJsonObject
                ?.entrySet()?.associate { (k, v) -> k to counts(v) }.orEmpty(),
            summaryCounts = counts(o.get("summaryCounts")),
            outcomeCounts = counts(o.get("outcomeCounts")),
            scope = str(o, "scope") ?: "own",
            canViewTeam = bool(o, "canViewTeam") ?: false,
            selectionAdjusted = bool(o, "selectionAdjusted") ?: false,
            staffOptions = staffOptions(o.get("staffOptions")),
        )
    }

    /** AX-276: `getMyMissionStaffDirectory` reply. */
    fun staffDirectory(element: JsonElement?): WorkStaffDirectory? {
        val o = element?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        return WorkStaffDirectory(
            scope = str(o, "scope") ?: "own",
            canViewTeam = bool(o, "canViewTeam") ?: false,
            staffOptions = staffOptions(o.get("staffOptions")),
        )
    }

    /** `[{staffId, name, employeeId?, designation?}]`; rows without an id are dropped. */
    fun staffOptions(element: JsonElement?): List<WorkStaffOption> {
        val array = element?.takeIf { it.isJsonArray }?.asJsonArray ?: return emptyList()
        val seen = HashSet<String>()
        return array.mapNotNull { e ->
            val o = e?.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            val id = str(o, "staffId") ?: return@mapNotNull null
            if (!seen.add(id)) return@mapNotNull null
            WorkStaffOption(
                staffId = id,
                name = str(o, "name") ?: id,
                employeeId = str(o, "employeeId"),
                designation = str(o, "designation"),
            )
        }
    }

    /** A plain `MissionItem[]` (searchMyMission) or the `items` array of a page. */
    fun items(element: JsonElement?): List<MissionItem> {
        val array: JsonArray = element?.takeIf { it.isJsonArray }?.asJsonArray ?: return emptyList()
        return array.mapNotNull { item(it) }
    }

    fun item(element: JsonElement?): MissionItem? {
        val o = element?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        val id = str(o, "id") ?: return null
        return MissionItem(
            id = id,
            kind = str(o, "kind") ?: "followup",
            status = str(o, "status") ?: "pending",
            workState = str(o, "workState") ?: "call_due",
            title = str(o, "title").orEmpty(),
            subtitle = str(o, "subtitle"),
            clientName = str(o, "clientName"),
            organizationName = str(o, "organizationName"),
            leadCode = str(o, "leadCode"),
            leadSource = str(o, "leadSource"),
            agentName = str(o, "agentName"),
            assignedToStaffId = str(o, "assignedToStaffId"),
            callAt = long(o, "callAt"),
            callDirection = str(o, "callDirection"),
            missingDetails = o.get("missingDetails")?.takeIf { it.isJsonArray }?.asJsonArray
                ?.mapNotNull { e -> e.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() } }
                .orEmpty(),
            agentScore = double(o, "agentScore"),
            aiSuggestedOutcome = str(o, "aiSuggestedOutcome"),
            aiConfidence = double(o, "aiConfidence"),
            outcomeResult = str(o, "outcomeResult"),
            leadStatus = str(o, "leadStatus"),
            customerStageLabel = str(o, "customerStageLabel"),
            leadId = str(o, "leadId"),
            coreLeadId = str(o, "coreLeadId"),
            workItemId = str(o, "workItemId"),
            phone = str(o, "phone"),
            followupId = str(o, "followupId"),
            coreFollowupId = str(o, "coreFollowupId"),
            callId = str(o, "callId"),
            coreCallId = str(o, "coreCallId"),
            callEntryId = str(o, "callEntryId"),
            coreCallEntryId = str(o, "coreCallEntryId"),
            reviewStatus = str(o, "reviewStatus"),
            callStatus = str(o, "callStatus"),
            priority = str(o, "priority"),
            dueAt = long(o, "dueAt"),
            queueEnteredAt = long(o, "queueEnteredAt"),
            urgent = bool(o, "urgent") ?: false,
            urgencyReason = str(o, "urgencyReason"),
            completedAt = long(o, "completedAt"),
            repeatCount = int(o, "repeatCount"),
            reassignedAt = long(o, "reassignedAt"),
            isAutomaticRetry = bool(o, "isAutomaticRetry") ?: false,
            completionType = str(o, "completionType"),
            lastAttemptResult = str(o, "lastAttemptResult"),
            lastAttemptAt = long(o, "lastAttemptAt"),
            autoRetryFollowupId = str(o, "autoRetryFollowupId"),
            autoRetryDueAt = long(o, "autoRetryDueAt"),
        )
    }

    private fun counts(element: JsonElement?): Map<String, Int> =
        element?.takeIf { it.isJsonObject }?.asJsonObject?.entrySet()
            ?.mapNotNull { (k, v) -> numberOf(v)?.toInt()?.let { k to it } }?.toMap().orEmpty()

    private fun prim(o: JsonObject, key: String) = o.get(key)?.takeIf { it.isJsonPrimitive }?.asJsonPrimitive

    internal fun str(o: JsonObject, key: String): String? =
        prim(o, key)?.let { if (it.isString || it.isNumber) it.asString else null }?.trim()?.takeIf { it.isNotEmpty() }

    private fun numberOf(e: JsonElement?): Double? {
        val p = e?.takeIf { it.isJsonPrimitive }?.asJsonPrimitive ?: return null
        return when {
            p.isNumber -> p.asDouble
            p.isString -> p.asString.trim().toDoubleOrNull()
            else -> null
        }?.takeIf { it.isFinite() }
    }

    internal fun double(o: JsonObject, key: String): Double? = numberOf(o.get(key))
    internal fun long(o: JsonObject, key: String): Long? = double(o, key)?.toLong()
    internal fun int(o: JsonObject, key: String): Int? = double(o, key)?.toInt()
    internal fun bool(o: JsonObject, key: String): Boolean? =
        prim(o, key)?.let { if (it.isBoolean) it.asBoolean else null }
}
