package com.manjugroups.m_connect.telecaller.outcome

import android.content.Context
import com.google.gson.JsonElement
import com.manjugroups.m_connect.auth.SessionManager
import com.manjugroups.m_connect.telecaller.core.TelecallerCore
import com.manjugroups.m_connect.telecaller.core.TelecallerCoreClient
import com.manjugroups.m_connect.telecaller.mywork.MissionParser

/** Receipt from core outcomes/save. */
data class OutcomeReceipt(val applied: Boolean, val result: String?, val workItemAlreadyClosed: String?)

/** Core calls the outcome sheet needs; a fake in tests. */
interface OutcomeSource {
    /** Staff id core uses for own-scope slot reads. */
    fun staffId(): String?
    /** The signed-in session; a change mid-save cancels the remaining writes. */
    fun sessionIdentity(): String? = staffId()
    suspend fun availableSlots(dueDate: String, leadId: String): List<FollowUpSlot>
    suspend fun createFollowUp(data: Map<String, Any?>): String
    suspend fun updateLeadStatus(leadId: String, status: String, remarks: String?, extras: Map<String, Any?> = emptyMap())
    suspend fun saveOutcome(data: Map<String, Any?>, idempotencyKey: String): OutcomeReceipt
    suspend fun rescheduleFollowUp(followupId: String, dueDate: String, dueTime: String)

    /** Convex complaints.raiseSupportTicketFromCall via /api/mobile/telecaller/support-ticket → ticketId. */
    suspend fun raiseSupportTicket(target: OutcomeTarget, draft: OutcomeDraft): String = throw UnsupportedOperationException()
    /** Convex otherTopics.save via /api/mobile/telecaller/other-topic → row id. */
    suspend fun saveOtherTopic(target: OutcomeTarget, draft: OutcomeDraft): String? = throw UnsupportedOperationException()
    suspend fun otherTopicOrgTypes(): List<String> = emptyList()
    suspend fun addOtherTopicOrgType(name: String): String = name
}

class CoreOutcomeSource(private val context: Context) : OutcomeSource {
    override fun sessionIdentity(): String? = SessionManager(context).token
    private val client: TelecallerCoreClient get() = TelecallerCore.client(context)

    override fun staffId(): String? = SessionManager(context).staffId

    override suspend fun availableSlots(dueDate: String, leadId: String): List<FollowUpSlot> {
        val staff = staffId() ?: return emptyList()
        return OutcomeParsers.slots(
            client.call("followups", "availableSlots", mapOf("assignedToStaffId" to staff, "dueDate" to dueDate, "leadId" to leadId)),
        )
    }

    override suspend fun createFollowUp(data: Map<String, Any?>): String =
        OutcomeParsers.followUpId(client.call("followups", "createRow", data))
            ?: throw IllegalStateException("The follow-up was not created. Try again.")

    override suspend fun updateLeadStatus(leadId: String, status: String, remarks: String?, extras: Map<String, Any?>) {
        client.call("leads", "update", linkedMapOf<String, Any?>("id" to leadId, "followUpStatus" to status, "followUpRemarks" to remarks) + extras)
    }

    override suspend fun saveOutcome(data: Map<String, Any?>, idempotencyKey: String): OutcomeReceipt =
        OutcomeParsers.receipt(client.call("outcomes", "save", data, idempotencyKey))

    override suspend fun rescheduleFollowUp(followupId: String, dueDate: String, dueTime: String) {
        client.call("followups", "updateRow", mapOf("id" to followupId, "dueDate" to dueDate, "dueTime" to dueTime))
    }

}

/** The server doesn't have the mobile route yet (Convex not deployed with it). */
class MobileRouteMissing : IllegalStateException("This needs a newer server. Ask the admin to update the server.")

/** Reads the Convex mobile routes' { success, data } / { success:false, error } answers. */
object ConvexMobileReply {
    fun data(response: retrofit2.Response<com.google.gson.JsonObject>): JsonElement? {
        val body = response.body()
        if (response.isSuccessful && body != null && MissionParser.bool(body, "success") != false) {
            return body.get("data")?.takeIf { !it.isJsonNull }
        }
        val error = body?.let { MissionParser.str(it, "error") } ?: runCatching {
            com.google.gson.JsonParser.parseString(response.errorBody()?.string().orEmpty()).asJsonObject
                .let { MissionParser.str(it, "error") }
        }.getOrNull()
        if (response.code() == 404 && error == null) throw MobileRouteMissing()
        throw IllegalStateException(
            when {
                response.code() == 401 -> "Your session has expired. Please sign in again."
                else -> error ?: "Something went wrong (HTTP ${response.code()})"
            },
        )
    }
}

object OutcomeParsers {
    fun slots(element: JsonElement?): List<FollowUpSlot> {
        val o = element?.takeIf { it.isJsonObject }?.asJsonObject ?: return emptyList()
        return o.get("slots")?.takeIf { it.isJsonArray }?.asJsonArray?.mapNotNull { e ->
            val s = e.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            val time = MissionParser.str(s, "time") ?: return@mapNotNull null
            FollowUpSlot(
                time = time,
                label = MissionParser.str(s, "label") ?: OutcomeRules.slotLabel(time),
                available = MissionParser.bool(s, "available") ?: false,
                reason = MissionParser.str(s, "reason"),
            )
        }.orEmpty()
    }

