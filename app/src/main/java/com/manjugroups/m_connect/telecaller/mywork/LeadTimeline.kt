package com.manjugroups.m_connect.telecaller.mywork

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import java.util.Locale

/**
 * AX-235: the lead pane, read from core `leads/getPhoneTimeline` (the same read
 * the web My Work lead pane polls every 15 s).
 */
data class TimelineLead(
    val id: String,
    val coreLeadId: String? = null,
    val leadCode: String? = null,
    val contactName: String? = null,
    val mobileNumber: String? = null,
    val email: String? = null,
    val source: String? = null,
    val followUpStatus: String? = null,
    val followUpRemarks: String? = null,
    val temperature: String? = null,
    val assignedToStaffId: String? = null,
    val assignedToStaffName: String? = null,
    val organizationName: String? = null,
    val organizationType: String? = null,
    val designation: String? = null,
    val location: String? = null,
    val whatsappNumber: String? = null,
    val interestedProduct: String? = null,
    val requirementNotes: String? = null,
)

data class TimelineCall(
    val callId: String?,
    val coreCallId: String? = null,
    val callAt: Long? = null,
    val status: String? = null,
    val asterCallStatus: String? = null,
    val callType: String? = null,
    val durationSec: Int? = null,
    val talkTimeSec: Int? = null,
    val recordingUrl: String? = null,
    val transcriptionStatus: String? = null,
    val agentName: String? = null,
    val summary: String? = null,
    val aiAction: String? = null,
    val aiTemperature: String? = null,
    val agentScore: Double? = null,
    val analysisStatus: String? = null,
    val transcriptId: String? = null,
    val callEntryId: String? = null,
    val callEntryStatus: String? = null,
    val confirmedOutcome: String? = null,
    val confirmedRemarks: String? = null,
    val confirmedByName: String? = null,
    val confirmedAt: Long? = null,
)

data class LeadTimelineData(
    val lead: TimelineLead,
    val calls: List<TimelineCall>,
    val totalCalls: Int,
    val summary: String? = null,
    val profile: LeadProfileSnapshot? = null,
) {
    /** The latest call that has an AI summary (the web's "AI brief"). */
    val latestAnalysed: TimelineCall? get() = calls.firstOrNull { !it.summary.isNullOrBlank() }
}

object LeadTimelineParser {

    fun parse(element: JsonElement?): LeadTimelineData? {
        val root = element?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        val main = obj(root, "mainLead") ?: return null
        val agg = obj(root, "aggregatedProfile")
        val manual = obj(main, "manualProfile")
        val id = s(main, "_id") ?: s(main, "coreLeadId") ?: return null
        val lead = TimelineLead(
            id = id,
            coreLeadId = s(main, "coreLeadId"),
            leadCode = s(main, "leadCode"),
            contactName = s(main, "contactName") ?: agg?.let { s(it, "clientName") },
            mobileNumber = s(main, "mobileNumber"),
            email = s(main, "emailId"),
            source = s(main, "source"),
            followUpStatus = s(main, "followUpStatus"),
            followUpRemarks = s(main, "followUpRemarks"),
            temperature = s(main, "temperature") ?: s(main, "aiLeadStatus"),
            assignedToStaffId = s(main, "assignedToStaffId") ?: obj(main, "assignedStaff")?.let { s(it, "_id") ?: s(it, "id") },
            assignedToStaffName = s(main, "assignedToStaffName") ?: obj(main, "assignedStaff")?.let { s(it, "name") },
            organizationName = manual?.let { s(it, "organizationName") } ?: agg?.let { s(it, "organizationName") },
            organizationType = manual?.let { s(it, "organizationType") } ?: agg?.let { s(it, "organizationType") },
            designation = agg?.let { s(it, "designation") },
            location = s(main, "locationPreferred") ?: manual?.let { s(it, "city") ?: s(it, "location") },
            whatsappNumber = agg?.let { s(it, "whatsappNumber") },
            interestedProduct = agg?.let { s(it, "interestedProduct") },
            requirementNotes = agg?.let { s(it, "requirementNotes") },
        )
        val calls = root.get("calls")?.takeIf { it.isJsonArray }?.asJsonArray
            ?.mapNotNull { e -> e.takeIf { it.isJsonObject }?.asJsonObject?.let(::call) }
            .orEmpty()
        return LeadTimelineData(
            lead = lead,
            calls = calls,
            totalCalls = MissionParser.int(root, "totalCalls") ?: calls.size,
            summary = agg?.let { s(it, "summary") },
            profile = LeadProfileSnapshot.parse(root),
        )
    }

