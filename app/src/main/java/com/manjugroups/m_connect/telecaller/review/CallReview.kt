package com.manjugroups.m_connect.telecaller.review

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.manjugroups.m_connect.telecaller.mywork.CallTalkTime
import com.manjugroups.m_connect.telecaller.mywork.MissionParser
import com.manjugroups.m_connect.telecaller.mywork.TimelineCall
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Locale

/**
 * Call detail, recordings and AI review, read from core
 * (`calls/getById`, `calls/transcriptByCallId`).
 */
object RecordingUrl {
    private val STORAGE_HOSTS = setOf("storage.theairix.com", "storage.aivida.in")
    private val WORKSPACES = setOf("mfpl", "aivida")

    fun resolve(raw: String?, storageBase: String): String? {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() && it != "null" && it != "undefined" } ?: return null
        val base = storageBase.trimEnd('/')
        val url = value.toHttpUrlOrNull()
        if (url != null) {
            if (url.host in STORAGE_HOSTS) {
                val seg = url.pathSegments.filter { it.isNotBlank() }
                val i = seg.indexOf("files")
                if (i >= 0 && seg.size > i + 2 && seg[i + 1] in WORKSPACES) {
                    return "$base/api/storage/files/${seg[i + 2]}?purpose=telecaller.recording&workspaceId=${seg[i + 1]}"
                }
                if (i >= 0 && seg.size > i + 1) {
                    return "$base/api/storage/files/${seg[i + 1]}?purpose=telecaller.recording&workspaceId=mfpl"
                }
            }
            url.queryParameter("storageId")?.takeIf { it.isNotBlank() }?.let { return "$base/api/storage/files/$it" }
            val seg = url.pathSegments.filter { it.isNotBlank() }
            val i = seg.indexOf("files")
            if (i > 0 && seg[i - 1] == "storage" && seg.size > i + 1 && url.host !in STORAGE_HOSTS) {
                return "$base/api/storage/files/${seg[i + 1]}"
            }
            return value.takeIf { url.isHttps }
        }
        if (value.startsWith("/")) return base + value
        return "$base/api/storage/files/$value"
    }

    /** Only our own storage proxy may receive the session token. */
    fun needsSession(url: String, storageBase: String): Boolean {
        val u = url.toHttpUrlOrNull() ?: return false
        val b = storageBase.toHttpUrlOrNull() ?: return false
        return u.isHttps && b.isHttps && u.host == b.host && u.port == b.port &&
            u.username.isEmpty() && u.password.isEmpty() && u.encodedPath.startsWith("/api/storage/files/")
    }
}

data class TranscriptTurnView(val startSec: Double?, val role: String, val text: String)

data class TranscriptData(
    val id: String?,
    val status: String?,
    val entries: List<RawTurn>,
    val agentSpeakerId: String?,
    val fullText: String?,
) {
    data class RawTurn(val speakerId: String, val text: String, val startSec: Double?, val endSec: Double?)
}

object TranscriptSpeakers {

    fun key(raw: String?): String? {
        val s = raw?.trim()?.lowercase(Locale.US) ?: return null
        if (s.isEmpty() || s == "unknown" || s == "none" || s == "-") return null
        Regex("""^(?:speaker[ _]?)?0*(\d+)$""").matchEntire(s)?.let { return "n:${it.groupValues[1].toInt()}" }
        if (s in setOf("agent", "telecaller", "staff", "executive")) return "role:agent"
        if (s in setOf("customer", "client", "lead")) return "role:customer"
        return "id:$s"
    }

    private val SELF_INTRO = Regex(
        """\b(i am|i'm|this is|myself)\b.*\bcalling from\b|\bcalling from (manju|airix|aivida)\b""",
        RegexOption.IGNORE_CASE,
    )

    fun agentKey(t: TranscriptData): String? {
        val voices = t.entries.mapNotNull { key(it.speakerId) }.distinct()
        if (voices.isEmpty()) return null
        var agent: String? = key(t.agentSpeakerId)?.takeIf { it in voices }
            ?: voices.firstOrNull { it == "role:agent" }
            ?: when {
                voices.size >= 2 -> if ("n:0" in voices) "n:0" else voices.first()
                else -> null
            }
        val introducers = t.entries
            .filter { (it.startSec ?: 0.0) <= 20.0 && SELF_INTRO.containsMatchIn(it.text) }
            .mapNotNull { key(it.speakerId) }.distinct()
        if (introducers.size == 1 && introducers[0] != agent) agent = introducers[0]
        return agent
    }

