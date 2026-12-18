package com.manjugroups.m_connect.telecaller.mywork

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Pure helpers for My Work: IST day keys, the core request, and the row labels (web my-work-page.tsx). */
object MyWorkFormat {

    val IST: TimeZone = TimeZone.getTimeZone("Asia/Kolkata")
    const val PAGE_SIZE = 30
    private const val NOW_BUCKET_MS = 2 * 60_000L

    /** `now` bucketed down to 2 minutes, like the web, so repeated reads agree. */
    fun bucketedNow(nowMs: Long): Long = nowMs - (nowMs % NOW_BUCKET_MS)

    fun dayKey(ms: Long): String = fmt("yyyy-MM-dd").format(Date(ms))

    /** Inclusive IST day range for the filters. Custom ranges are ordered and capped at 92 days like core. */
    fun dayRange(filters: WorkFilters, nowMs: Long): Pair<String, String> {
        val today = dayKey(nowMs)
        return when (filters.datePreset) {
            WorkDatePreset.TODAY -> today to today
            WorkDatePreset.YESTERDAY -> dayKey(nowMs - DAY_MS).let { it to it }
            WorkDatePreset.LAST_7_DAYS -> dayKey(nowMs - 6 * DAY_MS) to today
            WorkDatePreset.CUSTOM -> {
                val start = filters.customStart?.takeIf(::isDayKey) ?: today
                val end = filters.customEnd?.takeIf(::isDayKey) ?: start
                if (start <= end) start to end else end to start
            }
        }
    }

    fun isDayKey(value: String): Boolean = Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(value)

    /** `mywork/getMyMission` data for one page (the web's page pass; counts come back on it too). */
    fun missionRequest(
        filters: WorkFilters,
        page: Int,
        nowMs: Long,
        countsOnly: Boolean = false,
    ): Map<String, Any?> {
        val (start, end) = dayRange(filters, nowMs)
        return linkedMapOf<String, Any?>(
            "now" to bucketedNow(nowMs),
            "startDayKey" to start,
            "endDayKey" to end,
            "page" to page.coerceAtLeast(1),
            "pageSize" to PAGE_SIZE,
            "stage" to filters.stage.wire,
            "queueFilter" to filters.queue.wire,
            "leadStatus" to filters.leadStatus,
            "dateSort" to filters.sort.wire,
            "outcome" to filters.outcome.takeIf { filters.stage == WorkStage.COMPLETED && it != "all" },
            "includeStaffOptions" to false,
        ).apply {
            if (countsOnly) put("countsOnly", true)
            putScopeFilters(filters)
        }
    }

    /**
     * `mywork/searchMyMission` data; null when the query is too short (core returns [] under 2 chars).
     * AX-276: [filters] adds the telecaller / organization-type params (both omitted by default).
     */
    fun searchRequest(query: String, nowMs: Long, filters: WorkFilters? = null): Map<String, Any?>? {
        val q = query.trim()
        if (q.length < 2) return null
        return linkedMapOf<String, Any?>("now" to nowMs, "query" to q, "limit" to 50)
            .apply { if (filters != null) putScopeFilters(filters) }
    }

    /**
     * AX-276: `selectedStaffId` / `organizationType`, added only when set, so
     * the default request is key-for-key what it was before. Core enforces
     * the scope: an out-of-scope staff id is ignored (`selectionAdjusted`).
     */
    private fun MutableMap<String, Any?>.putScopeFilters(filters: WorkFilters) {
        filters.selectedStaffId?.trim()?.takeIf { it.isNotEmpty() }?.let { put("selectedStaffId", it) }
        orgTypeParam(filters.organizationType)?.let { put("organizationType", it) }
    }

    private val CUSTOM_ORG_TYPE = Regex("^custom_[a-z][a-z0-9_]{0,62}$")

