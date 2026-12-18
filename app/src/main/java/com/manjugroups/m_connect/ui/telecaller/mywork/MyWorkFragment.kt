package com.manjugroups.m_connect.ui.telecaller.mywork

import com.manjugroups.m_connect.ui.common.hideKeyboardOnDrag
import com.manjugroups.m_connect.ui.common.hideKeyboard
import android.animation.ObjectAnimator
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.manjugroups.m_connect.auth.SessionManager
import com.manjugroups.m_connect.calls.CallManager
import com.manjugroups.m_connect.calls.CallPhase
import com.manjugroups.m_connect.calls.CallPurpose
import com.manjugroups.m_connect.calls.LeadCallRequest
import com.manjugroups.m_connect.calls.MmsCallLauncher
import com.manjugroups.m_connect.databinding.FragmentMyWorkBinding
import com.manjugroups.m_connect.telecaller.mywork.CoreMyWorkSource
import com.manjugroups.m_connect.telecaller.mywork.LocalMyWorkCache
import com.manjugroups.m_connect.telecaller.mywork.MissionItem
import com.manjugroups.m_connect.telecaller.mywork.MyWorkFormat
import com.manjugroups.m_connect.telecaller.mywork.MyWorkReadContract
import com.manjugroups.m_connect.telecaller.mywork.WorkDatePreset
import com.manjugroups.m_connect.telecaller.mywork.WorkQueue
import com.manjugroups.m_connect.telecaller.mywork.WorkSessionChange
import com.manjugroups.m_connect.telecaller.mywork.WorkSessionIdentity
import com.manjugroups.m_connect.telecaller.mywork.WorkStage
import com.manjugroups.m_connect.telecaller.outcome.CoreOutcomeSource
import com.manjugroups.m_connect.telecaller.outcome.NotConnected
import com.manjugroups.m_connect.telecaller.outcome.OutcomeRules
import com.manjugroups.m_connect.telecaller.outcome.OutcomeTarget
import com.manjugroups.m_connect.ui.common.SkeletonLoader
import com.manjugroups.m_connect.ui.common.showSearchNoResults
import com.manjugroups.m_connect.ui.telecaller.outcome.CallOutcomeSheet
import com.manjugroups.m_connect.ui.telecaller.outcome.VisitBookingHost
import com.manjugroups.m_connect.ui.common.dismissRefresh
import com.manjugroups.m_connect.ui.common.pushDetail
import com.manjugroups.m_connect.ui.common.setupPullToRefresh
import com.manjugroups.m_connect.ui.common.toastSafe
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * My Work — the telecaller's queue, like the web My Work page (UI ported from
 * the current Airix lead workspace, AX-295): bottom stage navigation with
 * counts, work-type pills, date/order/status filters, search across all dates,
 * 30-row pages loaded as you scroll, a 30 s refresh while open, a refresh
 * 0/5/15 s after each call, and an embedded keypad (FAB) with Recents.
 *
 * MMS: every call (row Call, keypad Call) goes through [MmsCallLauncher], which
 * opens the existing MMS dialer with the number filled in; the agent presses
 * Call there. No YBE banner, no auto-dial bar, no call-review list, no App
 * users queue (Airix-only).
 */
class MyWorkFragment : Fragment() {
    private var pendingFinishedCall: com.manjugroups.m_connect.calls.CallSnapshot? = null

    private var _binding: FragmentMyWorkBinding? = null
    private val binding get() = _binding!!

