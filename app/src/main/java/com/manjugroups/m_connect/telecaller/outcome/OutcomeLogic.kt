package com.manjugroups.m_connect.telecaller.outcome

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.manjugroups.m_connect.telecaller.mywork.MissionItem
import com.manjugroups.m_connect.telecaller.mywork.MyWorkFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * AX-237: the post-call outcome, as the web My Work outcome console saves it
 * (web my-work-page.tsx outcomeChoices + mms-external-leads.tsx flows, core
 * outcomes/save). Pure logic; the sheet and the core calls live elsewhere.
 */
enum class OutcomeFlow(
    /** Web flow id (also what `hiddenOutcomeFlows` lists). */
    val id: String,
    val label: String,
    /** `result` sent to core outcomes/save. */
    val result: String,
    val hint: String,
) {
    FOLLOW_UP("fu", "Follow-up", "follow_up", "Call them back at a set time"),
    FIX_VISIT("fix_visit", "Fix a Visit", "client_place_visit", "Book a field visit"),
    ONLINE_MEET("online_meet", "Online Meet", "other", "Book an online meeting"),
    SV("sv", "SV", "site_visit", "Fix a site visit"),
    CP_VISIT("cp_visit", "CP", "client_place_visit", "Fix a client place visit"),
    BOOKING("booking", "Booking", "booking", "Mark for online booking"),
    NOT_INTERESTED("ni", "Not Interested", "not_interested", "Tell us why"),
    COMPLAINT("complaint", "Complaint", "complaint", "Note the complaint"),
    SUPPORT("support", "Support", "support", "Raise a support ticket"),
    OTHER_TOPIC("other_topic", "Other topic", "other_topic", "Call was about something else"),
    JOB_ENQUIRY("job_enquiry", "Job Enquiry", "job_enquiry", "Asking about a job"),
    INVALID_LEAD("invalid_lead", "Invalid Lead", "invalid_lead", "Wrong number or not a lead");

    /** Core lets these through while AI is still running (core save.go:65). */
    val aiIndependent: Boolean get() = result in AI_INDEPENDENT_RESULTS

    companion object {
        val AI_INDEPENDENT_RESULTS = setOf("invalid_lead", "trash", "job_enquiry", "other_topic")
        fun byId(id: String?): OutcomeFlow? = entries.firstOrNull { it.id == id }
    }
}

enum class FollowUpPriority(val wire: String, val label: String, val temperature: String) {
    HIGH("high", "High", "hot"),
    MEDIUM("medium", "Medium", "warm"),
    LOW("low", "Low", "cold"),
}

enum class NotInterestedReason(val code: String, val label: String, val detailPrompt: String?, val detailError: String?) {
    PRICING("pricing", "Pricing", null, null),
    OTHER_CRM("using_other_crm", "Using another CRM", "Which CRM?", "Enter which CRM the client uses."),
    FEATURE("feature_not_available", "Required feature not available", "Which feature?", "Enter which feature the client needs."),
    OTHER("other", "Other", "Note", "Add a note for the \"Other\" reason."),
}

/** web my-work-page.tsx SUPPORT_TYPES (category sent to complaints.raiseSupportTicketFromCall). */
enum class SupportType(val code: String, val label: String) {
    REFUND("refund", "Refund request"),
    PAYMENT("payment", "Payment issue"),
    CONSULTATION("consultation", "Consultation support"),
    BUG("bug", "App or website bug"),
    PROFILE("profile", "Profile or account"),
    OTHER("other", "Other support"),
}

/** MMS Not Interested: looking for a different property, or another reason (notes). */
enum class NiMode { DIFFERENT_PROPERTY, OTHER }