    fun turns(t: TranscriptData): List<TranscriptTurnView> {
        val voices = t.entries.mapNotNull { key(it.speakerId) }.distinct()
        val agent = agentKey(t)
        return t.entries.filter { it.text.isNotBlank() }.map { e ->
            val k = key(e.speakerId)
            val role = when {
                k != null && k == agent -> "Agent"
                k == "role:customer" -> "Customer"
                voices.size == 2 && agent != null && k != null -> "Customer"
                else -> "Speaker"
            }
            TranscriptTurnView(e.startSec, role, e.text.trim())
        }
    }

    fun swappedAgentSpeakerId(t: TranscriptData): String? {
        val voices = t.entries.mapNotNull { key(it.speakerId) }.distinct()
        if (voices.size < 2) return null
        val agent = agentKey(t)
        val other = voices.firstOrNull { it != agent } ?: return null
        return when {
            other.startsWith("n:") -> other.removePrefix("n:").takeIf { it == "0" || it == "1" }
            other == "role:agent" -> "agent"
            other == "role:customer" -> "customer"
            else -> null
        }
    }

    fun clock(sec: Double?): String {
        val s = (sec ?: 0.0).toInt().coerceAtLeast(0)
        return "%d:%02d".format(Locale.US, s / 60, s % 60)
    }
}

object QuestionCoverage {
    data class Field(val key: String, val label: String, val critical: Boolean, val ai: Boolean = true)
    data class Row(val field: Field, val status: String)

    val FIELDS = listOf(
        Field("organizationType", "Organization type", true, ai = false),
        Field("organizationName", "Organization name", true, ai = false),
        Field("name", "POC (Person of Contact)", true),
        Field("altMobile", "Alternate mobile / email", false),
        Field("city", "City", true),
        Field("address", "Address", false),
        Field("pincode", "Pincode", false),
        Field("visitDate", "Visit slot", false),
        Field("reviewDate", "Follow-up date & time", true),
    )

    fun rows(requiredCoverage: Map<String, String>): List<Row> {
        val rows = FIELDS.filter { it.ai }.map { f ->
            val raw = requiredCoverage[f.key]?.lowercase(Locale.US)
            Row(f, if (raw in setOf("collected", "partial", "missed", "na")) raw!! else "missed")
        }
        fun rank(r: Row) = when (r.status) {
            "missed" -> if (r.field.critical) 0 else 1
            "partial" -> if (r.field.critical) 2 else 3
            "collected" -> 4
            else -> 5
        }
        return rows.sortedBy(::rank)
    }

    fun criticalMissing(rows: List<Row>): Int = rows.count { it.field.critical && it.status == "missed" }

    fun label(status: String): String = when (status) {
        "collected" -> "Collected"
        "partial" -> "Partial"
        "na" -> "Not needed"
        else -> "Missed"
    }
}

data class CallDetail(
    val call: TimelineCall,
    val clientName: String?,
    val phone: String?,
    val leadId: String?,
    val hangupBy: String?,
    val summary: String?,
    val sentiment: String?,
    val agentScore: Double?,
    val qualityScore: Double?,
    val infoGathering: Double?,
    val decisionAction: String?,
    val decisionTemperature: String?,
    val decisionConfidence: Double?,
    val decisionReason: String?,
    val nextStep: String?,
    val objections: List<String>,
    val requiredCoverage: Map<String, String>,
    val analysisStatus: String?,
)

object CallDetailParser {

