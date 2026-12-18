package com.manjugroups.m_connect.calls

import android.content.Context
import com.manjugroups.m_connect.auth.SessionManager
import com.manjugroups.m_connect.telecaller.mywork.CoreMyWorkSource
import com.manjugroups.m_connect.telecaller.mywork.MissionItem
import com.manjugroups.m_connect.telecaller.mywork.WorkFilters
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Caller context shown on the incoming/in-call screen (call type, last outcome,
 * stage, owner, last call), read from the caller's own My Work via
 * `mywork/searchMyMission`.
 */
data class IncomingCallerCard(
    val name: String?,
    val tag: String,
    val rows: List<Pair<String, String>>,
    val note: String?,
    val leadId: String?,
    val item: MissionItem? = null,
)

object IncomingCallerContext {

    const val LOOKUP_PERMISSION = "telecaller.externalLeads.viewOwn"

    val NEW_CALLER = IncomingCallerCard(name = null, tag = "New caller", rows = emptyList(), note = null, leadId = null)

    private val TAGS = mapOf(
        "followup" to "Follow-up",
        "first_contact" to "New lead",
        "facebook" to "Facebook lead",
        "abandoned" to "Missed earlier",
        "mobile_missed" to "Missed call back",
        "call_review" to "Call review",
    )
    private val STAGES = mapOf(
        "call_due" to "To call",
        "yet_to_call" to "To call",
        "ai_processing" to "AI review",
        "outcome_pending" to "Outcome due",
        "completed" to "Done",
    )

    fun fromItem(item: MissionItem, timeZone: TimeZone = TimeZone.getTimeZone("Asia/Kolkata")): IncomingCallerCard {
        val name = item.clientName?.takeIf { it.isNotBlank() } ?: item.title.takeIf { it.isNotBlank() }
        val tag = TAGS[item.kind] ?: "Lead"
        val rows = buildList {
            val outcome = item.outcomeResult?.takeIf { it.isNotBlank() }?.let(::humanize)
                ?: item.aiSuggestedOutcome?.takeIf { it.isNotBlank() }?.let { "AI: ${humanize(it)}" }
            outcome?.let { add("Last outcome" to it) }
            (item.customerStageLabel?.takeIf { it.isNotBlank() } ?: STAGES[item.workState])?.let { add("Stage" to it) }
            item.agentName?.takeIf { it.isNotBlank() }?.let { add("Owner" to it) }
            item.callAt?.let { add("Last call" to formatWhen(it, timeZone)) }
        }
        val note = listOfNotNull(
            item.organizationName?.takeIf { it.isNotBlank() && it != name },
            item.leadCode?.takeIf { it.isNotBlank() },
        ).joinToString(" · ").takeIf { it.isNotBlank() }
        return IncomingCallerCard(name = name, tag = tag, rows = rows, note = note, leadId = item.coreLeadId ?: item.leadId, item = item)
    }

    fun pick(items: List<MissionItem>, number: String): MissionItem? {
        val digits = number.filter(Char::isDigit).takeLast(10)
        if (digits.length < 10) return null
        return items
            .filter { (it.phone ?: "").filter(Char::isDigit).endsWith(digits) }
            .maxByOrNull { it.callAt ?: it.dueAt ?: 0L }
    }

    suspend fun lookup(context: Context, number: String?): IncomingCallerCard? {
        val digits = number?.filter(Char::isDigit)?.takeLast(10) ?: return null
        if (digits.length < 10) return null
        val session = SessionManager(context.applicationContext)
        if (!session.isLoggedIn || (!session.isAdmin && !session.hasPermission(LOOKUP_PERMISSION))) return null
        return runCatching {
            val items = CoreMyWorkSource(context.applicationContext)
                .searchForKeypad(digits, System.currentTimeMillis(), WorkFilters())
            pick(items, digits)?.let { fromItem(it) } ?: NEW_CALLER
        }.getOrNull()
    }

    private fun humanize(value: String): String =
        value.replace('_', ' ').trim().replaceFirstChar { it.uppercase() }

    private fun formatWhen(at: Long, timeZone: TimeZone): String =
        SimpleDateFormat("d MMM, h:mm a", Locale.ENGLISH).apply { this.timeZone = timeZone }.format(Date(at))
            .replace("AM", "am").replace("PM", "pm")
}
