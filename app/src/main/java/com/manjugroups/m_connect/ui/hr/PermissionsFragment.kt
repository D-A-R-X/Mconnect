package com.manjugroups.m_connect.ui.hr

import com.manjugroups.m_connect.ui.common.toastSafe

import android.animation.ObjectAnimator
import com.manjugroups.m_connect.ui.common.BottomActionInsets
import com.manjugroups.m_connect.ui.common.dismissRefresh
import com.manjugroups.m_connect.ui.common.setupPullToRefresh
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import com.manjugroups.m_connect.ui.common.AppToast as Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.manjugroups.m_connect.R
import com.manjugroups.m_connect.auth.SessionManager
import com.manjugroups.m_connect.databinding.FragmentPermissionsBinding
import com.manjugroups.m_connect.network.PermissionData
import com.manjugroups.m_connect.notifications.WorkflowNotificationRoute
import com.manjugroups.m_connect.ui.common.navigateUp
import com.manjugroups.m_connect.ui.common.AdvancedListFilterSheet
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.max
import com.manjugroups.m_connect.ui.common.showOnce

class PermissionsFragment : Fragment() {

    private enum class HistoryFilter { REVIEW, APPROVED, REJECTED }
    private enum class StatusBucket { REVIEW, APPROVED, REJECTED }
    // Top-level scope inside History mode: My own permissions vs the
    // user's reporting-team's pending approvals. Team is only
    // available when canApprove() is true. Default = MY.
    private enum class Scope { MY, TEAM, ALL }

    private var _binding: FragmentPermissionsBinding? = null
    private val binding get() = _binding!!
    private val viewModel: PermissionsViewModel by viewModels()
    private lateinit var session: SessionManager
    private class ActionOwner(val bearer: String, val current: () -> Boolean) {
        override fun toString() = "HrActionOwner(redacted)"
    }
    private var pendingRejectOwner: Pair<String, ActionOwner>? = null

    /** Captured from the rendered row, never rebound to a later account/view. */
    private fun actionOwner(): ActionOwner? {
        val originalView = view ?: return null
        val originalLifecycle = viewLifecycleOwnerLiveData.value ?: return null
        val token = session.token?.takeIf { it.isNotBlank() } ?: return null
        val actor = session.staffId?.takeIf { it.isNotBlank() } ?: return null
        val bearer = session.bearerToken
        return ActionOwner(bearer) {
            isAdded && _binding != null && view === originalView &&
                originalLifecycle.lifecycle.currentState.isAtLeast(Lifecycle.State.CREATED) &&
                session.token == token && session.staffId == actor
        }
    }
    private var screenMode: String = MODE_HISTORY
    private var focusedEntityId: String? = null
    private var historyFilter: HistoryFilter = HistoryFilter.REVIEW
    private var scope: Scope = Scope.MY
    private var filterFromDate: String? = null
    private var filterToDate: String? = null
    private var filterStaffId: String? = null
    private var skeletonAnimator: ObjectAnimator? = null
    // Infinite scroll: render pager.limit rows, extend by a page as the list
    // nears its end. reset() on mode/scope/tab/source change.
    private var permWindowCtx: String? = null
    private var permFilteredCount = 0
    private val permPager = com.manjugroups.m_connect.ui.common.InfiniteScrollPager(
        onLoadMore = { renderState(viewModel.uiState.value) },
        onEndReached = { viewModel.loadNextPage(if (screenMode == MODE_APPROVAL) 1 else scope.ordinal) },
    )

    private fun canReviewPermissions(): Boolean = session.hasPermission("permissions.approve") ||
        viewModel.uiState.value.pendingApprovals.isNotEmpty()

    private fun loadPermissions(force: Boolean = false) = viewModel.load(
        session.bearerToken, canReviewPermissions(), filterFromDate, filterToDate,
        if (historyFilter == HistoryFilter.REVIEW) "pending" else historyFilter.name.lowercase(Locale.US),
        filterStaffId, force = force, selfStaffId = session.staffId,
        canViewAll = session.hasPermission("permissions.viewAll"),
        effectiveAdmin = session.isAdmin,
    )