/** web PROPERTY_TYPES / PAYMENT_TYPES / NOT_INTERESTED_BUDGET_RANGES (lib/telecaller-not-interested.ts). */
object MmsNotInterested {
    val PROPERTY_TYPES = listOf("Plot", "Villa", "Apartment")
    val PAYMENT_TYPES = listOf("Cash", "Loan")
    val BUDGET_RANGES = listOf("Up to \u20b930 lakhs", "\u20b930\u201350 lakhs", "\u20b950\u201375 lakhs", "\u20b975 lakhs\u2013\u20b91 crore", "Above \u20b91 crore")
    const val CUSTOM_BUDGET = "__custom_budget__"

    /** web normalizeNotInterestedDetails: comma list, trimmed, de-duplicated, order kept. */
    fun locations(raw: String): List<String> = raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    fun budget(draft: OutcomeDraft): String =
        (if (draft.niBudget == CUSTOM_BUDGET) draft.niCustomBudget else draft.niBudget).trim()
}

/** A free follow-up slot from core followups/availableSlots. */
data class FollowUpSlot(val time: String, val label: String, val available: Boolean, val reason: String?)

/** What the outcome sheet collected. */
data class OutcomeDraft(
    val flow: OutcomeFlow,
    val followUpDate: String? = null,
    val followUpTime: String? = null,
    val priority: FollowUpPriority = FollowUpPriority.MEDIUM,
    val notes: String = "",
    val niReason: NotInterestedReason? = null,
    val niDetail: String = "",
    /** MMS Not Interested fields (web NotInterested dialog). */
    val niMode: NiMode = NiMode.DIFFERENT_PROPERTY,
    val niPropertyType: String = "",
    val niLocations: String = "",
    val niPaymentType: String = "",
    val niBudget: String = "",
    val niCustomBudget: String = "",
    /** SV: the MFPL site visit created for this outcome, or the out-of-station GM handoff. */
    val createdSiteVisitId: String? = null,
    val createdHandoffId: String? = null,
    /** Follow-up already created for this draft (a retry must not create a second). */
    val createdFollowupId: String? = null,
    /** AX-239: Convex clientPlaceVisits id of the field visit booked for this outcome. */
    val createdVisitId: String? = null,
    /** AX-239: "Field visit / Online meet scheduled for <date> <time> with <names>." once booked. */
    val visitSummary: String? = null,
    /** Support: type + customer email (the query is [notes]). */
    val supportType: SupportType = SupportType.REFUND,
    val supportEmail: String = "",
    /** Support ticket already raised for this draft (a retry keeps the same ticket). */
    val createdTicketId: String? = null,
    /** Other topic: what the call was about, who, organisation type (notes = [notes]). */
    val otherTopic: String = "",
    val otherClientName: String = "",
    val otherOrgType: String = "",
    /** Convex otherTopics row saved for this draft. */
    val otherTopicId: String? = null,
    /** One per save action; a retry of the same draft reuses it (stable idempotency key). */
    val saveNonce: String? = null,
    /** Staff who started this save; a different signed-in staff can't finish it. */
    val actorKey: String? = null,
)

/** Where the outcome is filed + which lead. */
data class OutcomeTarget(
    val leadId: String,
    val customerName: String,
    val source: MyWorkFormat.OutcomeSource,
    val callId: String? = null,
    val aiSuggestedOutcome: String? = null,
    val aiConfidence: Double? = null,
    /** A call-review card whose AI analysis isn't ready yet (web locks every card). */
    val aiPending: Boolean = false,
    /** For pre-filling the visit / meet sheets (AX-239). */
    val phone: String? = null,
    val organizationName: String? = null,
    val coreLeadId: String? = null,
) {
    companion object {
        fun from(item: MissionItem): OutcomeTarget? {
            val leadId = item.leadId ?: item.coreLeadId ?: return null
            return OutcomeTarget(
                leadId = leadId,
                customerName = MyWorkFormat.displayName(item),
                source = MyWorkFormat.outcomeSource(item),
                callId = item.callId ?: item.coreCallId,
                aiSuggestedOutcome = item.aiSuggestedOutcome,
                aiConfidence = item.aiConfidence,
                aiPending = !OutcomeRules.reviewReady(item),
                phone = item.phone,
                organizationName = item.organizationName,
                coreLeadId = item.coreLeadId,
            )
        }
    }
}

