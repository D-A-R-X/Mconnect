package com.manjugroups.m_connect.ui.telecaller.outcome

import com.manjugroups.m_connect.ui.common.Keyboard
import android.app.DatePickerDialog
import android.content.Context
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.manjugroups.m_connect.databinding.SheetCallOutcomeBinding
import com.manjugroups.m_connect.telecaller.mywork.MyWorkFormat
import com.manjugroups.m_connect.telecaller.outcome.CoreOutcomeSource
import com.manjugroups.m_connect.telecaller.outcome.FollowUpPriority
import com.manjugroups.m_connect.telecaller.outcome.FollowUpSlot
import com.manjugroups.m_connect.telecaller.outcome.MmsNotInterested
import com.manjugroups.m_connect.telecaller.outcome.NiMode
import com.manjugroups.m_connect.telecaller.outcome.NotInterestedReason
import com.manjugroups.m_connect.telecaller.outcome.OutcomeDraft
import com.manjugroups.m_connect.telecaller.outcome.OutcomeFlow
import com.manjugroups.m_connect.telecaller.outcome.OutcomeReceipt
import com.manjugroups.m_connect.telecaller.outcome.OutcomeRules
import com.manjugroups.m_connect.telecaller.outcome.OutcomeSaver
import com.manjugroups.m_connect.telecaller.outcome.OutcomeSource
import com.manjugroups.m_connect.telecaller.outcome.OutcomeTarget
import com.manjugroups.m_connect.telecaller.outcome.SupportType
import com.manjugroups.m_connect.ui.common.ButtonLoader
import com.manjugroups.m_connect.ui.telecaller.mywork.ChoiceChips
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.Calendar
import java.util.Locale

/**
 * AX-237: the call outcome sheet. One tap picks the result (the AI
 * suggestion is pre-picked when it's a card mobile can save), a couple of
 * fields appear for it, Save runs the web's call order (OutcomeSaver).
 * [onSaved] gets the receipt so the caller can refresh My Work.
 */