    companion object {
        private const val ARG_MODE = "mode"
        private const val ARG_ENTITY_ID = "entity_id"
        private const val REJECT_RESULT_KEY = "permission_reject_reason"
        private const val ADVANCED_FILTER_RESULT = "permission_advanced_filter_result"
        private const val KEY_DATE = "date"
        private const val KEY_STATUS = "status"
        private const val KEY_STAFF = "staff"
        const val MODE_HISTORY = WorkflowNotificationRoute.MODE_HISTORY
        const val MODE_APPROVAL = WorkflowNotificationRoute.MODE_APPROVAL

        fun newInstance(mode: String = MODE_HISTORY, entityId: String? = null): PermissionsFragment {
            return PermissionsFragment().apply {
                arguments = Bundle().apply {
                    putString(ARG_MODE, mode)
                    putString(ARG_ENTITY_ID, entityId)
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        screenMode = arguments?.getString(ARG_MODE) ?: MODE_HISTORY
        focusedEntityId = arguments?.getString(ARG_ENTITY_ID)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentPermissionsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        session = SessionManager(requireContext())

        // Reject-with-reason bottom sheet result → run the reject with the
        // captured reason (shared component; reject only, not cancel).
        childFragmentManager.setFragmentResultListener(REJECT_RESULT_KEY, viewLifecycleOwner) { _, bundle ->
            val id = bundle.getString(com.manjugroups.m_connect.ui.common.RejectWithReasonBottomSheet.KEY_ITEM_ID).orEmpty()
            val reason = bundle.getString(com.manjugroups.m_connect.ui.common.RejectWithReasonBottomSheet.KEY_REASON).orEmpty()
            val pending = pendingRejectOwner
            pendingRejectOwner = null
            if (id.isNotEmpty() && pending != null && pending.first == id && pending.second.current()) {
                val owner = pending.second
                viewModel.rejectPermission(
                    owner.bearer,
                    id,
                    reason.ifBlank { "Rejected" },
                    session.hasPermission("permissions.approve"),
                    owner.current,
                )
            }
        }

        binding.summaryHeader.setOnBackClickListener { navigateUp() }
        // Always pushed on top of another screen, so both modes need a way back.
        binding.summaryHeader.setBackButtonVisible(true)
        BottomActionInsets.applyAboveSystemNavAndTabs(binding.btnApplyPermission)
        binding.btnAdvancedPermissionFilter.setOnClickListener { showAdvancedFilters() }
        parentFragmentManager.setFragmentResultListener(
            ADVANCED_FILTER_RESULT,
            viewLifecycleOwner,
        ) { _, bundle ->
            val state = AdvancedListFilterSheet.state(bundle) ?: return@setFragmentResultListener
            filterFromDate = state.fromDate
            filterToDate = state.toDate
            filterStaffId = state.value(KEY_STAFF)
            historyFilter = state.value(KEY_STATUS)?.let { value ->
                HistoryFilter.entries.firstOrNull { it.name == value }
            } ?: HistoryFilter.REVIEW
            binding.filterRow.selectTab(historyFilter.ordinal)
            loadPermissions()
        }
        binding.btnApplyPermission.setOnClickListener {
            parentFragmentManager.setFragmentResultListener(ApplyPermissionBottomSheet.RESULT_KEY_APPLIED, viewLifecycleOwner) { _, bundle ->
                val success = bundle.getBoolean("success", false)
                if (success) {
                    loadPermissions(force = true)
                }
            }
            ApplyPermissionBottomSheet.newInstance().showOnce(parentFragmentManager, "apply_permission_sheet")
        }

        val cal = Calendar.getInstance()
        val year = cal.get(Calendar.YEAR)
        binding.tvYear.text = "Period 1 Jan $year - 30 Dec $year"

        if (screenMode == MODE_APPROVAL) {
            binding.summaryHeader.setTitle("Permission Approvals")
            binding.summaryHeader.setSubtitle("Review Requests")
            binding.permissionsRefresh.isEnabled = false
            binding.btnApplyPermission.visibility = View.GONE
            binding.filterRow.visibility = View.GONE
        } else {
            binding.summaryHeader.setTitle("Permission Summary")
            binding.summaryHeader.setSubtitle("Submit Permission")
            binding.permissionsRefresh.isEnabled = true
            binding.filterRow.visibility = View.VISIBLE
            // My/Team scope switch is only meaningful to staff who
            // can approve. Plain employees stay on the (default) My
            // scope with no extra control on screen.
            val canApprove = session.hasPermission("permissions.approve")
            if (canApprove || session.hasPermission("permissions.viewAll")) {
                binding.dropdownScopeSelector.visibility = View.VISIBLE
                binding.dropdownScopeSelector.setOnClickListener { showScopePopupMenu(it) }
            } else {
                // Only one scope to choose from, so drop the whole control.
                // Hiding just the chevron left a chip reading "My Permission"
                // that looked tappable and did nothing. LeavesFragment already
                // hides the selector outright; this matches it.
                binding.dropdownScopeSelector.visibility = View.GONE
            }
            binding.tvScopeLabel.text = "My Permission"
            setupFilterTabs()
            updateScopeUi()
        }

        // Infinite scroll: render the next page of rows as the manual
        // permissionList (inside contentScroll) nears its end.
        permPager.bindNestedScroll(binding.contentScroll, totalCount = { permFilteredCount })

        collectState()
        collectEvents()
        loadPermissions()

        binding.permissionsRefresh.setupPullToRefresh {
            loadPermissions(force = true)
        }
    }

    private fun setupFilterTabs() {
        binding.filterRow.setTabs(
            listOf("Review", "Approved", "Rejected"),
            historyFilter.ordinal
        ) { position ->
            historyFilter = HistoryFilter.values()[position]
            loadPermissions()
            renderState(viewModel.uiState.value)
        }
    }

    private fun updateScopeUi() {
        val label = when (scope) {
            Scope.MY -> "My Permission"
            Scope.TEAM -> "Team Permission"
            Scope.ALL -> "All Permission"
        }
        binding.tvScopeLabel.text = label
        // Figma shows filters on all tabs. However, team approvals API currently only returns pending.
        binding.filterRow.visibility = View.VISIBLE
    }

    private fun switchScope(newScope: Scope) {
        scope = newScope
        filterStaffId = null
        updateScopeUi()
        loadPermissions()
        renderState(viewModel.uiState.value)
    }

    private fun showScopePopupMenu(anchor: View) {
        binding.scopeBackdrop.visibility = View.VISIBLE
        binding.scopeBackdrop.alpha = 0f
        binding.scopeBackdrop.animate().alpha(1f).setDuration(200).start()

        val popupView = LayoutInflater.from(requireContext()).inflate(R.layout.popup_scope_menu_perm, null)
        val popupWidth = dp(180)
        val popup = android.widget.PopupWindow(
            popupView,
            popupWidth,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
            true
        ).apply {
            elevation = dp(12).toFloat()
            isOutsideTouchable = true
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
            setOnDismissListener {
                binding.scopeBackdrop.animate()
                    .alpha(0f)
                    .setDuration(150)
                    .withEndAction { binding.scopeBackdrop.visibility = View.GONE }
                    .start()
            }
        }

        binding.scopeBackdrop.setOnClickListener { popup.dismiss() }

        val menuMy = popupView.findViewById<TextView>(R.id.menuMyPerm)
        val menuTeam = popupView.findViewById<View>(R.id.menuTeamPerm)
        val tvMenuTeam = popupView.findViewById<TextView>(R.id.tvMenuTeamPerm)
        val menuAll = popupView.findViewById<View>(R.id.menuAllPerm)
        menuTeam.visibility = if (canReviewPermissions()) View.VISIBLE else View.GONE
        menuAll?.visibility = if (session.hasPermission("permissions.viewAll")) View.VISIBLE else View.GONE
        val tvMenuAll = popupView.findViewById<TextView>(R.id.tvMenuAllPerm)

        val activeColor = ContextCompat.getColor(requireContext(), R.color.chat_blue_top)
        val defaultColor = android.graphics.Color.parseColor("#061D3D")

        menuMy.setTextColor(if (scope == Scope.MY) activeColor else defaultColor)
        tvMenuTeam?.setTextColor(if (scope == Scope.TEAM) activeColor else defaultColor)
        tvMenuAll?.setTextColor(if (scope == Scope.ALL) activeColor else defaultColor)

        // Each badge = the PENDING (actionable) count in that scope. Team is
        // already pending-only from the server; the company-wide All feed also
        // carries approved/rejected rows, so filter to pending here. Team is
        // direct-report scoped server-side, so it's genuinely 0 for a no-team user.
        val state = viewModel.uiState.value
        setScopeBadge(popupView.findViewById(R.id.dotTeamBadge), state.pendingApprovals.count { isPending(it) })
        setScopeBadge(
            popupView.findViewById(R.id.dotAllBadge),
            state.allApprovals.distinctBy { it.id }.count { isPending(it) },
        )

        menuMy.setOnClickListener {
            popup.dismiss()
            if (scope != Scope.MY) switchScope(Scope.MY)
        }

        menuTeam.setOnClickListener {
            popup.dismiss()
            if (scope != Scope.TEAM) switchScope(Scope.TEAM)
        }

        menuAll?.setOnClickListener {
            popup.dismiss()
            if (scope != Scope.ALL) switchScope(Scope.ALL)
        }

        val xOffset = anchor.width - popupWidth
        popup.showAsDropDown(anchor, xOffset, dp(4))

        popupView.alpha = 0f
        popupView.scaleX = 0.95f
        popupView.scaleY = 0.95f
        popupView.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(150)
            .setInterpolator(android.view.animation.DecelerateInterpolator())
            .start()
    }

    private fun isPending(p: com.manjugroups.m_connect.network.PermissionData): Boolean =
        p.status?.trim()?.lowercase() == "pending"

    private fun setScopeBadge(badge: TextView?, count: Int) {
        badge ?: return
        if (count > 0) {
            badge.visibility = View.VISIBLE
            badge.text = if (count > 99) "99+" else count.toString()
        } else {
            badge.visibility = View.GONE
        }
    }

    private fun collectState() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { state -> renderState(state) }
            }
        }
    }

