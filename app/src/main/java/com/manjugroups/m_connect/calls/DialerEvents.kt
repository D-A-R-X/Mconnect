package com.manjugroups.m_connect.calls

import com.manjugroups.m_connect.util.IndianDialNumber

/**
 * Reads the softphone's postMessage events (ModernDialerWebViewBridge) the same
 * way the web ModernDialerProvider does (readDialerSnapshot / readDialerSources).
 */
object DialerEventReader {

    val NUMBER_FIELDS = listOf(
        "from", "caller", "callerNumber", "fromNumber", "phone", "phoneNumber",
        "number", "remoteNumber", "customerNumber",
    )
    val OUTBOUND_FIELDS = listOf("to", "destination", "dialedNumber", "targetNumber")
    val CALL_ID_FIELDS = listOf("callId", "id", "callSessionId", "asterCallId")

    fun sources(payload: Map<String, Any?>): List<Map<*, *>> {
        val out = mutableListOf<Map<*, *>>()
        for (field in listOf("call", "activeCall", "currentCall", "session")) {
            (payload[field] as? Map<*, *>)?.let(out::add)
        }
        out += payload
        return out
    }

    fun string(payload: Map<String, Any?>, fields: List<String>): String? {
        for (source in sources(payload)) {
            for (field in fields) {
                when (val value = source[field]) {
                    is String -> value.trim().takeIf { it.isNotEmpty() }?.let { return it }
                    is Number -> {
                        val d = value.toDouble()
                        if (d.isFinite()) {
                            return if (d == Math.floor(d) && Math.abs(d) < 1e15) d.toLong().toString() else d.toString()
                        }
                    }
                }
            }
        }
        return null
    }

    fun progressStatus(payload: Map<String, Any?>): String =
        ((payload["status"] as? String) ?: (payload["state"] as? String))
            .orEmpty().trim().lowercase().replace(Regex("[\\s-]+"), "_")

    private val PROGRESS_ANSWERED = setOf("answered", "connected", "in_call", "active")
    private val PROGRESS_ENDED = setOf("ended", "completed", "hangup", "hung_up")
    private val BRIDGE_PROGRESS_FAILED = setOf("failed", "busy", "rejected", "unavailable")

    val WEB_PROGRESS_FAILED = setOf(
        "failed", "busy", "rejected", "unavailable", "congestion", "no_answer", "noanswer", "not_found", "invalid",
    )

    fun toInput(type: String, payload: Map<String, Any?>, now: Long): CallInput? = when (type) {
        "call:incoming" -> CallInput.BridgeIncoming(string(payload, NUMBER_FIELDS), now)
        "call:ringing-out" -> CallInput.Ringing(string(payload, OUTBOUND_FIELDS), now)
        "call:picked-up" -> CallInput.PickedUp
        "call:answered" -> CallInput.Answered(now)
        "call:progress" -> when (progressStatus(payload)) {
            in PROGRESS_ANSWERED -> CallInput.Answered(now)
            in PROGRESS_ENDED -> CallInput.Ended(CallInput.EndKind.NORMAL, null, now)
            in BRIDGE_PROGRESS_FAILED -> CallInput.Ended(CallInput.EndKind.FAILED, null, now)
            else -> null
        }
        "call:ended" -> CallInput.Ended(CallInput.EndKind.NORMAL, null, now)
        "call:error" -> CallInput.Ended(CallInput.EndKind.FAILED, payload["message"] as? String, now)
        "call:incoming-suppressed" -> CallInput.Ended(CallInput.EndKind.SUPPRESSED, null, now)
        ModernDialerEventTypes.LOCAL_CALL_FINISHED -> when (payload["status"] as? String) {
            "failed" -> CallInput.Ended(CallInput.EndKind.FAILED, null, now)
            "missed" -> CallInput.Ended(CallInput.EndKind.SUPPRESSED, null, now)
            else -> CallInput.Ended(CallInput.EndKind.NORMAL, null, now)
        }
        else -> null
    }
}

/** Synthetic events the bridge adds next to the softphone's own. */
object ModernDialerEventTypes {
    const val LOCAL_CALL_SENT = "local:call-sent"
    const val LOCAL_CALL_FINISHED = "local:call-finished"
}

/**
 * Which canonical dialer call an outbound purpose belongs to, and the 0 / 1 / 3 / 7 s
 * retry of core `calls/tagPurpose`.
 */
class PurposeIntent(
    val purpose: CallPurpose,
    val destination: String,
    val sessionToken: String?,
) {
    var sentAt: Long? = null
    var callId: String? = null
    var started = false
    var terminal = false
    var settled = false
}

object CallPurposeAttribution {
    val RETRY_DELAYS_MS: List<Long> = listOf(0L, 1_000L, 3_000L, 7_000L)
    const val STATUS_PENDING = "pending"
    private val PLACEHOLDER_IDS = setOf("placing", "ringing", "active")
    private const val BIND_WINDOW_MS = 30_000L

    enum class Phase { STARTED, TERMINAL }

    fun toDialableDigits(value: String?): String {
        val digits = value?.filter { it.isDigit() }.orEmpty()
        return if (digits.isEmpty()) "" else IndianDialNumber.normalize(digits).filter { it.isDigit() }
    }

    fun correlate(
        requestDestination: String?,
        eventDestination: String?,
        eventCallId: String?,
        correlatedCallId: String?,
    ): String? {
        val eventId = eventCallId?.trim()?.takeIf { it.isNotEmpty() }
        val known = correlatedCallId?.trim()?.takeIf { it.isNotEmpty() }
        if (known != null) return if (eventId == known) known else null
        val request = toDialableDigits(requestDestination)
        val event = toDialableDigits(eventDestination)
        return if (request.isNotEmpty() && event.isNotEmpty() && request == event) eventId else null
    }

    fun bindCallId(intent: PurposeIntent, eventCallId: String?, eventTo: String?, now: Long): String? {
        val callId = eventCallId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (callId in PLACEHOLDER_IDS) return null
        val sentAt = intent.sentAt ?: return null
        if (intent.callId == null && (now - sentAt > BIND_WINDOW_MS || now < sentAt)) return null
        return correlate(intent.destination, eventTo, callId, intent.callId)
    }

    fun phaseOf(type: String, payload: Map<String, Any?>): Phase? {
        val terminal = type == "call:ended" || type == "call:error" ||
            (type == "call:progress" && DialerEventReader.progressStatus(payload) in DialerEventReader.WEB_PROGRESS_FAILED)
        return when {
            terminal -> Phase.TERMINAL
            type in STARTED_TYPES -> Phase.STARTED
            else -> null
        }
    }

    private val STARTED_TYPES = setOf("call:ringing-out", "call:answered", "call:picked-up", "call:progress")

    suspend fun record(
        write: suspend () -> String,
        isCurrentSession: () -> Boolean,
        sleep: suspend (Long) -> Unit,
    ): String? {
        for (delayMs in RETRY_DELAYS_MS) {
            if (delayMs > 0) sleep(delayMs)
            if (!isCurrentSession()) return null
            val status = write()
            if (status != STATUS_PENDING) return status
        }
        return null
    }
}