object OutcomeRules {

    /** MMS outcome choices (web my-work-page.tsx outcomeChoices): FU, SV, CP, Booking, NI, Complaint, Job Enquiry, Invalid Lead. */
    val MOBILE_FLOWS: Set<OutcomeFlow> = setOf(
        OutcomeFlow.FOLLOW_UP,
        OutcomeFlow.SV,
        OutcomeFlow.CP_VISIT,
        OutcomeFlow.BOOKING,
        OutcomeFlow.NOT_INTERESTED,
        OutcomeFlow.COMPLAINT,
        OutcomeFlow.JOB_ENQUIRY,
        OutcomeFlow.INVALID_LEAD,
    )

    /** The cards to show: web order, minus the bootstrap's hidden flows, limited to what mobile can save. */
    fun visibleFlows(hidden: Collection<String>, supported: Set<OutcomeFlow> = MOBILE_FLOWS): List<OutcomeFlow> =
        OutcomeFlow.entries.filter { it.id !in hidden && it in supported }

    /** web reviewReady: a call-review row unlocks only once AI handed it to the agent. */
    fun reviewReady(item: MissionItem): Boolean = item.kind != "call_review" || item.reviewStatus == "agent_review" ||
        item.workState == "outcome_pending"

    /** web lib/aivida-ai-prefill.ts aividaMyWorkSuggestedFlow. */
    fun suggestedFlow(aiSuggestedOutcome: String?): OutcomeFlow? {
        val s = aiSuggestedOutcome?.trim()?.uppercase(Locale.US)?.replace('-', '_')?.replace(' ', '_') ?: return null
        return when (s) {
            "SV", "SITE_VISIT" -> OutcomeFlow.SV
            "FIELD_VISIT", "FIX_VISIT", "CP", "CP_VISIT", "CLIENT_PLACE_VISIT" -> OutcomeFlow.CP_VISIT
            "BOOKING", "ONLINE_BOOKING" -> OutcomeFlow.BOOKING
            "FOLLOW_UP", "FOLLOWUP" -> OutcomeFlow.FOLLOW_UP
            "NOT_INTERESTED" -> OutcomeFlow.NOT_INTERESTED
            "COMPLAINT" -> OutcomeFlow.COMPLAINT
            "SUPPORT", "SUPPORT_TICKET" -> OutcomeFlow.SUPPORT
            "JOB_ENQUIRY" -> OutcomeFlow.JOB_ENQUIRY
            "TRASH", "INVALID", "INVALID_LEAD" -> OutcomeFlow.INVALID_LEAD
            else -> null
        }
    }

