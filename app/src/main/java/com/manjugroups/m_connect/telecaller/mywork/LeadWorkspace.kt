package com.manjugroups.m_connect.telecaller.mywork

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.manjugroups.m_connect.telecaller.core.TelecallerCoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Native sections share the existing lead/call owner; selecting a section never places a call. */
enum class LeadWorkspaceSection(val label: String) {
    SUMMARY("Summary"), PROFILE("Profile"), CALLS("Calls"), VERIFICATION("Call verification"), HISTORY("History")
}

data class LeadOutcomeHistoryRow(val outcome: String, val notes: String?, val savedBy: String?, val savedAt: Long?, val callAt: Long?)
/** A local projection of the existing authorized timeline, with no additional request or write. */
object LeadOutcomeHistory {
    const val fieldVisitNotice = "Field visit history is not available in this mobile build. This does not mean there are no visits."
    fun rows(calls: List<TimelineCall>): List<LeadOutcomeHistoryRow> = calls.mapNotNull { call ->
        val outcome = call.confirmedOutcome?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        LeadOutcomeHistoryRow(outcome, call.confirmedRemarks?.trim()?.takeIf { it.isNotEmpty() },
            call.confirmedByName?.trim()?.takeIf { it.isNotEmpty() }, call.confirmedAt, call.callAt)
    }.sortedByDescending { it.savedAt ?: it.callAt ?: Long.MIN_VALUE }
}
data class LeadReviewBanner(val title: String, val description: String)
object LeadWorkspaceReview {
    fun call(data: LeadTimelineData, entryId: String?): TimelineCall? =
        if (entryId != null) data.calls.firstOrNull { it.callEntryId == entryId }
        else data.calls.maxByOrNull { it.callAt ?: Long.MIN_VALUE }
    fun banner(status: String?, call: TimelineCall?): LeadReviewBanner? = when (status) {
        null -> null
        "completed" -> LeadReviewBanner("Call review completed", "The call review is complete. Saved decisions are listed in Call verification.")
        "skipped" -> LeadReviewBanner("No AI review needed", "No meaningful conversation or recording is available for this review.")
        "failed" -> LeadReviewBanner("AI review unavailable", "Review the available call details and confirm the final outcome manually.")
        "agent_review" -> if (call?.summary.isNullOrBlank())
            LeadReviewBanner("AI summary unavailable", "Review the available recording or call details before confirming the outcome.")
        else LeadReviewBanner("AI review ready", "Review the transcript and AI brief, then choose and confirm the final outcome.")
        else -> LeadReviewBanner("AI review processing", "The review is still processing. Any suggested outcome needs staff confirmation.")
    }
}

data class VerifiedCall(
    val id: String, val coreId: String?, val at: Long?, val status: String?, val direction: String?,
    val agent: String?, val durationSeconds: Int?, val talkSeconds: Int?, val feedback: String?,
    val suggestedNextStep: String?, val confirmedOutcome: String?, val confirmedNotes: String?,
    val confirmedBy: String?, val confirmedAt: Long?, val followupDate: String?, val followupStatus: String?,
    val objections: List<String>, val transcriptPreview: String?, val agentScore: Double?, val qualityScore: Double?,
)
data class LegacyCallOutcome(val id: String, val kind: String?, val status: String?, val notes: String?, val at: Long?, val dueDate: String?, val staff: String?)
data class LeadVerification(val calls: List<VerifiedCall>, val legacy: List<LegacyCallOutcome>) {
    companion object {
        /** Scoped Core projection. Missing/malformed/foreign data is never an empty success. */
        fun parse(raw: JsonElement?, expectedLead: String): LeadVerification? {
            if (raw == null || raw.isJsonNull) return null
            require(raw.isJsonObject) { "Call verification unavailable" }
            val root = raw.asJsonObject
            val lead = root.get("lead")?.takeIf { it.isJsonObject }?.asJsonObject
            require(lead != null && expectedLead in listOf(text(lead, "_id"), text(lead, "coreLeadId"))) { "Call verification unavailable" }
            fun rows(key: String): List<JsonObject> {
                val array = root.get(key)
                require(array?.isJsonArray == true) { "Call verification unavailable" }
                return array!!.asJsonArray.map {
                    require(it.isJsonObject) { "Call verification unavailable" }; it.asJsonObject
                }
            }
            val callRows = rows("calls")
            val calls = callRows.map { c ->
                val id = text(c, "callId") ?: throw IllegalArgumentException("Call verification unavailable")
                val followup = c.get("linkedFollowup")?.takeIf { it.isJsonObject }?.asJsonObject
                VerifiedCall(id, text(c, "coreCallId"), number(c, "callAt")?.toLong() ?: number(c, "creationTime")?.toLong(),
                    text(c, "status"), text(c, "callType"), text(c, "agentName") ?: text(c, "assignedToStaffName") ?: text(c, "agent"),
                    seconds(c.get("duration")), seconds(c.get("talkTime")), text(c, "summary"), text(c, "nextStep"),
                    text(c, "confirmedOutcome"), text(c, "confirmedNextStep") ?: text(c, "confirmedRemarks"),
                    text(c, "confirmedByName"), number(c, "confirmedAt")?.toLong(), followup?.let { text(it, "dueDate") },
                    followup?.let { text(it, "status") },
                    c.get("objections")?.takeIf { it.isJsonArray }?.asJsonArray?.mapNotNull { textValue(it) }.orEmpty(),
                    text(c, "transcriptPreview"), number(c, "agentScore"), number(c, "qualityScore"))
            }
            val legacy = rows("legacyFollowups").map { row ->
                LegacyCallOutcome(text(row, "_id") ?: throw IllegalArgumentException("Call verification unavailable"),
                    text(row, "kind"), text(row, "status"), text(row, "description") ?: text(row, "notes"),
                    number(row, "createdAt")?.toLong(), text(row, "dueDate"), text(row, "assignedToStaffName"))
            }
            require(calls.map { it.id }.distinct().size == calls.size && legacy.map { it.id }.distinct().size == legacy.size) { "Call verification unavailable" }
            return LeadVerification(calls.sortedByDescending { it.at ?: Long.MIN_VALUE }, legacy.sortedByDescending { it.at ?: Long.MIN_VALUE })
        }
        private fun textValue(value: JsonElement?) = value?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
            ?.asString?.trim()?.takeIf { it.isNotEmpty() }
        private fun text(o: JsonObject, key: String) = textValue(o.get(key))
        private fun number(o: JsonObject, key: String) = o.get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
            ?.asDouble?.takeIf { it.isFinite() }
        private fun seconds(value: JsonElement?) = CallTalkTime.parseSeconds(value)?.takeIf { it >= 0 }
    }
}