    private val workSource by lazy { CoreMyWorkSource(requireContext().applicationContext) }
    private val viewModel: MyWorkViewModel by viewModels {
        val ctx = requireContext().applicationContext
        MyWorkViewModel.factory(workSource, LocalMyWorkCache(ctx))
    }
    private val callLauncher = MmsCallLauncher(this)
    private val visitBooking = VisitBookingHost(this)
    private lateinit var adapter: MyWorkAdapter
    private var skeleton: ObjectAnimator? = null
    private data class StageViews(
        val button: android.widget.LinearLayout,
        val icon: android.widget.ImageView,
        val label: android.widget.TextView,
        val count: android.widget.TextView,
    )
    private var stageViews = emptyList<StageViews>()
    private var navigationBottomInset = 0
    private var lastQueueLabels: List<String> = emptyList()
    private val collapsedSections = mutableSetOf<String>()
    private val presentation = EmbeddedKeypadState()
    private val keypad = MyWorkKeypadController(this, presentation, { workSource }, callLauncher) { visible ->
        updatePresentation(refreshOnReturn = !visible)
    }
    private var pendingKeypadEntry = false
    private var workWasVisible = false
    private var renderedQueueAccess: Boolean? = null
    private var rescheduleDialog: android.app.Dialog? = null
    /** The row whose Call was tapped last, and when (to match the call that ends). */
    private var lastCalled: Pair<MissionItem, Long>? = null
    /** The last dialer call this screen handled (CallSnapshot.seq), so each call ends once. */
    private var handledCallSeq: Long = -1L
    private var workSessionEpoch = 0L
    private var workSessionBound = false
    private var workSessionIdentity: WorkSessionIdentity? = null
    private var dismissWorkModal: (() -> Unit)? = null
    private var workModalJob: kotlinx.coroutines.Job? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentMyWorkBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        visitBooking.register()
        CallManager.attach()
        MyWorkRecents.install(requireContext())
        // A call that ended before this screen existed isn't this screen's call.
        CallManager.state.value.takeIf { !it.isLive }?.let { handledCallSeq = it.seq }
        val session = SessionManager(requireContext())
        presentation.setWorkAllowed(workAllowed(session))
        bindWorkSession()
        presentation.bindActor(session.token)
        val currentOwner = workSource.sessionIdentity()
        val restoreOwnedDraft = savedInstanceState != null && currentOwner != null &&
            savedInstanceState.getString(KEYPAD_OWNER_STAFF) == currentOwner.staffId &&
            savedInstanceState.getString(KEYPAD_OWNER_ORIGIN) == currentOwner.origin
        pendingKeypadEntry = savedInstanceState != null && restoreOwnedDraft && savedInstanceState.getBoolean(KEYPAD_OPEN)
        if (savedInstanceState != null) keypad.restoreDraft(if (restoreOwnedDraft) savedInstanceState.getString(KEYPAD_DRAFT).orEmpty() else "")
        // Same gate as the App Library Dialer entry.
        binding.myWorkKeypadFab.visibility = if (session.hasPermission("telecaller.dashboard") ||
            session.hasPermission("telecaller.calls")) View.VISIBLE else View.GONE
        binding.myWorkKeypadFab.setOnClickListener { openKeypad() }