    /** Client checks, same wording as the web; null when the draft can be saved. */
    fun validate(draft: OutcomeDraft, nowMs: Long): String? = when (draft.flow) {
        OutcomeFlow.FOLLOW_UP -> validateFollowUp(draft.followUpDate, draft.followUpTime, nowMs)
        OutcomeFlow.NOT_INTERESTED -> when (draft.niMode) {
            NiMode.OTHER -> if (draft.notes.isBlank()) "Enter notes for the not interested reason" else null
            NiMode.DIFFERENT_PROPERTY -> when {
                draft.niPropertyType.isBlank() -> "Select preferred property type"
                draft.niBudget.isBlank() -> "Select budget or choose custom entry"
                MmsNotInterested.budget(draft).isBlank() -> "Enter the customer's budget"
                else -> null
            }
        }
        OutcomeFlow.SV -> if (draft.createdSiteVisitId.isNullOrBlank() && draft.createdHandoffId.isNullOrBlank())
            "Create the site visit or GM handoff before completing this call as Site visit." else null
        OutcomeFlow.CP_VISIT -> if (draft.createdVisitId.isNullOrBlank()) "Create the CP visit before completing this call as CP visit." else null
        OutcomeFlow.COMPLAINT -> if (draft.notes.isBlank()) "Enter complaint details" else null
        OutcomeFlow.FIX_VISIT -> if (draft.createdVisitId.isNullOrBlank()) "Book the field visit first." else null
        OutcomeFlow.ONLINE_MEET -> if (draft.visitSummary.isNullOrBlank()) "Book the online meeting first." else null
        OutcomeFlow.SUPPORT -> when {
            draft.notes.isBlank() -> "Enter support query"
            draft.supportType != SupportType.OTHER && draft.supportEmail.isBlank() -> "Enter customer email"
            draft.supportEmail.isNotBlank() && !EMAIL.matches(draft.supportEmail.trim()) -> "Enter a valid customer email"
            else -> null
        }
        OutcomeFlow.OTHER_TOPIC -> when {
            draft.otherTopic.isBlank() -> "Enter the topic of the call"
            draft.otherClientName.isBlank() -> "Enter the client name"
            draft.otherOrgType.isBlank() -> "Choose an organization type"
            draft.notes.isBlank() -> "Add notes about what happened on the call"
            else -> null
        }
        else -> null
    }

    /** web lib/telecaller-followup-schedule.ts. */
    fun validateFollowUp(date: String?, time: String?, nowMs: Long): String? {
        if (date.isNullOrBlank()) return "Pick a follow-up date"
        if (time.isNullOrBlank()) return "Pick a follow-up time"
        val at = istMillis(date, time) ?: return "Pick a valid follow-up date and time"
        if (at <= nowMs) return "Choose a future follow-up date and time (India time)"
        return null
    }

    fun istMillis(date: String, time: String): Long? = runCatching {
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply {
            timeZone = MyWorkFormat.IST
            isLenient = false
        }.parse("$date $time")?.time
    }.getOrNull()

    /** Default follow-up day: tomorrow in IST. */
    fun tomorrow(nowMs: Long): String = MyWorkFormat.dayKey(nowMs + 24 * 60 * 60_000L)

    fun temperature(draft: OutcomeDraft): String? = when (draft.flow) {
        OutcomeFlow.FOLLOW_UP, OutcomeFlow.FIX_VISIT, OutcomeFlow.ONLINE_MEET -> draft.priority.temperature
        OutcomeFlow.NOT_INTERESTED -> "cold"
        OutcomeFlow.COMPLAINT -> "warm"
        OutcomeFlow.SV, OutcomeFlow.BOOKING -> "hot"
        OutcomeFlow.CP_VISIT -> "warm"
        else -> null
    }

    /** web telecaller-not-interested.ts: `NOT_INTERESTED::{"reasons":[...],"details":[...],"reasonCode":...}`. */
    fun notInterestedRemarks(reason: NotInterestedReason, detail: String): String {
        val obj = com.google.gson.JsonObject().apply {
            add("reasons", JsonArray().apply { add(reason.label) })
            detail.trim().takeIf { it.isNotEmpty() }?.let { d ->
                add("details", JsonArray().apply {
                    add(com.google.gson.JsonObject().apply {
                        addProperty("reason", reason.label)
                        addProperty("detail", d)
                    })
                })
            }
            addProperty("reasonCode", reason.code)
        }
        return "NOT_INTERESTED::" + Gson().toJson(obj)
    }

    private val EMAIL = Regex("""^[^\s@]+@[^\s@]+\.[^\s@]+$""")

    /** web: "Support ticket: <id>\nSupport type: <label>\nEmail: <email|Not provided>\nDetails: <query>". */
    fun supportRemarks(ticketId: String, draft: OutcomeDraft): String = listOf(
        "Support ticket: $ticketId",
        "Support type: ${draft.supportType.label}",
        "Email: ${draft.supportEmail.trim().ifBlank { "Not provided" }}",
        "Details: ${draft.notes.trim()}",
    ).joinToString("\n")