enum class LeadVerificationStatus { IDLE, LOADING, READY, UNAVAILABLE, FORBIDDEN }
data class LeadVerificationState(val status: LeadVerificationStatus = LeadVerificationStatus.IDLE, val data: LeadVerification? = null, val message: String? = null)

/** One explicit section read, no timer and no persistent or cross-sheet cache. */
class LeadVerificationController(private val source: MyWorkSource, private val leadId: String,
    private val scope: CoroutineScope, private val allowed: () -> Boolean) {
    private val mutable = MutableStateFlow(LeadVerificationState())
    val state = mutable.asStateFlow()
    private var identity: WorkSessionIdentity? = source.sessionIdentity()
    private var generation = 0L
    private var attempted = false
    private var visible = false
    private var job: Job? = null
    /** A rendered callback must still refer to this visible, current-session read snapshot. */
    fun owns(snapshot: LeadVerificationState): Boolean = visible && snapshot === mutable.value && allowed() &&
        (!source.requiresSessionBinding() || (identity != null && source.sessionIdentity() == identity))
    fun refreshIfVisible() { if (visible) activate(force = true) }
    fun sessionChanged() {
        val next = source.sessionIdentity()
        if (next == identity && allowed()) return
        generation++; job?.cancel(); job = null; identity = next; attempted = false
        mutable.value = LeadVerificationState()
    }
    fun deactivate() {
        visible = false
        if (job?.isActive == true) {
            generation++; job?.cancel(); job = null; attempted = false
            mutable.value = LeadVerificationState()
        }
    }
    fun activate(force: Boolean = false) {
        sessionChanged(); visible = true
        if (!allowed() || (source.requiresSessionBinding() && identity == null)) return
        if (job?.isActive == true || (attempted && !force)) return
        val actor = identity
        val receipt = ++generation
        val bound = source.forSession(actor)
        attempted = true
        mutable.value = LeadVerificationState(LeadVerificationStatus.LOADING)
        job = scope.launch {
            fun current() = visible && generation == receipt && allowed() &&
                (!source.requiresSessionBinding() || (actor != null && source.sessionIdentity() == actor))
            try {
                val data = bound.verification(leadId)
                if (!current()) return@launch
                mutable.value = if (data == null) LeadVerificationState(LeadVerificationStatus.UNAVAILABLE,
                    message = "Call verification isn't available for this customer.") else LeadVerificationState(LeadVerificationStatus.READY, data)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                if (!current()) return@launch
                val forbidden = error is TelecallerCoreException.NoTelecallerAccess ||
                    (error is TelecallerCoreException.Core && error.coreMessage.startsWith("FORBIDDEN"))
                mutable.value = LeadVerificationState(if (forbidden) LeadVerificationStatus.FORBIDDEN else LeadVerificationStatus.UNAVAILABLE,
                    message = if (forbidden) "You don't have access to this customer's call verification." else "Couldn't load call verification. Try again.")
            }
        }
    }
}