    private fun renderState(state: PermissionsState) {
        val canApprove = canReviewPermissions()
        if (scope == Scope.ALL && !session.hasPermission("permissions.viewAll")) scope = Scope.MY
        if (scope == Scope.TEAM && !canApprove && !state.isTeamLoading) scope = Scope.MY
        if (screenMode == MODE_HISTORY) {
            binding.dropdownScopeSelector.visibility = if (canApprove || session.hasPermission("permissions.viewAll")) View.VISIBLE else View.GONE
            binding.dropdownScopeSelector.setOnClickListener { showScopePopupMenu(it) }
        }
        // Approval-mode entry from notifications still renders the
        // pendingApprovals pile with Approve/Reject buttons.
        // History-mode now routes by the user's Scope toggle:
        //   • Scope.MY   → user's own permissions, status-filtered
        //   • Scope.TEAM → team pending approvals (Approve/Reject UI),
        //                   skipping the status filter since the
        //                   server only returns pending rows there.
        // Defense in depth — the server's GET /api/hr/permissions has
        // historically leaked the whole org's permissions when called
        // without ?staffId=. Even after that endpoint is fixed, we
        // sanitize on the client so My scope can NEVER show another
        // staff's row. Team / All keep the full server response since
        // those scopes are explicitly cross-staff.
        val mySelfId = session.staffId?.takeIf { it.isNotBlank() }
        val mineOnly = state.myPermissions.filter { PermissionRowAccess.isOwn(it, mySelfId) }

        val displayPermissions = if (screenMode == MODE_APPROVAL) {
            filterHistoryPermissions(state.pendingApprovals)
        } else when (scope) {
            Scope.MY -> filterHistoryPermissions(mineOnly)
            // Team = direct reports only (empty when the user has no team).
            Scope.TEAM -> filterHistoryPermissions(state.pendingApprovals)
            // All = every request company-wide (backend gates to admins/viewAll).
            Scope.ALL -> filterHistoryPermissions(state.allApprovals.distinctBy { it.id })
        }

        // Infinite-scroll windowing — key the window off the FULL filtered
        // list. Reset whenever the mode / scope / tab or the underlying source
        // list identity changes (a new fetch swaps the state lists), then below
        // we render only displayPermissions.take(permPager.limit). Empty-state
        // stays keyed off the FULL filtered size, not the window.
        permFilteredCount = displayPermissions.size
        // Appending a server page must not collapse the visible window to 20.
        val windowCtx = "$screenMode|$scope|$historyFilter|$filterFromDate|$filterToDate|$filterStaffId|${session.staffId}"
        if (windowCtx != permWindowCtx) {
            permWindowCtx = windowCtx
            permPager.reset()
        }

        val isLoading = when {
            screenMode == MODE_APPROVAL || scope == Scope.TEAM -> state.isTeamLoading
            scope == Scope.ALL -> state.isAllLoading
            else -> state.isLoading
        }
        if (!isLoading) binding.permissionsRefresh.dismissRefresh()

        // Collapsed selector badge tracks the CURRENT scope's pending count so
        // it matches what's on screen (team is 0 for a no-team user; All shows
        // the company-wide pending pile).
        val scopePending = when (scope) {
            Scope.MY -> mineOnly.count { isPending(it) }
            Scope.TEAM -> state.pendingApprovals.count { isPending(it) }
            Scope.ALL -> state.allApprovals.distinctBy { it.id }.count { isPending(it) }
        }
        if (scopePending > 0 && screenMode == MODE_HISTORY && canApprove) {
            binding.dotScopeBadge.visibility = View.VISIBLE
            binding.dotScopeBadge.text = if (scopePending > 99) "99+" else scopePending.toString()
        } else {
            binding.dotScopeBadge.visibility = View.GONE
        }

        binding.balanceCard.visibility = if (screenMode == MODE_HISTORY) View.VISIBLE else View.GONE
        binding.btnApplyPermission.visibility = if (screenMode == MODE_HISTORY) View.VISIBLE else View.GONE
        // MMS-290: grey "Unavailable" + reason once this month's hours or
        // requests are used up (never while loading/failed/unknown).
        HrApplyButtonBinder.bind(
            button = binding.btnApplyPermission,
            label = binding.tvApplyPermission,
            reason = binding.tvApplyPermissionReason,
            state = HrApplyAvailability.permission(
                loaded = state.usageLoaded,
                remainingHours = state.remainingHours,
                remainingRequests = state.remainingRequests,
            ),
            applyText = "Apply Permission",
        )

        val available = max(state.limitHours - state.usedHours, 0.0)
        binding.tvPermAvailable.text = if (state.usageLoaded) formatHours(available) else "--"
        binding.tvPermUsed.text = if (state.usageLoaded) formatHours(state.usedHours) else "--"

        configureHistoryCard(displayPermissions.isEmpty() && !isLoading)

        // Keep existing rows visible while this scope refreshes.
        val showSkeleton = isLoading && displayPermissions.isEmpty()
        binding.skeletonContainer.visibility = if (showSkeleton) View.VISIBLE else View.GONE
        binding.permissionList.visibility = if (showSkeleton) View.GONE else View.VISIBLE
        if (showSkeleton) {
            startSkeletonPulse()
            binding.emptyState.visibility = View.GONE
            return
        }

        stopSkeletonPulse()
        setEmptyCopy(displayPermissions.isEmpty())
        // Approval mode (notification deep-link) AND History-mode Team/All
        // scope both show Approve/Reject; Team/All scope is only entered
        // when the user has the permission, so this is safe.
        val showApprovalActions = (screenMode == MODE_APPROVAL && canApprove)
            || (screenMode == MODE_HISTORY && (scope == Scope.TEAM || scope == Scope.ALL) && canApprove)
        renderPermissions(displayPermissions.take(permPager.limit), showApprovalActions)
    }