    /** web other-topic-outcome.tsx remarks. */
    fun otherTopicRemarks(draft: OutcomeDraft): String = listOf(
        "Other topic: ${draft.otherTopic.trim()}",
        "Client: ${draft.otherClientName.trim()}",
        "Organization type: ${draft.otherOrgType.trim()}",
        "Notes: ${draft.notes.trim()}",
    ).joinToString("\n")

    /** web: "<leadId>:<callId|entryId|sourceCallId|manual>" (support ticket idempotency + other-topic sourceKey). */
    fun callSourceKey(target: OutcomeTarget): String {
        val call = target.callId ?: target.source.callEntryId ?: target.source.sourceAbandonedCallId ?: "manual"
        return "${target.leadId}:$call"
    }

    fun remarks(draft: OutcomeDraft): String? = when (draft.flow) {
        OutcomeFlow.SUPPORT -> draft.createdTicketId?.let { supportRemarks(it, draft) }
        OutcomeFlow.OTHER_TOPIC -> otherTopicRemarks(draft)
        OutcomeFlow.NOT_INTERESTED -> mmsNotInterestedRemarks(draft)
        OutcomeFlow.FIX_VISIT, OutcomeFlow.ONLINE_MEET ->
            listOfNotNull(draft.visitSummary, draft.notes.trim().takeIf { it.isNotEmpty() }).joinToString(" ").takeIf { it.isNotBlank() }
        else -> draft.notes.trim().takeIf { it.isNotEmpty() }
    }

    /** Lead status written before the save (web: Not Interested → rejected, Complaint → complaints, Booking → online_booking). */
    fun leadStatusBeforeSave(flow: OutcomeFlow): String? = when (flow) {
        OutcomeFlow.NOT_INTERESTED -> "rejected"
        OutcomeFlow.COMPLAINT -> "complaints"
        OutcomeFlow.BOOKING -> "online_booking"
        OutcomeFlow.OTHER_TOPIC -> "other_topic"
        else -> null
    }

    /**
     * Extra `leads/update` fields saved with the status (web: Not Interested ->
     * locationPreferred + budget). The web also merges manualProfile.propertyType;
     * mobile doesn't hold the lead's profile, so that part stays web-only.
     */
    fun leadUpdateExtras(draft: OutcomeDraft): Map<String, Any?> = when {
        draft.flow == OutcomeFlow.NOT_INTERESTED && draft.niMode == NiMode.DIFFERENT_PROPERTY -> linkedMapOf(
            "locationPreferred" to MmsNotInterested.locations(draft.niLocations).takeIf { it.isNotEmpty() }?.joinToString(", "),
            "budget" to MmsNotInterested.budget(draft).takeIf { it.isNotEmpty() },
        )
        else -> emptyMap()
    }

    /** web encodeNotInterestedRemarks: `NOT_INTERESTED::{...}` for both MMS modes. */
    fun mmsNotInterestedRemarks(draft: OutcomeDraft): String {
        val obj = com.google.gson.JsonObject()
        if (draft.niMode == NiMode.OTHER) {
            obj.add("reasons", JsonArray().apply { add("Other") })
            obj.addProperty("notes", draft.notes.trim())
        } else {
            obj.add("reasons", JsonArray())
            MmsNotInterested.locations(draft.niLocations).takeIf { it.isNotEmpty() }?.let { list ->
                obj.add("locations", JsonArray().apply { list.forEach { add(it) } })
            }
            obj.addProperty("propertyType", draft.niPropertyType)
            draft.niPaymentType.trim().takeIf { it.isNotEmpty() }?.let { obj.addProperty("paymentType", it) }
            obj.addProperty("budgetRange", MmsNotInterested.budget(draft))
        }
        return "NOT_INTERESTED::" + Gson().toJson(obj)
    }

