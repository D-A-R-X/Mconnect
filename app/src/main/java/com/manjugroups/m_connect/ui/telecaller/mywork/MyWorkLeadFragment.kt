package com.manjugroups.m_connect.ui.telecaller.mywork

import android.animation.ObjectAnimator
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.gson.Gson
import com.manjugroups.m_connect.R
import com.manjugroups.m_connect.calls.MmsCallLauncher
import com.manjugroups.m_connect.calls.CallManager
import com.manjugroups.m_connect.calls.CallPhase
import com.manjugroups.m_connect.calls.CallPurpose
import com.manjugroups.m_connect.calls.LeadCallRequest
import com.manjugroups.m_connect.databinding.FragmentMyWorkLeadBinding
import com.manjugroups.m_connect.databinding.ItemWorkCallBinding
import com.manjugroups.m_connect.telecaller.mywork.CallTalkTime
import com.manjugroups.m_connect.telecaller.mywork.CoreMyWorkSource
import com.manjugroups.m_connect.telecaller.mywork.LeadTimelineData
import com.manjugroups.m_connect.telecaller.mywork.MissionItem
import com.manjugroups.m_connect.telecaller.mywork.MyWorkFormat
import com.manjugroups.m_connect.telecaller.mywork.TimelineCall
import com.manjugroups.m_connect.telecaller.mywork.LeadWorkspaceSection
import com.manjugroups.m_connect.telecaller.mywork.LeadWorkspaceReview
import com.manjugroups.m_connect.telecaller.mywork.LeadVerificationState
import com.manjugroups.m_connect.telecaller.mywork.LeadVerificationStatus
import androidx.core.content.ContextCompat
import com.manjugroups.m_connect.ui.common.MconnectButtons
import com.manjugroups.m_connect.telecaller.outcome.OutcomeTarget
import com.manjugroups.m_connect.ui.common.SkeletonLoader
import com.manjugroups.m_connect.ui.common.toastSafe
import com.manjugroups.m_connect.ui.telecaller.outcome.CallOutcomeSheet
import com.manjugroups.m_connect.ui.telecaller.outcome.VisitBookingHost
import com.manjugroups.m_connect.ui.common.dismissRefresh
import com.manjugroups.m_connect.ui.common.setupPullToRefresh
import com.manjugroups.m_connect.ui.common.pushDetail
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * The customer behind a My Work row (lead workspace ported from Airix AX-295):
 * header with Call / Save outcome, then sections Summary (review banner, AI
 * brief, details), Profile, Calls, Call verification and History. Polls core
 * every 15 s while open.
 *
 * MMS: Call opens the MMS dialer with the number filled in ([MmsCallLauncher]).
 * Profile is read-only (MMS web fields; no Airix safe-save). Call rows are
 * read-only (MMS has no call-detail / recording screen in the app). History
 * shows saved call outcomes; field-visit history isn't in this build.
 */
class MyWorkLeadFragment : Fragment() {

    private var _binding: FragmentMyWorkLeadBinding? = null
    private val binding get() = _binding!!

    private val item: MissionItem? by lazy {
        arguments?.getString(ARG_ITEM)?.let { runCatching { Gson().fromJson(it, MissionItem::class.java) }.getOrNull() }
    }
    private val leadId: String by lazy { arguments?.getString(ARG_LEAD_ID).orEmpty() }