class CallOutcomeSheet(
    private val context: Context,
    private val scope: CoroutineScope,
    private val target: OutcomeTarget,
    private val onSaved: (OutcomeReceipt) -> Unit,
    private val source: OutcomeSource = CoreOutcomeSource(context.applicationContext),
    /** Called when the sheet closes (saved or not); auto-dial resumes then. */
    private val onClosed: () -> Unit = {},
    /**
     * AX-239: opens the field-visit / online-meet booking sheet for [OutcomeFlow.FIX_VISIT] /
     * [OutcomeFlow.ONLINE_MEET] and reports back (summary, visit id). Null hides those cards.
     */
    private val onBookVisit: ((OutcomeFlow, OutcomeTarget, (summary: String, visitId: String?) -> Unit) -> Unit)? = null,
) {
    private val dialog = BottomSheetDialog(context)
    private val b = SheetCallOutcomeBinding.inflate(LayoutInflater.from(context))
    private val saver = OutcomeSaver(source)
    private var draft: OutcomeDraft? = null
    private var flows: List<OutcomeFlow> = emptyList()
    private var slotsJob: Job? = null
    private var saving = false

    /** The host closes the sheet (account change / screen gone); onClosed still runs. */
    fun dismiss() { dialog.dismiss() }

    fun show() {
        dialog.setContentView(b.root)
        dialog.setOnDismissListener { onClosed() }
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true
        b.tvOutcomeCustomer.text = target.customerName

        // MMS has no Airix bootstrap: every MMS outcome flow is shown (web outcomeChoices).
        val hidden = emptyList<String>()
        flows = OutcomeRules.visibleFlows(hidden).filter {
            onBookVisit != null || (it != OutcomeFlow.SV && it != OutcomeFlow.CP_VISIT)
        }
        val suggested = OutcomeRules.suggestedFlow(target.aiSuggestedOutcome)
        if (suggested != null && suggested.id !in hidden) {
            b.tvOutcomeAi.visibility = View.VISIBLE
            val pct = target.aiConfidence?.takeIf { it > 0 }?.let { c -> " · ${Math.round(if (c <= 1) c * 100 else c)}%" }.orEmpty()
            b.tvOutcomeAi.text = "AI suggests ${suggested.label}$pct"
        }
        b.tvOutcomeAiLock.visibility = if (target.aiPending) View.VISIBLE else View.GONE

        b.etOutcomeNotes.addTextChangedListener(watcher { text -> draft = draft?.copy(notes = text); clearError() })
        b.etOutcomeNiDetail.addTextChangedListener(watcher { text -> draft = draft?.copy(niDetail = text); clearError() })
        b.etOutcomeNiLocations.addTextChangedListener(watcher { text -> draft = draft?.copy(niLocations = text); clearError() })
        b.etOutcomeNiCustomBudget.addTextChangedListener(watcher { text -> draft = draft?.copy(niCustomBudget = text); clearError() })
        b.etOutcomeSupportEmail.addTextChangedListener(watcher { text -> draft = draft?.copy(supportEmail = text); clearError() })
        b.etOutcomeOtherTopic.addTextChangedListener(watcher { text -> draft = draft?.copy(otherTopic = text); clearError() })
        b.etOutcomeOtherClient.addTextChangedListener(watcher { text -> draft = draft?.copy(otherClientName = text); clearError() })
        b.outcomeOtherOrgType.setOnClickListener { pickOrgType() }
        b.outcomeFollowUpDate.setOnClickListener { pickDate() }
        b.btnOutcomeSave.setOnClickListener { save() }
        b.btnOutcomeBookVisit.setOnClickListener { bookVisit() }

        renderFlows()
        probeConvexRoutes()
        // Pre-pick the AI suggestion when mobile can save it.
        if (!target.aiPending && suggested != null && suggested in flows) choose(suggested)
        dialog.show()
    }

    private fun renderFlows() {
        ChoiceChips.fill(b.outcomeFlows, flows.map { it to it.label }, draft?.flow) { choose(it) }
        for (i in 0 until b.outcomeFlows.childCount) {
            b.outcomeFlows.getChildAt(i).isEnabled = !target.aiPending
        }
    }

    private fun choose(flow: OutcomeFlow) {
        if (target.aiPending || saving) return
        val now = System.currentTimeMillis()
        // A message about the previous result doesn't apply to the new one.
        if (draft?.flow != flow) clearError()
        draft = when {
            draft?.flow == flow -> draft
            flow == OutcomeFlow.FOLLOW_UP -> OutcomeDraft(flow, followUpDate = OutcomeRules.tomorrow(now), notes = b.etOutcomeNotes.text.toString())
            flow == OutcomeFlow.OTHER_TOPIC -> OutcomeDraft(
                flow,
                notes = b.etOutcomeNotes.text.toString(),
                // Pre-fill the client with the lead's name (never the lead code core falls back to).
                otherClientName = target.customerName.takeIf { it.any(Char::isLetter) && it != "Unnamed customer" }.orEmpty(),
            )
            else -> OutcomeDraft(flow, notes = if (draft == null) "" else b.etOutcomeNotes.text.toString())
        }
        renderFlows()
        renderForm()
        if (flow == OutcomeFlow.FOLLOW_UP) loadSlots()
    }

    private fun renderForm() {
        val d = draft ?: return
        b.tvOutcomeHint.visibility = View.VISIBLE
        b.tvOutcomeHint.text = d.flow.hint
        b.outcomeFollowUpBlock.visibility = if (d.flow == OutcomeFlow.FOLLOW_UP) View.VISIBLE else View.GONE
        b.outcomeNiBlock.visibility = if (d.flow == OutcomeFlow.NOT_INTERESTED) View.VISIBLE else View.GONE
        b.outcomeSupportBlock.visibility = if (d.flow == OutcomeFlow.SUPPORT) View.VISIBLE else View.GONE
        b.outcomeOtherBlock.visibility = if (d.flow == OutcomeFlow.OTHER_TOPIC) View.VISIBLE else View.GONE
        if (d.flow == OutcomeFlow.SUPPORT) {
            ChoiceChips.fill(b.outcomeSupportTypes, SupportType.entries.map { it to it.label }, d.supportType) {
                draft = draft?.copy(supportType = it)
                clearError()
                renderForm()
            }
            b.etOutcomeSupportEmail.hint = if (d.supportType == SupportType.OTHER) "Customer email (optional)" else "Customer email"
        }
        if (d.flow == OutcomeFlow.OTHER_TOPIC) {
            if (b.etOutcomeOtherClient.text.toString() != d.otherClientName) b.etOutcomeOtherClient.setText(d.otherClientName)
            b.outcomeOtherOrgType.text = d.otherOrgType
        }
        val visit = d.flow == OutcomeFlow.SV || d.flow == OutcomeFlow.CP_VISIT
        b.outcomeVisitBlock.visibility = if (visit) View.VISIBLE else View.GONE
        if (visit) {
            val booked = d.visitSummary
            val noun = if (d.flow == OutcomeFlow.SV) "site visit" else "CP visit"
            b.tvOutcomeVisitStatus.text = booked
                ?: "Create the $noun first (enter the customer's details in the form). The outcome saves right after."
            b.btnOutcomeBookVisit.text = if (booked == null) "Create $noun" else "Created"
            b.btnOutcomeBookVisit.isEnabled = booked == null && !saving
        }
        val notesHint = when (d.flow) {
            OutcomeFlow.FOLLOW_UP -> "Description (optional)"
            OutcomeFlow.COMPLAINT -> "Complaint details"
            OutcomeFlow.SV, OutcomeFlow.CP_VISIT -> "Notes (optional)"
            OutcomeFlow.BOOKING -> "Remarks (optional)"
            OutcomeFlow.SUPPORT -> "Support query"
            OutcomeFlow.OTHER_TOPIC -> "Notes about the call"
            else -> null
        }
        b.etOutcomeNotes.visibility = if (notesHint != null) View.VISIBLE else View.GONE
        b.etOutcomeNotes.hint = notesHint
        if (d.flow == OutcomeFlow.FOLLOW_UP) {
            b.outcomeFollowUpDate.text = d.followUpDate?.let(OutcomeRules::prettyDay).orEmpty()
            ChoiceChips.fill(b.outcomePriority, FollowUpPriority.entries.map { it to it.label }, d.priority) {
                draft = draft?.copy(priority = it)
                renderForm()
            }
        }
        if (d.flow == OutcomeFlow.NOT_INTERESTED) renderMmsNotInterested(d)
        // Visits save themselves once booked; Save shows only to retry a failed save.
        b.btnOutcomeSave.visibility = if (visit && d.visitSummary == null) View.GONE else View.VISIBLE
        b.btnOutcomeSave.isEnabled = !saving
    }

    /** MMS Not Interested (web NotInterested dialog): different property, or another reason with notes. */
    private fun renderMmsNotInterested(d: OutcomeDraft) {
        val modes = listOf(NiMode.DIFFERENT_PROPERTY to "Looking for a different property", NiMode.OTHER to "Other reason")
        ChoiceChips.fill(b.outcomeNiReasons, modes, d.niMode) {
            draft = draft?.copy(niMode = it)
            clearError()
            renderForm()
        }
        b.etOutcomeNiDetail.visibility = View.GONE
        val property = d.niMode == NiMode.DIFFERENT_PROPERTY
        b.outcomeNiPropertyBlock.visibility = if (property) View.VISIBLE else View.GONE
        // The Other reason writes its notes in the shared notes box.
        b.etOutcomeNotes.visibility = if (property) View.GONE else View.VISIBLE
        b.etOutcomeNotes.hint = "Notes for the not interested reason"
        if (!property) return
        ChoiceChips.fill(b.outcomeNiPropertyTypes, MmsNotInterested.PROPERTY_TYPES.map { it to it }, d.niPropertyType.takeIf { it.isNotEmpty() }) {
            draft = draft?.copy(niPropertyType = it)
            clearError()
            renderForm()
        }
        // Payment is optional: tapping the chosen one clears it (web toggle).
        ChoiceChips.fill(b.outcomeNiPayment, MmsNotInterested.PAYMENT_TYPES.map { it to it }, d.niPaymentType.takeIf { it.isNotEmpty() }) {
            draft = draft?.copy(niPaymentType = if (draft?.niPaymentType == it) "" else it)
            renderForm()
        }
        val budgets = MmsNotInterested.BUDGET_RANGES.map { it to it } + (MmsNotInterested.CUSTOM_BUDGET to "Custom entry")
        ChoiceChips.fill(b.outcomeNiBudget, budgets, d.niBudget.takeIf { it.isNotEmpty() }) {
            draft = draft?.copy(niBudget = it)
            clearError()
            renderForm()
        }
        b.etOutcomeNiCustomBudget.visibility = if (d.niBudget == MmsNotInterested.CUSTOM_BUDGET) View.VISIBLE else View.GONE
        if (b.etOutcomeNiLocations.text.toString() != d.niLocations) b.etOutcomeNiLocations.setText(d.niLocations)
    }

    private fun bookVisit() {
        val d = draft ?: return
        val book = onBookVisit ?: return
        book(d.flow, target) { summary, visitId ->
            if (draft?.flow != d.flow) return@book
            draft = when (d.flow) {
                // visitId is "siteVisitId|handoffId" for SV (one of them set).
                OutcomeFlow.SV -> draft?.copy(
                    visitSummary = summary,
                    createdSiteVisitId = visitId?.substringBefore('|')?.takeIf { it.isNotBlank() },
                    createdHandoffId = visitId?.substringAfter('|', "")?.takeIf { it.isNotBlank() },
                )
                else -> draft?.copy(visitSummary = summary, createdVisitId = visitId)
            }
            renderForm()
            save()
        }
    }

    private fun loadSlots() {
        val day = draft?.followUpDate ?: return
        slotsJob?.cancel()
        b.tvOutcomeSlotsStatus.visibility = View.VISIBLE
        b.tvOutcomeSlotsStatus.text = "Loading free times…"
        b.outcomeSlots.removeAllViews()
        slotsJob = scope.launch {
            val slots = runCatching { source.availableSlots(day, target.leadId) }.getOrElse { e ->
                b.tvOutcomeSlotsStatus.text = "Couldn't load free times (${e.message ?: "network"}). Pick another day to retry."
                return@launch
            }
            if (draft?.followUpDate != day) return@launch
            renderSlots(slots)
        }
    }

    private fun renderSlots(slots: List<FollowUpSlot>) {
        val now = System.currentTimeMillis()
        val free = slots.filter { it.available && (OutcomeRules.istMillis(draft?.followUpDate ?: "", it.time) ?: 0) > now }
        if (free.isEmpty()) {
            b.tvOutcomeSlotsStatus.text = "No free time on this day. Pick another day."
            b.outcomeSlots.removeAllViews()
            draft = draft?.copy(followUpTime = null)
            return
        }
        b.tvOutcomeSlotsStatus.text = "${free.size} free times · scroll for more"
        val selected = draft?.followUpTime?.takeIf { t -> free.any { it.time == t } } ?: free.first().time
        draft = draft?.copy(followUpTime = selected)
        ChoiceChips.fill(b.outcomeSlots, free.map { it.time to it.label }, selected) { time ->
            draft = draft?.copy(followUpTime = time)
            clearError()
            renderSlots(slots)
        }
    }

    private var orgTypes: List<String>? = null

    /**
     * Support / Other topic need the Convex mobile routes. Ask once (the org-type
     * list doubles as the probe); a server without them hides both cards.
     */
    private fun probeConvexRoutes() {
        if (flows.none { it == OutcomeFlow.SUPPORT || it == OutcomeFlow.OTHER_TOPIC }) return
        scope.launch {
            try {
                orgTypes = source.otherTopicOrgTypes()
            } catch (e: com.manjugroups.m_connect.telecaller.outcome.MobileRouteMissing) {
                flows = flows.filter { it != OutcomeFlow.SUPPORT && it != OutcomeFlow.OTHER_TOPIC }
                if (draft?.flow == OutcomeFlow.SUPPORT || draft?.flow == OutcomeFlow.OTHER_TOPIC) draft = null
                renderFlows()
                if (draft == null) renderEmptyForm()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                // Network trouble: keep the cards; the save itself reports any error.
            }
        }
    }

    private fun renderEmptyForm() {
        listOf(b.outcomeFollowUpBlock, b.outcomeNiBlock, b.outcomeSupportBlock, b.outcomeOtherBlock, b.outcomeVisitBlock, b.etOutcomeNotes, b.tvOutcomeHint)
            .forEach { it.visibility = View.GONE }
        b.btnOutcomeSave.visibility = View.GONE
    }

    /** Organization type: the shared list (built-ins + company types), or add a new one, like the web. */
    private fun pickOrgType() {
        val cached = orgTypes
        if (cached != null) {
            showOrgTypes(cached)
            return
        }
        b.outcomeOtherOrgType.hint = "Loading types…"
        scope.launch {
            val types = runCatching { source.otherTopicOrgTypes() }.getOrElse { e ->
                b.outcomeOtherOrgType.hint = "Organization type"
                showError(e.message ?: "Couldn't load organization types")
                return@launch
            }
            b.outcomeOtherOrgType.hint = "Organization type"
            orgTypes = types
            showOrgTypes(types)
        }
    }

    private fun showOrgTypes(types: List<String>) {
        com.manjugroups.m_connect.ui.common.SearchableSelectionDialog.show(
            context = context,
            title = "Organization type",
            options = types.map { com.manjugroups.m_connect.ui.common.SearchableOption(it, it) },
            onCreateNew = { typed -> addOrgType(typed) },
            createLabel = "Add type",
        ) { picked ->
            draft = draft?.copy(otherOrgType = picked)
            clearError()
            renderForm()
        }
    }

    private fun addOrgType(name: String) {
        val clean = name.trim()
        if (clean.length < 2) {
            showError("Enter an organization type")
            return
        }
        scope.launch {
            runCatching { source.addOtherTopicOrgType(clean) }
                .onSuccess { saved ->
                    orgTypes = (orgTypes.orEmpty() + saved).distinct()
                    draft = draft?.copy(otherOrgType = saved)
                    clearError()
                    renderForm()
                }
                .onFailure { showError(it.message ?: "Couldn't add the organization type") }
        }
    }

    private fun pickDate() {
        val c = MyWorkFormat.calendarOf(draft?.followUpDate)
        Keyboard.hide(b.root) // AX-266: close the keyboard before the picker opens
        DatePickerDialog(context, { _, y, m, d ->
            draft = draft?.copy(followUpDate = String.format(Locale.US, "%04d-%02d-%02d", y, m + 1, d), followUpTime = null)
            renderForm()
            loadSlots()
        }, c.get(Calendar.YEAR), c.get(Calendar.MONTH), c.get(Calendar.DAY_OF_MONTH)).apply {
            datePicker.minDate = System.currentTimeMillis() - 1000
        }.show()
    }

    private fun save() {
        val d = draft ?: return
        if (saving) return
        saving = true
        clearError()
        ButtonLoader.start(b.btnOutcomeSave, "Saving…")
        scope.launch {
            // Fresh idempotencyKey per Save tap while preserving any already-created follow-up/visit/ticket IDs.
            val result = saver.save(target, d.copy(saveNonce = null))
            saving = false
            ButtonLoader.stop(b.btnOutcomeSave)
            when (result) {
                is OutcomeSaver.Result.Saved -> {
                    dialog.dismiss()
                    onSaved(result.receipt)
                }
                is OutcomeSaver.Result.Invalid -> showError(result.message)
                is OutcomeSaver.Result.Failed -> {
                    draft = result.draft
                    showError(result.message)
                }
            }
        }
    }

    private fun showError(message: String) {
        b.tvOutcomeError.visibility = View.VISIBLE
        b.tvOutcomeError.text = message
    }

    private fun clearError() {
        b.tvOutcomeError.visibility = View.GONE
    }

    private fun watcher(onText: (String) -> Unit) = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: Editable?) = onText(s?.toString().orEmpty())
    }
}