    /** `followups/createRow` data for a Follow-up outcome. */
    fun followUpRequest(target: OutcomeTarget, draft: OutcomeDraft): Map<String, Any?> = linkedMapOf(
        "leadId" to target.leadId,
        "callId" to target.callId,
        "kind" to "call_back",
        "title" to "Follow up with customer",
        "description" to draft.notes.trim().takeIf { it.isNotEmpty() },
        "priority" to draft.priority.wire,
        "dueDate" to draft.followUpDate,
        "dueTime" to draft.followUpTime,
    )

    /** `outcomes/save` data (without the idempotency key). */
    fun saveRequest(target: OutcomeTarget, draft: OutcomeDraft, linkedFollowupId: String?): Map<String, Any?> = linkedMapOf(
        "leadId" to target.leadId,
        "workItemId" to target.source.workItemId,
        "callEntryId" to target.source.callEntryId,
        "sourceFollowupId" to target.source.sourceFollowupId,
        "sourceAbandonedCallId" to target.source.sourceAbandonedCallId,
        "result" to draft.flow.result,
        "temperature" to temperature(draft),
        "remarks" to remarks(draft),
        "linkedFollowupId" to linkedFollowupId,
        "mfplCpVisitId" to draft.createdVisitId?.takeIf { draft.flow == OutcomeFlow.FIX_VISIT || draft.flow == OutcomeFlow.CP_VISIT },
        "mfplSiteVisitId" to draft.createdSiteVisitId?.takeIf { draft.flow == OutcomeFlow.SV },
        "mfplHandoffId" to draft.createdHandoffId?.takeIf { draft.flow == OutcomeFlow.SV },
    )

    /** web: "Field visit scheduled for 27 Nov 10:30 with A, B." / "Online meet scheduled for …". */
    fun visitSummary(flow: OutcomeFlow, date: String?, time: String?, staffNames: String?): String {
        val what = if (flow == OutcomeFlow.ONLINE_MEET) "Online meet" else "Field visit"
        val day = date?.let { d ->
            runCatching {
                val p = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = MyWorkFormat.IST }
                SimpleDateFormat("dd MMM", Locale.US).apply { timeZone = MyWorkFormat.IST }.format(p.parse(d)!!)
            }.getOrDefault(d)
        }
        val at = listOfNotNull(day, time?.takeIf { it.isNotBlank() }).joinToString(" ")
        val who = staffNames?.takeIf { it.isNotBlank() }?.let { " with $it" }.orEmpty()
        return "$what scheduled" + (if (at.isNotEmpty()) " for $at" else "") + "$who."
    }

    /**
     * web routes/outcomes.ts key: `outcome:<leadId>:<fnv1a32 of the payload + minute>`.
     * The same save retried within the minute replays the stored receipt
     * instead of conflicting.
     */
    fun idempotencyKey(request: Map<String, Any?>, staffId: String?, nowMs: Long): String {
        val parts = listOf(
            request["leadId"], request["workItemId"], request["callEntryId"], request["sourceFollowupId"],
            request["sourceAbandonedCallId"], request["result"], request["temperature"], request["remarks"],
            request["linkedFollowupId"], request["mfplSiteVisitId"], request["mfplCpVisitId"], request["mfplHandoffId"], staffId,
        ).map { it?.toString() ?: "" }
        return "outcome:${request["leadId"]}:${fnv1a32(Gson().toJson(parts))}"
    }

    fun fnv1a32(text: String): String {
        var hash = 0x811c9dc5.toInt()
        for (b in text.toByteArray(Charsets.UTF_8)) {
            hash = hash xor (b.toInt() and 0xff)
            hash *= 0x01000193
        }
        return "%08x".format(hash)
    }

    /** "2:30 PM" for a slot time "14:30". */
    fun slotLabel(time: String): String = runCatching {
        val d = SimpleDateFormat("HH:mm", Locale.US).parse(time)!!
        SimpleDateFormat("h:mm a", Locale.US).format(d)
    }.getOrDefault(time)

    fun prettyDay(dayKey: String): String = runCatching {
        val p = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = MyWorkFormat.IST }
        SimpleDateFormat("EEE, dd MMM", Locale.US).apply { timeZone = MyWorkFormat.IST }.format(p.parse(dayKey)!!)
    }.getOrDefault(dayKey)

    fun now(): Date = Date()
}