    /** A known org-type code, or null for "all" / blank / anything core would reject. */
    fun orgTypeParam(value: String?): String? {
        val v = value?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() && it != WORK_ORG_TYPE_ALL } ?: return null
        return v.takeIf { code -> WORK_ORG_TYPES.any { it.first == code } || CUSTOM_ORG_TYPE.matches(code) }
    }

    fun orgTypeLabel(value: String?): String? {
        val code = orgTypeParam(value) ?: return null
        return WORK_ORG_TYPES.firstOrNull { it.first == code }?.second
            ?: code.removePrefix("custom_").replace('_', ' ').replaceFirstChar { it.titlecase(Locale.US) }
    }

    // ── AX-276: telecaller picker / active filters ───────────────────────

    /**
     * Core answered `selectionAdjusted` for a picked telecaller (out of scope
     * now): the filters with the picker back on "All telecallers", else null.
     */
    fun afterSelectionAdjusted(filters: WorkFilters, page: MissionPage): WorkFilters? =
        if (page.selectionAdjusted && filters.selectedStaffId != null) {
            filters.copy(selectedStaffId = null, selectedStaffName = null)
        } else {
            null
        }

    /** Picker list: the staff directory, else getMyMission's staffOptions. */
    fun staffPickerOptions(directory: List<WorkStaffOption>?, fallback: List<WorkStaffOption>): List<WorkStaffOption> =
        directory?.takeIf { it.isNotEmpty() } ?: fallback

    /** The telecaller picker shows only when core says the viewer can see a team (or to clear a stale pick). */
    fun showStaffPicker(canViewTeam: Boolean, filters: WorkFilters): Boolean =
        canViewTeam || filters.selectedStaffId != null

    enum class FilterKey { STAFF, DATE, SORT, ORG_TYPE, LEAD_STATUS, OUTCOME }

    data class ActiveFilter(val key: FilterKey, val label: String)

    /** One chip per non-default sheet filter, in sheet order (same rules as [WorkFilters.activeSheetFilters]). */
    fun activeFilters(filters: WorkFilters, nowMs: Long): List<ActiveFilter> = buildList {
        if (filters.selectedStaffId != null) {
            add(ActiveFilter(FilterKey.STAFF, filters.selectedStaffName?.takeIf { it.isNotBlank() } ?: "One telecaller"))
        }
        if (filters.datePreset != WorkDatePreset.TODAY) add(ActiveFilter(FilterKey.DATE, rangeLabel(filters, nowMs)))
        if (filters.sort != WorkSort.ROUND) add(ActiveFilter(FilterKey.SORT, filters.sort.label))
        filters.organizationType?.let { add(ActiveFilter(FilterKey.ORG_TYPE, filters.organizationTypeLabel ?: orgTypeLabel(it) ?: it)) }
        if (filters.leadStatus != "all") add(ActiveFilter(FilterKey.LEAD_STATUS, leadStatusLabel(filters.leadStatus)))
        if (filters.stage == WorkStage.COMPLETED && filters.outcome != "all") {
            add(ActiveFilter(FilterKey.OUTCOME, WORK_OUTCOMES.firstOrNull { it.first == filters.outcome }?.second ?: filters.outcome))
        }
    }

    /** [filters] with one filter back on its default (a chip's x). */
    fun clear(filters: WorkFilters, key: FilterKey): WorkFilters {
        val d = WorkFilters()
        return when (key) {
            FilterKey.STAFF -> filters.copy(selectedStaffId = null, selectedStaffName = null)
            FilterKey.DATE -> filters.copy(datePreset = d.datePreset, customStart = null, customEnd = null)
            FilterKey.SORT -> filters.copy(sort = d.sort)
            FilterKey.ORG_TYPE -> filters.copy(organizationType = null, organizationTypeLabel = null)
            FilterKey.LEAD_STATUS -> filters.copy(leadStatus = d.leadStatus)
            FilterKey.OUTCOME -> filters.copy(outcome = d.outcome)
        }
    }

    /** "Clear all": the defaults, keeping the stage tab and work type (exactly what the sheet's Reset did). */
    fun clearAll(filters: WorkFilters): WorkFilters = WorkFilters(stage = filters.stage, queue = filters.queue)

    fun rangeLabel(filters: WorkFilters, nowMs: Long): String = when (filters.datePreset) {
        WorkDatePreset.TODAY -> "Today"
        WorkDatePreset.YESTERDAY -> "Yesterday"
        WorkDatePreset.LAST_7_DAYS -> "Last 7 days"
        WorkDatePreset.CUSTOM -> {
            val (s, e) = dayRange(filters, nowMs)
            if (s == e) shortDay(s) else "${shortDay(s)} – ${shortDay(e)}"
        }
    }

    private fun shortDay(key: String): String = runCatching {
        fmt("dd MMM").format(fmt("yyyy-MM-dd").parse(key)!!)
    }.getOrDefault(key)

    // ── Rows ─────────────────────────────────────────────────────────────

    /** web: first 2 + "••••" + last 4; "Phone unavailable" when empty. */
    fun maskPhone(raw: String?): String {
        val digits = raw?.filter { it.isDigit() }.orEmpty()
        if (digits.isEmpty()) return "Phone unavailable"
        if (digits.length <= 6) return digits
        val local = if (digits.length > 10) digits.takeLast(10) else digits
        return local.take(2) + "••••" + local.takeLast(4)
    }

    fun displayName(item: MissionItem): String =
        item.clientName?.takeIf { it.isNotBlank() } ?: "Unnamed customer"

    /** Line 2: organisation · cleaned title · lead code or masked phone. */
    fun detailLine(item: MissionItem): String {
        val name = displayName(item)
        val parts = mutableListOf<String>()
        item.organizationName?.takeIf { it.isNotBlank() && !it.equals(name, ignoreCase = true) }?.let(parts::add)
        cleanTitle(item.title).takeIf { it.isNotBlank() }?.let(parts::add)
        parts += item.leadCode?.takeIf { it.isNotBlank() } ?: maskPhone(item.phone)
        return parts.joinToString(" · ")
    }

    fun cleanTitle(title: String): String = maskPhonesInText(
        title.replace(Regex("^\\s*follow[ -]?up\\s*[-–:]\\s*", RegexOption.IGNORE_CASE), "").trim(),
    )

    /** Indian mobile numbers inside free text (titles, notes) get the same mask as the phone field. */
    fun maskPhonesInText(text: String): String =
        Regex("""(?<!\d)(?:\+?91[ -]?)?([6-9]\d{4})[ -]?(\d{5})(?!\d)""").replace(text) { m ->
            maskPhone(m.groupValues[1] + m.groupValues[2])
        }

    /** Line 3 time label (web formatQueueTime + label rules), IST `dd MMM HH:mm`. */
    fun timeLabel(item: MissionItem): String? {
        val (prefix, at) = when {
            item.status == "completed" || item.workState == "completed" ->
                "Completed" to (item.completedAt ?: item.callAt ?: item.dueAt)
            item.kind == "followup" -> "Due" to item.dueAt
            item.kind == "first_contact" -> "Due" to (item.callAt ?: item.dueAt)
            else -> "Called" to (item.callAt ?: item.dueAt)
        }
        return at?.let { "$prefix ${clock(it)}" }
    }

    fun clock(ms: Long): String = fmt("dd MMM HH:mm").format(Date(ms))
    fun timeOnly(ms: Long): String = fmt("HH:mm").format(Date(ms))

    fun directionLabel(item: MissionItem): String? = when (item.callDirection) {
        "inbound" -> "Inbound"
        "outbound" -> "Outbound"
        else -> null
    }

    enum class Tone { NEUTRAL, INFO, SUCCESS, WARNING, ERROR }

    data class Chip(val text: String, val tone: Tone)

    /** Overdue badge for an urgent row still to call, else the state badge. */
    fun stateChip(item: MissionItem, nowMs: Long): Chip {
        if (item.urgent && item.workState == "call_due") {
            if (item.kind == "abandoned" || item.kind == "mobile_missed") return Chip("Callback overdue", Tone.ERROR)
            return Chip(overdueLabel(item.dueAt, nowMs), Tone.ERROR)
        }
        return when (item.workState) {
            "ai_processing" -> Chip("AI processing", Tone.INFO)
            "outcome_pending" -> Chip("Outcome pending", Tone.WARNING)
            "completed" -> Chip("Completed", Tone.SUCCESS)
            else -> Chip("Call due", Tone.NEUTRAL)
        }
    }

    /** web overdue-label.ts: "Overdue 2h 5m" / "Overdue 12m" / "Overdue". */
    fun overdueLabel(dueAt: Long?, nowMs: Long): String {
        val due = dueAt ?: return "Overdue"
        val minutes = ((nowMs - due) / 60_000L).coerceAtLeast(0)
        if (minutes <= 0) return "Overdue"
        val days = minutes / (24 * 60)
        val hours = (minutes % (24 * 60)) / 60
        val mins = minutes % 60
        return when {
            days > 0 -> "Overdue ${days}d ${hours}h"
            hours > 0 -> "Overdue ${hours}h ${mins}m"
            else -> "Overdue ${mins}m"
        }
    }

    /** web my-work-retry.ts badge: "Automatic retry · 14:20" (To call) or "No response · tried 11:05" (Completed). */
    fun retryChip(item: MissionItem): Chip? {
        if (item.workState == "call_due" && item.isAutomaticRetry) {
            val at = item.autoRetryDueAt ?: item.dueAt
            return Chip(at?.let { "Automatic retry · ${timeOnly(it)}" } ?: "Automatic retry", Tone.INFO)
        }
        if (item.workState == "completed" && item.completionType == "no_response") {
            return Chip(item.lastAttemptAt?.let { "No response · tried ${timeOnly(it)}" } ?: "No response", Tone.WARNING)
        }
        return null
    }

    /** Lead status chip: follow-up for a pending follow-up, else the journey stage, else the status. */
    fun statusChip(item: MissionItem): Chip? {
        if (item.kind == "followup" && item.status == "pending") return Chip("Follow-up", Tone.INFO)
        item.customerStageLabel?.takeIf { it.isNotBlank() && !isHiddenStage(it) }?.let { return Chip(it, Tone.SUCCESS) }
        val status = normalizeStatus(item.leadStatus) ?: return null
        return when (status) {
            "hot" -> Chip("Hot", Tone.ERROR)
            "warm" -> Chip("Warm", Tone.WARNING)
            "cold" -> Chip("Cold", Tone.INFO)
            else -> Chip(leadStatusLabel(status), Tone.NEUTRAL)
        }
    }

    // Aivida hides the real-estate journey stages (bookings, CP).
    private fun isHiddenStage(label: String): Boolean =
        label.contains("book", ignoreCase = true) || label.contains("CP", ignoreCase = false)

    /** web canonical mapping: new/open → pending, rejected → not_interested. */
    fun normalizeStatus(raw: String?): String? {
        val s = raw?.trim()?.lowercase(Locale.US)?.replace(' ', '_')?.replace('-', '_')?.takeIf { it.isNotBlank() }
            ?: return null
        return when (s) {
            "new", "open" -> "pending"
            "rejected" -> "not_interested"
            "followup" -> "follow_up"
            else -> s
        }
    }

    fun leadStatusLabel(status: String): String =
        WORK_LEAD_STATUSES.firstOrNull { it.first == status }?.second
            ?: status.replace('_', ' ').replaceFirstChar { it.titlecase(Locale.US) }

    fun outcomeLabel(result: String?): String? {
        val r = result?.takeIf { it.isNotBlank() } ?: return null
        return when (r) {
            "follow_up" -> "Follow-up"
            "client_place_visit" -> "Field visit"
            "other" -> "Online meet / Other"
            else -> WORK_OUTCOMES.firstOrNull { it.first == r }?.second ?: leadStatusLabel(r)
        }
    }

    /** Extra chips on line 4 after the state chip. */
    fun extraChips(item: MissionItem): List<Chip> = buildList {
        retryChip(item)?.let(::add)
        if (item.workState == "completed") outcomeLabel(item.outcomeResult)?.let { add(Chip(it, Tone.SUCCESS)) }
        if ((item.repeatCount ?: 0) > 1) add(Chip("Called ${item.repeatCount} times", Tone.NEUTRAL))
        if (item.missingDetails.isNotEmpty()) {
            val n = item.missingDetails.size
            add(Chip("$n detail${if (n == 1) "" else "s"} missing", Tone.WARNING))
        }
        if (item.reassignedAt != null) add(Chip("Reassigned", Tone.NEUTRAL))
    }

    /** web: the Call button is off for call-review rows and when there's nothing to dial. */
    fun canCall(item: MissionItem): Boolean =
        item.kind != "call_review" && (!item.phone.isNullOrBlank() || !item.leadId.isNullOrBlank())

    fun isFollowUp(item: MissionItem): Boolean = item.kind == "followup"

    /** Where an outcome for this row is filed (web outcome-source.ts), for outcomes/save. */
    data class OutcomeSource(
        val workItemId: String? = null,
        val callEntryId: String? = null,
        val sourceAbandonedCallId: String? = null,
        val sourceFollowupId: String? = null,
    )

    fun outcomeSource(item: MissionItem): OutcomeSource {
        val id = item.id
        fun after(prefix: String) = id.removePrefix(prefix).takeIf { id.startsWith(prefix) && it.isNotBlank() }
        after("work:")?.let { return OutcomeSource(workItemId = item.workItemId ?: it) }
        after("review:")?.let { return OutcomeSource(callEntryId = item.callEntryId ?: it) }
        after("abandoned:")?.let { return OutcomeSource(sourceAbandonedCallId = item.callId ?: it) }
        after("mobile_missed:")?.let { return OutcomeSource(sourceAbandonedCallId = item.callId ?: it) }
        after("followup:")?.let { return OutcomeSource(sourceFollowupId = item.followupId ?: it) }
        return OutcomeSource(workItemId = item.workItemId, callEntryId = item.callEntryId)
    }

    /** The web jumps to the first non-empty stage when the work type changes. */
    fun firstNonEmptyStage(queue: WorkQueue, page: MissionPage, current: WorkStage): WorkStage {
        val counts = page.queueStageCounts[queue.wire] ?: return current
        val order = if (queue == WorkQueue.CALL_REVIEW) {
            listOf(WorkStage.OUTCOME, WorkStage.AI_REVIEW, WorkStage.COMPLETED, WorkStage.TO_CALL)
        } else {
            listOf(WorkStage.TO_CALL, WorkStage.OUTCOME, WorkStage.AI_REVIEW, WorkStage.COMPLETED)
        }
        return order.firstOrNull { (counts[it.wire] ?: 0) > 0 } ?: current
    }

    /** IST calendar for a day key (date picker defaults). */
    fun calendarOf(dayKey: String?): Calendar = Calendar.getInstance(IST).apply {
        dayKey?.takeIf(::isDayKey)?.let { runCatching { time = fmt("yyyy-MM-dd").parse(it)!! } }
    }

    private const val DAY_MS = 24 * 60 * 60_000L

    private fun fmt(pattern: String) = SimpleDateFormat(pattern, Locale.US).apply { timeZone = IST }
}