    private fun configureHistoryCard(isEmpty: Boolean) {
        // No-op: section title/subtitle removed per design
    }

    private fun setEmptyCopy(isEmpty: Boolean) {
        if (!isEmpty) return
        if (screenMode == MODE_APPROVAL) {
            binding.emptyState.setTitle("No Permission Approvals")
            binding.emptyState.setDescription("There are no pending permission requests in review right now.")
            return
        }
        if (scope == Scope.TEAM) {
            binding.emptyState.setTitle("No Team Permissions")
            binding.emptyState.setDescription("No pending permission requests from your team.")
            return
        }
        when (historyFilter) {
            HistoryFilter.REVIEW -> {
                binding.emptyState.setTitle("No Permissions Yet!")
                binding.emptyState.setDescription(
                    "Need a short break? Tap 'Apply Permission' and we'll handle the rest!"
                )
            }
            HistoryFilter.APPROVED -> {
                binding.emptyState.setTitle("No Approved Permissions")
                binding.emptyState.setDescription("Your approved permission requests will appear here.")
            }
            HistoryFilter.REJECTED -> {
                binding.emptyState.setTitle("No Rejected Permissions")
                binding.emptyState.setDescription("If any permission gets rejected, you'll find it listed here.")
            }
        }
    }

    private fun collectEvents() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.event.collect { notice ->
                    notice.deliver { toastSafe(it) }
                }
            }
        }
    }

    private fun filterHistoryPermissions(items: List<PermissionData>): List<PermissionData> {
        return items
            // Cancelled permissions are not a category — never show them.
            .filterNot { it.status?.trim()?.lowercase(Locale.getDefault()) == "cancelled" }
            .filter { perm ->
                when (historyFilter) {
                    HistoryFilter.REVIEW -> bucketForStatus(perm.status) == StatusBucket.REVIEW
                    HistoryFilter.APPROVED -> bucketForStatus(perm.status) == StatusBucket.APPROVED
                    HistoryFilter.REJECTED -> bucketForStatus(perm.status) == StatusBucket.REJECTED
                }
            }
            .filter { perm ->
                val fromDate = filterFromDate
                val toDate = filterToDate
                (fromDate.isNullOrBlank() || perm.date == null || perm.date >= fromDate) &&
                    (toDate.isNullOrBlank() || perm.date == null || perm.date <= toDate) &&
                    (filterStaffId == null || perm.staffId == filterStaffId)
            }
    }

    private fun currentPermissionSource(state: PermissionsState): List<PermissionData> {
        val selfId = session.staffId?.takeIf(String::isNotBlank)
        val mine = state.myPermissions.filter { PermissionRowAccess.isOwn(it, selfId) }
        return if (screenMode == MODE_APPROVAL) state.pendingApprovals else when (scope) {
            Scope.MY -> mine
            Scope.TEAM -> state.pendingApprovals
            Scope.ALL -> state.allApprovals.distinctBy { it.id }
        }
    }

    private fun showAdvancedFilters() {
        val source = currentPermissionSource(viewModel.uiState.value)
            .filterNot { it.status?.trim()?.lowercase(Locale.US) == "cancelled" }
        val staff = if (scope == Scope.MY && screenMode != MODE_APPROVAL) emptyList()
        else source.mapNotNull { permission ->
            val id = permission.staffId?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            AdvancedListFilterSheet.Option(id, permission.staffName ?: "Staff")
        }.distinctBy { it.value }.sortedBy { it.label.lowercase(Locale.US) }
        val categories = buildList {
            add(AdvancedListFilterSheet.Category(KEY_DATE, "Permission date", dateRange = true))
            add(AdvancedListFilterSheet.Category(
                KEY_STATUS,
                "Status",
                HistoryFilter.entries.map { AdvancedListFilterSheet.Option(it.name, humanizeFilter(it.name)) },
            ))
            if (staff.isNotEmpty()) add(AdvancedListFilterSheet.Category(KEY_STAFF, "Staff", staff))
        }
        val initial = AdvancedListFilterSheet.State(
            selected = buildMap {
                put(KEY_STATUS, setOf(historyFilter.name))
                filterStaffId?.let { put(KEY_STAFF, setOf(it)) }
            },
            fromDate = filterFromDate,
            toDate = filterToDate,
        )
        AdvancedListFilterSheet.newInstance(categories, initial, ADVANCED_FILTER_RESULT).apply {
            countProvider = { state -> source.count { matchesPermissionState(it, state) } }
        }.showOnce(parentFragmentManager, "permission_advanced_filters")
    }

    private fun matchesPermissionState(
        permission: PermissionData,
        state: AdvancedListFilterSheet.State,
    ): Boolean {
        val selectedStatus = state.value(KEY_STATUS)?.let { value ->
            HistoryFilter.entries.firstOrNull { it.name == value }
        } ?: HistoryFilter.REVIEW
        val bucketMatches = when (selectedStatus) {
            HistoryFilter.REVIEW -> bucketForStatus(permission.status) == StatusBucket.REVIEW
            HistoryFilter.APPROVED -> bucketForStatus(permission.status) == StatusBucket.APPROVED
            HistoryFilter.REJECTED -> bucketForStatus(permission.status) == StatusBucket.REJECTED
        }
        return bucketMatches &&
            (state.fromDate.isNullOrBlank() || permission.date == null || permission.date >= state.fromDate) &&
            (state.toDate.isNullOrBlank() || permission.date == null || permission.date <= state.toDate) &&
            (state.value(KEY_STAFF) == null || permission.staffId == state.value(KEY_STAFF))
    }

    private fun humanizeFilter(value: String): String = value.lowercase(Locale.US)
        .split('_', '-')
        .joinToString(" ") { it.replaceFirstChar(Char::titlecase) }

    // Cancels an in-flight chunked render when a newer pass starts.
    private var renderGen = 0

    private fun renderPermissions(items: List<PermissionData>, approvalMode: Boolean) {
        renderGen++
        binding.permissionList.removeAllViews()
        binding.emptyState.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE

        val headingFmt = SimpleDateFormat("d MMMM yyyy", Locale.getDefault())
        val parseFmt = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
        val statusFmt = SimpleDateFormat("d MMM yyyy", Locale.getDefault())

        fun bindCard(perm: PermissionData): View {
            val ownerAtBind = actionOwner()
            val card = LayoutInflater.from(requireContext())
                .inflate(R.layout.item_permission, binding.permissionList, false)

            val date = parseServerDate(parseFmt, perm.date)
            val dateHeadingText = date?.let { headingFmt.format(it) } ?: perm.date ?: "Permission Date"

            val rangeText = buildString {
                append(perm.fromTime ?: "—")
                append(" - ")
                append(perm.toTime ?: "—")
            }
            val hoursText = perm.hours?.let { formatHours(it) } ?: "—"

            val bucket = bucketForStatus(perm.status)
            val statusDate = parseCreationDate(perm.createdAt)
            val statusDateText = statusDate?.let { statusFmt.format(it) }

            val isCancelled = perm.status?.trim()?.lowercase(Locale.getDefault()) == "cancelled"
            val statusNote: String
            val statusColor: Int
            val statusIconRes: Int
            if (isCancelled) {
                statusNote = "Cancelled"
                statusColor = ContextCompat.getColor(requireContext(), R.color.lt_foreground_muted)
                statusIconRes = R.drawable.ic_leave_status_rejected
            } else {
                when (bucket) {
                    StatusBucket.APPROVED -> {
                        statusNote = if (statusDateText.isNullOrBlank()) "Approved" else "Approved at $statusDateText"
                        statusColor = ContextCompat.getColor(requireContext(), R.color.lt_success)
                        statusIconRes = R.drawable.ic_leave_status_approved
                    }
                    StatusBucket.REJECTED -> {
                        statusNote = if (statusDateText.isNullOrBlank()) "Rejected" else "Rejected at $statusDateText"
                        statusColor = ContextCompat.getColor(requireContext(), R.color.lt_error)
                        statusIconRes = R.drawable.ic_leave_status_rejected
                    }
                    StatusBucket.REVIEW -> {
                        statusNote = if (statusDateText.isNullOrBlank()) "In Review" else "In Review at $statusDateText"
                        statusColor = ContextCompat.getColor(requireContext(), R.color.chat_blue_top)
                        statusIconRes = R.drawable.ic_leave_status_review
                    }
                }
            }

            card.findViewById<TextView>(R.id.tvPermDate).text = dateHeadingText
            card.findViewById<TextView>(R.id.tvPermTime).text = rangeText
            card.findViewById<TextView>(R.id.tvPermHours).text = hoursText

            val reasonLabel = card.findViewById<TextView>(R.id.tvPermReasonLabel)
            reasonLabel.text = perm.reason.takeUnless { it.isNullOrBlank() } ?: "Permission Time"

            val statusNoteView = card.findViewById<TextView>(R.id.tvPermStatusNote)
            statusNoteView.text = statusNote
            statusNoteView.setTextColor(statusColor)
            val statusIconView = card.findViewById<ImageView>(R.id.ivPermStatusIcon)
            statusIconView.setImageResource(statusIconRes)
            if (isCancelled) {
                statusIconView.setColorFilter(statusColor)
            } else {
                statusIconView.clearColorFilter()
            }

            val staffName = card.findViewById<TextView>(R.id.tvPermStaffName)
            val staffInitial = card.findViewById<TextView>(R.id.tvPermStaffInitial)
            val staffRow = card.findViewById<View>(R.id.staffInfoRow)
            val byLabel = card.findViewById<TextView>(R.id.tvBy)
            val actionRow = card.findViewById<View>(R.id.permissionActionRow)
            val approveButton = card.findViewById<View>(R.id.btnApprovePermission)
            val rejectButton = card.findViewById<View>(R.id.btnRejectPermission)

            val displayName = perm.staffName?.trim().takeUnless { it.isNullOrBlank() } ?: "Self"
            val initial = displayName.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "?"
            staffRow.visibility = View.VISIBLE
            byLabel.visibility = View.VISIBLE
            staffName.visibility = View.VISIBLE
            staffName.text = displayName
            staffInitial.text = initial

            // Never approve/reject your OWN permission — not even as a super
            // admin. Own rows stay visible (in review) but carry no buttons.
            val isOwnPerm = !perm.staffId.isNullOrBlank() && perm.staffId == session.staffId
            if (approvalMode && PermissionRowAccess.canAct(perm, session.staffId, session.isAdmin)) {
                // Approve/Reject only for a team member's request that is still
                // PENDING. Already-decided (approved/rejected) rows must show
                // their status, not the action buttons — even in Team/All scope.
                actionRow.visibility = View.VISIBLE
                approveButton.setOnClickListener {
                    val owner = ownerAtBind ?: return@setOnClickListener
                    if (!owner.current()) return@setOnClickListener
                    perm.id?.let { id ->
                        viewModel.approvePermission(
                            owner.bearer,
                            id,
                            session.hasPermission("permissions.approve"),
                            owner.current,
                        )
                    }
                }
                rejectButton.setOnClickListener {
                    val owner = ownerAtBind ?: return@setOnClickListener
                    if (!owner.current()) return@setOnClickListener
                    perm.id?.let { id -> showRejectDialog(id, owner) }
                }
            } else {
                actionRow.visibility = View.GONE
            }

            // Per-row cancel affordance — visible ONLY on the user's
            // own pending requests on the My scope of History mode.
            // Approver-mode rows already get Approve/Reject; cancelled
            // rows live in REJECTED/APPROVED buckets and shouldn't
            // re-surface a trash icon there.
            val cancelIcon = card.findViewById<android.widget.FrameLayout>(R.id.ivPermCancel)
            val canCancel = !approvalMode
                && screenMode == MODE_HISTORY
                && scope == Scope.MY
                && bucket == StatusBucket.REVIEW
                && perm.id != null
                && PermissionRowAccess.canCancel(perm, session.staffId)
            cancelIcon.visibility = if (canCancel) View.VISIBLE else View.GONE
            if (canCancel) {
                if (isCancelled) {
                    cancelIcon.isEnabled = false
                    cancelIcon.alpha = 0.5f
                    cancelIcon.setOnClickListener(null)
                } else {
                    cancelIcon.isEnabled = true
                    cancelIcon.alpha = 1.0f
                    cancelIcon.setOnClickListener {
                        val id = perm.id ?: return@setOnClickListener
                        ownerAtBind?.takeIf { it.current() }?.let { showCancelPermissionDialog(id, it) }
                    }
                }
            } else {
                cancelIcon.setOnClickListener(null)
            }

            if (perm.id == focusedEntityId) {
                card.alpha = 1f
            }

            return card
        }

        // Chunked render — see renderLeaves: hundreds of admin-scope rows in
        // one main-thread inflate pass froze mid-range phones.
        val gen = renderGen
        val chunk = 24
        fun renderChunk(start: Int) {
            if (gen != renderGen || _binding == null) return
            val end = minOf(start + chunk, items.size)
            for (i in start until end) binding.permissionList.addView(bindCard(items[i]))
            if (end < items.size) binding.permissionList.post { renderChunk(end) }
        }
        renderChunk(0)
    }

    private fun showCancelPermissionDialog(permissionId: String, owner: ActionOwner) {
        if (!owner.current()) return
        val dialog = android.app.Dialog(requireContext())
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        val dialogView = LayoutInflater.from(requireContext()).inflate(R.layout.dialog_cancel_leave, null)
        dialog.setContentView(dialogView)

        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)

        dialogView.findViewById<View>(R.id.btnDialogCancel).setOnClickListener {
            dialog.dismiss()
        }

        dialogView.findViewById<View>(R.id.btnDialogConfirm).setOnClickListener {
            dialog.dismiss()
            viewModel.cancelPermission(
                owner.bearer,
                permissionId,
                session.hasPermission("permissions.approve"),
                owner.current,
            )
        }

        dialog.show()
    }

    private fun parseServerDate(parseFmt: SimpleDateFormat, raw: String?): Date? {
        return raw?.let { runCatching { parseFmt.parse(it) }.getOrNull() }
    }

    private fun parseCreationDate(raw: Double?): Date? {
        if (raw == null) return null
        val millis = when {
            raw > 1_000_000_000_000 -> raw.toLong()
            raw > 1_000_000_000 -> (raw * 1000).toLong()
            else -> raw.toLong()
        }
        return runCatching { Date(millis) }.getOrNull()
    }

    private fun bucketForStatus(status: String?): StatusBucket {
        return when (status?.trim()?.lowercase(Locale.getDefault())) {
            "approved" -> StatusBucket.APPROVED
            "rejected" -> StatusBucket.REJECTED
            else -> StatusBucket.REVIEW
        }
    }

    private fun formatHours(hours: Double): String {
        // Show "1.5 Hrs" for fractional hours, "2 Hrs" for whole.
        val whole = hours.toInt()
        val isWhole = hours - whole == 0.0
        return if (isWhole) "$whole Hr${if (whole == 1) "" else "s"}"
        else String.format(Locale.getDefault(), "%.1f Hrs", hours)
    }

    private fun showRejectDialog(permissionId: String, owner: ActionOwner) {
        if (!owner.current()) return
        pendingRejectOwner = permissionId to owner
        com.manjugroups.m_connect.ui.common.RejectWithReasonBottomSheet.newInstance(
            itemId = permissionId,
            resultKey = REJECT_RESULT_KEY,
            title = "Reject permission request",
            buttonText = "Reject Permission",
        ).showOnce(childFragmentManager, "reject_permission")
    }

    private fun resolveColor(attr: Int): Int {
        val tv = android.util.TypedValue()
        requireContext().theme.resolveAttribute(attr, tv, true)
        return tv.data
    }

    private fun dp(value: Int): Int {
        val density = resources.displayMetrics.density
        return (value * density).toInt()
    }

    private fun startSkeletonPulse() {
        com.manjugroups.m_connect.ui.common.SkeletonUtils.startSkeletonPulse(binding.skeletonContainer)
    }

    private fun stopSkeletonPulse() {
        com.manjugroups.m_connect.ui.common.SkeletonUtils.stopSkeletonPulse(binding.skeletonContainer)
    }

    override fun onResume() {
        super.onResume()
        (activity as? com.manjugroups.m_connect.MainActivity)?.setTabBarVisible(false)
        // The header draws behind the status bar; don't inherit a white strip
        // from whichever screen was open before.
        (activity as? com.manjugroups.m_connect.MainActivity)?.setTopBarAppearance(
            android.graphics.Color.parseColor("#0B61CA"),
            darkStatusIcons = false,
            fullBleed = true,
        )
    }

    override fun onDestroyView() {
        pendingRejectOwner = null
        super.onDestroyView()
        stopSkeletonPulse()
        _binding = null
    }
}