/** AX-159/174 not-connected quick result (web my-work-retry.ts). */
object NotConnected {
    val RETRY_RESULTS = setOf("no_answer", "busy", "switched_off", "zero_talk", "failed")

    fun attemptLabel(result: String?): String = when (result) {
        "answered" -> "Answered"
        "no_answer" -> "No answer"
        "busy" -> "Busy"
        "switched_off" -> "Switched off"
        "zero_talk" -> "No conversation"
        "failed" -> "Call failed"
        else -> "Not connected"
    }

    data class QuickResult(
        val item: MissionItem,
        val attemptResult: String,
        val retryFollowupId: String?,
        val retryDueAt: Long?,
    )

    /**
     * The newest attempt on this lead / phone since the call started (2 min
     * slack), shown only when it settled as not connected.
     */
    fun quickResult(items: List<MissionItem>, leadId: String?, phone: String?, startedAt: Long): QuickResult? {
        val last10 = phone?.filter { it.isDigit() }?.takeLast(10)?.takeIf { it.length == 10 }
        val mine = items.filter { i ->
            (leadId != null && (i.leadId == leadId || i.coreLeadId == leadId)) ||
                (last10 != null && i.phone?.filter { it.isDigit() }?.takeLast(10) == last10)
        }
        val attempt = mine.filter { (it.lastAttemptAt ?: 0) >= startedAt - 120_000L }
            .maxByOrNull { it.lastAttemptAt ?: 0 } ?: return null
        val result = attempt.lastAttemptResult ?: return null
        if (result !in RETRY_RESULTS) return null
        // The retry row may carry only the lead id (no phone): match it on the attempt's lead too.
        val attemptLead = attempt.leadId ?: attempt.coreLeadId
        val related = (mine + items.filter { i -> attemptLead != null && (i.leadId == attemptLead || i.coreLeadId == attemptLead) })
            .distinctBy { it.id }
        val retry = related.firstOrNull { it.autoRetryFollowupId != null }
            ?: related.firstOrNull { it.isAutomaticRetry && it.workState == "call_due" }
        return QuickResult(
            item = attempt,
            attemptResult = result,
            retryFollowupId = retry?.autoRetryFollowupId ?: retry?.coreFollowupId?.takeIf { retry.isAutomaticRetry },
            retryDueAt = retry?.autoRetryDueAt ?: retry?.dueAt?.takeIf { retry.isAutomaticRetry },
        )
    }

    /** "No answer · retry at 14:20" / "… automatic retry at 10:00 tomorrow" / "… no automatic retry scheduled". */
    fun line(q: QuickResult, nowMs: Long): String {
        val label = attemptLabel(q.attemptResult)
        val due = q.retryDueAt ?: return "$label · no automatic retry scheduled"
        val today = MyWorkFormat.dayKey(nowMs)
        val tomorrow = MyWorkFormat.dayKey(nowMs + 24 * 60 * 60_000L)
        return when (MyWorkFormat.dayKey(due)) {
            today -> "$label · retry at ${MyWorkFormat.timeOnly(due)}"
            tomorrow -> "$label · automatic retry at ${MyWorkFormat.timeOnly(due)} tomorrow"
            else -> "$label · retry ${SimpleDateFormat("EEE dd MMM, HH:mm", Locale.US).apply { timeZone = MyWorkFormat.IST }.format(Date(due))}"
        }
    }
}