    /** createRow answers a bare id string (sometimes wrapped); accept both. */
    fun followUpId(element: JsonElement?): String? {
        if (element == null || element.isJsonNull) return null
        if (element.isJsonPrimitive) return element.asString.takeIf { it.isNotBlank() }
        val o = element.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        return MissionParser.str(o, "id") ?: MissionParser.str(o, "_id") ?: MissionParser.str(o, "followupId")
    }

    fun receipt(element: JsonElement?): OutcomeReceipt {
        val o = element?.takeIf { it.isJsonObject }?.asJsonObject
        return OutcomeReceipt(
            applied = o?.let { MissionParser.bool(it, "applied") } ?: true,
            result = o?.let { MissionParser.str(it, "result") },
            workItemAlreadyClosed = o?.let { MissionParser.str(it, "workItemAlreadyClosed") },
        )
    }
}

/**
 * The save, in the web's order:
 * Follow-up → createRow (once per draft) → outcomes/save(linkedFollowupId);
 * Not Interested / Complaint → leads/update → outcomes/save;
 * Invalid lead / Job enquiry → outcomes/save.
 * Returns the draft with the created follow-up id so a retry reuses it.
 */
class OutcomeSaver(private val source: OutcomeSource, private val clock: () -> Long = System::currentTimeMillis) {

    sealed class Result {
        data class Saved(val receipt: OutcomeReceipt) : Result()
        data class Invalid(val message: String) : Result()
        data class Failed(val message: String, val draft: OutcomeDraft) : Result()
    }

    suspend fun save(target: OutcomeTarget, input: OutcomeDraft): Result {
        OutcomeRules.validate(input, clock())?.let { return Result.Invalid(it) }
        val session = source.sessionIdentity()
        val actor = source.staffId()
        if (session == null || actor == null || (input.actorKey != null && input.actorKey != actor)) {
            return Result.Invalid("Session changed. Reopen this outcome.")
        }
        fun requireCurrent() {
            if (source.sessionIdentity() != session) throw kotlinx.coroutines.CancellationException("Session changed")
        }
        var draft = input.copy(saveNonce = input.saveNonce ?: java.util.UUID.randomUUID().toString(), actorKey = actor)
        return try {
            requireCurrent()
            var linked: String? = null
            // web: Support raises the Convex ticket first (once per draft), Other topic saves its row first.
            if (draft.flow == OutcomeFlow.SUPPORT && draft.createdTicketId == null) {
                draft = draft.copy(createdTicketId = source.raiseSupportTicket(target, draft))
            }
            if (draft.flow == OutcomeFlow.OTHER_TOPIC && draft.otherTopicId == null) {
                requireCurrent()
                draft = draft.copy(otherTopicId = source.saveOtherTopic(target, draft) ?: "saved")
            }
            if (draft.flow == OutcomeFlow.FOLLOW_UP) {
                requireCurrent()
                linked = draft.createdFollowupId ?: source.createFollowUp(OutcomeRules.followUpRequest(target, draft))
                draft = draft.copy(createdFollowupId = linked)
            }
            OutcomeRules.leadStatusBeforeSave(draft.flow)?.let { status ->
                requireCurrent()
                source.updateLeadStatus(target.leadId, status, OutcomeRules.remarks(draft), OutcomeRules.leadUpdateExtras(draft))
            }
            val request = OutcomeRules.saveRequest(target, draft, linked)
            requireCurrent()
            val key = OutcomeRules.idempotencyKey(request, actor, clock()) + ":" + draft.saveNonce
            val receipt = source.saveOutcome(request.filterValues { it != null }, key)
            // web: after a Support save the lead is set to support (best effort; a failure only warns).
            if (draft.flow == OutcomeFlow.SUPPORT) {
                requireCurrent()
                runCatching { source.updateLeadStatus(target.leadId, "support", OutcomeRules.remarks(draft)) }
            }
            Result.Saved(receipt)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            val message = e.message?.takeIf { it.isNotBlank() } ?: "The outcome was not saved. Try again."
            val prefix = when {
                draft.createdFollowupId != null && draft.flow == OutcomeFlow.FOLLOW_UP ->
                    "The follow-up is created, but the call outcome was not saved ($message). Press Save again to retry."
                draft.createdVisitId != null && (draft.flow == OutcomeFlow.FIX_VISIT || draft.flow == OutcomeFlow.CP_VISIT) ->
                    "The CP visit is created, but the call outcome was not saved ($message). Press Save again to retry."
                (draft.createdSiteVisitId != null || draft.createdHandoffId != null) && draft.flow == OutcomeFlow.SV ->
                    "The site visit is created, but the call outcome was not saved ($message). Press Save again to retry."
                draft.createdTicketId != null && draft.flow == OutcomeFlow.SUPPORT ->
                    "Support ticket ${draft.createdTicketId} is raised, but the call outcome was not saved ($message). Press Save again to retry; the same ticket is kept."
                draft.visitSummary != null && draft.flow == OutcomeFlow.ONLINE_MEET ->
                    "The online meeting is scheduled, but the call outcome was not saved ($message). Press Save again to retry."
                else -> message
            }
            Result.Failed(prefix, draft)
        }
    }
}
