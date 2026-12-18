package com.manjugroups.m_connect.calls

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.manjugroups.m_connect.util.IndianDialNumber

/**
 * Core `leads/getDialerCallTarget` reply (telecaller-core compat.DialerTarget):
 * `{leadId, coreLeadId, leadCode, contactName, destination, displayLabel}`.
 */
data class DialerCallTarget(
    val leadId: String?,
    val coreLeadId: String?,
    val leadCode: String?,
    val contactName: String?,
    val destination: String,
    val displayLabel: String?,
)

object DialerCallTargetParser {
    /** Null when the reply has no callable destination. */
    fun parse(element: JsonElement?): DialerCallTarget? {
        val obj = element?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        val destination = str(obj, "destination")?.filter { it.isDigit() }?.takeIf { it.length >= 6 } ?: return null
        return DialerCallTarget(
            leadId = str(obj, "leadId"),
            coreLeadId = str(obj, "coreLeadId"),
            leadCode = str(obj, "leadCode"),
            contactName = str(obj, "contactName"),
            destination = destination,
            displayLabel = str(obj, "displayLabel"),
        )
    }

    /** Request body, as the web sends it once viewer keys are stripped: `{leadId}`. */
    fun request(leadId: String): Map<String, Any?> = mapOf("leadId" to leadId)

    private fun str(o: JsonObject, key: String): String? = o.get(key)
        ?.takeIf { it.isJsonPrimitive }
        ?.asString?.trim()?.takeIf { it.isNotEmpty() }
}

enum class LeadCallRoute { MMS, SIM, UNAVAILABLE }

data class LeadCallDecision(val route: LeadCallRoute, val note: String? = null)

/**
 * Which line a lead call uses: the Mconnect line whenever the staff member has
 * a Modern Dialer mapping; unavailable if the dialer config could not be reached.
 */
object LeadCallRouting {
    const val SIM_NOTE_NO_MAPPING =
        "Mconnect line isn't set up for your account, so this call uses your phone's SIM."
    const val SIM_NOTE_NO_GATE =
        "You don't have Mconnect dialer access, so this call uses your phone's SIM."
    const val UNAVAILABLE_NOTE =
        "Couldn't reach the dialer service. Check your connection and try again."

    fun decide(
        configReachable: Boolean,
        configured: Boolean,
        hasToken: Boolean,
        hasExtension: Boolean,
        dialerGate: Boolean = true,
    ): LeadCallDecision = when {
        !dialerGate -> LeadCallDecision(LeadCallRoute.SIM, SIM_NOTE_NO_GATE)
        !configReachable -> LeadCallDecision(LeadCallRoute.UNAVAILABLE, UNAVAILABLE_NOTE)
        !configured || !hasToken || !hasExtension -> LeadCallDecision(LeadCallRoute.SIM, SIM_NOTE_NO_MAPPING)
        else -> LeadCallDecision(LeadCallRoute.MMS)
    }

    /**
     * Number to send to the softphone: core's destination first, else the
     * phone the screen already showed (the web's optimistic-phone path).
     * Null when neither is callable.
     */
    fun destination(target: DialerCallTarget?, knownPhone: String?, scoped: Boolean = false): String? {
        val fromCore = target?.destination?.let(::dialable)
        if (scoped) return fromCore
        return fromCore ?: knownPhone?.let(::dialable)
    }

    fun displayName(target: DialerCallTarget?, knownName: String?): String? =
        knownName?.takeIf { it.isNotBlank() }
            ?: target?.contactName
            ?: target?.displayLabel

    private fun dialable(raw: String): String? {
        val digits = raw.filter { it.isDigit() }
        if (digits.length < 10) return null
        return IndianDialNumber.normalize(digits).filter { it.isDigit() }.takeIf { it.length >= 10 }
    }
}

/** One line of the live transcript (web TranscriptTurn). */
data class TranscriptTurn(val speaker: String, val text: String)

data class TranscriptState(
    val enabled: Boolean = false,
    val status: String = "idle",
    val error: String? = null,
    val turns: List<TranscriptTurn> = emptyList(),
    val partials: Map<String, String> = emptyMap(),
) {
    /** Nothing to show: the in-call screen hides the transcript card. */
    val isEmpty: Boolean get() = turns.isEmpty() && partials.values.none { it.isNotBlank() }

    /** Finished turns, then any in-progress partials, as "You: …" / "Customer: …". */
    fun lines(): List<String> {
        val out = turns.map { "${label(it.speaker)}: ${it.text}" }.toMutableList()
        for (speaker in listOf("customer", "agent")) {
            partials[speaker]?.trim()?.takeIf { it.isNotEmpty() }?.let { out += "${label(speaker)}: $it…" }
        }
        return out
    }

    private fun label(speaker: String) = if (speaker == "agent") "You" else "Customer"
}

/**
 * Holds the latest `transcript:update` snapshot. Each update carries the full
 * turn list (the web replaces its state the same way); at most [maxTurns] are kept.
 */
class TranscriptBuffer(private val maxTurns: Int = 60) {
    var state: TranscriptState = TranscriptState()
        private set

    fun apply(payload: Map<String, Any?>): TranscriptState {
        val turns = (payload["turns"] as? List<*>).orEmpty().mapNotNull { raw ->
            val turn = raw as? Map<*, *> ?: return@mapNotNull null
            val speaker = turn["speaker"] as? String
            val text = turn["text"] as? String
            if ((speaker == "agent" || speaker == "customer") && text != null && text.isNotBlank()) {
                TranscriptTurn(speaker, text.trim())
            } else {
                null
            }
        }.takeLast(maxTurns)
        val rawPartials = payload["partials"] as? Map<*, *>
        val partials = buildMap {
            for (speaker in listOf("agent", "customer")) {
                (rawPartials?.get(speaker) as? String)?.let { put(speaker, it) }
            }
        }
        val status = (payload["status"] as? String)
            ?.takeIf { it in setOf("connecting", "live", "stopped", "error") } ?: "idle"
        state = TranscriptState(
            enabled = payload["enabled"] == true,
            status = status,
            error = payload["error"] as? String,
            turns = turns,
            partials = partials,
        )
        return state
    }

    fun reset() {
        state = TranscriptState()
    }
}

/** Reading the dialer-call-ended push. */
object EndedPushPolicy {
    private val ANSWERED = setOf(
        "answered", "answered_elsewhere", "answered_other_device", "picked_up", "pickedup",
        "connected", "in_call", "accepted",
    )

    /** True when the push says another device (e.g. the web dialer) took the call. */
    fun answeredElsewhere(data: Map<String, String>): Boolean {
        if (!data["answeredAt"].isNullOrBlank() || !data["answeredBy"].isNullOrBlank()) return true
        return listOf("reason", "status", "stage", "endReason", "outcome").any { key ->
            data[key]?.trim()?.lowercase()?.replace(Regex("[\\s-]+"), "_") in ANSWERED
        }
    }
}