        adapter = MyWorkAdapter(
            onOpen = ::openLead,
            onCall = ::call,
            // YBE consultation calls are Aivida-only; MMS has no banner rows.
            onBanner = { },
            onOutcome = ::openOutcome,
            onNotConnected = { reschedule -> if (reschedule) rescheduleRetry() else viewModel.dismissNotConnected() },
            onToggleSection = { sectionId ->
                if (!collapsedSections.add(sectionId)) collapsedSections.remove(sectionId)
                adapter.submitList(buildRows(viewModel.state.value))
            },
        )
        val lm = LinearLayoutManager(requireContext())
        binding.myWorkList.layoutManager = lm
        binding.myWorkList.adapter = adapter
        binding.myWorkList.itemAnimator = null
        binding.myWorkList.hideKeyboardOnDrag() // AX-266: dragging the results closes the search keyboard
        binding.myWorkList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (presentation.workVisible && dy > 0 && lm.findLastVisibleItemPosition() >= adapter.itemCount - 5) viewModel.loadMore()
            }
        })
        binding.swipeMyWork.setupPullToRefresh {
            if (presentation.workVisible) viewModel.refresh(userInitiated = true) else binding.swipeMyWork.dismissRefresh()
        }
        binding.btnMyWorkFilters.setOnClickListener {
            if (!presentation.request(EmbeddedKeypadState.Modal.FILTERS)) return@setOnClickListener
            updatePresentation()
            // AX-276: the telecaller picker only for viewers core says can see a team.
            val identity = workSource.sessionIdentity()
            val sheetScope = newWorkModalScope()
            val sheet = MyWorkFiltersSheet(
                context = requireContext(),
                initial = viewModel.state.value.filters,
                canViewTeam = viewModel.state.value.counts?.canViewTeam == true,
                scope = sheetScope,
                loadStaff = { viewModel.staffOptions() },
                loadDirectory = { viewModel.filterDirectory() },
                // MMS: no organisation-type filter (MMS_SHOW_ORG_TYPE_FILTER), so no catalogue read.
                loadOrganizations = null,
            ) { if (identity != null && identity == workSource.sessionIdentity()) viewModel.setFilters(it) }.apply {
                onDismiss = {
                    workModalJob?.cancel(); workModalJob = null; dismissWorkModal = null
                    presentation.dismiss(EmbeddedKeypadState.Modal.FILTERS); updatePresentation()
                }
            }
            dismissWorkModal = sheet::dismiss
            sheet.show()
        }
        // Calls & recordings review list; App users queue stays hidden (Aivida-only).
        binding.btnMyWorkCalls.visibility = View.VISIBLE
        binding.btnMyWorkCalls.setOnClickListener {
            hideKeyboard()
            pushDetail(com.manjugroups.m_connect.ui.telecaller.review.CallsFragment())
        }
        binding.btnMyWorkAppUsers.visibility = View.GONE
        binding.btnMyWorkRetry.setOnClickListener { if (presentation.workVisible) viewModel.refresh(userInitiated = true) }
        // The ongoing call shows in the MMS dialer screen.
        binding.myWorkActiveCall.setOnClickListener { callLauncher.showDialer() }
        // The 300 ms debounce and the 2-char minimum live in MyWorkViewModel.setSearch.
        binding.etMyWorkSearch.setOnQueryChanged(debounceMs = 0L) { if (presentation.workVisible) viewModel.setSearch(it) }
        // Auto-dial is Aivida-only (MMS core has no auto-dial queue): bar hidden.
        binding.myWorkAutoDial.visibility = View.GONE
        setUpStageNavigation()

        // The same observer stays alive under the keypad / dialer screen, so a
        // call that ends while My Work is covered is still seen (by its seq).
        viewLifecycleOwner.lifecycleScope.launch { CallManager.state.collect(::renderCall) }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.state.collect(::render) }
                launch { viewModel.notices.collect { toastSafe(it) } }
                // web: poll every 30 s while visible, and once on coming back.
                launch {
                    var first = true
                    while (true) {
                        // Hidden under a pushed detail screen: no polling (web pauses hidden tabs).
                        if (presentation.workVisible && (!first || viewModel.state.value.loadedPages > 0)) viewModel.refresh()
                        first = false
                        delay(MyWorkViewModel.POLL_MS)
                    }
                }
            }
        }
        renderQueueAccess()
    }

    /** MMS gate (same as the App Library My Work entry). */
    private fun workAllowed(session: SessionManager) = MyWorkReadContract.canOpen(session.isAdmin, session.iamPermissions)

    override fun onResume() {
        super.onResume()
        activateVisibleHost()
        DialerChrome.apply(this)
        if (pendingKeypadEntry) {
            pendingKeypadEntry = false
            openKeypad()
        }
        updatePresentation(refreshOnReturn = true)
        keypad.onHostVisible()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (hidden) {
            rescheduleDialog?.dismiss()
            viewModel.cancelAfterCallRefresh()
        }
        // pushDetail keeps this view under the detail; re-assert the chrome and catch up.
        if (hidden || !isResumed) presentation.hostVisible = false
        if (hidden) { keypad.onHostHidden(); keypad.close() }
        if (!hidden) {
            activateVisibleHost()
            DialerChrome.apply(this)
        }
        updatePresentation(refreshOnReturn = !hidden)
        if (!hidden) keypad.onHostVisible()
    }

    private fun activateVisibleHost() {
        if (isHidden || !isResumed || _binding == null) { presentation.hostVisible = false; return }
        bindWorkSession()
        presentation.setWorkAllowed(workAllowed(SessionManager(requireContext())))
        val actor = workSessionIdentity?.rawActor
        presentation.becomeVisible(actor)
        keypad.onPrimaryActorVisible(actor)
    }

    override fun onPause() {
        rescheduleDialog?.dismiss()
        presentation.hostVisible = false
        keypad.onHostHidden()
        workWasVisible = false
        viewModel.cancelAfterCallRefresh()
        DialerChrome.restore(this)
        super.onPause()
    }

    override fun onDestroyView() {
        presentation.hostVisible = false
        closeWorkModal()
        val ownedReschedule = rescheduleDialog != null
        rescheduleDialog?.dismiss()
        rescheduleDialog = null
        if (ownedReschedule) presentation.dismiss(EmbeddedKeypadState.Modal.RESCHEDULE)
        keypad.destroyView()
        presentation.resetViewActivation()
        skeleton?.cancel()
        skeleton = null
        lastActiveFilters = null
        stageViews = emptyList()
        navigationBottomInset = 0
        renderedQueueAccess = null
        _binding = null
        super.onDestroyView()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(KEYPAD_OPEN, presentation.modal == EmbeddedKeypadState.Modal.KEYPAD)
        outState.putString(KEYPAD_DRAFT, keypad.draft)
        workSource.sessionIdentity()?.takeIf { it == workSessionIdentity }?.let {
            outState.putString(KEYPAD_OWNER_STAFF, it.staffId)
            outState.putString(KEYPAD_OWNER_ORIGIN, it.origin)
        }
        super.onSaveInstanceState(outState)
    }

    private fun openKeypad(prefill: String? = null) {
        if (!presentation.request(EmbeddedKeypadState.Modal.KEYPAD, CallManager.state.value.isLive)) return
        hideKeyboard()
        updatePresentation()
        keypad.show(prefill)
    }

    private fun updatePresentation(refreshOnReturn: Boolean = false) {
        if (_binding == null) return
        bindWorkSession()
        renderQueueAccess()
        val visible = presentation.workVisible
        binding.myWorkKeypadFab.isEnabled = presentation.modal == EmbeddedKeypadState.Modal.NONE && !CallManager.state.value.isLive
        if (!visible) { viewModel.cancelAfterCallRefresh(); workWasVisible = false; return }
        val first = presentation.activateWorkOnce()
        if (first) viewModel.start()
        else if (!workWasVisible && refreshOnReturn && pendingFinishedCall == null && viewModel.state.value.loadedPages > 0) viewModel.refresh()
        workWasVisible = true
        pendingFinishedCall?.let(::onCallFinished)
    }

    private fun bindWorkSession() {
        val hadSession = workSessionBound
        val next = workSource.sessionIdentity()
        val change = when {
            !hadSession -> WorkSessionChange.OWNER_CHANGED
            next == workSessionIdentity -> WorkSessionChange.UNCHANGED
            next != null && next.sameOwner(workSessionIdentity) -> WorkSessionChange.RENEWED
            else -> WorkSessionChange.OWNER_CHANGED
        }
        workSessionBound = true
        workSessionIdentity = next
        viewModel.bindSession()
        when (change) {
            WorkSessionChange.UNCHANGED -> Unit
            WorkSessionChange.OWNER_CHANGED -> {
                workSessionEpoch++
                presentation.resetViewActivation()
                presentation.bindActor(next?.rawActor)
                if (hadSession) keypad.clearActor()
                closeWorkModal()
                rescheduleDialog?.dismiss(); rescheduleDialog = null
                lastCalled = null; pendingFinishedCall = null
                _binding?.etMyWorkSearch?.setQuery("", notify = false)
                workWasVisible = false
            }
            WorkSessionChange.RENEWED -> {
                presentation.retireRescheduleForRenewal {
                    val ownedPicker = rescheduleDialog
                    rescheduleDialog = null
                    ownedPicker?.dismiss()
                }
                workSessionEpoch++
                if (presentation.workVisible) viewModel.refresh()
            }
        }
    }

    private fun newWorkModalScope(): kotlinx.coroutines.CoroutineScope {
        workModalJob?.cancel()
        val parent = viewLifecycleOwner.lifecycleScope
        val job = kotlinx.coroutines.SupervisorJob(parent.coroutineContext[kotlinx.coroutines.Job])
        workModalJob = job
        return kotlinx.coroutines.CoroutineScope(parent.coroutineContext + job)
    }

    private fun closeWorkModal() {
        val close = dismissWorkModal
        dismissWorkModal = null
        workModalJob?.cancel(); workModalJob = null
        close?.invoke()
    }

    private fun renderQueueAccess() {
        val b = _binding ?: return
        val allowed = presentation.workAllowed
        if (renderedQueueAccess == allowed) return
        renderedQueueAccess = allowed
        listOf(b.tvMyWorkRange, b.btnMyWorkFilters, b.etMyWorkSearch,
            b.myWorkTabsBlock, b.swipeMyWork, b.myWorkStages).forEach { it.visibility = if (allowed) View.VISIBLE else View.GONE }
        positionKeypadFab()
        if (!allowed) {
            b.myWorkActiveFiltersScroll.visibility = View.GONE
            b.tvMyWorkNotice.visibility = View.VISIBLE
            b.tvMyWorkNotice.text = "My Work access is unavailable."
            adapter.submitList(emptyList())
            skeleton?.cancel(); skeleton = null
        } else {
            render(viewModel.state.value)
        }
    }

    private fun setUpStageNavigation() {
        val bar = binding.myWorkStages
        bar.removeAllViews()
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        stageViews = MyWorkStageNavigation.items(null, viewModel.state.value.filters.stage.wire).map { item ->
            val button = android.widget.LinearLayout(requireContext()).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                gravity = android.view.Gravity.CENTER
                minimumHeight = dp(64)
                isClickable = true; isFocusable = true
                setBackgroundResource(android.R.drawable.list_selector_background)
                accessibilityDelegate = object : View.AccessibilityDelegate() {
                    override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                        super.onInitializeAccessibilityNodeInfo(host, info)
                        info.className = android.widget.Button::class.java.name
                    }
                }
            }
            val icon = android.widget.ImageView(requireContext())
            val label = android.widget.TextView(requireContext()).apply {
                textSize = 12f
                typeface = androidx.core.content.res.ResourcesCompat.getFont(context, com.manjugroups.m_connect.R.font.inter_semibold)
                gravity = android.view.Gravity.CENTER
            }
            val count = android.widget.TextView(requireContext()).apply { textSize = 11f; gravity = android.view.Gravity.CENTER }
            listOf(icon, label, count).forEach { it.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
            icon.setImageResource(when (item.icon) {
                MyWorkStageIcon.CALL -> com.manjugroups.m_connect.R.drawable.ic_dialer_call
                MyWorkStageIcon.AI -> com.manjugroups.m_connect.R.drawable.ic_my_work_stage_ai
                MyWorkStageIcon.OUTCOME -> com.manjugroups.m_connect.R.drawable.ic_my_work_stage_outcome
                MyWorkStageIcon.DONE -> com.manjugroups.m_connect.R.drawable.ic_my_work_stage_done
            })
            button.addView(icon, android.widget.LinearLayout.LayoutParams(dp(22), dp(22)))
            button.addView(label)
            button.addView(count)
            button.setOnClickListener {
                val stage = WorkStage.fromWire(item.wire) ?: return@setOnClickListener
                if (presentation.workVisible && !viewModel.state.value.isSearching && viewModel.state.value.filters.stage != stage) {
                    viewModel.setStage(stage)
                }
            }
            bar.addView(button, android.widget.LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            StageViews(button, icon, label, count)
        }
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            navigationBottomInset = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars()).bottom
            bar.setPadding(bar.paddingLeft, dp(4), bar.paddingRight, dp(4) + navigationBottomInset)
            positionKeypadFab()
            insets
        }
        bar.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> positionKeypadFab() }
        androidx.core.view.ViewCompat.requestApplyInsets(binding.root)
        renderStageNavigation(viewModel.state.value)
    }

    private fun positionKeypadFab() {
        val b = _binding ?: return
        val gap = (20 * resources.displayMetrics.density).toInt()
        val bottom = gap + if (b.myWorkStages.visibility == View.VISIBLE) b.myWorkStages.height else navigationBottomInset
        val params = b.myWorkKeypadFab.layoutParams as ViewGroup.MarginLayoutParams
        if (params.bottomMargin != bottom) { params.bottomMargin = bottom; b.myWorkKeypadFab.layoutParams = params }
    }

    private fun renderStageNavigation(state: MyWorkUiState) {
        val color = android.util.TypedValue()
        fun resolve(attr: Int): Int { requireContext().theme.resolveAttribute(attr, color, true); return color.data }
        MyWorkStageNavigation.items(state.counts?.stageCounts, state.filters.stage.wire).zip(stageViews).forEach { (item, views) ->
            val tint = resolve(if (item.selected) com.manjugroups.m_connect.R.attr.colorButtonPrimary else com.manjugroups.m_connect.R.attr.colorForegroundSecondary)
            views.icon.imageTintList = android.content.res.ColorStateList.valueOf(tint)
            views.label.text = item.label; views.label.setTextColor(tint)
            views.count.text = item.count?.toString().orEmpty(); views.count.setTextColor(tint)
            views.button.isSelected = item.selected
            views.button.isEnabled = !state.isSearching
            views.button.alpha = if (state.isSearching) 0.5f else 1f
            views.button.contentDescription = item.label + (item.count?.let { ", $it items" } ?: "")
            androidx.core.view.ViewCompat.setStateDescription(views.button, if (item.selected) "Selected" else null)
        }
    }

    private fun queueLabels(state: MyWorkUiState): List<String> = WorkQueue.entries.map { q ->
        val n = state.counts?.queueCount(q)
        if (n == null) q.label else "${q.label} $n"
    }

    private fun render(state: MyWorkUiState) {
        val b = _binding ?: return
        if (!presentation.workAllowed) { renderQueueAccess(); return }
        val now = System.currentTimeMillis()
        val total = state.counts?.queueCount(state.filters.queue)
        b.tvMyWorkRange.text = listOfNotNull(
            MyWorkFormat.rangeLabel(state.filters, now),
            total?.let { "$it item${if (it == 1) "" else "s"}" },
        ).joinToString(" · ")
        val active = state.filters.activeSheetFilters
        b.tvMyWorkFilterCount.visibility = if (active > 0) View.VISIBLE else View.GONE
        b.tvMyWorkFilterCount.text = active.toString()
        renderActiveFilters(state)

        // Tabs and work types hide while searching (results span every stage).
        b.myWorkTabsBlock.visibility = if (state.isSearching) View.GONE else View.VISIBLE
        renderStageNavigation(state)
        val queueLabels = queueLabels(state)
        val queueIndex = WorkQueue.entries.indexOf(state.filters.queue)
        if (queueLabels != lastQueueLabels) {
            lastQueueLabels = queueLabels
            b.myWorkQueues.setTabs(queueLabels, queueIndex) { if (presentation.workVisible) viewModel.setQueue(WorkQueue.entries[it]) }
        } else if (b.myWorkQueues.getSelectedIndex() != queueIndex) {
            b.myWorkQueues.selectTab(queueIndex)
        }

        val notice = when {
            state.fromCache && state.error != null -> "Showing saved work · ${state.error}"
            state.error != null && state.items.isNotEmpty() -> state.error
            else -> null
        }
        b.tvMyWorkNotice.visibility = if (notice != null) View.VISIBLE else View.GONE
        b.tvMyWorkNotice.text = notice

        if (!state.refreshing) b.swipeMyWork.dismissRefresh()

        val showSkeleton = (state.loading && state.items.isEmpty() && !state.isSearching) ||
            (state.searching && state.searchResults == null)
        if (showSkeleton) {
            b.myWorkSkeleton.visibility = View.VISIBLE
            if (skeleton == null) skeleton = SkeletonLoader.show(b.myWorkSkeleton, count = 5)
            b.myWorkList.visibility = View.GONE
            b.myWorkEmptyScroll.visibility = View.GONE
            return
        }
        skeleton?.cancel()
        skeleton = null
        b.myWorkSkeleton.visibility = View.GONE
        b.myWorkSkeleton.alpha = 1f

        val rows = buildRows(state)
        val blocked = state.noAccess || (state.error != null && state.items.isEmpty() && state.searchResults == null)
        if (state.visibleItems.isNotEmpty() || (!blocked && state.searchResults == null && rows.isNotEmpty())) {
            // Counts / shortcuts stay on top; an empty stage gets a one-line note under them.
            val list = if (state.visibleItems.isEmpty()) rows + WorkRow.SectionLabel(emptyTitle(state.filters.stage)) else rows
            b.myWorkEmptyScroll.visibility = View.GONE
            b.myWorkList.visibility = View.VISIBLE
            adapter.submitList(list)
            return
        }
        adapter.submitList(emptyList())
        b.myWorkList.visibility = View.GONE
        b.myWorkEmptyScroll.visibility = View.VISIBLE
        val img = com.manjugroups.m_connect.R.drawable.ic_home_empty_trips
        when {
            state.noAccess -> b.myWorkEmpty.setEmptyState(
                img, "No access to My Work", "Ask your admin for Telecaller lead access (view own leads).",
            )
            state.error != null -> b.myWorkEmpty.setEmptyState(img, "Couldn't load My Work", state.error)
            state.searchResults != null -> b.myWorkEmpty.showSearchNoResults(
                state.searchQuery, "Search covers every stage and date. Try a name, phone or lead code.", img,
            )
            else -> b.myWorkEmpty.setEmptyState(
                img, emptyTitle(state.filters.stage), "Pull down to refresh. New calls, follow-ups and reviews show up here.",
            )
        }
        b.btnMyWorkRetry.visibility = if (state.error != null && !state.noAccess) View.VISIBLE else View.GONE
    }

    private var lastActiveFilters: List<MyWorkFormat.ActiveFilter>? = null

    /** AX-276: chips for the non-default sheet filters; the row is gone when there are none. */
    private fun renderActiveFilters(state: MyWorkUiState) {
        val b = _binding ?: return
        val active = MyWorkFormat.activeFilters(state.filters, System.currentTimeMillis())
        b.myWorkActiveFiltersScroll.visibility = if (active.isEmpty()) View.GONE else View.VISIBLE
        if (active == lastActiveFilters) return
        lastActiveFilters = active
        ActiveFilterChips.fill(b.myWorkActiveFilters, active) { viewModel.clearFilter(it) }
    }

    private fun emptyTitle(stage: WorkStage): String = when (stage) {
        WorkStage.TO_CALL -> "Nothing to call right now"
        WorkStage.AI_REVIEW -> "No calls being reviewed by AI"
        WorkStage.OUTCOME -> "No outcomes pending"
        WorkStage.COMPLETED -> "Nothing completed yet"
    }

    private fun buildRows(state: MyWorkUiState): List<WorkRow> {
        val rows = mutableListOf<WorkRow>()
        val showAgent = state.counts?.canViewTeam == true
        if (state.searchResults != null) {
            rows += WorkRow.SectionLabel(
                "${state.searchResults.size} result${if (state.searchResults.size == 1) "" else "s"} across all dates",
            )
            state.searchResults.forEach { rows += WorkRow.Work(it, state.nowMs, showAgent) }
            return rows
        }
        state.notConnected?.let { q ->
            rows += WorkRow.NotConnectedCard(
                title = "Call not connected · ${MyWorkFormat.displayName(q.item)}",
                line = NotConnected.line(q, System.currentTimeMillis()),
                canReschedule = q.retryFollowupId != null,
            )
        }
        state.counts?.let { counts ->
            val title = when (state.filters.datePreset) {
                WorkDatePreset.TODAY -> "Today's progress"
                else -> "Progress · ${MyWorkFormat.rangeLabel(state.filters, System.currentTimeMillis())}"
            }
            val day = state.day?.takeIf { state.filters.datePreset == WorkDatePreset.TODAY }
            if (counts.goal > 0 || state.items.isNotEmpty() || day != null) rows += WorkRow.Progress(counts, title, day)
        }
        var leadsExpanded = true
        if (state.items.isNotEmpty()) {
            val stageHeader = when (state.filters.stage) {
                WorkStage.TO_CALL -> if (state.filters.queue == WorkQueue.ALL) "Leads to call" else "${state.filters.queue.label} · To call"
                WorkStage.AI_REVIEW -> if (state.filters.queue == WorkQueue.ALL) "Leads - AI review" else "${state.filters.queue.label} · AI review"
                WorkStage.OUTCOME -> if (state.filters.queue == WorkQueue.ALL) "Leads - save outcome" else "${state.filters.queue.label} · Outcome"
                WorkStage.COMPLETED -> if (state.filters.queue == WorkQueue.ALL) "Leads - completed" else "${state.filters.queue.label} · Completed"
            }
            val stageSectionId = "stage_${state.filters.stage.name.lowercase()}_${state.filters.queue.wire}"
            leadsExpanded = stageSectionId !in collapsedSections
            val stageTotal = if (state.filters.queue == WorkQueue.ALL) {
                state.counts?.stageCount(state.filters.stage) ?: state.items.size
            } else {
                state.counts?.queueStageCounts?.get(state.filters.queue.wire)?.get(state.filters.stage.wire) ?: state.items.size
            }
            rows += WorkRow.CategoryHeader(stageSectionId, stageHeader, stageTotal, leadsExpanded)
        }
        if (leadsExpanded) {
            state.items.forEach { rows += WorkRow.Work(it, state.nowMs, showAgent) }
            if (state.hasMore || state.loadingMore) rows += WorkRow.LoadingMore
        }
        return rows
    }

    private fun renderCall(snapshot: com.manjugroups.m_connect.calls.CallSnapshot) {
        val b = _binding ?: return
        keypad.onCallState(snapshot)
        b.myWorkKeypadFab.isEnabled = presentation.modal == EmbeddedKeypadState.Modal.NONE && !snapshot.isLive
        b.myWorkActiveCall.visibility = if (snapshot.isLive) View.VISIBLE else View.GONE
        b.tvMyWorkActiveCall.text = "On a call with ${snapshot.title}"
        // MMS: an ended call stays ENDED (with its seq) until the next one, so a
        // call that ended while the dialer screen covered this one is still seen.
        if (snapshot.phase == CallPhase.ENDED && snapshot.seq != handledCallSeq) {
            handledCallSeq = snapshot.seq
            onCallFinished(snapshot)
        }
    }

    /**
     * A call ended. If it was the one placed from a row here: answered → open
     * the outcome sheet (web: outcome right after the call); not answered →
     * the not-connected card. Either way refresh at 0 / 5 / 15 s. Covered by
     * the dialer screen: wait until My Work is visible again.
     */
    private fun onCallFinished(snapshot: com.manjugroups.m_connect.calls.CallSnapshot) {
        if (!presentation.workAllowed) { pendingFinishedCall = null; lastCalled = null; return }
        if (isHidden || !isResumed || !presentation.workVisible) { pendingFinishedCall = snapshot; return }
        pendingFinishedCall = null
        val placed = lastCalled?.takeIf { (item, at) ->
            snapshot.direction == com.manjugroups.m_connect.calls.CallDirection.OUTGOING &&
                snapshot.startedAt >= at - 5_000 &&
                (snapshot.leadId == null || snapshot.leadId == (item.leadId ?: item.coreLeadId))
        }
        lastCalled = null
        val item = placed?.first
        when {
            item == null -> viewModel.onCallEnded()
            snapshot.answeredAt != null -> {
                viewModel.onCallEnded()
                if (item.kind != "call_review" && !com.manjugroups.m_connect.calls.CallOutcomeLedger.wasSaved(snapshot.sessionId)) {
                    openOutcome(item)
                }
            }
            else -> viewModel.onCallEnded(item.leadId ?: item.coreLeadId, item.phone, snapshot.startedAt)
        }
    }

    private fun openOutcome(item: MissionItem) {
        if (!isAdded) return
        hideKeyboard() // AX-266: row action from the (searchable) list opens a sheet
        val target = OutcomeTarget.from(item) ?: run {
            toastSafe("This callback is not linked to a customer yet")
            return
        }
        if (!presentation.request(EmbeddedKeypadState.Modal.OUTCOME)) return
        updatePresentation()
        val identity = workSource.sessionIdentity()
        val sheetScope = newWorkModalScope()
        var saved = false
        val sheet = CallOutcomeSheet(
            requireContext(), sheetScope, target,
            onSaved = { receipt ->
                if (identity != null && identity == workSource.sessionIdentity()) {
                    saved = true
                    toastSafe(if (receipt.workItemAlreadyClosed != null) "Outcome saved (the task was already closed)" else "Outcome saved")
                }
            },
            onClosed = {
                workModalJob?.cancel(); workModalJob = null; dismissWorkModal = null
                presentation.dismiss(EmbeddedKeypadState.Modal.OUTCOME)
                updatePresentation(refreshOnReturn = saved && identity == workSource.sessionIdentity())
            },
            onBookVisit = visitBooking::book,
        )
        dismissWorkModal = sheet::dismiss
        sheet.show()
    }

    /** web Reschedule: followups/updateRow on the automatic-retry follow-up (IST date + time). */
    private fun rescheduleRetry() {
        val quick = viewModel.state.value.notConnected ?: return
        val followupId = quick.retryFollowupId ?: return
        val actor = SessionManager(requireContext()).token?.takeIf { it.isNotBlank() } ?: return
        if (!presentation.request(EmbeddedKeypadState.Modal.RESCHEDULE)) return
        val receipt = presentation.viewReceipt()
        val viewOwner = viewLifecycleOwner
        updatePresentation()
        val start = quick.retryDueAt ?: (System.currentTimeMillis() + 60 * 60_000L)
        val cal = java.util.Calendar.getInstance(MyWorkFormat.IST).apply { timeInMillis = start }
        hideKeyboard() // AX-266: close the keyboard before the picker opens
        fun currentActor() = if (isAdded) SessionManager(requireContext()).token else null
        fun ownsPicker() = presentation.ownsModal(receipt, currentActor(), EmbeddedKeypadState.Modal.RESCHEDULE)
        fun track(dialog: android.app.Dialog) {
            rescheduleDialog = dialog
            dialog.setOnDismissListener {
                // The date dialog dismisses after opening time; only the current dialog ends coverage.
                if (rescheduleDialog === dialog) {
                    rescheduleDialog = null
                    if (presentation.dismissOwnedModal(receipt, currentActor(), EmbeddedKeypadState.Modal.RESCHEDULE)) updatePresentation()
                }
            }
        }
        val dateDialog = android.app.DatePickerDialog(requireContext(), { _, y, m, d ->
            if (!ownsPicker()) return@DatePickerDialog
            val timeDialog = android.app.TimePickerDialog(requireContext(), { _, h, min ->
                if (!ownsPicker()) return@TimePickerDialog
                val day = String.format(java.util.Locale.US, "%04d-%02d-%02d", y, m + 1, d)
                val time = String.format(java.util.Locale.US, "%02d:%02d", h, min)
                val at = OutcomeRules.istMillis(day, time)
                if (at == null || at <= System.currentTimeMillis()) {
                    toastSafe("Choose a future retry date and time (India time)")
                    return@TimePickerDialog
                }
                viewOwner.lifecycleScope.launch {
                    if (currentActor() != actor) return@launch
                    val result = try {
                        Result.success(CoreOutcomeSource(requireContext().applicationContext).rescheduleFollowUp(followupId, day, time))
                    } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (e: Exception) { Result.failure(e) }
                    if (currentActor() != actor || viewLifecycleOwnerLiveData.value !== viewOwner) return@launch
                    result
                        .onSuccess {
                            toastSafe("Automatic retry rescheduled")
                            viewModel.dismissNotConnected()
                            viewModel.refresh()
                        }
                        .onFailure { toastSafe(it.message ?: "Could not reschedule. Try again.") }
                }
            }, cal.get(java.util.Calendar.HOUR_OF_DAY), cal.get(java.util.Calendar.MINUTE), false)
            track(timeDialog)
            timeDialog.show()
        }, cal.get(java.util.Calendar.YEAR), cal.get(java.util.Calendar.MONTH), cal.get(java.util.Calendar.DAY_OF_MONTH)).apply {
            datePicker.minDate = System.currentTimeMillis() - 1000
        }
        track(dateDialog)
        dateDialog.show()
    }

    private fun openLead(item: MissionItem) {
        hideKeyboard() // AX-266: My Work search → customer screen arrives without the keyboard
        val leadId = item.leadId ?: item.coreLeadId
        if (leadId.isNullOrBlank()) {
            toastSafe("This callback is not linked to a customer yet")
            return
        }
        pushDetail(MyWorkLeadFragment.newInstance(item))
    }

    private fun call(item: MissionItem) {
        val ctx = context ?: return
        val session = SessionManager(ctx)
        val otherAssignee = AssignedTelecallerGuard.otherAssignee(
            item.assignedToStaffId, item.agentName, session.staffId, session.userName,
        )
        val request = LeadCallRequest(
            leadId = item.leadId ?: item.coreLeadId,
            knownPhone = item.phone,
            displayName = MyWorkFormat.displayName(item).takeIf { item.clientName != null },
            purpose = if (MyWorkFormat.isFollowUp(item)) CallPurpose.LEAD_FOLLOW_UP else null,
        )
        AssignedTelecallerGuard.confirmIfAssignedToOther(ctx, MyWorkFormat.displayName(item), otherAssignee) {
            if (callLauncher.call(request)) lastCalled = item to System.currentTimeMillis()
        }
    }

    companion object {
        private const val KEYPAD_OPEN = "my_work.keypad.open"
        private const val KEYPAD_DRAFT = "my_work.keypad.draft"
        private const val KEYPAD_OWNER_STAFF = "my_work.keypad.owner.staff"
        private const val KEYPAD_OWNER_ORIGIN = "my_work.keypad.owner.origin"
        fun newInstance() = MyWorkFragment()
    }
}
