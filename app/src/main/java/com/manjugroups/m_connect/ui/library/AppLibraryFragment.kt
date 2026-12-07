package com.manjugroups.m_connect.ui.library

import com.manjugroups.m_connect.ui.common.toastSafe

import android.graphics.Color
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.manjugroups.m_connect.R
import com.manjugroups.m_connect.auth.IamUpdateBus
import com.manjugroups.m_connect.databinding.FragmentAppLibraryBinding
import kotlinx.coroutines.launch
import com.manjugroups.m_connect.ui.common.applySmoothTransitions
import com.manjugroups.m_connect.ui.common.pushDetail
import com.manjugroups.m_connect.ui.common.applyShrinkableBlueHeaderBackground
import com.manjugroups.m_connect.ui.common.dismissRefresh
import com.manjugroups.m_connect.ui.common.setBottomCornerRadius
import com.manjugroups.m_connect.ui.common.setupPullToRefresh
import com.manjugroups.m_connect.ui.PlaceholderFragment
import com.manjugroups.m_connect.ui.hr.AttendanceHistoryFragment
import com.manjugroups.m_connect.ui.hr.AttendanceReviewFragment
import com.manjugroups.m_connect.ui.hr.LeavesFragment
import com.manjugroups.m_connect.ui.hr.PermissionsFragment
import com.manjugroups.m_connect.auth.SessionManager
import com.manjugroups.m_connect.network.GeoTrackApi
import com.manjugroups.m_connect.ui.marketing.CpApprovalQueueFragment
import com.manjugroups.m_connect.ui.marketing.CpVisitsFragment
import com.manjugroups.m_connect.ui.marketing.SiteVisitsFragment
import com.manjugroups.m_connect.ui.marketing.bookings.BookingsFragment
import com.manjugroups.m_connect.ui.profile.ProfileFragment
import com.manjugroups.m_connect.ui.projects.ProjectExpensesFragment
import com.manjugroups.m_connect.ui.tasks.TasksFragment
import com.manjugroups.m_connect.ui.telecaller.DialerFragment
import com.manjugroups.m_connect.ui.telecaller.MyLeadsFragment
import com.manjugroups.m_connect.ui.library.collections.CollectionsFragment
import com.manjugroups.m_connect.ui.library.accounts.PostSalesVerificationFragment
import com.manjugroups.m_connect.ui.library.loans.LoanDeskFragment
import androidx.activity.result.contract.ActivityResultContracts
import android.Manifest
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.manjugroups.m_connect.ui.common.AppToast as Toast
import com.manjugroups.m_connect.ui.common.commitOnce


class AppLibraryFragment : Fragment() {

    private var _binding: FragmentAppLibraryBinding? = null
    private val binding get() = _binding!!

    // Only used for the CP Approvals row's pending count.
    private val geoApi = GeoTrackApi.create()

    private enum class Filter { ALL, TASK_MANAGER, HR, MARKETING, PROJECT, LAND, FLEET, SALES, ACCOUNTS, FRONT_DESK, SETTINGS }