    private fun call(o: JsonObject): TimelineCall {
        val analysis = obj(o, "analysis")
        val decision = analysis?.let { obj(it, "leadDecision") }
        val transcript = obj(o, "transcript")
        return TimelineCall(
            callId = s(o, "callId"),
            coreCallId = s(o, "coreCallId"),
            callAt = MissionParser.long(o, "callAt") ?: MissionParser.long(o, "creationTime"),
            status = s(o, "status"),
            asterCallStatus = s(o, "asterCallStatus"),
            callType = s(o, "callType"),
            durationSec = listOf("callDuration", "durationSeconds", "talkTime", "duration")
                .firstNotNullOfOrNull { key -> CallTalkTime.parseSeconds(o.get(key))?.takeIf { it > 0 } },
            talkTimeSec = listOf("talkTime", "talkTimeSeconds")
                .firstNotNullOfOrNull { key -> CallTalkTime.parseSeconds(o.get(key))?.takeIf { it > 0 } },
            recordingUrl = s(o, "recordingUrl"),
            transcriptionStatus = s(o, "transcriptionStatus") ?: transcript?.let { s(it, "status") },
            agentName = s(o, "agentName") ?: s(o, "assignedToStaffName") ?: s(o, "agent"),
            summary = analysis?.let { s(it, "summary") },
            aiAction = decision?.let { s(it, "action") },
            aiTemperature = decision?.let { s(it, "temperature") },
            agentScore = analysis?.let { MissionParser.double(it, "agentScore") },
            analysisStatus = analysis?.let { s(it, "status") },
            transcriptId = transcript?.let { s(it, "_id") },
            callEntryId = s(o, "callEntryId"),
            callEntryStatus = s(o, "callEntryStatus"),
            confirmedOutcome = s(o, "confirmedOutcome"),
            confirmedRemarks = s(o, "confirmedRemarks"),
            confirmedByName = s(o, "confirmedByName"),
            confirmedAt = MissionParser.long(o, "confirmedAt"),
        )
    }

    private fun obj(o: JsonObject, key: String): JsonObject? = o.get(key)?.takeIf { it.isJsonObject }?.asJsonObject
    private fun s(o: JsonObject, key: String): String? = MissionParser.str(o, key)
}

/** AX-219 (web call-talk-time.ts): talk time when there was talk, else "0:35 ring" for a call that rang. */
object CallTalkTime {

    /** web normalizeAsterUiStatus: `status` first, then `asterCallStatus`. */
    fun uiStatus(call: TimelineCall): String {
        when (call.status?.trim()?.lowercase(Locale.US)?.replace(' ', '_')) {
            "abandon", "abandoned" -> return "abandoned"
            "no_answer", "noanswer", "not_answered" -> return "no_response"
            "busy" -> return "busy"
            "failed" -> return "failed"
            "answered", "completed", "connected" -> return "connected"
        }
        return when (call.asterCallStatus?.trim()?.uppercase(Locale.US)?.replace(' ', '_')) {
            "NOT_ANSWERED", "NO_ANSWER", "NOANSWER" -> "no_response"
            "ANSWERED" -> "connected"
            "BUSY" -> "busy"
            "FAILED" -> "failed"
            else -> "unknown"
        }
    }

    fun isAnswered(call: TimelineCall): Boolean = uiStatus(call) == "connected"

    /** Seconds from 35, "35", "00:00:35", "1:05" or "1m 5s". */
    fun parseSeconds(element: JsonElement?): Int? {
        val p = element?.takeIf { it.isJsonPrimitive }?.asJsonPrimitive ?: return null
        if (p.isNumber) return p.asDouble.takeIf { it.isFinite() }?.toInt()
        if (!p.isString) return null
        val raw = p.asString.trim().takeIf { it.isNotEmpty() } ?: return null
        raw.toDoubleOrNull()?.let { return it.toInt() }
        if (raw.contains(':')) {
            val parts = raw.split(':').map { it.trim().toIntOrNull() ?: return null }
            return parts.fold(0) { acc, n -> acc * 60 + n }
        }
        val m = Regex("""(?:(\d+)\s*h)?\s*(?:(\d+)\s*m)?\s*(?:(\d+)\s*s)?""").matchEntire(raw.lowercase(Locale.US))
            ?: return null
        val (h, mi, se) = m.destructured
        if (h.isEmpty() && mi.isEmpty() && se.isEmpty()) return null
        return (h.toIntOrNull() ?: 0) * 3600 + (mi.toIntOrNull() ?: 0) * 60 + (se.toIntOrNull() ?: 0)
    }

    fun label(call: TimelineCall): String? {
        val talk = call.talkTimeSec ?: 0
        if (talk > 0) return mmss(talk)
        val ring = call.durationSec ?: 0
        if (!isAnswered(call) && ring > 0) return "${mmss(ring)} ring"
        return if (isAnswered(call) && ring > 0) mmss(ring) else null
    }

    fun mmss(seconds: Int): String = "%d:%02d".format(Locale.US, seconds / 60, seconds % 60)

    fun statusLabel(call: TimelineCall): String = when (uiStatus(call)) {
        "connected" -> "Answered"
        "no_response" -> "No answer"
        "abandoned" -> "Abandoned"
        "busy" -> "Busy"
        "failed" -> "Failed"
        else -> "Call"
    }

    fun directionLabel(call: TimelineCall): String = when (call.callType?.uppercase(Locale.US)) {
        "INBOUND", "IN" -> "Incoming"
        "OUTBOUND", "OUT" -> "Outgoing"
        else -> "Call"
    }
}