    fun parse(element: JsonElement?): CallDetail? {
        val o = element?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        val analysis = obj(o, "latestAnalysis")
        val decision = analysis?.let { obj(it, "leadDecision") }
        val outcome = analysis?.let { obj(it, "callOutcome") }
        val breakdown = analysis?.let { obj(it, "agentBreakdown") }
        val call = TimelineCall(
            callId = s(o, "_id") ?: s(o, "coreId"),
            coreCallId = s(o, "coreId"),
            callAt = MissionParser.long(o, "callAt") ?: MissionParser.long(o, "_creationTime"),
            status = s(o, "status"),
            asterCallStatus = s(o, "asterCallStatus"),
            callType = s(o, "callType") ?: s(o, "reportingCallType"),
            durationSec = listOf("duration", "talkTime").firstNotNullOfOrNull { CallTalkTime.parseSeconds(o.get(it))?.takeIf { v -> v > 0 } },
            talkTimeSec = CallTalkTime.parseSeconds(o.get("talkTime"))?.takeIf { it > 0 },
            recordingUrl = s(o, "recordingUrl") ?: s(o, "recordLocation"),
            agentName = s(o, "agentName") ?: s(o, "handlerName") ?: s(o, "assignedToStaffName") ?: s(o, "agent"),
            summary = analysis?.let { s(it, "summary") } ?: s(o, "aiSummary"),
            aiAction = decision?.let { s(it, "action") } ?: s(o, "aiCallStatus"),
            agentScore = analysis?.let { MissionParser.double(it, "agentScore") } ?: MissionParser.double(o, "aiAgentScore"),
            analysisStatus = analysis?.let { s(it, "status") },
        )
        return CallDetail(
            call = call,
            clientName = s(o, "clientName"),
            phone = s(o, "phoneNumber"),
            leadId = s(o, "externalLeadId"),
            hangupBy = s(o, "hangupBy"),
            summary = call.summary,
            sentiment = analysis?.let { s(it, "sentiment") },
            agentScore = call.agentScore,
            qualityScore = analysis?.let { MissionParser.double(it, "qualityScore") } ?: MissionParser.double(o, "aiQualityScore"),
            infoGathering = breakdown?.let { MissionParser.double(it, "infoGathering") },
            decisionAction = call.aiAction,
            decisionTemperature = decision?.let { s(it, "temperature") },
            decisionConfidence = decision?.let { MissionParser.double(it, "confidence") },
            decisionReason = decision?.let { s(it, "reason") },
            nextStep = outcome?.let { s(it, "nextStep") },
            objections = outcome?.get("objections")?.takeIf { it.isJsonArray }?.asJsonArray
                ?.mapNotNull { e -> e.takeIf { it.isJsonPrimitive }?.asString?.trim()?.takeIf { it.isNotEmpty() } }.orEmpty(),
            requiredCoverage = analysis?.let { obj(it, "requiredCoverage") }?.entrySet()
                ?.mapNotNull { (k, v) -> v.takeIf { it.isJsonPrimitive }?.asString?.let { k to it } }?.toMap().orEmpty(),
            analysisStatus = call.analysisStatus,
        )
    }

    fun transcript(element: JsonElement?): TranscriptData? {
        val o = element?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        val entries = o.get("diarizedEntries")?.takeIf { it.isJsonArray }?.asJsonArray?.mapNotNull { e ->
            val t = e.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            TranscriptData.RawTurn(
                speakerId = s(t, "speakerId") ?: "",
                text = s(t, "transcript") ?: s(t, "text") ?: return@mapNotNull null,
                startSec = MissionParser.double(t, "startTime"),
                endSec = MissionParser.double(t, "endTime"),
            )
        }.orEmpty()
        return TranscriptData(
            id = s(o, "_id") ?: s(o, "coreId"),
            status = s(o, "status"),
            entries = entries,
            agentSpeakerId = s(o, "agentSpeakerId"),
            fullText = s(o, "translatedText") ?: s(o, "fullText"),
        )
    }

    fun canRerun(detail: CallDetail, transcript: TranscriptData?): Boolean {
        val tStatus = transcript?.status?.lowercase(Locale.US) ?: detail.call.transcriptionStatus?.lowercase(Locale.US)
        return tStatus in setOf("failed", "transcribed") || detail.analysisStatus?.lowercase(Locale.US) == "failed" ||
            (tStatus == "completed" && detail.analysisStatus == null && detail.summary == null)
    }

    private fun obj(o: JsonObject, key: String): JsonObject? = o.get(key)?.takeIf { it.isJsonObject }?.asJsonObject
    private fun s(o: JsonObject, key: String): String? = MissionParser.str(o, key)
}