    private val viewModel: MyWorkLeadViewModel by viewModels {
        MyWorkLeadViewModel.factory(CoreMyWorkSource(requireContext().applicationContext), leadId)
    }
    private val callLauncher = MmsCallLauncher(this)
    private val visitBooking = VisitBookingHost(this)
    private var skeleton: ObjectAnimator? = null
    /** The last dialer call this screen handled (CallSnapshot.seq), so each call ends once. */
    private var handledCallSeq: Long = -1L
    private var lastPhase: CallPhase? = null
    private var lastCallSnapshot: com.manjugroups.m_connect.calls.CallSnapshot? = null
    private var pendingFinishedCall: com.manjugroups.m_connect.calls.CallSnapshot? = null
    private var callPlacedAt: Long? = null
    private var hadCallInSession = false
    private var outcomeSaved = false
    /** Section pill labels last drawn (rebuilt only when the Calls count changes). */
    private var sectionLabels: List<String>? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentMyWorkLeadBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        visitBooking.register()
        renderHeader(null)
        val ownedBinding = binding
        // Web-style section pills (MMS-329, Airix AX-283): filled brand pill when
        // selected, outlined otherwise; scrolls when they overflow.
        binding.workLeadSections.apply {
            selectedBgRes = R.drawable.bg_work_section_pill_selected
            unselectedBgRes = R.drawable.bg_work_section_pill_unselected
            textColorSelected = ContextCompat.getColorStateList(requireContext(), R.color.mc_button_on_filled)?.defaultColor
                ?: textColorSelected
            textColorUnselected = WorkChips.color(requireContext(), R.attr.colorForegroundSecondary)
        }
        sectionLabels = null
        renderSectionTabs(binding, sectionLabels(null))
        binding.swipeWorkLead.setupPullToRefresh {
            if (_binding !== ownedBinding || !isResumed || isHidden || !viewModel.canUsePane()) return@setupPullToRefresh
            viewModel.load(userInitiated = true)
            if (viewModel.section == LeadWorkspaceSection.VERIFICATION) viewModel.verification.refreshIfVisible()
        }
        binding.btnWorkLeadCall.setOnClickListener { call() }
        onOutcomeVisibility()
        CallManager.attach()
        // A call that ended before this screen existed isn't this screen's call.
        CallManager.state.value.takeIf { !it.isLive }?.let { handledCallSeq = it.seq }