    private val requestCameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            openScreen(com.manjugroups.m_connect.ui.library.frontdesk.QrScannerFragment())
        } else {
            toastSafe("Camera permission is required to scan QR codes")
        }
    }

    private fun checkCameraPermissionAndOpen() {
        val permission = Manifest.permission.CAMERA
        if (ContextCompat.checkSelfPermission(requireContext(), permission) == PackageManager.PERMISSION_GRANTED) {
            openScreen(com.manjugroups.m_connect.ui.library.frontdesk.QrScannerFragment())
        } else {
            requestCameraPermissionLauncher.launch(permission)
        }
    }
    // Tracked so the IAM-bus listener can re-apply whichever filter
    // the user is currently looking at when tiles re-bind; otherwise
    // an IAM update would silently snap the filter back to ALL.
    private var currentFilter: Filter = Filter.ALL

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentAppLibraryBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        movePillStripIntoScroll()
        setupClickActions()
        pruneEmptySections()
        refreshCpApprovalsEntry()
        refreshSvApprovalsEntry()
        setupFilterPills()
        setupScrollAnimation()
        applyFilter(Filter.ALL)

        // Live-update tiles whenever the IAM bus emits. The bus is
        // driven by MainActivity.onResume (every foreground) AND by
        // this fragment's own onResume below (every time the user
        // opens the Apps tab), so a permission change on the web is
        // reflected within seconds — no app restart needed.
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                IamUpdateBus.updates.collect {
                    // SessionManager already has the new set by the
                    // time we get here (the bus writes it before
                    // emitting), so just re-bind tiles + prune empty
                    // sections + re-apply the current filter so
                    // visibility is recomputed.
                    setupClickActions()
                    pruneEmptySections()
                    applyFilter(currentFilter)
                    refreshCpApprovalsEntry()
                    refreshSvApprovalsEntry()
                }
            }
        }

        // The queue emits this after each approve/reject and on dismiss, so the
        // row's count reflects what the user just cleared.
        // The queue is now a pushed page, so its result lands on the PARENT
        // manager rather than this fragment's child manager.
        parentFragmentManager.setFragmentResultListener(
            CpApprovalQueueFragment.RESULT_KEY, viewLifecycleOwner,
        ) { _, _ -> refreshCpApprovalsEntry() }
        parentFragmentManager.setFragmentResultListener(
            com.manjugroups.m_connect.ui.marketing.SvApprovalQueueFragment.RESULT_KEY, viewLifecycleOwner,
        ) { _, _ -> refreshSvApprovalsEntry() }

        // App Library has no remote data of its own — the pull just
        // re-plays the entry animation so the user sees the screen
        // visibly "refresh" without any unnecessary network noise.
        binding.libraryRefresh.setupPullToRefresh {
            binding.sectionsContainer.post { playLibraryEntryAnimation() }
            binding.libraryRefresh.postDelayed({ _binding?.libraryRefresh?.dismissRefresh() }, 600)
        }

        binding.sectionsContainer.post { playLibraryEntryAnimation() }
    }


    private fun playLibraryEntryAnimation() {
        if (_binding == null) return
        val density = binding.root.resources.displayMetrics.density
        val emphasized = android.view.animation.PathInterpolator(0.4f, 0f, 0.2f, 1f)
        val expoOut = android.view.animation.PathInterpolator(0.19f, 1f, 0.22f, 1f)

        // 1. Header text slides in from the left — mirrors the Home banner title cadence.
        binding.libraryHeaderContent.animate().cancel()
        binding.libraryHeaderContent.alpha = 0f
        binding.libraryHeaderContent.translationX = -28f * density
        binding.libraryHeaderContent.translationY = 0f
        binding.libraryHeaderContent.animate()
            .alpha(1f).translationX(0f)
            .setStartDelay(80L)
            .setDuration(420L)
            .setInterpolator(emphasized)
            .start()

        // 2. Illustration drifts in from the right with a subtle scale-up.
        binding.ivLibraryIllustration.animate().cancel()
        binding.ivLibraryIllustration.alpha = 0f
        binding.ivLibraryIllustration.translationX = 32f * density
        binding.ivLibraryIllustration.translationY = 0f
        binding.ivLibraryIllustration.scaleX = 0.88f
        binding.ivLibraryIllustration.scaleY = 0.88f
        binding.ivLibraryIllustration.animate()
            .alpha(1f).translationX(0f).scaleX(1f).scaleY(1f)
            .setStartDelay(180L)
            .setDuration(520L)
            .setInterpolator(expoOut)
            .start()

        // 3. Filter pill strip rises in from below as the white curtain over the blue.
        val pill = binding.pillAllApps.parent as? View
        pill?.let {
            it.animate().cancel()
            it.alpha = 0f
            it.translationY = 28f * density
            it.animate()
                .alpha(1f).translationY(0f)
                .setStartDelay(260L)
                .setDuration(460L)
                .setInterpolator(expoOut)
                .start()
        }

        // 4. Each pill icon scale-pops in after the strip arrives — gives the toolbar
        //    a small "items dropping into place" rhythm.
        val pillIcons = listOf(
            binding.pillAllAppsIcon, binding.pillTaskManagerIcon, binding.pillHrIcon, binding.pillMarketingIcon,
            binding.pillProjectIcon, binding.pillLandIcon, binding.pillFleetIcon,
            binding.pillSalesIcon, binding.pillAccountsIcon, binding.pillFrontDeskIcon,
            binding.pillSettingsIcon
        )
        pillIcons.forEachIndexed { i, icon ->
            icon.animate().cancel()
            icon.scaleX = 0.6f
            icon.scaleY = 0.6f
            icon.alpha = 0f
            icon.animate()
                .alpha(1f).scaleX(1f).scaleY(1f)
                .setStartDelay(420L + i * 40L)
                .setDuration(320L)
                .setInterpolator(expoOut)
                .start()
        }

        // 5. Section cards rise from below in a stagger — the "ascending curtain" mirror
        //    of the Home curtain descending. 60ms stagger so 4 cards finish around 900ms.
        val container = binding.sectionsContainer
        for (i in 0 until container.childCount) {
            val child = container.getChildAt(i)
            child.animate().cancel()
            child.alpha = 0f
            child.translationY = 36f * density
            child.animate()
                .alpha(1f).translationY(0f)
                .setStartDelay(340L + i * 60L)
                .setDuration(460L)
                .setInterpolator(expoOut)
                .start()
        }
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden && _binding != null) {
            applyLibraryChrome()
            binding.sectionsContainer.post { playLibraryEntryAnimation() }
        }
    }

    private fun applyLibraryChrome() {
        (activity as? com.manjugroups.m_connect.MainActivity)?.let { main ->
            main.setTabBarVisible(true)
            main.setTopBarAppearance(Color.parseColor("#0B61CA"), false, fullBleed = true)
        }
    }

    /**
     * The pill strip is declared inside the sticky blue header in the XML
     * (so the designer view shows the original layered look). At runtime
     * we move it OUT of the header into the scrollable column so it sits
     * BELOW the sticky header and scrolls up under it as the user pans
     * the cards.
     *
     * We also wrap the strip in a HorizontalScrollView so the filter
     * pills themselves can scroll horizontally — only 5 are shown at a
     * time and the rest (e.g. Settings when Land is added) become
     * reachable by swiping the strip left.
     */
    private fun movePillStripIntoScroll() {
        val strip = binding.libraryPillStrip
        val oldParent = strip.parent as? ViewGroup ?: return
        oldParent.removeView(strip)

        val ctx = requireContext()
        val density = ctx.resources.displayMetrics.density

        // Inside the HorizontalScrollView the strip must be wrap_content
        // so its content width can exceed the viewport and trigger
        // scrolling. Move the pill-strip background drawable onto the HSV
        // (it has rounded top corners that should bound the visible
        // viewport, not the inner over-scrolling content).
        val hsv = android.widget.HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            background = strip.background
        }
        strip.background = null
        strip.layoutParams = android.widget.LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        hsv.addView(strip)

        val scrollColumn = binding.sectionsContainer.parent as? ViewGroup ?: return
        val hsvLp = ViewGroup.MarginLayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            (79 * density).toInt(),
        )
        scrollColumn.addView(hsv, 0, hsvLp)

        // After layout, size each pill to exactly 1/5 of the visible HSV
        // width so 5 fit on screen regardless of device width.
        val sizePills = { width: Int ->
            val pillWidth = width / 5
            if (pillWidth > 0) {
                listOf(
                    binding.pillAllApps,
                    binding.pillTaskManager,
                    binding.pillHr,
                    binding.pillMarketing,
                    binding.pillProject,
                    binding.pillLand,
                    binding.pillFleet,
                    binding.pillSales,
                    binding.pillAccounts,
                    binding.pillFrontDesk,
                    binding.pillSettings,
                ).forEach { pill ->
                    val lp = pill.layoutParams as android.widget.LinearLayout.LayoutParams
                    lp.width = pillWidth
                    lp.weight = 0f
                    pill.layoutParams = lp
                }
            }
        }

        if (hsv.width > 0) {
            sizePills(hsv.width)
        } else {
            hsv.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
                override fun onLayoutChange(
                    v: View, left: Int, top: Int, right: Int, bottom: Int,
                    oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int
                ) {
                    val width = right - left
                    if (width > 0) {
                        hsv.removeOnLayoutChangeListener(this)
                        sizePills(width)
                    }
                }
            })
        }
    }

    /**
     * Collapsing-header effect for the sticky blue bar:
     *  - subtitle + illustration fade out as the user scrolls down
     *  - the header shrinks from 160dp → 108dp — only the dead space
     *    BELOW the title is removed, so the title itself stays exactly
     *    where it was (60dp from header top, safely below the status
     *    bar / notch).
     *  - the pill strip (now a scroll-child) slides up under the header.
     * Effect saturates within ~140dp of scroll.
     *
     * Important: the title is NOT translated. Pulling it up made it
     * collide with the system clock / notch on full-bleed devices —
     * which is what you saw in the broken screenshot. The header
     * collapses from the bottom only.
     */
    /**
     * "Panel slides up over fixed header" scroll effect.
     *  - The blue header stays at full size and full opacity.
     *  - The SwipeRefresh + scroll column translates UP as the user
     *    scrolls; once the user has scrolled past the header height,
     *    the panel has fully overlaid the header.
     *  - Header background's bottom corners interpolate 24dp → 0dp so
     *    the bottom edge straightens into a sharp rectangle as the
     *    panel slides up.
     */
    private fun setupScrollAnimation() {
        val density = binding.root.resources.displayMetrics.density
        val maxPanelRadiusPx = 30f * density

        // Blue header — full rectangular background (no rounded bottom corners).
        binding.libraryHeaderFrame.applyShrinkableBlueHeaderBackground()

        // Grey background card — rounded TOP corners + grey bg applied to
        // `libraryWhitePanel`, which lives INSIDE the NestedScrollView.
        // The panel IS the scrolling content, so it moves up at
        // exactly 1× rate (no parallax, no shrinking, no separate
        // translation). The ancestors all set clipChildren=false in
        // XML so the rounded top edge can draw OUTSIDE the panel into
        // the blue header's area — that's how the panel visually
        // "overlays" the blue as it scrolls up.
        val whiteCardBg = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            setColor(android.graphics.Color.parseColor("#F1F3F8"))
            cornerRadii = floatArrayOf(
                maxPanelRadiusPx, maxPanelRadiusPx, // top-left
                maxPanelRadiusPx, maxPanelRadiusPx, // top-right
                0f, 0f,                              // bottom-right
                0f, 0f,                              // bottom-left
            )
        }
        binding.libraryWhitePanel.background = whiteCardBg

        binding.scrollLibrary.setOnScrollChangeListener(androidx.core.widget.NestedScrollView.OnScrollChangeListener { _, _, scrollY, _, oldScrollY ->
            val dy = scrollY - oldScrollY
            if (dy > 10) {
                (activity as? com.manjugroups.m_connect.MainActivity)?.setBottomNavScrollState(false)
            } else if (scrollY <= 10) {
                (activity as? com.manjugroups.m_connect.MainActivity)?.setBottomNavScrollState(true)
            }
        })
    }

    private fun setupClickActions() {
        // Pull effective IAM permissions once per setup pass. Every
        // App Library tile then gates its click + visibility on the
        // matching permission key — mirrors the web's per-designation
        // IAM model so a staff who can't see a feature on web can't
        // see its mobile tile either. Mobile uses GONE rather than
        // disabled-grey because the App Library is a discoverable
        // catalog; if a permission lapses, the tile vanishes rather
        // than tempting the user to tap it. bindIamEntry handles both
        // visibility and click wiring atomically.
        val session = SessionManager(requireContext())
        val hasAny = { keys: List<String> -> keys.any { session.hasPermission(it) } }
        // Web-parity telesales lockout (app-sidebar's TELESALES_RESTRICTED_GROUPS):
        // telesales-wing staff never see the Accounts group, even when an IAM
        // template accidentally grants the permission. Designation is the
        // mobile session's signal (the web additionally checks department,
        // which mobile sessions don't carry).
        val isTelesalesRestricted = (session.designation ?: "")
            .lowercase(java.util.Locale.US)
            .let { it.contains("lead management executive") || it.contains("telesales") }

        // ── HR ────────────────────────────────────────────────────────────
        bindIamEntry(
            row = binding.itemHrAttendance,
            allowed = hasAny(listOf("attendance.view", "attendance.viewAll")),
        ) { openScreen(AttendanceHistoryFragment()) }
        bindIamEntry(
            row = binding.itemHrFines,
            allowed = hasAny(listOf("fines.viewOwn", "fines.view")),
        ) { openScreen(com.manjugroups.m_connect.ui.hr.FinesDeductionsFragment()) }
        bindIamEntry(
            row = binding.itemHrLeave,
            allowed = hasAny(listOf("leaves.view", "leaves.viewAll", "leaves.approve")),
        ) { openScreen(LeavesFragment()) }
        bindIamEntry(
            row = binding.itemHrPermissions,
            allowed = hasAny(listOf("permissions.view", "permissions.viewAll", "permissions.approve")),
        ) { openScreen(PermissionsFragment()) }
        bindIamEntry(
            row = binding.itemHrLoans,
            allowed = hasAny(listOf("loans.view", "loans.manage", "loans.approve")),
        ) { openScreen(com.manjugroups.m_connect.ui.library.loans.LoansFragment()) }
        // Security - device reset / staff login / password reset over the staff
        // directory, the mobile counterpart of the web staff Security tab. Shown
        // when the user holds EITHER right; the screen hides the tabs they
        // cannot use, and the server enforces both regardless.
        bindIamEntry(
            row = binding.itemHrSecurity,
            allowed = com.manjugroups.m_connect.ui.hr.SecurityFragment.isAvailable(session),
        ) { openScreen(com.manjugroups.m_connect.ui.hr.SecurityFragment.newInstance()) }
        // Lens Enrollment - capture staff faces for the Lens CCTV cameras.
        // Managers (super admin / lens.reenroll; legacy lens.enroll until the
        // server has self-enrollment) get the staff list. Everyone else gets
        // "My face enrollment" once the server supports it (LensAccess).
        val lensList = com.manjugroups.m_connect.ui.lens.LensAccess.canSeeStaffList(requireContext(), session)
        bindIamEntry(
            row = binding.itemHrLensEnrollment,
            allowed = lensList || com.manjugroups.m_connect.ui.lens.LensAccess.canSeeSelf(requireContext(), session),
        ) {
            openScreen(
                if (lensList) com.manjugroups.m_connect.ui.lens.LensStaffFragment()
                else com.manjugroups.m_connect.ui.lens.LensCapturesFragment.newSelf(),
            )
        }

        // ── Marketing ─────────────────────────────────────────────────────
        bindIamEntry(
            row = binding.itemMarketingCpVisits,
            allowed = session.hasPermission("marketing.cpVisits.view"),
        ) { openScreen(CpVisitsFragment()) }
        // CP Approvals — the out-of-geofence completion queue. Same entry the
        // banner inside CP Visits opens, surfaced here so an approver can reach
        // it without first loading the visit list. Gated on the approve right;
        // refreshCpApprovalsEntry() additionally reveals it for anyone who has
        // work actually waiting, matching the banner's rule so nobody who could
        // reach the queue before loses it.
        bindIamEntry(
            row = binding.itemMarketingCpApprovals,
            allowed = session.hasPermission("marketing.cpVisits.approve"),
        ) { openCpApprovalQueue() }

        // SV Approvals — site visits handed to this GM to approve (out of
        // station / immediate pickup / direct). Shown to GMs who can confirm
        // SVs; refreshSvApprovalsEntry() also reveals it when work is waiting.
        bindIamEntry(
            row = binding.itemMarketingSvApprovals,
            allowed = session.hasPermission("marketing.siteVisits.confirm"),
        ) { openScreen(com.manjugroups.m_connect.ui.marketing.SvApprovalQueueFragment.newInstance()) }

        bindIamEntry(
            row = binding.itemMarketingSiteVisits,
            allowed = session.hasPermission("marketing.siteVisits.view"),
        ) { openScreen(SiteVisitsFragment()) }
        // SV Analysis — read-only day counts by status and AVP (the web Site
        // Visit Analysis page). Exactly the Site Visits gate; the server
        // decides which SVs each viewer is counted for.
        bindIamEntry(
            row = binding.itemMarketingSvAnalysis,
            allowed = session.hasPermission("marketing.siteVisits.view"),
        ) { openScreen(com.manjugroups.m_connect.ui.marketing.SvAnalysisFragment.newInstance()) }
        // The dialer lives inside My Work now (keypad + Call). A separate Dialer
        // row stays only for staff with dialer rights who can't open My Work,
        // so nobody loses the dialer (or its Available/Break status).
        val canOpenMyWork = com.manjugroups.m_connect.telecaller.mywork.MyWorkReadContract
            .canOpen(session.isAdmin, session.iamPermissions.toSet())
        bindIamEntry(
            row = binding.itemMarketingDialer,
            allowed = hasAny(listOf("telecaller.dashboard", "telecaller.calls")) && !canOpenMyWork,
        ) { openScreen(DialerFragment()) }
        bindIamEntry(
            row = binding.itemMarketingMyWork,
            allowed = com.manjugroups.m_connect.telecaller.mywork.MyWorkReadContract.canOpen(session.isAdmin, session.iamPermissions.toSet()),
        ) { openScreen(com.manjugroups.m_connect.ui.telecaller.mywork.MyWorkFragment.newInstance()) }
        // Leads is gated as Coming Soon — same treatment as Dialer / Inventory.
        // IAM still decides whether the row appears, but it's non-tappable
        // until the feature ships. Layout swaps the chevron for a "Coming
        // soon" pill; we mirror that here by clearing the click handler +
        // isClickable.
        bindIamEntry(
            row = binding.itemMarketingMyLeads,
            allowed = hasAny(listOf(
                "telecaller.externalLeads.viewOwn",
                "telecaller.externalLeads.viewAll",
            )),
        ) { /* no-op — Leads is coming soon */ }
        binding.itemMarketingMyLeads.isClickable = false
        binding.itemMarketingMyLeads.isFocusable = false
        binding.itemMarketingMyLeads.setOnClickListener(null)
        binding.itemMarketingMyLeads.background = null
        // Inventory is gated as Coming Soon — same treatment as Dialer.
        // IAM still decides whether the row appears, but it's non-tappable
        // until the feature ships. Layout swaps the chevron for a "Coming
        // soon" pill; we mirror that here by clearing the click handler +
        // isClickable.
        bindIamEntry(
            row = binding.itemMarketingInventory,
            allowed = session.hasPermission("projects.view"),
        ) { /* no-op — Inventory is coming soon */ }
        binding.itemMarketingInventory.isClickable = false
        binding.itemMarketingInventory.isFocusable = false
        binding.itemMarketingInventory.setOnClickListener(null)
        binding.itemMarketingInventory.background = null
        // Booking tile now opens the list screen (the "+" inside the list
        // routes to the create form). Permission to merely view the list is
        // marketing.bookings.view; the create button inside the list is
        // gated separately on marketing.bookings.create. Showing the tile
        // if the user has EITHER permission preserves access for creators
        // even when their org hasn't granted the view scope.
        bindIamEntry(
            row = binding.itemMarketingNewBooking,
            allowed = session.hasPermission("marketing.bookings.view") ||
                session.hasPermission("marketing.bookings.create"),
        ) { openScreen(BookingsFragment.newInstance()) }
        // 3D Layout Maps — same gate as the web's Marketing > Layout Maps route.
        bindIamEntry(
            row = binding.itemMarketingLayoutMaps,
            allowed = hasAny(listOf(
                // The web's own Layout Maps permission, and booking staff
                // (they book from the map).
                "marketing.layoutMaps.view",
                "marketing.bookings.create",
                "marketing.dashboard.view",
                "marketing.dashboard.viewAll",
                "marketing.bookings.viewOwn",
                "marketing.bookings.viewTeam",
                "marketing.bookings.viewAll",
                "marketing.bookings.viewTelesalesHead",
                "marketing.bookings.view",
                "marketing.siteVisits.view",
            )),
        ) { openScreen(com.manjugroups.m_connect.ui.layoutmap.LayoutMapProjectsFragment()) }

        // Attendance Approvals tile removed — not needed in the app library.
        binding.itemHrAttendanceReview.visibility = View.GONE
        binding.dividerHrAttendanceReview.visibility = View.GONE

        // ── Task Manager ──────────────────────────────────────────────────
        // Web parity: the sidebar gates Task Manager on dailyTasks.view (a
        // self-service default — everyone has their own daily-task queue).
        bindIamEntry(
            row = binding.itemTaskManagerOpen,
            allowed = hasAny(listOf("dailyTasks.view", "dailyTasks.viewAll", "dailyTasks.create")),
        ) { openScreen(com.manjugroups.m_connect.ui.tasks.TaskManagerFragment()) }

        // ── Project ───────────────────────────────────────────────────────
        bindIamEntry(
            row = binding.itemProjectTasks,
            allowed = hasAny(listOf("tasks.view", "tasks.viewAll", "tasks.create")),
        ) { openScreen(TasksFragment()) }
        // Daily Log and Issues are PROJECT-module surfaces (web: tabs inside
        // the project detail, behind projects.view) — gating them on the
        // self-service tasks.view leaked the whole Project card to roles
        // like telecallers.
        bindIamEntry(
            row = binding.itemProjectDailyLog,
            allowed = session.hasPermission("projects.view"),
        ) { openScreen(com.manjugroups.m_connect.ui.projects.DailyLogFragment()) }
        bindIamEntry(
            row = binding.itemProjectIssues,
            allowed = session.hasPermission("projects.view"),
        ) { openScreen(com.manjugroups.m_connect.ui.issues.IssuesFragment()) }
        bindIamEntry(
            row = binding.itemProjectExpenses,
            allowed = hasAny(listOf(
                "projects.expenses.view",
                "projects.expenses.create",
                "projects.expenses.approve",
            )),
        ) { openScreen(ProjectExpensesFragment()) }

        // Settings → Profile. Every authenticated staff edits their own
        // profile; no IAM gate.
        binding.itemSettings.setOnClickListener { openScreen(ProfileFragment()) }

        // ── Land Procurement ──────────────────────────────────────────────
        bindIamEntry(
            row = binding.itemLandInspection,
            allowed = hasAny(listOf(
                "land.inspect",
                "land.inspection.view",
                "land.inspection.edit",
                "land.view",
            )),
        ) { openScreen(com.manjugroups.m_connect.ui.library.land.LandInspectionFragment()) }
        bindIamEntry(
            row = binding.itemLandQueries,
            // No dedicated `land.queries.*` permission key — gate on the
            // section's view permission. Queries are a sub-feature of
            // the inspection workflow.
            allowed = hasAny(listOf("land.view", "land.inspect", "land.inspection.view")),
        ) { openScreen(com.manjugroups.m_connect.ui.library.land.QueriesFragment()) }

        // ── Fleet Management ──────────────────────────────────────────────
        // Drivers (roster check, matching the web's /fleet/my-trips gate),
        // super-admins, and anyone granted marketing.fleet.myTrips.view.
        // marketing.siteVisits.view used to leak this card to every
        // marketing/telecaller role, hence the narrow gate.
        bindIamEntry(
            row = binding.itemFleetMyTrips,
            allowed = session.canViewFleetMyTrips(),
        ) {
            openScreen(MyTripsFragment())
        }
        // Cab requests: same gate as the web tab (create, approve or viewAll).
        bindIamEntry(
            row = binding.itemFleetCabRequests,
            allowed = hasAny(
                listOf(
                    "marketing.fleet.cabRequest.create",
                    "marketing.fleet.cabRequest.approve",
                    "marketing.fleet.cabRequest.viewAll",
                ),
            ),
        ) {
            openScreen(com.manjugroups.m_connect.ui.fleet.CabRequestsFragment.newInstance())
        }
        // Agency-only portal: external fleet agencies land on it directly and
        // never see this library (handled in MainActivity). Deliberately NOT
        // surfaced to staff, even fleet administrators — every screen inside
        // calls the travel-desk API, which authenticates agency session tokens
        // only. A staff token 401s there, and the 401 watchdog treats that as
        // an expired session and logs the user out. Opening it up needs those
        // routes to accept staff tokens with the fleet IAM permissions first.
        bindIamEntry(
            row = binding.itemFleetAdminFleet,
            allowed = false,
        ) {
            openScreen(com.manjugroups.m_connect.ui.library.AdminFleetContainerFragment())
        }

        // ── Post Sales ────────────────────────────────────────────────────
        bindIamEntry(
            row = binding.itemSalesCollections,
            allowed = session.hasPermission("postSales.collections.create"),
        ) { openScreen(CollectionsFragment()) }
        bindIamEntry(
            row = binding.itemSalesLoanDesk,
            allowed = session.hasPermission("postSales.loanDesk.manage"),
        ) { openScreen(LoanDeskFragment()) }

        // ── Accounts ───────────────────────────────────────────────────────
        // Accounts section — the collections verification / payment queue.
        // Shows for the Accounts-module "Requests" permission (accounts.requests.view)
        // OR the Post-Sales verify permission — but NEVER for telesales staff:
        // the web sidebar hard-hides the Accounts group for them even when an
        // IAM template accidentally grants the key.
        bindIamEntry(
            row = binding.itemAccountsPostSalesVerification,
            allowed = !isTelesalesRestricted &&
                hasAny(listOf("accounts.requests.view", "postSales.accounts.verify")),
        ) { openScreen(PostSalesVerificationFragment()) }

        // ── Front Desk ──────────────────────────────────────────────────────
        bindIamEntry(
            row = binding.itemFrontDeskQR,
            allowed = hasAny(
                listOf(
                    "frontdesk.view",
                    "frontdesk.checkin",
                    "frontdesk.invite",
                    "marketing.siteVisits.view",
                    "marketing.siteVisits.viewTeam",
                    "marketing.siteVisits.viewAll",
                    "marketing.siteVisits.scanConsulting",
                ),
            ),
        ) { checkCameraPermissionAndOpen() }
    }

    private fun setupFilterPills() {
        binding.pillAllApps.setOnClickListener { applyFilter(Filter.ALL) }
        binding.pillTaskManager.setOnClickListener { applyFilter(Filter.TASK_MANAGER) }
        binding.pillHr.setOnClickListener { applyFilter(Filter.HR) }
        binding.pillMarketing.setOnClickListener { applyFilter(Filter.MARKETING) }
        binding.pillProject.setOnClickListener { applyFilter(Filter.PROJECT) }
        binding.pillLand.setOnClickListener { applyFilter(Filter.LAND) }
        binding.pillFleet.setOnClickListener { applyFilter(Filter.FLEET) }
        binding.pillSales.setOnClickListener { applyFilter(Filter.SALES) }
        binding.pillAccounts.setOnClickListener { applyFilter(Filter.ACCOUNTS) }
        binding.pillFrontDesk.setOnClickListener { applyFilter(Filter.FRONT_DESK) }
        binding.pillSettings.setOnClickListener { applyFilter(Filter.SETTINGS) }
    }

    private fun applyFilter(filter: Filter) {
        currentFilter = filter
        // Section visibility is the AND of two predicates:
        //   1. the filter chip picks this section (or ALL is selected)
        //   2. the section has at least one tile the user can see
        // (2) is determined by walking the tile IDs in sectionTileMap;
        // applying it here means selecting a category never resurrects
        // a card that IAM has pruned to empty.
        fun show(card: View, allowedByFilter: Boolean, sectionFilter: Filter): Int {
            if (!allowedByFilter) return View.GONE
            val tileIds = sectionTileMap.firstOrNull { it.first == sectionFilter }?.third
                ?: return View.VISIBLE
            val anyVisible = tileIds.any { id ->
                binding.root.findViewById<View>(id)?.visibility == View.VISIBLE
            }
            return if (anyVisible) View.VISIBLE else View.GONE
        }
        binding.cardTaskManager.visibility = show(binding.cardTaskManager, filter == Filter.ALL || filter == Filter.TASK_MANAGER, Filter.TASK_MANAGER)
        binding.cardHr.visibility = show(binding.cardHr, filter == Filter.ALL || filter == Filter.HR, Filter.HR)
        binding.cardMarketing.visibility = show(binding.cardMarketing, filter == Filter.ALL || filter == Filter.MARKETING, Filter.MARKETING)
        binding.cardProject.visibility = show(binding.cardProject, filter == Filter.ALL || filter == Filter.PROJECT, Filter.PROJECT)
        binding.cardLand.visibility = show(binding.cardLand, filter == Filter.ALL || filter == Filter.LAND, Filter.LAND)
        binding.cardFleet.visibility = show(binding.cardFleet, filter == Filter.ALL || filter == Filter.FLEET, Filter.FLEET)
        binding.cardSales.visibility = show(binding.cardSales, filter == Filter.ALL || filter == Filter.SALES, Filter.SALES)
        binding.cardAccounts.visibility = show(binding.cardAccounts, filter == Filter.ALL || filter == Filter.ACCOUNTS, Filter.ACCOUNTS)
        binding.cardFrontDesk.visibility = show(binding.cardFrontDesk, filter == Filter.ALL || filter == Filter.FRONT_DESK, Filter.FRONT_DESK)
        binding.cardConfig.visibility = show(binding.cardConfig, filter == Filter.ALL || filter == Filter.SETTINGS, Filter.SETTINGS)

        styleTab(binding.pillAllAppsIcon, binding.pillAllAppsText, binding.pillAllAppsIndicator, filter == Filter.ALL)
        styleTab(
            binding.pillTaskManagerIcon, binding.pillTaskManagerText, binding.pillTaskManagerIndicator,
            filter == Filter.TASK_MANAGER,
        )
        styleTab(binding.pillHrIcon, binding.pillHrText, binding.pillHrIndicator, filter == Filter.HR)
        styleTab(binding.pillMarketingIcon, binding.pillMarketingText, binding.pillMarketingIndicator, filter == Filter.MARKETING)
        styleTab(binding.pillProjectIcon, binding.pillProjectText, binding.pillProjectIndicator, filter == Filter.PROJECT)
        styleTab(binding.pillLandIcon, binding.pillLandText, binding.pillLandIndicator, filter == Filter.LAND)
        styleTab(binding.pillFleetIcon, binding.pillFleetText, binding.pillFleetIndicator, filter == Filter.FLEET)
        styleTab(binding.pillSalesIcon, binding.pillSalesText, binding.pillSalesIndicator, filter == Filter.SALES)
        styleTab(binding.pillAccountsIcon, binding.pillAccountsText, binding.pillAccountsIndicator, filter == Filter.ACCOUNTS)
        styleTab(binding.pillFrontDeskIcon, binding.pillFrontDeskText, binding.pillFrontDeskIndicator, filter == Filter.FRONT_DESK)
        styleTab(binding.pillSettingsIcon, binding.pillSettingsText, binding.pillSettingsIndicator, filter == Filter.SETTINGS)
    }

    /**
     * Flips a pill between active and inactive look — matches the
     * reference design exactly:
     * - Active   = solid blue circle behind a white icon + blue label
     *              + small blue underline dash below.
     * - Inactive = bare grey icon (no circle, no border) + grey label
     *              + indicator hidden.
     */
    private fun styleTab(
        icon: android.widget.ImageView,
        label: TextView,
        indicator: View,
        active: Boolean,
        activeCircle: Int = R.drawable.bg_apps_pill_circle_active,
        activeColor: String = "#0B61CA",
        // Inactive icon tint — grey for every tab.
        inactiveIconColor: String = "#6A6D78",
    ) {
        if (active) {
            icon.setBackgroundResource(activeCircle)
            icon.imageTintList = android.content.res.ColorStateList.valueOf(
                Color.parseColor("#FFFFFF")
            )
            label.setTextColor(Color.parseColor(activeColor))
            indicator.visibility = View.VISIBLE
        } else {
            icon.setBackgroundResource(R.drawable.bg_apps_pill_circle_inactive)
            icon.imageTintList = android.content.res.ColorStateList.valueOf(
                Color.parseColor(inactiveIconColor)
            )
            label.setTextColor(Color.parseColor("#6A6D78"))
            indicator.visibility = View.GONE
        }
    }

    // ---------- CP Approvals row ----------

    private fun openCpApprovalQueue() {
        openScreen(CpApprovalQueueFragment.newInstance())
    }

    /**
     * Fills in the CP Approvals row's pending count, and reveals the row for a
     * user who has approvals waiting without holding the approve permission.
     *
     * The banner inside CP Visits shows on `count > 0 || isApprover`. Mirroring
     * that here matters: the queue endpoint resolves the approver server-side,
     * so a completion can be stamped to someone whose IAM template never granted
     * the right. Gating the row on the permission alone would strand them.
     *
     * Runs after the synchronous bind so first paint is never blocked on a
     * network call — an approver sees the row immediately, and the badge (or a
     * late reveal) lands when the count returns.
     */
    /** SV Approvals row: pending count, and reveal it when work is waiting. */
    private fun refreshSvApprovalsEntry() {
        if (_binding == null) return
        val session = SessionManager(requireContext())
        viewLifecycleOwner.lifecycleScope.launch {
            val count = runCatching {
                com.manjugroups.m_connect.ui.marketing.SvApprovalQueueFragment
                    .loadPending(com.manjugroups.m_connect.network.ApiService.create(), session).size
            }.getOrNull() ?: return@launch
            if (!isAdded || _binding == null) return@launch
            val badge = binding.tvMarketingSvApprovalsCount
            badge.text = count.toString()
            badge.visibility = if (count > 0) View.VISIBLE else View.GONE
            val row = binding.itemMarketingSvApprovals
            if (count > 0 && row.visibility != View.VISIBLE) {
                row.visibility = View.VISIBLE
                row.setOnClickListener {
                    openScreen(com.manjugroups.m_connect.ui.marketing.SvApprovalQueueFragment.newInstance())
                }
                pruneEmptySections()
                applyFilter(currentFilter)
            }
        }
    }

    private fun refreshCpApprovalsEntry() {
        if (_binding == null) return
        val session = SessionManager(requireContext())
        // The server refuses the queue without CP Approval access; don't ask.
        if (!CpApprovalQueueFragment.canViewQueue(session)) return
        viewLifecycleOwner.lifecycleScope.launch {
            val count = runCatching {
                geoApi.getPendingCpApprovals(session.bearerToken).items.size
            }.getOrNull() ?: return@launch   // leave the synchronous state alone on failure
            if (!isAdded || _binding == null) return@launch

            val badge = binding.tvMarketingCpApprovalsCount
            badge.text = count.toString()
            badge.visibility = if (count > 0) View.VISIBLE else View.GONE

            val row = binding.itemMarketingCpApprovals
            if (count > 0 && row.visibility != View.VISIBLE) {
                row.visibility = View.VISIBLE
                row.setOnClickListener { openCpApprovalQueue() }
                // The row appearing can un-hide the Marketing card and change
                // which dividers are dangling, so recompute both.
                pruneEmptySections()
                applyFilter(currentFilter)
            }
        }
    }

    private fun bindIamEntry(row: View, allowed: Boolean, onClick: () -> Unit) {
        if (allowed) {
            row.visibility = View.VISIBLE
            row.setOnClickListener { onClick() }
        } else {
            row.visibility = View.GONE
            row.setOnClickListener(null)
        }
    }

    // Map of section card → tile IDs inside it. When every tile in a
    // section is hidden by IAM (all GONE after setupClickActions), the
    // whole section card disappears too — otherwise the user would see
    // an empty card with just the section header. The matching filter
    // pill also hides so the user can't tap a category that has nothing
    // to show. Re-run on every setupClickActions / IAM bus update.
    private val sectionTileMap: List<Triple<Filter, View, List<Int>>> by lazy {
        listOf(
            Triple(
                Filter.TASK_MANAGER, binding.cardTaskManager,
                listOf(R.id.itemTaskManagerOpen),
            ),
            Triple(
                Filter.HR, binding.cardHr,
                listOf(
                    R.id.itemHrAttendance,
                    R.id.itemHrFines,
                    R.id.itemHrLeave,
                    R.id.itemHrPermissions,
                    R.id.itemHrLoans,
                    R.id.itemHrSecurity,
                    R.id.itemHrLensEnrollment,
                ),
            ),
            Triple(
                Filter.MARKETING, binding.cardMarketing,
                listOf(
                    R.id.itemMarketingCpVisits,
                    R.id.itemMarketingCpApprovals,
                    R.id.itemMarketingSvApprovals,
                    R.id.itemMarketingSiteVisits,
                    R.id.itemMarketingSvAnalysis,
                    R.id.itemMarketingMyLeads,
                    R.id.itemMarketingDialer,
                    R.id.itemMarketingMyWork,
                    R.id.itemMarketingInventory,
                    R.id.itemMarketingNewBooking,
                    R.id.itemMarketingLayoutMaps,
                ),
            ),
            Triple(
                Filter.PROJECT, binding.cardProject,
                listOf(
                    R.id.itemProjectTasks, R.id.itemProjectDailyLog,
                    R.id.itemProjectIssues, R.id.itemProjectExpenses,
                ),
            ),
            Triple(
                Filter.LAND, binding.cardLand,
                listOf(R.id.itemLandInspection, R.id.itemLandQueries),
            ),
            Triple(
                Filter.FLEET, binding.cardFleet,
                listOf(R.id.itemFleetMyTrips, R.id.itemFleetCabRequests, R.id.itemFleetAdminFleet),
            ),
            Triple(
                Filter.SALES, binding.cardSales,
                listOf(R.id.itemSalesCollections, R.id.itemSalesLoanDesk),
            ),
            Triple(
                Filter.ACCOUNTS, binding.cardAccounts,
                listOf(R.id.itemAccountsPostSalesVerification),
            ),
            Triple(
                Filter.FRONT_DESK, binding.cardFrontDesk,
                listOf(R.id.itemFrontDeskQR),
            ),
            // Settings card: itemSettings is never IAM-gated (every
            // staff can edit their own profile), so this section is
            // effectively always non-empty. Listed for completeness.
            Triple(
                Filter.SETTINGS, binding.cardConfig,
                listOf(R.id.itemSettings),
            ),
        )
    }

    private fun pruneEmptySections() {
        if (_binding == null) return
        val filterHasVisibleCard = mutableMapOf<Filter, Boolean>()
        for ((filter, card, tileIds) in sectionTileMap) {
            val anyVisible = tileIds.any { id ->
                binding.root.findViewById<View>(id)?.visibility == View.VISIBLE
            }
            card.visibility = if (anyVisible) View.VISIBLE else View.GONE
            if (anyVisible) {
                filterHasVisibleCard[filter] = true
            }

            // When IAM hides some tiles inside a visible card, the static
            // `<View>` dividers between rows can be left dangling (no row
            // above or no row below), or doubled-up when an interior row
            // collapses — e.g. with Loans hidden, the divider above Loans
            // AND `dividerHrAttendanceReview` end up between Permissions
            // and Approvals. Re-run a sweep that keeps exactly one
            // divider between each pair of visible rows.
            if (anyVisible) {
                val firstVisibleTile = tileIds
                    .mapNotNull { binding.root.findViewById<View>(it) }
                    .firstOrNull { it.visibility == View.VISIBLE }
                    ?: tileIds.firstNotNullOfOrNull { binding.root.findViewById<View>(it) }
                (firstVisibleTile?.parent as? ViewGroup)?.let { pruneDanglingDividers(it) }
            }
        }

        for (filter in Filter.values()) {
            val pillRoot = pillRootFor(filter)
            if (pillRoot != null) {
                val isVisible = filterHasVisibleCard[filter] == true
                pillRoot.visibility = if (isVisible) View.VISIBLE else View.GONE
            }
        }

        // Once some section pills are hidden by IAM, the static 1dp separators
        // between them double up (two hidden pills leave two adjacent dividers)
        // or dangle at the strip's edge. Reuse the same one-divider-per-gap
        // sweep as the tile rows — pills are LinearLayouts, separators are
        // plain Views, so it applies unchanged.
        pruneDanglingDividers(binding.libraryPillStrip)
    }

    /**
     * Walks a tile container in order and enforces: at most one divider
     * sits between any two visible rows, and no divider hangs at the top
     * or bottom of the run. Identifies rows as `LinearLayout` children
     * (the tile rows are LinearLayouts; the dividers are plain `View`s).
     */
    private fun pruneDanglingDividers(container: ViewGroup) {
        var lastShownDivider: View? = null
        // pendingGap = a visible row has been seen; the next divider is
        // eligible. dividerInGap = a divider has already been placed in
        // the current gap, so any further divider before the next visible
        // row should be hidden.
        var pendingGap = false
        var dividerInGap = false
        for (i in 0 until container.childCount) {
            val child = container.getChildAt(i)
            if (child is android.widget.LinearLayout) {
                // It's a tile row. A visible row opens a new gap; a GONE
                // row collapses to 0 height and doesn't change state.
                if (child.visibility == View.VISIBLE) {
                    pendingGap = true
                    dividerInGap = false
                }
            } else {
                // Plain View → treat as a divider.
                if (pendingGap && !dividerInGap) {
                    child.visibility = View.VISIBLE
                    lastShownDivider = child
                    dividerInGap = true
                } else {
                    child.visibility = View.GONE
                }
            }
        }
        // If a divider was placed but no visible row followed it before
        // we hit the end (trailing divider), hide it too.
        if (dividerInGap) lastShownDivider?.visibility = View.GONE
    }

    /**
     * Resolve the clickable wrapper for a given filter's pill. The
     * pills sit in a horizontal strip; each one has a known root view
     * (e.g. `pillHr` for the HR section's pill). Returns null for
     * Filter.ALL (which is never hidden — it remains a way back to the
     * unfiltered view if some sections are visible, or it's the only
     * pill visible when everything else is gone, but tapping it just
     * shows whatever cards remain).
     */
    private fun pillRootFor(filter: Filter): View? = when (filter) {
        Filter.ALL -> null
        Filter.TASK_MANAGER -> binding.pillTaskManager
        Filter.HR -> binding.pillHr
        Filter.MARKETING -> binding.pillMarketing
        Filter.PROJECT -> binding.pillProject
        Filter.LAND -> binding.pillLand
        Filter.FLEET -> binding.pillFleet
        Filter.SALES -> binding.pillSales
        Filter.ACCOUNTS -> binding.pillAccounts
        Filter.FRONT_DESK -> binding.pillFrontDesk
        Filter.SETTINGS -> binding.pillSettings
    }

    private fun openScreen(fragment: Fragment) {
        parentFragmentManager.pushDetail(fragment)
    }

    private fun comingSoon(feature: String) {
        parentFragmentManager.pushDetail(PlaceholderFragment.newInstance("$feature - Coming Soon"))
    }

    override fun onResume() {
        super.onResume()
        // Pre-warmed root tabs can reach RESUMED while hidden. They must not
        // repaint the visible tab's system chrome.
        if (!isHidden) applyLibraryChrome()
        if (_binding != null) {
            binding.sectionsContainer.post { playLibraryEntryAnimation() }
        }
        // Pull the freshest permissions whenever the user opens the
        // Apps tab — covers the case where MainActivity's foreground
        // resume already fired (and was throttled) but the user has
        // been mid-session and now wants to see something newly
        // granted. The bus's own throttle prevents back-to-back
        // fetches; the SharedFlow subscriber set up in onViewCreated
        // re-binds tiles automatically when the fetch returns a
        // changed permission set.
        if (_binding == null) return
        refreshCpApprovalsEntry()
        refreshSvApprovalsEntry()
        val session = SessionManager(requireContext())
        viewLifecycleOwner.lifecycleScope.launch {
            IamUpdateBus.refresh(session)
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