        // Keep observing CallManager while Dialer / InCallActivity is on top (matches MyWorkFragment)
        // so we never miss the ACTIVE -> ENDED/IDLE transition while this host is stopped.
        viewLifecycleOwner.lifecycleScope.launch {
            CallManager.state.collect { s ->
                val previous = lastPhase
                val finished = lastCallSnapshot
                lastPhase = s.phase
                if (s.phase != CallPhase.IDLE) lastCallSnapshot = s
                val endedByPhase = s.phase == CallPhase.ENDED && s.seq != handledCallSeq
                val endedByTransition = previous != null && previous.isLive && !s.isLive
                if (endedByPhase || endedByTransition) {
                    val ended = if (s.phase == CallPhase.IDLE) finished ?: s else s
                    if (ended.seq == 0L || ended.seq != handledCallSeq) {
                        if (ended.seq > 0L) handledCallSeq = ended.seq
                        if (isResumed && !isHidden) {
                            viewLifecycleOwner.lifecycleScope.launch {
                                for (wait in listOf(0L, 5_000L, 10_000L)) { delay(wait); viewModel.load() }
                            }
                            onCallFinished(ended)
                        } else {
                            pendingFinishedCall = ended
                        }
                    }
                }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.state.collect(::render) }
                launch { viewModel.verification.state.collect(::renderVerification) }
                launch {
                    while (true) {
                        viewModel.load()
                        delay(MyWorkLeadViewModel.POLL_MS)
                    }
                }
            }
        }
    }

    /** AX-237: Outcome shows for an outcome-pending row, open call review, or after/editing a call on this lead. */
    private fun onOutcomeVisibility() {
        val b = _binding ?: return
        val target = outcomeTarget()
        b.workLeadOutcomeBlock.visibility = if (target != null) View.VISIBLE else View.GONE
        val hasSavedOutcome = outcomeSaved ||
            viewModel.state.value.data?.calls?.any { !it.confirmedOutcome.isNullOrBlank() } == true ||
            !item?.outcomeResult.isNullOrBlank()
        b.btnWorkLeadOutcome.text = if (hasSavedOutcome) "Edit outcome" else "Save outcome"
        b.btnWorkLeadOutcome.setOnClickListener {
            val current = outcomeTarget()
            if (current != null) openOutcome(current)
            else toastSafe("Unable to open outcome right now. Please refresh and try again.")
        }
    }

    private fun outcomeTarget(): OutcomeTarget? {
        if (!viewModel.canUsePane()) return null
        item?.takeIf { it.workState == "outcome_pending" }?.let { OutcomeTarget.from(it) }?.let { return it }
        val data = viewModel.state.value.data
        val review = data?.calls?.firstOrNull {
            it.callEntryStatus == "agent_review" && it.confirmedOutcome == null && !it.callEntryId.isNullOrBlank()
        }
        if (data != null && review != null) {
            return OutcomeTarget(
                phone = data.lead.mobileNumber,
                organizationName = data.lead.organizationName,
                coreLeadId = data.lead.coreLeadId,
                leadId = data.lead.id,
                customerName = data.lead.contactName ?: item?.clientName ?: "Customer",
                source = MyWorkFormat.OutcomeSource(callEntryId = review.callEntryId),
                callId = review.callId,
                aiSuggestedOutcome = item?.aiSuggestedOutcome ?: review.aiAction,
                aiConfidence = item?.aiConfidence,
            )
        }
        // Allow saving/editing outcome for any loaded lead that has calls or was just called.
        if (data != null && (hadCallInSession || outcomeSaved || data.calls.isNotEmpty() || item?.workState == "completed")) {
            val latestCall = data.calls.firstOrNull()
            val baseSource = item?.let(MyWorkFormat::outcomeSource) ?: MyWorkFormat.OutcomeSource()
            return OutcomeTarget(
                phone = data.lead.mobileNumber,
                organizationName = data.lead.organizationName,
                coreLeadId = data.lead.coreLeadId,
                leadId = data.lead.id,
                customerName = data.lead.contactName ?: item?.clientName ?: "Customer",
                source = baseSource.copy(
                    callEntryId = latestCall?.callEntryId ?: baseSource.callEntryId,
                ),
                callId = latestCall?.callId ?: latestCall?.coreCallId ?: item?.callId,
                aiSuggestedOutcome = item?.aiSuggestedOutcome ?: latestCall?.aiAction,
                aiConfidence = item?.aiConfidence,
            )
        }
        return null
    }

    /** A call placed from here ended: answered → outcome right away (web flow). */
    private fun onCallFinished(snapshot: com.manjugroups.m_connect.calls.CallSnapshot) {
        if (!viewModel.canUsePane()) return
        val placedAt = callPlacedAt ?: return
        callPlacedAt = null
        if (com.manjugroups.m_connect.calls.CallOutcomeLedger.wasSaved(snapshot.sessionId)) return
        if (snapshot.direction != com.manjugroups.m_connect.calls.CallDirection.OUTGOING) return
        if (snapshot.startedAt < placedAt - 5_000 || snapshot.answeredAt == null) return
        val target = item?.takeIf { it.kind != "call_review" }?.let { OutcomeTarget.from(it) }
            ?: viewModel.state.value.data?.lead?.let {
                OutcomeTarget(it.id, it.contactName ?: "Customer", MyWorkFormat.OutcomeSource(), phone = it.mobileNumber, organizationName = it.organizationName, coreLeadId = it.coreLeadId)
            }
            ?: return
        openOutcome(target)
    }

    private fun openOutcome(target: OutcomeTarget) {
        if (!isAdded || !viewModel.canUsePane()) return
        CallOutcomeSheet(requireContext(), viewLifecycleOwner.lifecycleScope, target, onSaved = { receipt ->
            if (viewModel.canUsePane()) {
                toastSafe(if (receipt.workItemAlreadyClosed != null) "Outcome saved (the task was already closed)" else "Outcome saved")
                outcomeSaved = true
                viewModel.load(userInitiated = false)
                onOutcomeVisibility()
            }
        }, onBookVisit = visitBooking::book).show()
    }

    private fun flushPendingFinishedCall() {
        val ended = pendingFinishedCall ?: return
        pendingFinishedCall = null
        viewLifecycleOwner.lifecycleScope.launch {
            for (wait in listOf(0L, 5_000L, 10_000L)) { delay(wait); viewModel.load() }
        }
        onCallFinished(ended)
    }

    override fun onResume() {
        super.onResume()
        viewModel.bindSession()
        viewModel.selectSection(viewModel.section)
        render(viewModel.state.value)
        DialerChrome.apply(this)
        flushPendingFinishedCall()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        // pushDetail keeps this view under the detail; re-assert the chrome.
        if (!hidden) {
            viewModel.bindSession()
            viewModel.selectSection(viewModel.section)
            render(viewModel.state.value)
            DialerChrome.apply(this)
            flushPendingFinishedCall()
        } else {
            viewModel.pauseSection()
        }
    }

    override fun onPause() {
        viewModel.pauseSection()
        DialerChrome.restore(this)
        super.onPause()
    }

    override fun onDestroyView() {
        viewModel.pauseSection()
        skeleton?.cancel()
        skeleton = null
        sectionLabels = null
        _binding = null
        super.onDestroyView()
    }

    private fun render(state: MyWorkLeadUiState) {
        val b = _binding ?: return
        if (!state.refreshing) b.swipeWorkLead.dismissRefresh()
        if (state.loading && state.data == null) {
            b.workLeadSkeleton.visibility = View.VISIBLE
            if (skeleton == null) skeleton = SkeletonLoader.show(b.workLeadSkeleton, count = 3)
        } else {
            skeleton?.cancel()
            skeleton = null
            b.workLeadSkeleton.visibility = View.GONE
            b.workLeadSkeleton.alpha = 1f
        }
        val error = when {
            state.notFound -> "This customer isn't available to you (moved, or outside your access)."
            state.error != null && state.data != null -> "Couldn't refresh · ${state.error}"
            else -> state.error
        }
        b.tvWorkLeadError.visibility = if (error != null) View.VISIBLE else View.GONE
        b.tvWorkLeadError.text = error
        onOutcomeVisibility()
        state.data?.let {
            renderHeader(it)
            renderAi(it)
            renderProfile(it)
            renderDetails(it)
            renderCalls(it)
            applySection(it)
        }
        if (state.data == null) {
            b.workLeadSections.visibility = View.GONE
            b.workLeadVerification.visibility = View.GONE
            b.workLeadHistory.visibility = View.GONE
            b.workLeadHistoryCalls.removeAllViews()
            b.workLeadHistoryVisits.removeAllViews()
            b.workLeadReviewBanner.visibility = View.GONE
            b.workLeadProfile.visibility = View.GONE
            b.workLeadProfileFields.removeAllViews()
            b.workLeadDetails.visibility = View.GONE
            b.workLeadCalls.removeAllViews()
            b.workLeadAiCard.visibility = View.GONE
            b.tvWorkLeadCallsTitle.visibility = View.GONE
            renderHeader(null)
            if (state.requiresReopen) {
                b.tvWorkLeadName.text = "Customer"
                b.tvWorkLeadAvatar.text = "?"
                b.tvWorkLeadOrg.text = ""
                b.tvWorkLeadCode.text = ""
                b.workLeadChips.removeAllViews()
                b.workLeadCallBlock.visibility = View.GONE
                b.workLeadOutcomeBlock.visibility = View.GONE
            }
        }
    }

    private fun renderHeader(data: LeadTimelineData?) {
        val b = _binding ?: return
        val lead = data?.lead
        val name = lead?.contactName ?: item?.clientName ?: "Unnamed customer"
        b.tvWorkLeadName.text = name
        b.tvWorkLeadAvatar.text = name.trim().firstOrNull()?.uppercase() ?: "?"
        val org = listOfNotNull(
            lead?.organizationName ?: item?.organizationName,
            lead?.organizationType?.replace('_', ' ')?.replaceFirstChar { it.titlecase(Locale.US) },
        ).filter { it.isNotBlank() }.distinct()
        b.tvWorkLeadOrg.visibility = if (org.isEmpty()) View.GONE else View.VISIBLE
        b.tvWorkLeadOrg.text = org.joinToString(" · ")
        b.tvWorkLeadCode.text = listOfNotNull(
            lead?.leadCode ?: item?.leadCode,
            MyWorkFormat.maskPhone(lead?.mobileNumber ?: item?.phone),
        ).joinToString(" · ")

        val chips = buildList {
            (lead?.temperature ?: item?.leadStatus)?.let { MyWorkFormat.normalizeStatus(it) }?.let { t ->
                when (t) {
                    "hot" -> add(MyWorkFormat.Chip("Hot", MyWorkFormat.Tone.ERROR))
                    "warm" -> add(MyWorkFormat.Chip("Warm", MyWorkFormat.Tone.WARNING))
                    "cold" -> add(MyWorkFormat.Chip("Cold", MyWorkFormat.Tone.INFO))
                }
            }
            lead?.followUpStatus?.let { MyWorkFormat.normalizeStatus(it) }
                ?.takeIf { it !in setOf("hot", "warm", "cold") }
                ?.let { add(MyWorkFormat.Chip(MyWorkFormat.leadStatusLabel(it), MyWorkFormat.Tone.NEUTRAL)) }
            if ((lead?.source ?: item?.leadSource).equals("facebook", true)) add(MyWorkFormat.Chip("Facebook", MyWorkFormat.Tone.INFO))
            item?.let { add(MyWorkFormat.stateChip(it, System.currentTimeMillis())) }
        }
        WorkChips.fill(b.workLeadChips, chips)
        val callable = item?.let(MyWorkFormat::canCall) ?: !(lead?.mobileNumber.isNullOrBlank())
        b.workLeadCallBlock.visibility = if (callable) View.VISIBLE else View.GONE
    }

    private fun renderAi(data: LeadTimelineData) {
        val b = _binding ?: return
        val call = LeadWorkspaceReview.call(data, item?.callEntryId)
        val summary = call?.summary ?: if (data.calls.isEmpty()) data.summary else null
        b.workLeadAiCard.visibility = if (summary.isNullOrBlank()) View.GONE else View.VISIBLE
        b.tvWorkLeadAiSummary.text = summary
        val action = call?.aiAction?.replace('_', ' ')?.lowercase(Locale.US)?.replaceFirstChar { it.titlecase(Locale.US) }
        b.tvWorkLeadAiAction.visibility = if (action == null) View.GONE else View.VISIBLE
        b.tvWorkLeadAiAction.text = action?.let { "Suggested: $it" }
    }

    private fun applySection(data: LeadTimelineData) {
        val b = _binding ?: return
        b.workLeadSections.visibility = View.VISIBLE
        val section = viewModel.section
        val summary = section == LeadWorkspaceSection.SUMMARY
        b.workLeadAiCard.visibility = if (summary && !b.tvWorkLeadAiSummary.text.isNullOrBlank()) View.VISIBLE else View.GONE
        b.workLeadDetails.visibility = if (summary && b.workLeadDetails.childCount > 0) View.VISIBLE else View.GONE
        b.workLeadProfile.visibility = if (section == LeadWorkspaceSection.PROFILE && data.profile != null) View.VISIBLE else View.GONE
        val calls = section == LeadWorkspaceSection.CALLS
        b.tvWorkLeadCallsTitle.visibility = if (calls) View.VISIBLE else View.GONE
        b.tvWorkLeadCallsTitle.text = if (data.calls.isEmpty()) "No calls yet" else "Calls · ${data.totalCalls}"
        renderSectionTabs(b, sectionLabels(data.totalCalls))
        b.workLeadCalls.visibility = if (calls) View.VISIBLE else View.GONE
        b.workLeadVerification.visibility = if (section == LeadWorkspaceSection.VERIFICATION) View.VISIBLE else View.GONE
        b.workLeadHistory.visibility = if (section == LeadWorkspaceSection.HISTORY) View.VISIBLE else View.GONE
        if (section == LeadWorkspaceSection.HISTORY) renderHistory(data)
        val banner = LeadWorkspaceReview.banner(item?.reviewStatus, LeadWorkspaceReview.call(data, item?.callEntryId))
        b.workLeadReviewBanner.visibility = if (summary && banner != null) View.VISIBLE else View.GONE
        b.tvWorkLeadReviewTitle.text = banner?.title
        b.tvWorkLeadReviewDescription.text = banner?.description
        renderVerification(viewModel.verification.state.value)
    }

    private fun sectionLabels(totalCalls: Int?): List<String> = LeadWorkspaceSection.entries.map {
        if (it == LeadWorkspaceSection.CALLS && totalCalls != null) "Calls ($totalCalls)" else it.label
    }

    /** Rebuilds the pills only when a label changes (the Calls count); otherwise keeps the selection in sync. */
    private fun renderSectionTabs(b: FragmentMyWorkLeadBinding, labels: List<String>) {
        val index = viewModel.section.ordinal
        if (labels != sectionLabels) {
            sectionLabels = labels
            b.workLeadSections.setTabs(labels, index) { position ->
                if (_binding !== b || !isResumed || isHidden || !viewModel.canUsePane()) return@setTabs
                LeadWorkspaceSection.entries.getOrNull(position)?.let(viewModel::selectSection)
                render(viewModel.state.value)
            }
        } else if (b.workLeadSections.getSelectedIndex() != index) {
            b.workLeadSections.selectTab(index)
        }
    }

    private fun renderHistory(data: LeadTimelineData) {
        val b = _binding ?: return
        b.workLeadHistoryCalls.removeAllViews()
        val ctx = requireContext()
        fun card(title: String, build: LinearLayout.() -> Unit) {
            b.workLeadHistoryCalls.addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) }
                setBackgroundResource(R.drawable.bg_home_trip_card)
                setPadding(dp(16), dp(12), dp(16), dp(12))
                addView(detailRow(title, ""))
                build()
            })
        }
        val rows = com.manjugroups.m_connect.telecaller.mywork.LeadOutcomeHistory.rows(data.calls)
        if (rows.isEmpty()) card("No saved call outcomes") {
            addView(detailRow("Call outcomes", "No saved outcome is present in the available call history. AI suggestions are not saved decisions."))
        }
        rows.forEach { row -> card(MyWorkFormat.outcomeLabel(row.outcome) ?: row.outcome.replace('_', ' ')) {
            row.savedAt?.let { addView(detailRow("Saved", MyWorkFormat.clock(it))) }
            row.callAt?.let { addView(detailRow("Call", MyWorkFormat.clock(it))) }
            row.savedBy?.let { addView(detailRow("Saved by", it)) }
            row.notes?.let { addView(detailRow("Staff notes", it)) }
        } }
        // MMS: no field-visit history read in this build (Airix AX-316 isn't in MMS core).
        b.workLeadHistoryVisits.removeAllViews()
        b.workLeadHistoryVisits.addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) }
            setBackgroundResource(R.drawable.bg_home_trip_card)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            addView(detailRow("Field visits", ""))
            addView(detailRow("History", com.manjugroups.m_connect.telecaller.mywork.LeadOutcomeHistory.fieldVisitNotice))
        })
    }

    private fun renderVerification(state: LeadVerificationState) {
        val b = _binding ?: return
        if (viewModel.section != LeadWorkspaceSection.VERIFICATION || !viewModel.canUsePane() || viewModel.state.value.data == null) {
            b.workLeadVerification.visibility = View.GONE
            return
        }
        b.workLeadVerification.visibility = View.VISIBLE
        if (state.status == LeadVerificationStatus.IDLE && isResumed && !isHidden) {
            viewModel.verification.activate()
            return
        }
        if (!viewModel.verification.owns(state)) return
        b.workLeadVerification.removeAllViews()
        val ctx = requireContext()
        fun card(title: String, build: LinearLayout.() -> Unit) {
            b.workLeadVerification.addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) }
                setBackgroundResource(R.drawable.bg_home_trip_card)
                setPadding(dp(16), dp(12), dp(16), dp(12))
                addView(detailRow(title, ""))
                build()
            })
        }
        when (state.status) {
            LeadVerificationStatus.IDLE, LeadVerificationStatus.LOADING -> card("Call verification") {
                addView(detailRow("Loading", "Getting saved call feedback and outcomes…"))
            }
            LeadVerificationStatus.UNAVAILABLE, LeadVerificationStatus.FORBIDDEN -> card("Call verification") {
                addView(detailRow("Unavailable", state.message ?: "Call verification isn't available."))
                addView(MconnectButtons.create(ctx, MconnectButtons.Kind.SECONDARY, "Try again", size = MconnectButtons.Size.MEDIUM) {
                    if (_binding === b && isResumed && !isHidden && viewModel.canUsePane() && viewModel.verification.owns(state)) viewModel.verification.refreshIfVisible()
                })
            }
            LeadVerificationStatus.READY -> {
                val data = state.data ?: return
                if (data.calls.isEmpty() && data.legacy.isEmpty()) card("No verification history") {
                    addView(detailRow("Call review", "No previous call feedback or imported outcome is attached to this customer."))
                }
                data.calls.forEachIndexed { index, call ->
                    card(if (index == 0) "Latest call" else "Previous call") {
                        addView(detailRow("Call", listOfNotNull(call.at?.let(MyWorkFormat::clock), call.status, call.agent).joinToString(" · ").ifBlank { "Details unavailable" }))
                        call.talkSeconds?.let { addView(detailRow("Talk time", "${it / 60}m ${it % 60}s")) }
                        addView(detailRow("AI feedback", call.feedback ?: "AI feedback isn't available for this call."))
                        if (call.confirmedOutcome != null) {
                            addView(detailRow("Confirmed outcome", MyWorkFormat.outcomeLabel(call.confirmedOutcome) ?: call.confirmedOutcome.replace('_', ' ')))
                            call.confirmedNotes?.let { addView(detailRow("Staff decision", it)) }
                            call.confirmedBy?.let { addView(detailRow("Confirmed by", it)) }
                            call.followupDate?.let { addView(detailRow("Follow-up due", listOfNotNull(it, call.followupStatus).joinToString(" · "))) }
                        }
                        if (call.objections.isNotEmpty()) addView(detailRow("Objections", call.objections.joinToString(" · ")))
                        // MMS has no in-app transcript / AI review screen: the preview shows here.
                        call.transcriptPreview?.let { addView(detailRow("Transcript preview", it)) }
                    }
                }
                data.legacy.forEach { row -> card("Imported outcome") {
                    addView(detailRow(listOfNotNull(row.kind, row.status).joinToString(" · ").ifBlank { "Legacy history" }, row.notes ?: "No notes recorded"))
                    row.dueDate?.let { addView(detailRow("Due date", it)) }
                    row.staff?.let { addView(detailRow("Entered by", it)) }
                } }
            }
        }
    }

    /** MMS: read-only profile in the web's sections (no edit / save path). */
    private fun renderProfile(data: LeadTimelineData) {
        val b = _binding ?: return
        val profile = data.profile
        b.workLeadProfileFields.removeAllViews()
        b.workLeadProfile.visibility = if (profile == null) View.GONE else View.VISIBLE
        b.editWorkLeadProfile.visibility = View.GONE
        b.profileAccessNotice.visibility = View.GONE
        if (profile == null) return
        val ctx = requireContext()
        var section: String? = null
        for (field in com.manjugroups.m_connect.telecaller.mywork.LeadProfileSchema.fields) {
            val value = profile.value(field.key)
            if (value.text.isBlank()) continue
            if (field.section != section) {
                section = field.section
                b.workLeadProfileFields.addView(TextView(ctx).apply {
                    text = field.section
                    setTextAppearance(R.style.TextAppearance_Mconnect_Label)
                    setTextColor(WorkChips.color(ctx, R.attr.colorForegroundPrimary))
                    setPadding(0, dp(12), 0, 0)
                })
            }
            val origin = when (value.origin) {
                com.manjugroups.m_connect.telecaller.mywork.ProfileValueOrigin.MANUAL -> "Staff edited"
                com.manjugroups.m_connect.telecaller.mywork.ProfileValueOrigin.AI -> "AI suggestion"
                com.manjugroups.m_connect.telecaller.mywork.ProfileValueOrigin.SUGGESTED -> "Suggested"
                else -> null
            }
            b.workLeadProfileFields.addView(detailRow(listOfNotNull(field.label, origin).joinToString(" · "), value.text))
        }
        if (b.workLeadProfileFields.childCount == 0) {
            b.workLeadProfileFields.addView(detailRow("Details", "No profile details captured yet"))
        }
    }

    private fun renderDetails(data: LeadTimelineData) {
        val b = _binding ?: return
        val lead = data.lead
        val latest = data.calls.firstOrNull()
        val rows = listOfNotNull(
            lead.assignedToStaffName?.let { "Assigned to" to it },
            latest?.callAt?.let { at ->
                "Latest call" to listOfNotNull(MyWorkFormat.clock(at), CallTalkTime.label(latest)).joinToString(" · ")
            },
            lead.followUpRemarks?.let { "Next action" to it },
            lead.interestedProduct?.let { "Interested in" to it },
            lead.requirementNotes?.let { "Requirement" to it },
            lead.location?.let { "Location" to it },
            lead.designation?.let { "Designation" to it },
            lead.email?.let { "Email" to it },
        )
        b.workLeadDetails.removeAllViews()
        b.workLeadDetails.visibility = if (rows.isEmpty()) View.GONE else View.VISIBLE
        rows.forEach { (label, value) -> b.workLeadDetails.addView(detailRow(label, value)) }
    }

    private fun detailRow(label: String, value: String): View {
        val ctx = requireContext()
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(8))
            addView(TextView(ctx).apply {
                text = label
                setTextAppearance(R.style.TextAppearance_Mconnect_LabelSmall)
                setTextColor(WorkChips.color(ctx, R.attr.colorForegroundMuted))
            })
            addView(TextView(ctx).apply {
                text = value
                setTextAppearance(R.style.TextAppearance_Mconnect_BodySmall)
                setTextColor(WorkChips.color(ctx, R.attr.colorForegroundPrimary))
                setPadding(0, dp(2), 0, 0)
                // Long notes (AI review remarks) start clamped; tap to expand / collapse.
                if (value.length > LONG_VALUE_CHARS) {
                    maxLines = CLAMPED_LINES
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setOnClickListener {
                        val open = maxLines != Int.MAX_VALUE
                        maxLines = if (open) Int.MAX_VALUE else CLAMPED_LINES
                    }
                }
            })
        }
    }

    private fun renderCalls(data: LeadTimelineData) {
        val b = _binding ?: return
        b.tvWorkLeadCallsTitle.visibility = if (data.calls.isEmpty()) View.GONE else View.VISIBLE
        b.tvWorkLeadCallsTitle.text = "Calls · ${data.totalCalls}"
        b.workLeadCalls.removeAllViews()
        data.calls.take(MAX_CALLS).forEach { call -> b.workLeadCalls.addView(callRow(call)) }
    }

    private fun callRow(call: TimelineCall): View {
        val row = ItemWorkCallBinding.inflate(layoutInflater, binding.workLeadCalls, false)
        val answered = CallTalkTime.isAnswered(call)
        row.ivWorkCallDirection.setBackgroundResource(
            if (answered) R.drawable.bg_call_round_soft_success else R.drawable.bg_badge_error,
        )
        row.ivWorkCallDirection.setColorFilter(
            WorkChips.color(requireContext(), if (answered) R.attr.colorSuccess else R.attr.colorError),
        )
        row.tvWorkCallTitle.text = listOfNotNull(CallTalkTime.directionLabel(call), call.callAt?.let(MyWorkFormat::clock))
            .joinToString(" · ")
        row.tvWorkCallMeta.text = listOfNotNull(CallTalkTime.statusLabel(call), CallTalkTime.label(call), call.agentName)
            .joinToString(" · ")
        val chips = buildList {
            MyWorkFormat.outcomeLabel(call.confirmedOutcome)?.let { add(MyWorkFormat.Chip(it, MyWorkFormat.Tone.SUCCESS)) }
            if (call.confirmedOutcome == null && call.callEntryStatus == "agent_review") {
                add(MyWorkFormat.Chip("Outcome pending", MyWorkFormat.Tone.WARNING))
            }
            if (call.analysisStatus != null && call.analysisStatus != "completed" && call.summary == null) {
                add(MyWorkFormat.Chip("AI processing", MyWorkFormat.Tone.INFO))
            }
        }
        WorkChips.fill(row.workCallChips, chips)
        row.tvWorkCallSummary.visibility = if (call.summary.isNullOrBlank()) View.GONE else View.VISIBLE
        row.tvWorkCallSummary.text = call.summary
        val openCall: (View) -> Unit = {
            call.callId?.let { id ->
                pushDetail(com.manjugroups.m_connect.ui.telecaller.review.CallDetailFragment.newInstance(id, leadId))
            }
        }
        row.btnWorkCallPlay.visibility = if (!call.recordingUrl.isNullOrBlank() && !call.callId.isNullOrBlank()) View.VISIBLE else View.GONE
        row.btnWorkCallPlay.setOnClickListener(openCall)
        if (!call.callId.isNullOrBlank()) row.root.setOnClickListener(openCall)
        return row.root
    }

    private fun call() {
        if (!viewModel.canUsePane()) return
        val ctx = context ?: return
        val session = com.manjugroups.m_connect.auth.SessionManager(ctx)
        val lead = viewModel.state.value.data?.lead
        val otherAssignee = AssignedTelecallerGuard.otherAssignee(
            lead?.assignedToStaffId ?: item?.assignedToStaffId,
            lead?.assignedToStaffName ?: item?.agentName,
            session.staffId,
            session.userName,
        )
        val displayName = lead?.contactName ?: item?.clientName
        AssignedTelecallerGuard.confirmIfAssignedToOther(ctx, displayName, otherAssignee) {
            callPlacedAt = System.currentTimeMillis()
            hadCallInSession = true
            outcomeSaved = false
            callLauncher.call(
                LeadCallRequest(
                    leadId = lead?.id ?: leadId,
                    knownPhone = lead?.mobileNumber ?: item?.phone,
                    displayName = displayName,
                    purpose = if (item?.let(MyWorkFormat::isFollowUp) == true) CallPurpose.LEAD_FOLLOW_UP else null,
                ),
            )
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val ARG_ITEM = "item"
        private const val ARG_LEAD_ID = "leadId"
        private const val MAX_CALLS = 30
        private const val LONG_VALUE_CHARS = 180
        private const val CLAMPED_LINES = 4

        fun newInstance(item: MissionItem): MyWorkLeadFragment = MyWorkLeadFragment().apply {
            arguments = Bundle().apply {
                putString(ARG_ITEM, Gson().toJson(item))
                putString(ARG_LEAD_ID, item.leadId ?: item.coreLeadId)
            }
        }
    }
}
