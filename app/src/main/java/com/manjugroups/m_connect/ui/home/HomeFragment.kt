package com.manjugroups.m_connect.ui.home

import com.manjugroups.m_connect.ui.common.toastSafe

import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.manjugroups.m_connect.ui.common.AppToast as Toast
import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.fragment.app.setFragmentResultListener
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import coil.load
import coil.transform.CircleCropTransformation
import com.manjugroups.m_connect.R
import com.manjugroups.m_connect.auth.SessionManager
import com.manjugroups.m_connect.databinding.FragmentHomeBinding
import com.manjugroups.m_connect.network.ApiService
import com.manjugroups.m_connect.network.AssignedPlace
import com.manjugroups.m_connect.network.StorageUploader
import com.manjugroups.m_connect.network.TodayVisit
import com.manjugroups.m_connect.ui.notifications.NotificationsFragment
import com.manjugroups.m_connect.ui.common.ProfilePhotos
import com.manjugroups.m_connect.ui.common.LocalCache
import com.manjugroups.m_connect.ui.common.SkeletonLoader
import com.manjugroups.m_connect.ui.common.SkeletonUtils
import com.manjugroups.m_connect.ui.common.VisitRefreshSignal
import com.manjugroups.m_connect.ui.common.applySmoothTransitions
import com.manjugroups.m_connect.ui.common.pushDetail
import com.manjugroups.m_connect.ui.common.applyShrinkableBlueHeaderBackground
import com.manjugroups.m_connect.ui.common.dismissRefresh
import com.manjugroups.m_connect.ui.common.setBottomCornerRadius
import com.manjugroups.m_connect.ui.common.setupPullToRefresh
import com.manjugroups.m_connect.ui.profile.ProfileFragment
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import com.manjugroups.m_connect.ui.common.showOnce
import com.manjugroups.m_connect.ui.common.commitOnce

class HomeFragment : Fragment() {

    private var _binding: FragmentHomeBinding? = null
    private val binding get() = _binding!!
    private val viewModel: HomeViewModel by viewModels()
    private lateinit var session: SessionManager
    private val api = ApiService.create()
    private val geoApi = com.manjugroups.m_connect.network.GeoTrackApi.create()
    // VP / Management dashboard (replaces Today's Trip for vpDashboard.view holders).
    private var vpDashboardData: com.manjugroups.m_connect.network.MobileDashboardResponse? = null
    private var vpDashboardLoading = false
    private var lastDashSignature: String? = null
    // Dashboard date filter: null = today. Every tile re-fetches for this day.
    private var vpSelectedDate: String? = null

    private companion object {
        const val DASH_DATE_RESULT_KEY = "home_dash_date_result"
        // Today's Trip infinite-scroll window: first page size + how many rows'
        // worth of scroll from the bottom triggers the next page.
        const val HOME_TRIP_PAGE = 15
        const val HOME_TRIP_NEAR_END_ROWS = 4
    }
    private val visitEmptySubtitle =
        "It looks like you don’t have any meetings scheduled at the moment. " +
            "This space will be updated as new meetings are added!"

    private var pendingEntryAnimation = true

    // True once today's visits have resolved at least once. Gates the
    // visit skeleton so a refresh / attendance update never blanks the
    // trip card back to a skeleton or the empty state.
    private var homeVisitsResolved = false
    // True once Home has painted real content at least once; gates the
    // full-screen skeleton so later refreshes don't re-cover the Overview tabs.
    private var hasRenderedHomeOnce = false
    // True once a real visits load cycle has begun (isVisitsLoading flipped
    // true). The flow starts at `false`, so without this guard the
    // collector's "load finished" branch fires on that initial replayed
    // false and renders the empty card before any load even starts — the
    // empty-flash-before-data the user kept seeing.
    private var homeLoadStarted = false
    // Deferred visit skeleton — only paints if the load is still running
    // after the grace period, so fast/cached loads never flash it.
    private var pendingVisitSkeleton: Runnable? = null
    private val visitSkeletonDelayMs = 200L
    // Visits whose SV outcome was just saved. Their card shows a skeleton until
    // the reloaded list lands, instead of the old status.
    private val refreshingVisitIds = mutableSetOf<String>()

    private var tooltipAnimator: android.animation.Animator? = null
    private var handleAnimator: android.animation.Animator? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: android.os.Bundle?
    ): View {
        _binding = FragmentHomeBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: android.os.Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        session = SessionManager(requireContext())
        wireClockInForTripAutoStart()
        // Pinned Lens face-enrollment task (hidden until the server asks for it).
        com.manjugroups.m_connect.ui.lens.LensEnrollTaskCard.attach(this, binding.lensEnrollTaskSlot)

        binding.homeHeader.setup(this, refreshProfile = false, onDesignationChanged = {
            setupRoleAdaptiveView()
            (viewModel.uiState.value as? HomeUiState.Loaded)?.let { state ->
                renderVisitCard(state)
            }
        })
        setupPullToRefresh()
        if (session.canViewVpDashboard()) {
            binding.btnDashDateFilter.setOnClickListener { showDashDatePicker() }
            parentFragmentManager.setFragmentResultListener(
                DASH_DATE_RESULT_KEY, viewLifecycleOwner
            ) { _, bundle ->
                val picked = bundle.getString(
                    com.manjugroups.m_connect.ui.hr.CalendarRangePickerSheet.KEY_FROM
                ).orEmpty()
                if (picked.isBlank()) return@setFragmentResultListener
                vpSelectedDate = if (picked == indiaToday()) null else picked
                // Counts for another day may coincidentally match — clear the
                // cached signature so the header swap is never skipped.
                lastDashSignature = null
                applyDashHeader()
                loadVpDashboard(force = true)
            }
            loadVpDashboard()
        }
        setupHomeScrollAnimation()
        armHomeSettle()
        collectState()
        collectEvents()
        observeIamUpdates()
        observeSavedOutcomes()
        // onResume owns the initial reads too; launching here duplicated the startup batch.
        startBannerAnimation()

        setupRoleAdaptiveView()
        setupMarketingOverview()
        setupDriverTabs()
        // Fleet dispatch is loaded onResume alongside the normal home data.
        // Overview (dashboard) vs Today's Trip from the start, so a normal user
        // never flashes the dashboard before data loads.
        applyDashboardVisibility()

        setFragmentResultListener(DriverStartTripBottomSheet.RESULT_KEY) { _, bundle ->
            val success = bundle.getBoolean("success")
            if (success) {
                val visitId = bundle.getString("visitId").orEmpty()
                viewModel.loadHomeData(session.bearerToken, requireContext().applicationContext)
                val state = viewModel.uiState.value
                if (state is HomeUiState.Loaded) {
                    state.todayVisits.firstOrNull { it.id == visitId }?.let { visit ->
                        val startedVisit = visit.copy(status = "in-progress")
                        openTripNavigationForVisit(startedVisit)
                    }
                }
            }
        }

        // When the CP/SV outcome sheet (opened straight from the home
        // card) saves an outcome, refresh today's trips so the card flips
        // to its Completed state without the user re-entering the screen.
        setFragmentResultListener(CompleteCpVisitBottomSheet.RESULT_KEY) { _, bundle ->
            viewModel.loadHomeData(session.bearerToken, requireContext().applicationContext)
            CpRevisitConfirmation.fromResult(bundle)?.let { revisit ->
                CpRevisitConfirmation.show(this@HomeFragment, revisit) {}
            }
        }
        // The edge-drag QR panel opens the Front-Desk check-in scanner —
        // only wire it for staff who hold a frontdesk permission (web
        // parity: /frontdesk is gated the same way). Everyone else keeps
        // an artifact-free home edge.
        if (listOf(
                "frontdesk.view",
                "frontdesk.checkin",
                "frontdesk.invite",
                "marketing.siteVisits.view",
                "marketing.siteVisits.viewTeam",
                "marketing.siteVisits.viewAll",
                "marketing.siteVisits.scanConsulting",
            )
                .any { session.hasPermission(it) }
        ) {
            setupEdgeDragQr()
        } else {
            // No frontdesk access — hide the edge-QR handle/panel so it isn't a
            // dead, non-functional tab on the home edge (it had no touch
            // listener, so tapping it did nothing).
            binding.edgeDragHandle.visibility = View.GONE
            binding.edgeQrPanel.visibility = View.GONE
        }
    }

    /**
     * Belt-and-suspenders for the "banner stuck at the top" race: on some
     * devices the header/content measure in an order that leaves
     * homeHeaderSpacer at 0 (so the Overview/Trip drawer sits OVER the blue
     * banner) or leaves an early scroll offset. On every layout pass for the
     * first ~1.2s after the view is created, force the rest state — spacer =
     * header height, scrollY 0, translations cleared — then stop so normal
     * scrolling / the two-stage dashboard scroll aren't fought.
     */
    /** Force the Home to its rest state: header spacer = header height (so the
     *  drawer sits BELOW the blue banner, not over it), scroll at 0, and the
     *  two-stage translations cleared. Called directly (resume) and from the
     *  layout-pass settler below. */
    private fun settleHomeToRest() {
        val b = _binding ?: return
        val h = b.homeHeader.height
        // Sync the spacer to the header height. Force it even when layoutParams
        // already equals h — the VIEW can be laid out at a stale (smaller)
        // height while layoutParams reads the right value, which left the drawer
        // covering the banner. Re-request layout on the container so the scroll
        // view actually re-measures the spacer.
        if (h > 0 && (b.homeHeaderSpacer.layoutParams.height != h || b.homeHeaderSpacer.height != h)) {
            b.homeHeaderSpacer.layoutParams =
                b.homeHeaderSpacer.layoutParams.apply { height = h }
            b.homeHeaderSpacer.requestLayout()
            b.homeScrollContent.requestLayout()
        }
        if (b.homeContent.scrollY != 0) b.homeContent.scrollTo(0, 0)
        if (b.whiteContentArea.translationY != 0f) b.whiteContentArea.translationY = 0f
        // Clear any leftover two-stage card translation (Overview or Trip) so the
        // section sits at its natural rest position under the header.
        b.root.findViewById<View>(R.id.overviewCardsArea)?.translationY = 0f
        b.root.findViewById<View>(R.id.tripCardsArea)?.translationY = 0f
    }

    // While elapsedRealtime() is below this, keep forcing the rest state. It
    // covers the async loadHomeData → render → applyDashboardVisibility
    // re-layout that lands AFTER a short one-shot window and would otherwise
    // leave the Overview/Trip drawer stuck over the banner (esp. on resume from
    // Notifications). collectState() also re-settles on Loaded while armed.
    private var homeSettleDeadline = 0L

    private fun armHomeSettle(durationMs: Long = 3000L) {
        homeSettleDeadline = android.os.SystemClock.elapsedRealtime() + durationMs
        settleHomeToRest()
        val b = _binding ?: return
        b.root.post { settleHomeToRest() }
        val observer = b.homeContent.viewTreeObserver
        val listener = android.view.ViewTreeObserver.OnGlobalLayoutListener {
            if (android.os.SystemClock.elapsedRealtime() <= homeSettleDeadline) settleHomeToRest()
        }
        observer.addOnGlobalLayoutListener(listener)
        b.homeContent.postDelayed({
            _binding?.homeContent?.viewTreeObserver?.removeOnGlobalLayoutListener(listener)
        }, durationMs)
    }

    private fun setupPullToRefresh() {
        // Fire the same loads the screen does on first open so a pull
        // refreshes attendance, today's visits and notifications in
        // one gesture. The spinner is dismissed in collectState() when
        // the next "loaded" state lands.
        binding.homeRefresh.setupPullToRefresh {
            // Recover the rest state on every pull. The banner can get wedged
            // under the white drawer (spacer laid out at ~0 while scrollY is
            // already 0, so there's no scroll room to reveal it) and the user
            // reported refresh couldn't fix it — because refresh only reloaded
            // data. Reset the one-shot, snap to top, and re-arm the settler so
            // the reloaded content re-pins to rest too.
            homeRestInitialized = false
            _binding?.homeContent?.scrollTo(0, 0)
            armHomeSettle()
            // Dashboard users see the KPI overview, so a pull must refresh THAT
            // (a single fast call) and the spinner is dismissed the moment it
            // lands — instead of spinning for the slow visits/attendance chain
            // they never even see.
            if (session.canViewVpDashboard()) loadVpDashboard(force = true)
            viewModel.loadHomeData(session.bearerToken, requireContext().applicationContext)
            loadUnreadNotifications()
            // Safety net: the spinner is normally dismissed when the next
            // "Loaded" state lands, but a refresh that produces IDENTICAL data
            // may not re-emit (StateFlow de-dups) and a stalled/slow request
            // could otherwise spin forever. Force-dismiss after a hard cap —
            // kept short so the loader never appears to "load too much".
            binding.homeRefresh.postDelayed({ _binding?.homeRefresh?.dismissRefresh() }, 3500)
        }
        // setupPullToRefresh() installs a generic inset listener that anchors
        // the spinner near the top — on the full-bleed Home header that lands
        // it OVER the blue banner. syncSpacer owns the Home spinner position
        // (just below the banner), so remove the generic one to stop the two
        // fighting (the cause of the spinner sometimes appearing mid-screen).
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(binding.homeRefresh, null)
    }

    /**
     * Collapsing-header effect — same pattern as App Library / Attendance:
     *  - the "Plan, Visit & Achieve" banner (cardWorkSummary) fades and
     *    its layout height shrinks to 0 so the header collapses to just
     *    the profile row (avatar + name + bell) when scrolled.
     *  - the profile row stays at full opacity and full Y position so it
     *    never crosses into the status bar.
     * Effect saturates within ~140dp of scroll.
     */
    // The Overview drawer's rounded-top background; its corner radius is
    // animated 24dp → 0dp as the drawer reaches the scroll limit so it sits
    // flush under the blue profile row, then re-rounds on scroll-back.
    private var drawerBg: android.graphics.drawable.GradientDrawable? = null
    private var drawerMaxRadiusPx = 0f
    // One-shot: force the scroll to its rest state after the header/content
    // first measure, so an early focus-driven auto-scroll can't leave the
    // Overview drawer wedged over the banner (the "stuck banner" bug).
    private var homeRestInitialized = false

    /**
     * "Panel slides up over fixed header" scroll effect.
     * Home's blue header (with profile row + banner) stays anchored at
     * full size and full opacity; the SwipeRefresh panel translates up
     * over it as the user scrolls, eventually fully overlaying the
     * blue. Header's bottom corners straighten 24dp → 0dp in step with
     * the slide.
     */
    private fun setupHomeScrollAnimation() {
        val density = binding.root.resources.displayMetrics.density
        val maxCornerRadiusPx = 24f * density
        val headerBg = binding.homeHeader.getHeaderBinding().homeHeaderContainer
            .applyShrinkableBlueHeaderBackground()
        headerBg.setBottomCornerRadius(maxCornerRadiusPx)

        // The white card with rounded TOP corners is the
        // `whiteContentArea` — which lives INSIDE the NestedScrollView,
        // so it scrolls up at exactly 1× rate as the user scrolls (no
        // parallax, no shrinking — single scroll source). The panel
        // (SwipeRefreshLayout) itself is transparent.
        //
        // The ancestors all set clipChildren=false in XML so the
        // rounded top edge can draw OUTSIDE the panel's bounds, into
        // the blue header's area — that's how the white visually
        // "overlays" the blue as it scrolls up.
        val whiteCardBg = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            // Light grey (page-bg tone) so the pure-white trip cards
            // inside read as floating on a softer surface, matching the
            // reference design.
            setColor(android.graphics.Color.parseColor("#F1F3F8"))
            cornerRadii = floatArrayOf(
                maxCornerRadiusPx, maxCornerRadiusPx, // top-left
                maxCornerRadiusPx, maxCornerRadiusPx, // top-right
                0f, 0f,                                // bottom-right
                0f, 0f,                                // bottom-left
            )
        }
        binding.whiteContentArea.background = whiteCardBg
        drawerBg = whiteCardBg
        drawerMaxRadiusPx = maxCornerRadiusPx

        // Touch routing: the header is pinned behind the full-height scroll
        // panel. Route touches above the visible-header line to the header (so
        // its buttons work) and the rest to the scroll panel (so the tabs stay
        // tappable and scrollable once the content covers the header).
        binding.homeStickyColumn.headerView = binding.homeHeader
        binding.homeStickyColumn.scrollContainer = binding.homeRefresh
        binding.homeStickyColumn.coverLineProvider = {
            val b = _binding
            if (b == null) 0 else (b.homeHeader.height - b.homeContent.scrollY).coerceAtLeast(0)
        }
        // Keep the transparent spacer exactly the header's height so the white
        // Overview panel sits just below the pinned header at rest.
        val syncSpacer = {
            val b = _binding
            if (b != null) {
                val h = b.homeHeader.height
                if (h > 0) {
                    // Self-heal the spacer on EVERY layout pass (this runs from
                    // the header/content/whiteArea layout listeners), not just
                    // when layoutParams differ. The spacer VIEW can be laid out
                    // at a stale ~0 height while its layoutParams already read
                    // the header height — that mismatch is what wedges the white
                    // drawer over the banner at rest. Force both to h and
                    // re-measure the scroll content so the fix actually takes.
                    if (b.homeHeaderSpacer.layoutParams.height != h ||
                        b.homeHeaderSpacer.height != h
                    ) {
                        b.homeHeaderSpacer.layoutParams =
                            b.homeHeaderSpacer.layoutParams.apply { height = h }
                        b.homeHeaderSpacer.requestLayout()
                        b.homeScrollContent.requestLayout()
                    }
                    // homeRefresh is full-height, so the default pull spinner
                    // starts at the very top and sweeps DOWN over the blue
                    // banner. Anchor it to emerge from just BELOW the banner
                    // instead: it appears at the banner's bottom edge and pulls
                    // a little further into the white area — never crossing the
                    // banner.
                    val d = resources.displayMetrics.density
                    b.homeRefresh.setProgressViewOffset(false, (h - 8 * d).toInt(), (h + 32 * d).toInt())
                    // Scroll limit: lift the drawer just enough to cover the
                    // BANNER and sit flush under the profile row (avatar/name/
                    // bell) — NOT past it. So the range = bannerHeight + the
                    // 12dp drawer margin = (headerHeight + 12) − profileRowBottom.
                    // The NestedScroll's paddingBottom(120dp) already adds range.
                    val vp = b.homeContent.height
                    val profileBottom = runCatching {
                        b.homeHeader.getHeaderBinding().homeProfileRow.bottom
                    }.getOrDefault(0)
                    if (vp > 0 && profileBottom > 0) {
                        val sLimit = h + (12 * d).toInt() - profileBottom
                        // Both the dashboard Overview AND a normal user's Today's
                        // Trip use the same two-stage scroll: the drawer lifts to
                        // cover the banner (stage 1), then its sticky header pins
                        // under the profile row and only the CARD area scrolls
                        // under it (stage 2). Pick whichever section is live.
                        val dashboard = session.canViewVpDashboard()
                        val stickyHeaderId = if (dashboard) 0 else R.id.tripHeader
                        val cardsAreaId = if (dashboard) R.id.overviewCardsArea else R.id.tripCardsArea
                        // overflow = how far the cards extend past the pinned
                        // header's bottom (space between it and the nav bar). If
                        // they fit, overflow is 0 and the scroll stops at sLimit —
                        // so the drawer NEVER rises above the profile/notify row.
                        val headerH = b.root.findViewById<View>(stickyHeaderId)?.height ?: 0
                        val cardsH = b.root.findViewById<View>(cardsAreaId)?.height ?: 0
                        val navHeight = (110 * d).toInt()
                        val availableCards = vp - navHeight - profileBottom - headerH
                        val overflow = (cardsH - availableCards).coerceAtLeast(0)
                        b.homeContent.maxScrollY = sLimit + overflow
                        // Give the scroll view enough range to actually reach the
                        // limit. Dashboard always reserves it; a normal user only
                        // needs it when the trip list overflows the fold — a short
                        // list keeps its natural height (no empty gap, no forced
                        // banner-lift).
                        val target = when {
                            overflow > 0 -> (vp + sLimit + overflow).coerceAtLeast(0)
                            else -> 0
                        }
                        if (b.homeScrollContent.minimumHeight != target) {
                            b.homeScrollContent.minimumHeight = target
                        }
                        // Establish the rest state ONCE, now that measurement is
                        // valid: undo any early auto-scroll (focus-driven) and
                        // clear the two-stage translations so the banner shows.
                        // One-shot — syncSpacer also fires on tab toggle/relayout,
                        // and yanking scrollTo(0,0) there would break sticky-tabs.
                        if (!homeRestInitialized) {
                            homeRestInitialized = true
                            b.homeContent.scrollTo(0, 0)
                            b.whiteContentArea.translationY = 0f
                            b.root.findViewById<View>(R.id.overviewCardsArea)?.translationY = 0f
                            b.root.findViewById<View>(R.id.overviewHeader)?.translationY = 0f
                            b.root.findViewById<View>(R.id.overviewHeader)?.translationZ = 0f
                            b.root.findViewById<View>(R.id.tripCardsArea)?.translationY = 0f
                            b.root.findViewById<View>(R.id.tripHeader)?.translationZ = 0f
                        }
                    }
                }
            }
        }
        binding.homeHeader.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> syncSpacer() }
        binding.homeContent.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> syncSpacer() }
        // The grid's height changes when the Marketing/HR tab toggles, so recompute
        // the scroll range then too.
        binding.whiteContentArea.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> syncSpacer() }
        binding.homeHeader.post { syncSpacer() }

        binding.homeContent.setOnScrollChangeListener(androidx.core.widget.NestedScrollView.OnScrollChangeListener { _, _, scrollY, _, oldScrollY ->
            val dy = scrollY - oldScrollY
            if (dy > 10) {
                (activity as? com.manjugroups.m_connect.MainActivity)?.setBottomNavScrollState(false)
            } else if (scrollY <= 10) {
                (activity as? com.manjugroups.m_connect.MainActivity)?.setBottomNavScrollState(true)
            }
            // Straighten the drawer's top corners as it nears the scroll limit
            // (so it sits flush under the blue profile row), then re-round the
            // moment it scrolls back down.
            val b = _binding
            val bg = drawerBg
            if (b != null && bg != null) {
                val den = resources.displayMetrics.density
                val profileBottom = runCatching {
                    b.homeHeader.getHeaderBinding().homeProfileRow.bottom
                }.getOrDefault(0)
                if (profileBottom > 0) {
                    val sLimit = b.homeHeader.height + 12f * den - profileBottom
                    val fade = 36f * den // straighten over the last 36dp of travel
                    val frac = ((sLimit - scrollY) / fade).coerceIn(0f, 1f) // 1 far → 0 at limit
                    val r = drawerMaxRadiusPx * frac
                    bg.cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)

                    // Two-stage scroll: once past the limit, pin the drawer top +
                    // sticky header at the profile row and let the cards scroll
                    // UNDER them, so cards hidden behind the bottom nav stay
                    // reachable AND the profile/notify header is never covered.
                    // Applies to the dashboard Overview and the normal Today's Trip
                    // list alike (whichever section is live).
                    run {
                        val dashboard = session.canViewVpDashboard()
                        val cardsArea = b.root.findViewById<View>(
                            if (dashboard) R.id.overviewCardsArea else R.id.tripCardsArea
                        )
                        val stickyHeader = b.root.findViewById<View>(
                            if (dashboard) 0 else R.id.tripHeader
                        )
                        val overshoot = (scrollY - sLimit).coerceAtLeast(0f)
                        b.whiteContentArea.translationY = overshoot
                        cardsArea?.translationY = -overshoot
                        if (dashboard) {
                            b.root.findViewById<View>(R.id.overviewHeader)?.translationY = -overshoot
                        }
                        stickyHeader?.translationZ = if (overshoot > 0f) 20f * den else 0f
                        b.whiteContentArea.clipChildren = overshoot > 0f
                    }
                }
            }
            // Self-heal: any time the scroll reaches the very top, force the
            // rest state. If the drawer was wedged over the banner (stale spacer
            // / leftover translation), scrolling back up — or the refresh snap —
            // always restores it. settleHomeToRest is a cheap no-op when already
            // correct (it only re-lays out when the spacer height is wrong).
            if (scrollY <= 0) settleHomeToRest()

            // Infinite-scroll: grow the Today's Trip window as the user nears
            // the bottom (integrated here instead of the pager's own listener,
            // which would clobber this scroll-animation listener).
            maybeExtendTripWindow(scrollY)
        })
    }

    private fun startBannerAnimation() {
        val image = binding.homeHeader.getHeaderBinding().ivBannerAnimation
        if (!image.isShown) return
        val anim = image.drawable as? android.graphics.drawable.AnimationDrawable
        anim?.isOneShot = true
        anim?.start()
    }

    private fun stopDecorativeAnimations() {
        _binding?.homeHeader?.let { header ->
            header.stopFloatingAnimation()
            (header.getHeaderBinding().ivBannerAnimation.drawable as? android.graphics.drawable.AnimationDrawable)?.stop()
        }
        stopFloatingAnimations()
    }

    override fun onPause() {
        stopDecorativeAnimations()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        loadFleetDispatch()
        com.manjugroups.m_connect.ui.lens.LensEnrollTaskCard.refresh(this)
        // Clear any pull-refresh spinner left spinning from before (e.g. the
        // user opened Notifications mid-refresh and came back to a stuck loader).
        _binding?.homeRefresh?.dismissRefresh()
        // Returning from a pushed screen (Notifications, Task Manager, …) KEEPS
        // this fragment's view, so onViewCreated's rest-settler never re-runs —
        // and the content came back scrolled up with the banner covered (spacer
        // reset to 0). A layout pass may not fire on resume, so settle DIRECTLY
        // now, again on the next frame, and once more after a beat (covers the
        // case where the header re-measures late).
        armHomeSettle()
        // Restore the tab bar unless the edge-QR panel or its onboarding
        // tooltip is ACTIVELY on screen. The old `hasSeenEdgeQrTooltip && …`
        // gate hid the nav FOREVER for any user who never sees that tooltip —
        // e.g. anyone without frontdesk permissions, where the edge-QR flow
        // never runs — so their bottom navigation disappeared entirely.
        val edgeQrActive = _binding != null && (
            binding.edgeQrPanel.visibility == android.view.View.VISIBLE ||
                binding.edgeQrTooltip.visibility == android.view.View.VISIBLE ||
                binding.edgeQrTourDimBg.visibility == android.view.View.VISIBLE
            )
        // Only assert the activity chrome while Home is actually the visible
        // screen. A hidden Home still resumes when a detail (e.g. the trip
        // navigation) sits on top of it after an activity recreation — asserting
        // HOME chrome then would fight the detail and leave the nav/status-bar in
        // an inconsistent state. When Home is hidden, MainActivity's
        // back-stack-derived sync owns the chrome.
        if (!isHidden) {
            (activity as? com.manjugroups.m_connect.MainActivity)?.setTabBarVisible(!edgeQrActive)
            // Home = full-bleed blue status bar with LIGHT (white) icons. Apply
            // it now AND re-post it, so a screen we just returned from (e.g. the
            // white Notifications header) can't win the race and leave a white
            // status-bar strip with dark icons over the blue header.
            applyHomeTopBar()
            _binding?.root?.post { if (isResumed && !isHidden) applyHomeTopBar() }
        }
        loadUnreadNotifications()
        // Refresh attendance and visits — covers biometric punches and returning from trips.
        viewModel.loadHomeData(session.bearerToken, requireContext().applicationContext)
        // Pull the staff record so a profile photo updated from web/iOS
        // appears here too. ProfilePhotos.resolve rebuilds the serve URL
        // from the current BASE_URL on every render, so cached photos
        // never stick to an old domain.
        binding.homeHeader.setup(this, onDesignationChanged = {
            setupRoleAdaptiveView()
            (viewModel.uiState.value as? HomeUiState.Loaded)?.let { state ->
                renderVisitCard(state)
            }
        })
        // Replay the stagger when returning to the Home tab (either from a child
        // fragment via back, or after pop-back from another tab via show/hide).
        if (_binding != null && binding.homeStickyColumn.visibility == View.VISIBLE) {
            // Posted lambdas run a frame later — guard against view teardown.
            binding.homeContent.post { _binding?.homeHeader?.playEntryAnimation() }
        }
        startBannerAnimation()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (hidden) {
            stopDecorativeAnimations()
        } else {
            // Re-showing Home by UNHIDING (pop-back from a pushDetail screen, or a
            // tab return) does NOT re-run onResume — pushDetail retains this view
            // via add()+hide(), so the fragment stayed RESUMED while hidden. The
            // detail's white status-bar strip (dark icons) would otherwise stick
            // over Home's blue header = the recurring "top white gap". Home is the
            // single source of truth for its own chrome, so re-assert the blue
            // full-bleed bar here — immediately AND on the next frame, to beat any
            // late status-bar write from the outgoing screen's teardown.
            applyHomeTopBar()
            _binding?.root?.post { if (isResumed && !isHidden) applyHomeTopBar() }
            if (_binding != null &&
                binding.homeStickyColumn.visibility == View.VISIBLE) {
                binding.homeContent.post { _binding?.homeHeader?.playEntryAnimation() }
            }
        }
    }

    /** Home = full-bleed blue status bar with LIGHT (white) icons. Shared by
     *  onResume and onHiddenChanged so every path back onto Home re-asserts it. */
    private fun applyHomeTopBar() {
        (activity as? com.manjugroups.m_connect.MainActivity)?.setTopBarAppearance(
            Color.parseColor("#0B61CA"),
            false,
            fullBleed = true,
        )
    }



    /** Re-evaluate the dashboard-vs-trip gate when IAM data changes — notably
     *  when the normalized `role` first populates for a session that logged in
     *  before the app persisted it, so a super-admin's dashboard reappears
     *  without a manual refresh. Designation-based (VP/GM) users don't depend
     *  on this — their designation is already stored. */
    private fun observeIamUpdates() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                com.manjugroups.m_connect.auth.IamUpdateBus.updates.collect {
                    if (_binding == null) return@collect
                    applyDashboardVisibility()
                    if (session.canViewVpDashboard()) loadVpDashboard()
                    (viewModel.uiState.value as? HomeUiState.Loaded)?.let { renderVisitCard(it) }
                }
            }
        }
    }

    private fun collectState() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { state ->
                    when (state) {
                        is HomeUiState.Loading -> {
                            // The full-screen skeleton is ONLY for the very first
                            // open (nothing on screen yet). On any later refresh —
                            // returning to the Home tab, a background reload — we
                            // keep the already-rendered content up; the opaque
                            // skeleton would otherwise re-cover the Overview and
                            // its Marketing/HR tabs, making them feel "unclickable"
                            // until the reload finished. Pull-refresh has its own
                            // spinner, so skip the skeleton there too.
                            if (!hasRenderedHomeOnce && !binding.homeRefresh.isRefreshing) {
                                SkeletonUtils.startSkeletonPulse(binding.skeletonContainer)
                                // The sticky header + scroll content are now siblings
                                // under homeStickyColumn — hide the WHOLE column so the
                                // skeleton overlay doesn't paint over a half-loaded
                                // header.
                                binding.homeStickyColumn.visibility = View.GONE
                            }
                        }

                        is HomeUiState.Loaded -> {
                            SkeletonUtils.stopSkeletonPulse(binding.skeletonContainer)
                            binding.homeRefresh.dismissRefresh()
                            binding.homeStickyColumn.visibility = View.VISIBLE
                            // Content is on screen now — future Loading emits keep
                            // it visible instead of flashing the full-screen skeleton.
                            hasRenderedHomeOnce = true
                            renderSummary()
                            // Paint the trip card only once visits have
                            // resolved (or we already have some to show) AND
                            // we're not mid visits-fetch. Otherwise a
                            // Loaded-with-empty-trips state during the
                            // initial load would flash the empty view before
                            // the visit skeleton appears.
                            val hasVisits = state.todayVisits.any { it.status != "cancelled" }
                            // Dashboard users get the KPI overview, which comes
                            // from the dashboard endpoint and not the visits
                            // fetch — render it immediately instead of waiting
                            // on that call (keeps Home Overview loading reliably).
                            if (session.canViewVpDashboard() ||
                                ((homeVisitsResolved || hasVisits) &&
                                    !viewModel.isVisitsLoading.value)
                            ) {
                                renderVisitCard(state)
                                // The render (+ applyDashboardVisibility) re-lays
                                // the drawer out and can leave the banner wedged.
                                // Re-pin to rest if we're still in the post-resume
                                // settle window OR the user is simply at the top
                                // (scrollY 0) — the latter covers a SLOW load that
                                // lands after the 3s window, which was the main
                                // "stuck most times" trigger. Guarded on at-rest so
                                // we never yank a user who has scrolled down.
                                val atRest = (_binding?.homeContent?.scrollY ?: 0) <= 0
                                if (atRest ||
                                    android.os.SystemClock.elapsedRealtime() <= homeSettleDeadline
                                ) {
                                    settleHomeToRest()
                                    _binding?.root?.post { settleHomeToRest() }
                                }
                            }
                            if (pendingEntryAnimation) {
                                pendingEntryAnimation = false
                                // The posted lambda runs a frame later — the view can
                                // be destroyed by then (fast tab switch), so guard.
                                binding.homeContent.post { _binding?.homeHeader?.playEntryAnimation() }
                            }
                        }

                        is HomeUiState.Error -> {
                            SkeletonUtils.stopSkeletonPulse(binding.skeletonContainer)
                            binding.homeRefresh.dismissRefresh()
                            binding.homeStickyColumn.visibility = View.VISIBLE
                            binding.homeHeader.setBannerSubtitle("Today task & presence activity")
                            binding.tvVisitCountBadge.visibility = View.GONE
                            binding.visitListContent.visibility = View.GONE
                            binding.visitEmptyContent.visibility = View.VISIBLE
                            binding.tvVisitEmptyTitle.text = "No Trips Available"
                            binding.tvVisitEmptySubtitle.text = visitEmptySubtitle
                        }
                    }
                }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.isVisitsLoading.collect { loading ->
                    val hasVisits = (viewModel.uiState.value as? HomeUiState.Loaded)
                        ?.todayVisits?.any { it.status != "cancelled" } == true
                    if (loading) {
                        homeLoadStarted = true
                        // Arm the deferred skeleton — first load, nothing
                        // to show yet. If the load resolves within the
                        // grace period the timer is cancelled and no
                        // skeleton flashes.
                        if (!homeVisitsResolved && !hasVisits) {
                            scheduleVisitSkeleton()
                        }
                    } else if (homeLoadStarted) {
                        // A REAL load cycle finished — now it's safe to
                        // resolve to the real cards (or the empty state).
                        homeVisitsResolved = true
                        (viewModel.uiState.value as? HomeUiState.Loaded)?.let(::renderVisitCard)
                    } else if (hasVisits) {
                        // Initial replayed `false` but we already have
                        // cached trips — show them now. Don't mark resolved
                        // or render the empty state: a real load is still
                        // coming, and an empty cache here must wait for it
                        // rather than flashing "No Trips".
                        (viewModel.uiState.value as? HomeUiState.Loaded)?.let(::renderVisitCard)
                    }
                }
            }
        }
    }

    private var visitSkeletonAnimating = false

    /**
     * Arms the deferred visit skeleton. No-op if already showing/armed or
     * already resolved. It only paints if [visitSkeletonDelayMs] elapses
     * with the load still running and nothing to show — so quick loads
     * never flash it.
     */
    private fun scheduleVisitSkeleton() {
        if (_binding == null || homeVisitsResolved) return
        if (binding.visitSkeletonContainer.visibility == View.VISIBLE) return
        if (pendingVisitSkeleton != null) return
        val r = Runnable {
            pendingVisitSkeleton = null
            val hasVisits = (viewModel.uiState.value as? HomeUiState.Loaded)
                ?.todayVisits?.any { it.status != "cancelled" } == true
            if (_binding != null && !homeVisitsResolved && !hasVisits &&
                viewModel.isVisitsLoading.value
            ) {
                setVisitSkeletonVisible(true)
            }
        }
        pendingVisitSkeleton = r
        binding.root.postDelayed(r, visitSkeletonDelayMs)
    }

    private fun cancelPendingVisitSkeleton() {
        pendingVisitSkeleton?.let { _binding?.root?.removeCallbacks(it) }
        pendingVisitSkeleton = null
    }

    private fun setVisitSkeletonVisible(visible: Boolean) {
        val skeleton = binding.visitSkeletonContainer
        if (visible) {
            binding.visitListContent.visibility = View.GONE
            binding.visitEmptyContent.visibility = View.GONE
            skeleton.visibility = View.VISIBLE
            if (!visitSkeletonAnimating) {
                val pulse = android.view.animation.AnimationUtils.loadAnimation(
                    requireContext(), R.anim.skeleton_pulse
                )
                forEachLeafBlock(skeleton) { it.startAnimation(pulse) }
                visitSkeletonAnimating = true
            }
        } else {
            if (visitSkeletonAnimating) {
                forEachLeafBlock(skeleton) { it.clearAnimation() }
                visitSkeletonAnimating = false
            }
            skeleton.visibility = View.GONE
        }
    }

    private fun forEachLeafBlock(group: ViewGroup, action: (View) -> Unit) {
        for (i in 0 until group.childCount) {
            val child = group.getChildAt(i)
            if (child is ViewGroup) forEachLeafBlock(child, action)
            else action(child)
        }
    }

    private fun collectEvents() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.punchEvent.collect { event ->
                    // Success is already confirmed by the "Clockout/Clock-in
                    // Successful" sheet — only surface errors as a toast.
                    if (event is PunchEvent.Error) {
                        toastSafe(event.message)
                    } else if (event is PunchEvent.Info) {
                        toastSafe(event.message)
                    }
                }
            }
        }
    }

    private fun renderSummary() {
        // As per the provided frames, the banner text is static: "Plan, Visit & Achieve"
        // But we can update the subtitle or other elements if needed.
        // For now, keeping it consistent with the image.
    }

    // Signature of the last-rendered visit list. renderVisitCard is invoked
    // from ~7 different state collectors, and each call re-inflates EVERY visit
    // card on the main thread. Re-inflating unchanged cards repeatedly pegged
    // the UI thread and ANR'd the Home screen ("crashing while loading"). We
    // skip the re-inflation when nothing visible changed.
    private var lastVisitRenderSignature: String? = null

    // Infinite-scroll window for the Today's Trip list. The visits endpoint
    // returns the whole day in one shot; rendering a card per trip up-front is
    // slow for staff with many stops, so we render only a growing window and
    // extend it as the user nears the bottom (see the scroll listener). Reset
    // to the first page whenever the underlying list/tab changes.
    private var homeTripLimit = HOME_TRIP_PAGE
    private var homeTripTotal = 0
    private var lastVisitBaseSignature: String? = null

    /**
     * Show the company Overview ONLY for dashboard users; everyone else sees
     * the "Today's Trip" section. The Overview include (`homeOverviewInclude`)
     * is otherwise ALWAYS in the layout and `cardTodayVisit` is always gone —
     * so without this toggle a normal user saw the dashboard and never saw
     * their trips. Gated on [SessionManager.canViewVpDashboard].
     */
    private fun applyDashboardVisibility() {
        if (_binding == null) return
        val dash = session.canViewVpDashboard()
        binding.root.findViewById<View>(R.id.homeOverviewInclude)?.visibility =
            if (dash) View.VISIBLE else View.GONE
        binding.root.findViewById<View>(R.id.cardTodayVisit)?.visibility =
            if (dash) View.GONE else View.VISIBLE
    }

    private fun renderVisitCard(state: HomeUiState.Loaded) {
        // We have a definitive answer — drop any armed/showing skeleton.
        cancelPendingVisitSkeleton()
        setVisitSkeletonVisible(false)
        // Fleet administrators own this surface: renderFleetDispatch fills it
        // with the allocation queue. Letting the normal path run too would
        // clobber those cards with the admin's own (usually empty) trip list
        // on every state emission.
        if (session.isInternalFleetDispatcher) {
            applyDashboardVisibility()
            renderFleetDispatch()
            return
        }
        // Overview (dashboard) vs Today's Trip — one or the other, never both.
        applyDashboardVisibility()
        // VP / Management dashboard replaces the Today's Trip list for anyone
        // with vpDashboard.view (super-admins included). Its numbers come from
        // the dashboard endpoint, not the visits flow, so short-circuit here
        // before any trip rendering / empty-state logic.
        if (session.canViewVpDashboard()) {
            applyDashHeader()
            // The globe icon belongs to the "Today's Trip" view, not the KPI
            // dashboard — hide it so the header reads cleanly, and surface
            // the date filter in its place. Visibility is set unconditionally
            // (even before the numbers land) so the overview + its tabs show
            // immediately; bindDashboardData() fills the counts when ready.
            binding.ivVisitTitleGlobe.visibility = View.GONE
            binding.tvVisitCountBadge.visibility = View.GONE
            binding.btnDashDateFilter.visibility = View.VISIBLE
            binding.visitListContent.visibility = View.VISIBLE
            binding.visitEmptyContent.visibility = View.GONE
            bindDashboardData()
            return
        }
        // Home shows today's visits only.
        val unfilteredVisits = state.todayVisits.filter { it.status != "cancelled" }
        val visits = if (session.isDriverMode) {
            // Expiry removed for CP/SV: a past-slot visit is no longer bucketed
            // into Completed. Upcoming keeps every not-done visit so a late visit
            // stays actionable instead of dead-ending as "Expired".
            val doneSet = setOf("completed", "complete", "done", "closed")
            when (selectedTab) {
                "upcoming" -> unfilteredVisits.filter {
                    it.status.lowercase(Locale.getDefault()) !in doneSet
                }
                "completed" -> unfilteredVisits.filter {
                    it.status.lowercase(Locale.getDefault()) in doneSet
                }
                else -> unfilteredVisits
            }
        } else {
            unfilteredVisits
        }
        val displayCount = visits.size

        if (displayCount > 0) {
            binding.tvVisitCountBadge.visibility = View.VISIBLE
            binding.tvVisitCountBadge.text = displayCount.toString()
        } else {
            binding.tvVisitCountBadge.visibility = View.GONE
        }

        if (displayCount == 0) {
            binding.visitListContent.visibility = View.GONE
            binding.visitEmptyContent.visibility = View.VISIBLE
            // Drivers get the reason, not the generic copy. My Trips already
            // surfaced this; Home didn't, so a driver whose fleet fetch failed
            // (most often the dispatcher assigned the vehicle to a different
            // phone number than the one they log in with) saw a bare "No Trips
            // Available" with nothing to act on.
            val driverErr = viewModel.driverTripsError.value
            if (session.isDriverMode && !driverErr.isNullOrBlank()) {
                binding.tvVisitEmptyTitle.text = "No Driver Trips"
                // Name the number we actually searched with. "Check the phone
                // number" is useless without it — this way the driver can hold
                // the screen next to the dispatcher's Fleet row and see the
                // mismatch immediately, instead of it being guesswork.
                val phone = session.userPhone?.trim().orEmpty()
                binding.tvVisitEmptySubtitle.text = if (phone.isNotEmpty()) {
                    "$driverErr\n\nSearched for: $phone"
                } else {
                    driverErr
                }
            } else {
                // Match Frame 4 text exactly
                binding.tvVisitEmptyTitle.text = "No Trips Available"
                binding.tvVisitEmptySubtitle.text = "It looks like you don't have any meetings scheduled at the moment.\nThis space will be updated as new meetings are added!"
            }
            return
        }

        binding.visitListContent.visibility = View.VISIBLE
        binding.visitEmptyContent.visibility = View.GONE

        // Super admins see the WHOLE company's trips (100s). Inflating a card
        // per trip ANRs Home and lags/crashes on every return to it, so show
        // compact CP / SV / Fleet counts instead — no per-visit inflation.
        if (session.isAdmin) {
            renderAdminTripSummary(visits)
            return
        }

        // Reset the infinite-scroll window whenever the underlying list or tab
        // changes (a new fetch / tab switch) so a fresh view starts at page 1.
        val baseSignature = buildString {
            append(state.hasOpenSessionNow).append('|').append(selectedTab).append('|')
            visits.forEach { append(it.id).append(':').append(it.status).append(';') }
        }
        if (baseSignature != lastVisitBaseSignature) {
            lastVisitBaseSignature = baseSignature
            homeTripLimit = HOME_TRIP_PAGE
        }
        homeTripTotal = displayCount
        val shown = minOf(homeTripLimit, displayCount)

        // Only re-inflate when the visible window actually changed. The
        // childCount check forces a rebuild after view recreation (fresh empty
        // container) and after the window grows on scroll (same list, more rows).
        val refreshing = visits.take(shown).map { it.id }.filter { it in refreshingVisitIds }
        val signature = "$baseSignature#$shown#${refreshing.joinToString(",")}"
        if (signature == lastVisitRenderSignature &&
            binding.visitListContent.childCount == shown
        ) {
            return
        }
        lastVisitRenderSignature = signature

        binding.visitListContent.removeAllViews()

        visits.take(shown).forEachIndexed { index, visit ->
            val itemView = if (visit.id in refreshingVisitIds) {
                SkeletonLoader.pulsingListCard(requireContext())
            } else {
                createVisitItem(visit, index, displayCount, state.hasOpenSessionNow)
            }
            binding.visitListContent.addView(itemView)
        }
    }

    /**
     * An SV outcome was saved on the trip screen or the SV page. Going back
     * only re-shows Home's kept view, so without this the card kept its old
     * status until something else reloaded Home. Show a skeleton on that card
     * and reload today's visits; the card returns once the new list lands.
     */
    private fun observeSavedOutcomes() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                VisitRefreshSignal.outcomeSaved.collect(::reloadVisitAfterOutcome)
            }
        }
    }

    private fun reloadVisitAfterOutcome(visitId: String) {
        if (_binding == null) return
        refreshingVisitIds += visitId
        if (homeVisitsResolved) {
            (viewModel.uiState.value as? HomeUiState.Loaded)?.let(::renderVisitCard)
        }
        val reload = viewModel.reloadTodayVisitsAsync(
            session.bearerToken,
            requireContext().applicationContext,
        )
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                reload.await()
            } finally {
                refreshingVisitIds -= visitId
                if (_binding != null && homeVisitsResolved) {
                    (viewModel.uiState.value as? HomeUiState.Loaded)?.let(::renderVisitCard)
                }
            }
        }
    }

    /** Grow the Today's Trip window when the user nears the bottom, then
     *  re-render the (now larger) window. No-op for dashboard/admin views and
     *  when the whole list is already shown. Called from the scroll listener. */
    private fun maybeExtendTripWindow(scrollY: Int) {
        if (session.canViewVpDashboard() || session.isAdmin) return
        if (homeTripLimit >= homeTripTotal) return
        val b = _binding ?: return
        val child = b.homeContent.getChildAt(0) ?: return
        val rowH = (84 * resources.displayMetrics.density).toInt()
        val distanceToBottom = child.measuredHeight - (scrollY + b.homeContent.measuredHeight)
        if (distanceToBottom <= HOME_TRIP_NEAR_END_ROWS * rowH) {
            homeTripLimit += HOME_TRIP_PAGE
            (viewModel.uiState.value as? HomeUiState.Loaded)?.let { renderVisitCard(it) }
        }
    }

    /**
     * Admin/super-admin view of Today's Trip: three compact CP / SV / Fleet
     * count cards instead of a card per (100s of) trips. Only the counting
     * loop runs — no layout inflation — so Home no longer janks or crashes for
     * admins, and returning to it is instant.
     */
    private fun renderAdminTripSummary(visits: List<TodayVisit>) {
        var cp = 0
        var sv = 0
        var fleet = 0
        visits.forEach { v ->
            when {
                v.tripType?.lowercase(Locale.getDefault()) == "fleet" -> fleet++
                v.cpVisit != null || v.visitCategory == "direct_cp" ||
                    v.visitCategory == "sv_cum_cp" || v.tripType == "client_place" -> cp++
                else -> sv++
            }
        }
        // renderVisitCard fires from ~7 flows; rebuild only when a count moves.
        val signature = "admin|$cp|$sv|$fleet"
        if (signature == lastVisitRenderSignature && binding.visitListContent.childCount == 1) return
        lastVisitRenderSignature = signature

        val ctx = requireContext()
        binding.visitListContent.removeAllViews()
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        row.addView(adminCountCard(ctx, "CP Visits", cp, "#0B61CA", 0))
        row.addView(adminCountCard(ctx, "Site Visits", sv, "#7C3AED", dpx(8)))
        row.addView(adminCountCard(ctx, "Fleet", fleet, "#059669", dpx(8)))
        binding.visitListContent.addView(row)
    }

    private fun adminCountCard(
        ctx: android.content.Context, label: String, count: Int, colorHex: String, startMargin: Int,
    ): View {
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER
            setBackgroundResource(R.drawable.bg_input)
            setPadding(dpx(10), dpx(18), dpx(10), dpx(18))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginStart = startMargin }
        }
        card.addView(TextView(ctx).apply {
            text = count.toString()
            textSize = 26f
            setTextColor(Color.parseColor(colorHex))
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        })
        card.addView(TextView(ctx).apply {
            text = label
            textSize = 12f
            setTextColor(Color.parseColor("#667085"))
            setPadding(0, dpx(4), 0, 0)
        })
        return card
    }

    private fun dpx(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    // ── VP / Management Dashboard ───────────────────────────────────────────

    private fun dashCacheKey(date: String?): String =
        "dash:${session.staffId.orEmpty()}:${date ?: "today"}"

    private fun loadVpDashboard(force: Boolean = false) {
        // Pull-to-refresh / dashboard reload refreshes Team Performance too.
        if (force) _binding?.root?.findViewById<TeamPerformanceView>(R.id.teamPerformance)?.load(force = true)
        if (vpDashboardLoading && !force) return
        vpDashboardLoading = true
        val requestedDate = vpSelectedDate
        // Cache-first: paint the last-known numbers immediately so the overview
        // never sits blank while the network round-trips.
        if (vpDashboardData == null) {
            LocalCache.get(
                requireContext(),
                dashCacheKey(requestedDate),
                com.manjugroups.m_connect.network.MobileDashboardResponse::class.java,
            )?.let { cached ->
                vpDashboardData = cached
                bindDashboardData()
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            // Prefer the company-wide aggregate route; when it isn't deployed
            // (404), fall back to counting what the live per-screen endpoints
            // already expose (CP + Site visits for the selected day).
            val resp = runCatching {
                api.getMobileDashboard(session.bearerToken, requestedDate)
            }.getOrNull()
            // Drop the pull-to-refresh spinner the moment the primary (fast)
            // aggregate call resolves — do NOT hold it through the slow
            // client-side computeVpFallback below, which is what left the
            // spinner spinning for a long time on slower networks.
            if (view != null) _binding?.homeRefresh?.dismissRefresh()
            val data = if (resp?.success == true) resp
                else runCatching { computeVpFallback(requestedDate ?: indiaToday()) }.getOrNull()
            vpDashboardLoading = false
            if (view == null) return@launch
            // The user picked a different date while this was in flight —
            // that newer load owns the render; drop this stale result.
            if (requestedDate != vpSelectedDate) return@launch
            if (data != null) {
                vpDashboardData = data
                // Only the deployed aggregate route is worth caching; the
                // thin CP/SV fallback would poison the next instant paint.
                if (resp?.success == true) {
                    LocalCache.put(
                        requireContext(), dashCacheKey(requestedDate),
                        data, System.currentTimeMillis(),
                    )
                }
                bindDashboardData()
            }
        }
    }

    /** Date-filter picker for the dashboard: every tile re-fetches for the
     *  picked day; picking today returns to the live "Today's Overview".
     *  Uses the app's own calendar sheet (single-select mode), not the stock
     *  Android dialog. */
    private fun showDashDatePicker() {
        val initial = vpSelectedDate ?: indiaToday()
        com.manjugroups.m_connect.ui.hr.CalendarRangePickerSheet.newInstance(
            title = "Dashboard Date",
            subtitle = "Pick a day to view its overview",
            initialFrom = initial,
            initialTo = initial,
            resultKey = DASH_DATE_RESULT_KEY,
            singleSelect = true,
        ).showOnce(parentFragmentManager, "dash_date_picker")
    }

    /**
     * Date pill on the marketing overview. Mirrors the dashboard's real
     * selection: "Today" while the live day is showing, otherwise the picked
     * date. Kept in sync with [applyDashHeader] so the two pills can never
     * disagree about which day is on screen.
     */
    private fun applyOverviewDateLabel() {
        val day = vpSelectedDate
        val label = if (day == null) {
            java.text.SimpleDateFormat("dd MMM yyyy", java.util.Locale.US).apply {
                timeZone = java.util.TimeZone.getTimeZone("Asia/Kolkata")
            }.format(java.util.Date())
        } else {
            prettyDashDate(day)
        }
        _binding?.root?.findViewById<TextView>(R.id.tvOverviewDateFilter)?.text =
            label.uppercase(java.util.Locale.US)
    }

    /**
     * Writes the selected day's real counts into the marketing overview tiles.
     * Only the three the dashboard endpoint answers for are filled; bookings,
     * collections and booking value have no field on the response, so they
     * keep their "–" rather than showing a number we cannot stand behind.
     */
    private fun bindOverviewCards() {
        val root = _binding?.root ?: return
        val d = vpDashboardData
        fun value(id: Int, text: String) {
            root.findViewById<View>(id)?.findViewById<TextView>(R.id.tvKpiValue)?.text = text
        }
        value(R.id.cardTotalCalls, d?.totalCalls?.toString() ?: "–")
        value(R.id.cardHotLeads, d?.hot?.toString() ?: "–")
        value(R.id.cardSiteVisits, d?.svVisitsFixed?.toString() ?: "–")
        // Null means the backend predates these fields OR the viewer lacks the
        // permission — both are "we can't say", which is a dash, not a zero.
        value(R.id.cardBookings, d?.bookingCount?.toString() ?: "–")
        value(R.id.cardCollection, d?.collectionAmount?.let { inrCompact(it) } ?: "–")
        value(R.id.cardBookingValue, d?.bookingValue?.let { inrCompact(it) } ?: "–")
        bindFunnel()
        bindConversionKpis()
    }

    /**
     * Rupees in the Indian short scale the rest of the app uses — ₹18.60 L,
     * ₹1.85 Cr. Money on a dashboard tile has to fit one line, and a raw
     * 18600000 is unreadable at a glance.
     */
    private fun inrCompact(amount: Double): String = when {
        amount >= 10_000_000 -> "₹%.2f Cr".format(amount / 10_000_000)
        amount >= 100_000 -> "₹%.2f L".format(amount / 100_000)
        amount >= 1_000 -> "₹%.1f K".format(amount / 1_000)
        amount > 0 -> "₹%.0f".format(amount)
        else -> "₹0"
    }

    /** Header + date-chip copy for the current dashboard date. */
    private fun applyDashHeader() {
        applyOverviewDateLabel()
        val day = vpSelectedDate
        binding.tvVisitSectionTitle.text =
            if (day == null) "Today's Overview" else "Overview"
        binding.tvDashDateFilter.text = if (day == null) "Today" else prettyDashDate(day)
    }

    private fun prettyDashDate(d: String): String = runCatching {
        java.text.SimpleDateFormat("d MMM yyyy", java.util.Locale.US)
            .format(java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).parse(d)!!)
    }.getOrDefault(d)

    /** India-local yyyy-MM-dd — matches how a visit's scheduledDate is stored. */
    private fun indiaToday(): String =
        java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("Asia/Kolkata")
        }.format(java.util.Date())

    /**
     * Fallback dashboard data when the `/api/dashboard/vp` aggregate isn't
     * deployed. Counts the selected day's metrics from the same live endpoints
     * the individual screens use (admins/viewAll get the company-wide pool):
     *  - CP + Site visits  → geoApi.getMyMarketingCpVisits / getMySiteVisits
     *  - Present           → api.getAllAttendance (approvedAttendance)
     *  - Bookings          → api.listMyBookings (excl draft/cancelled)
     * Incoming/Outbound calls, Collections, and Registrations have no clean
     * live company-wide source (calls + registrations live only behind the
     * un-deployed dashboard routes; the for-accounts collections endpoint is a
     * pending-verification queue, not the approved total) — those stay at -1
     * and render as "–". Returns null only if every call fails.
     */
    private suspend fun computeVpFallback(date: String): com.manjugroups.m_connect.network.MobileDashboardResponse {
        // Without a limit the route returns 10, so the fallback tile never read above 10.
        val cp = try {
            geoApi.getMyMarketingCpVisits(session.bearerToken, date, date, limit = HOME_CP_MERGE_LIMIT)
        } catch (_: Exception) { null }
        val sv = try { geoApi.getMySiteVisits(session.bearerToken, date, date) } catch (_: Exception) { null }
        return com.manjugroups.m_connect.network.MobileDashboardResponse(
            success = true,
            totalStaff = 0,
            present = 0,
            absent = 0,
            cpVisitsFixed = cp?.visits?.size ?: 0,
            svVisitsFixed = sv?.visits?.size ?: 0
        )
    }

    private data class DashTile(
        val iconRes: Int, val label: String, val primary: String, val secondary: String?,
        // colorHex = icon (ramp 600), bgHex = tint (ramp 50), deepHex = chip text (ramp 900)
        val colorHex: String, val bgHex: String, val deepHex: String, val onTap: () -> Unit,
    )

    /** Grid of KPI tiles (2 per row) driven by the dashboard endpoint. Each
     *  tile shows a count and opens its detail screen. Guarded by a value
     *  signature so the ~7 render flows don't rebuild it on every emit. */
    private fun renderVpDashboard() {
        // The VP dashboard is rendered statically via layoutHr/layoutMarketing;
        // bindDashboardData() writes the live counts into those views.
        bindDashboardData()
    }

    /** Writes the current [vpDashboardData] counts into the static HR +
     *  Marketing overview layouts. Safe to call any time (no-op until data
     *  lands) so a late network result still repaints without waiting for the
     *  next visits emit. */
    private fun bindDashboardData() {
        val root = _binding?.root ?: return
        val d = vpDashboardData ?: return
        fun set(id: Int, value: Int) {
            root.findViewById<android.widget.TextView>(id)?.text = value.toString()
        }
        set(R.id.numStaff, d.totalStaff)
        set(R.id.numPresent, d.present)
        set(R.id.numAbsent, d.absent)
        set(R.id.numLeave, d.leave)
        set(R.id.numCalls, d.totalCalls)
        set(R.id.numIncoming, d.incomingCalls)
        set(R.id.numOutgoing, d.outboundCalls)
        set(R.id.numHot, d.hot)
        set(R.id.numWarm, d.warm)
        set(R.id.numCold, d.cold)
        set(R.id.numSv, d.svVisitsFixed)
        set(R.id.numCp, d.cpVisitsFixed)
        // Same numbers, second surface: the marketing overview tiles.
        bindOverviewCards()

        // Trend pills. These were hardcoded strings with no ids ("↗ 12% vs
        // last week" sat under a value of 0), so they were decoration that
        // read as data. Now driven off the same-weekday-last-week baseline,
        // and hidden outright when there is nothing true to say.
        bindTrend(root, R.id.trendCalls, d.totalCalls, d.prevTotalCalls)
        bindTrend(root, R.id.trendIncoming, d.incomingCalls, d.prevIncomingCalls)
        bindTrend(root, R.id.trendOutgoing, d.outboundCalls, d.prevOutboundCalls)

        // Present-vs-headcount needs no backend support — both numbers are
        // already on this response.
        root.findViewById<android.widget.TextView>(R.id.trendPresent)?.let { pill ->
            if (d.totalStaff <= 0) {
                pill.visibility = View.GONE
            } else {
                pill.visibility = View.VISIBLE
                val pct = (d.present * 100.0 / d.totalStaff).roundToInt()
                pill.text = "$pct% of Total"
            }
        }
    }

    /**
     * Render a "vs last week" pill, or hide it. [previous] is null on a backend
     * that predates the comparison fields — in that case showing any delta
     * would be a guess, so the pill goes away.
     */
    private fun bindTrend(root: View, pillId: Int, current: Int, previous: Int?) {
        val pill = root.findViewById<android.widget.TextView>(pillId) ?: return
        if (previous == null || (previous == 0 && current == 0)) {
            pill.visibility = View.GONE
            return
        }
        pill.visibility = View.VISIBLE
        pill.text = when {
            previous == 0 -> "↗ new vs last week"
            else -> {
                val delta = (current - previous) * 100.0 / previous
                val arrow = when {
                    delta > 0 -> "↗"
                    delta < 0 -> "↘"
                    else -> "→"
                }
                "$arrow ${abs(delta).roundToInt()}% vs last week"
            }
        }
    }

    private fun dashTile(ctx: android.content.Context, t: DashTile, startMargin: Int): View {
        val iconColor = Color.parseColor(t.colorHex)
        val tintBg = Color.parseColor(t.bgHex)

        // Elevated, ripple-backed card. Height = MATCH_PARENT so both tiles in
        // a row equalise to the taller one (even grid); minHeight stops the
        // no-secondary tiles from collapsing.
        val card = com.google.android.material.card.MaterialCardView(ctx).apply {
            radius = dpx(18).toFloat()
            cardElevation = dpx(2).toFloat()
            strokeWidth = 0
            setCardBackgroundColor(Color.WHITE)
            minimumHeight = dpx(122)
            isClickable = true
            isFocusable = true
            rippleColor = android.content.res.ColorStateList.valueOf(
                androidx.core.graphics.ColorUtils.setAlphaComponent(iconColor, 20)
            )
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                .apply { marginStart = startMargin }
            setOnClickListener { t.onTap() }
        }

        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpx(15), dpx(15), dpx(15), dpx(15))
            layoutParams = android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        // Tinted circular chip (ramp-50 fill) holding a vector icon (ramp-600).
        content.addView(android.widget.FrameLayout(ctx).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(tintBg)
            }
            layoutParams = LinearLayout.LayoutParams(dpx(40), dpx(40))
            addView(android.widget.ImageView(ctx).apply {
                setImageResource(t.iconRes)
                setColorFilter(iconColor)
                layoutParams = android.widget.FrameLayout.LayoutParams(dpx(20), dpx(20), android.view.Gravity.CENTER)
            })
        })

        // Value — dark, so the number reads as the hero (not tinted).
        content.addView(TextView(ctx).apply {
            text = t.primary
            textSize = 25f
            setTextColor(Color.parseColor("#0B1728"))
            typeface = interBoldOrDefault()
            maxLines = 1
            setPadding(0, dpx(12), 0, 0)
        })
        content.addView(TextView(ctx).apply {
            text = t.label
            textSize = 13f
            setTextColor(Color.parseColor("#667085"))
            typeface = interFontOrDefault()
            setPadding(0, dpx(3), 0, 0)
        })
        // Secondary count as a soft colour pill (ramp-50 fill + ramp-900 text).
        t.secondary?.let { sec ->
            content.addView(TextView(ctx).apply {
                text = sec
                textSize = 11f
                setTextColor(Color.parseColor(t.deepHex))
                typeface = interFontOrDefault()
                setPadding(dpx(9), dpx(3), dpx(9), dpx(3))
                background = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = dpx(20).toFloat()
                    setColor(tintBg)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dpx(9) }
            })
        }

        card.addView(content)
        return card
    }

    private fun interBoldOrDefault(): android.graphics.Typeface =
        runCatching { androidx.core.content.res.ResourcesCompat.getFont(requireContext(), R.font.inter_bold) }
            .getOrNull() ?: android.graphics.Typeface.DEFAULT_BOLD

    private fun interFontOrDefault(): android.graphics.Typeface =
        runCatching { androidx.core.content.res.ResourcesCompat.getFont(requireContext(), R.font.inter_medium) }
            .getOrNull() ?: android.graphics.Typeface.DEFAULT

    private fun openScreen(fragment: androidx.fragment.app.Fragment) {
        parentFragmentManager.pushDetail(fragment)
    }

    private fun createVisitItem(
        visit: TodayVisit,
        index: Int,
        total: Int,
        canStartTrip: Boolean,
    ): View {
        val itemView = layoutInflater.inflate(R.layout.item_home_today_visit, binding.visitListContent, false)
        val title = itemView.findViewById<TextView>(R.id.tvVisitItemTitle)
        val time = itemView.findViewById<TextView>(R.id.tvVisitItemTime)
        val actionBtn = itemView.findViewById<LinearLayout>(R.id.btnVisitItemAction)
        val action = itemView.findViewById<TextView>(R.id.tvVisitItemActionLabel)
        val actionIcon = itemView.findViewById<ImageView>(R.id.ivVisitItemActionIcon)
        val lead = itemView.findViewById<TextView>(R.id.tvVisitItemLead)
        val avatar = itemView.findViewById<TextView>(R.id.tvVisitItemAvatar)
        val staffName = itemView.findViewById<TextView>(R.id.tvVisitItemStaffName)
        val staffRole = itemView.findViewById<TextView>(R.id.tvVisitItemStaffRole)
        val statusPill = itemView.findViewById<LinearLayout>(R.id.visitItemStatusPill)
        val statusText = itemView.findViewById<TextView>(R.id.tvVisitItemStatus)
        val distance = itemView.findViewById<TextView>(R.id.tvVisitItemDistance)
        val eta = itemView.findViewById<TextView>(R.id.tvVisitItemEta)

        val clientName = visit.placeName ?: visit.leadName ?: "Scheduled Visit"
        // Client name lives in the header (avatar + staffName) only — the
        // body's left cell now shows the visit Type ("Direct CP" / "SV
        // confirmation CP" / etc.) instead of repeating the client name.
        bindTripCardHeader(avatar, staffName, staffRole, clientName)
        // "Location" cell — show the visit destination (address, else place name)
        // instead of a time, per the trip-card design.
        time.text = visit.placeAddress?.takeIf { it.isNotBlank() }
            ?: visit.placeName?.takeIf { it.isNotBlank() }
            ?: "Location not set"
        distance.text = if (visit.placeLat != null && visit.placeLng != null) "Open route" else "Not mapped"

        val isCpVisit = visit.clientPlaceVisitId != null
        // Surface the visit category so the field staff can tell at a
        // glance which lane this row belongs to before tapping in.
        // "sv_cum_cp" rows open into the locked Reject/Confirm sheet on
        // the trip nav; "direct_cp" rows open the full outcome flow.
        val categoryLabel = com.manjugroups.m_connect.ui.marketing.formatCpVisitTypeLabel(
            visitCategory = visit.visitCategory,
            cpType = visit.cpVisit?.cpType,
            hasCpRow = isCpVisit,
        )
        // Bind category into the body's Type cell. The standalone
        // tvVisitItemLead badge below the grid is no longer needed.
        title.text = categoryLabel
        lead.visibility = View.GONE

        val status = visit.status.lowercase(Locale.getDefault())
        val isCompleted = status in setOf("completed", "complete", "done", "closed")
        val needsCpDetails = isCpVisit && status == "arrived" && visit.cpVisit?.outcome.isNullOrBlank()
        val isInProgress = status in setOf(
            "in-progress", "in_progress", "ongoing", "started", "active", "arrived",
            "on_site", "on-site", "on_counselling", "on-counselling", "picked_from_site"
        )
        // Fleet "completed offline" — the admin marked this SV as done without
        // a live trip; the site incharge must record the outcome from mobile.
        val isFleetOutcomePending = visit.completedOffline == true && visit.outcome.isNullOrBlank()
        // Joint CP whose outcome is submitted but not yet reviewed. Matched
        // FIRST below: it is neither in-progress nor completed, so without its
        // own branch this row fell through to the else and told a staff member
        // who had already done the OTP and the outcome to "Start Trip" again.
        val jointPendingReview =
            status == com.manjugroups.m_connect.ui.marketing.JOINT_PENDING_REVIEW
        // Outcome recorded outside the client's geofence, held for the GM. Same
        // hole as above: not in-progress, not completed, no branch — so Home
        // told a staff member who had finished the visit to start it again.
        // The CP Visits list has handled this for months; Home never did.
        val pendingGmApproval = status == "pending_gm_approval" || status == "pending-gm-approval"
        val viewerIsJointReviewer = visit.joint?.workflow?.reviewerStaffId
            ?.trim()?.takeIf { it.isNotEmpty() } == session.staffId?.trim()

        when {
            jointPendingReview -> {
                val workflow = visit.joint?.workflow
                val viewerIsReviewer = viewerIsJointReviewer
                statusText.text = "Pending Review"
                statusPill.background =
                    requireContext().getDrawable(R.drawable.bg_home_trip_status_progress)
                statusText.setTextColor(android.graphics.Color.parseColor("#B54708"))
                action.text = if (viewerIsReviewer) {
                    "Review outcome"
                } else {
                    workflow?.reviewerName?.trim()?.takeIf { it.isNotEmpty() }
                        ?.let { "Awaiting: $it" } ?: "Awaiting review"
                }
                actionBtn.background = requireContext().getDrawable(
                    if (viewerIsReviewer) {
                        R.drawable.bg_home_trip_action_ready
                    } else {
                        R.drawable.bg_home_trip_action_disabled
                    },
                )
                action.setTextColor(
                    if (viewerIsReviewer) {
                        android.graphics.Color.WHITE
                    } else {
                        android.graphics.Color.parseColor("#475467")
                    },
                )
                actionIcon.visibility = View.GONE
                eta.text = if (viewerIsReviewer) "Review pending" else "With reviewer"
            }
            pendingGmApproval -> {
                statusText.text = "Pending Approval"
                statusPill.background =
                    requireContext().getDrawable(R.drawable.bg_home_trip_status_progress)
                statusText.setTextColor(android.graphics.Color.parseColor("#B54708"))
                action.text = visit.approvalGmName?.trim()?.takeIf { it.isNotEmpty() }
                    ?.let { "Awaiting: $it" } ?: "Awaiting GM"
                actionBtn.background =
                    requireContext().getDrawable(R.drawable.bg_home_trip_action_disabled)
                action.setTextColor(android.graphics.Color.parseColor("#475467"))
                actionIcon.visibility = View.GONE
                eta.text = "With approver"
            }
            needsCpDetails -> {
                statusText.text = "Reaching"
                statusPill.background = requireContext().getDrawable(R.drawable.bg_home_trip_status_progress)
                statusText.setTextColor(android.graphics.Color.parseColor("#B54708"))
                // The trip has reached the client (status == arrived);
                // the only thing left is to capture the visit outcome.
                // Per-cpType label mirrors the trip-detail screen's
                // CTA so the home card and the detail screen agree on
                // what tapping it does. SV-cum-CP keeps the locked-SV
                // label; the three special types name their dedicated
                // form so the user knows what's about to open.
                val cpTypeLabel = visit.cpVisit?.cpType
                    ?.lowercase(Locale.getDefault())
                action.text = when {
                    visit.visitCategory == "sv_cum_cp" -> "Complete SV details"
                    cpTypeLabel == "collection_cp" -> "Submit Payment Entry"
                    cpTypeLabel == "old_client" -> "Add Visit Remarks"
                    cpTypeLabel == "gift_distribution" -> "Confirm Gift Distribution"
                    else -> "Complete CP details"
                }
                actionBtn.background = requireContext().getDrawable(R.drawable.bg_home_trip_action_ready)
                action.setTextColor(android.graphics.Color.WHITE)
                actionIcon.visibility = View.VISIBLE
                eta.text = "Within ${visit.reachingRadiusMeters ?: 500}m"
            }
            isInProgress -> {
                statusText.text = when (status) {
                    "arrived" -> "Reaching"
                    "on_site", "on-site" -> "On Site"
                    "on_counselling", "on-counselling" -> "On Counselling"
                    "picked_from_site" -> "Picked from Site"
                    else -> "Enroute"
                }
                statusPill.background = requireContext().getDrawable(R.drawable.bg_home_trip_status_progress)
                statusText.setTextColor(android.graphics.Color.parseColor("#B54708"))
                action.text = when (status) {
                    "arrived" -> "Complete Trip"
                    "on_site", "on-site" -> "Picked from Site"
                    "on_counselling", "on-counselling" -> "Record Outcome"
                    "picked_from_site" -> "End Trip"
                    else -> "Enroute"
                }
                actionBtn.background = requireContext().getDrawable(R.drawable.bg_home_trip_action_progress)
                action.setTextColor(android.graphics.Color.parseColor("#B54708"))
                actionIcon.visibility = View.GONE
                eta.text = when (status) {
                    "arrived" -> "At client place"
                    "on_site", "on-site" -> "At site"
                    "on_counselling", "on-counselling" -> "Counselling started"
                    "picked_from_site" -> "Returning"
                    else -> "Tracking"
                }
            }
            isFleetOutcomePending -> {
                statusText.text = "Outcome Pending"
                statusPill.background = requireContext().getDrawable(R.drawable.bg_home_trip_status_progress)
                statusText.setTextColor(android.graphics.Color.parseColor("#B54708"))
                action.text = "Record Outcome"
                actionBtn.background = requireContext().getDrawable(R.drawable.bg_home_trip_action_ready)
                action.setTextColor(android.graphics.Color.WHITE)
                actionIcon.setImageResource(R.drawable.ic_home_trip_play)
                actionIcon.visibility = View.VISIBLE
                eta.text = "Action needed"
            }
            isCompleted -> {
                statusText.text = "Complete"
                statusPill.background = requireContext().getDrawable(R.drawable.bg_home_trip_status_done)
                statusText.setTextColor(android.graphics.Color.parseColor("#475467"))
                action.text = "Complete"
                actionBtn.background = requireContext().getDrawable(R.drawable.bg_home_trip_action_disabled)
                action.setTextColor(android.graphics.Color.parseColor("#475467"))
                actionIcon.visibility = View.GONE
                eta.text = "Complete"
            }
            !canStartTrip -> {
                statusText.text = "Clock in"
                statusPill.background = requireContext().getDrawable(R.drawable.bg_home_trip_status_done)
                statusText.setTextColor(android.graphics.Color.parseColor("#475467"))
                action.text = "Clock In First"
                actionBtn.background = requireContext().getDrawable(R.drawable.bg_home_trip_action_disabled)
                action.setTextColor(android.graphics.Color.parseColor("#475467"))
                actionIcon.visibility = View.GONE
                eta.text = "After clock in"
            }
            else -> {
                statusText.text = "Start"
                statusPill.background = requireContext().getDrawable(R.drawable.bg_home_trip_status_ready)
                statusText.setTextColor(android.graphics.Color.parseColor("#169B2F"))
                action.text = "Start Trip"
                actionBtn.background = requireContext().getDrawable(R.drawable.bg_home_trip_action_ready)
                action.setTextColor(android.graphics.Color.WHITE)
                actionIcon.visibility = View.VISIBLE
                eta.text = "After start"
            }
        }

        // Client-not-met / GM-bounce notices on the ETA line while the visit is
        // live. Priority: 3-strike client-unavailable warning → GM reject bounce
        // → "client not met" auto-reschedule notice.
        if (!isCompleted && !isFleetOutcomePending) {
            val rejectRemark = visit.rejectRemark?.trim()
            val rescheduleCount = visit.rescheduleCount ?: 0
            when {
                visit.clientUnavailableWarning == true -> {
                    eta.text = "⚠ Client unavailable — last 3 visits missed"
                    eta.setTextColor(android.graphics.Color.parseColor("#B42318"))
                }
                visit.reassignedFromRejection == true -> {
                    eta.text = if (!rejectRemark.isNullOrEmpty()) {
                        "GM sent back: $rejectRemark"
                    } else {
                        "Reassigned by GM"
                    }
                    eta.setTextColor(android.graphics.Color.parseColor("#B54708"))
                }
                rescheduleCount > 0 -> {
                    val date = visit.lastNotMetDate?.trim()
                    val nth = ordinal(rescheduleCount)
                    eta.text = if (!date.isNullOrEmpty()) {
                        "Client not met on $date · rescheduled $nth time"
                    } else {
                        "Client not met · rescheduled $nth time"
                    }
                    eta.setTextColor(android.graphics.Color.parseColor("#B54708"))
                }
            }
        }

        if (session.isDriverMode) {
            if (session.isInternalFleetDriver && !isCompleted) {
                // Internal fleet driver: every tap opens the granular fleet
                // trip flow (Start → Reached → Picked → End), same as the
                // external agency driver — not the field-visit navigation.
                val openFleet: (View) -> Unit = { openFleetDriverDetail(visit) }
                itemView.isClickable = true
                itemView.isFocusable = true
                itemView.setOnClickListener(openFleet)
                actionBtn.isClickable = true
                actionBtn.setOnClickListener(openFleet)
            } else if (isCompleted) {
                val openDetail: (View) -> Unit = {
                    DriverTripCompletedBottomSheet.newInstance(visit.id)
                        .showOnce(parentFragmentManager, "driver_trip_completed")
                }
                itemView.isClickable = true
                itemView.isFocusable = true
                itemView.setOnClickListener(openDetail)
                actionBtn.isClickable = true
                actionBtn.setOnClickListener(openDetail)
            } else if (!isInProgress && canStartTrip) {
                // Card and button both open the trip detail first — address,
                // stage progress, then Start Trip — rather than dropping the
                // driver straight into the km/photo sheet.
                val openTripDetail: (View) -> Unit = { openDriverTripDetail(visit) }
                itemView.isClickable = true
                itemView.isFocusable = true
                itemView.setOnClickListener(openTripDetail)
                actionBtn.isClickable = true
                actionBtn.setOnClickListener(openTripDetail)
            } else if (!isInProgress && !canStartTrip) {
                // The card says "Clock In First" — so take them there instead of
                // opening trip navigation they can't act on yet. Same redirect
                // CP Visits already uses for this state.
                val goClockIn: (View) -> Unit = { openClockInForTrip(visit) }
                itemView.isClickable = true
                itemView.isFocusable = true
                itemView.setOnClickListener(goClockIn)
                actionBtn.isClickable = true
                actionBtn.setOnClickListener(goClockIn)
            } else {
                val openNav: (View) -> Unit = { openTripNavigationForVisit(visit) }
                itemView.isClickable = true
                itemView.isFocusable = true
                itemView.setOnClickListener(openNav)
                actionBtn.isClickable = true
                actionBtn.setOnClickListener(openNav)
            }
        } else {
            if (jointPendingReview && viewerIsJointReviewer) {
                // Review right here: read the workflow on tap, then show the
                // dialog. Opening the trip screen meant waiting for its
                // five-second poll, so the action looked dead until refresh.
                val review: (View) -> Unit = {
                    val cpId = visit.clientPlaceVisitId?.takeIf { id -> id.isNotBlank() } ?: visit.id
                    com.manjugroups.m_connect.ui.marketing.JointCpReviewFlow.start(this, cpId) {
                        if (isAdded) viewModel.loadTodayVisits(session.bearerToken, requireContext())
                    }
                }
                itemView.isClickable = true
                itemView.isFocusable = true
                itemView.setOnClickListener(review)
                actionBtn.isClickable = true
                actionBtn.setOnClickListener(review)
            } else if (isFleetOutcomePending) {
                // Fleet trip completed offline by admin — the site incharge
                // must record the outcome (booking/postpone/not interested).
                val openOutcome: (View) -> Unit = {
                    openCpOutcomeSheetForSiteVisit(visit)
                }
                itemView.isClickable = true
                itemView.isFocusable = true
                itemView.setOnClickListener(openOutcome)
                actionBtn.isClickable = true
                actionBtn.setOnClickListener(openOutcome)
            } else if (isCompleted || pendingGmApproval) {
                // Completed visits open a read-only summary instead of the trip flow.
                // So does one held for approval: OTP, proof and outcome are all
                // done, and the trip screen would offer "Start Trip" again.
                val openDetail: (View) -> Unit = { openCompletedVisitDetail(visit) }
                itemView.isClickable = true
                itemView.isFocusable = true
                itemView.setOnClickListener(openDetail)
                actionBtn.isClickable = true
                actionBtn.setOnClickListener(openDetail)
            } else if (needsCpDetails) {
                // Arrival is already verified (status == arrived) — the
                // outcome form is the only remaining step. Open it right
                // from the home card so the user doesn't have to open the
                // trip detail and tap "Complete CP details" there. The
                // whole card and the button both trigger it.
                val openOutcome: (View) -> Unit = { openCpOutcomeSheetForVisit(visit) }
                itemView.isClickable = true
                itemView.isFocusable = true
                itemView.setOnClickListener(openOutcome)
                actionBtn.isClickable = true
                actionBtn.setOnClickListener(openOutcome)
            } else {
                // Starting a NEW trip requires an open attendance session —
                // tracking is bounded to clock-in → clock-out, so a clocked-out
                // staffer must clock in first. The card already reads "Clock In
                // First" in this state (see !canStartTrip above); make the tap
                // agree by sending them to clock in instead of silently opening
                // navigation. An already in-progress trip stays openable so
                // mid-trip staff aren't locked out of their live journey.
                val handler: (View) -> Unit =
                    if (!isInProgress && !canStartTrip) {
                        { openClockInForTrip(visit) }
                    } else {
                        { openTripNavigationForVisit(visit) }
                    }
                itemView.isClickable = true
                itemView.isFocusable = true
                itemView.setOnClickListener(handler)
                actionBtn.isClickable = true
                actionBtn.setOnClickListener(handler)
            }
        }

        applyItemSpacing(itemView, index, total)
        return itemView
    }

    private fun createAssignedPlaceItem(place: AssignedPlace, index: Int, total: Int): View {
        val itemView = layoutInflater.inflate(R.layout.item_home_today_visit, binding.visitListContent, false)
        val title = itemView.findViewById<TextView>(R.id.tvVisitItemTitle)
        val time = itemView.findViewById<TextView>(R.id.tvVisitItemTime)
        val actionBtn = itemView.findViewById<LinearLayout>(R.id.btnVisitItemAction)
        val action = itemView.findViewById<TextView>(R.id.tvVisitItemActionLabel)
        val actionIcon = itemView.findViewById<ImageView>(R.id.ivVisitItemActionIcon)
        val avatar = itemView.findViewById<TextView>(R.id.tvVisitItemAvatar)
        val staffName = itemView.findViewById<TextView>(R.id.tvVisitItemStaffName)
        val staffRole = itemView.findViewById<TextView>(R.id.tvVisitItemStaffRole)
        val statusPill = itemView.findViewById<LinearLayout>(R.id.visitItemStatusPill)
        val statusText = itemView.findViewById<TextView>(R.id.tvVisitItemStatus)
        val distance = itemView.findViewById<TextView>(R.id.tvVisitItemDistance)
        val eta = itemView.findViewById<TextView>(R.id.tvVisitItemEta)

        bindTripCardHeader(avatar, staffName, staffRole, place.name)
        // Place name is already shown in the header — body Type cell calls
        // out the row kind ("Assigned place") instead of repeating it.
        title.text = "Assigned place"
        // "Location" cell — the assigned place's address (else its name).
        time.text = place.address?.takeIf { it.isNotBlank() }
            ?: place.name.takeIf { it.isNotBlank() }
            ?: "Location not set"
        distance.text = if (place.lat != null && place.lng != null) "Open route" else "Not mapped"
        eta.text = "After start"
        statusText.text = "Ready"
        statusPill.background = requireContext().getDrawable(R.drawable.bg_home_trip_status_ready)
        statusText.setTextColor(android.graphics.Color.parseColor("#169B2F"))
        action.text = "Start Trip"
        actionBtn.background = requireContext().getDrawable(R.drawable.bg_home_trip_action_ready)
        action.setTextColor(android.graphics.Color.WHITE)
        actionIcon.visibility = View.VISIBLE

        val openNav: (View) -> Unit = { openTripNavigationForPlace(place) }
        itemView.isClickable = true
        itemView.isFocusable = true
        itemView.setOnClickListener(openNav)
        actionBtn.isClickable = true
        actionBtn.setOnClickListener(openNav)

        applyItemSpacing(itemView, index, total)
        return itemView
    }

    private fun bindTripCardHeader(
        avatar: TextView,
        nameView: TextView,
        roleView: TextView,
        clientName: String,
    ) {
        val name = formatPersonName(clientName.ifBlank { "Client" })
        avatar.text = name.firstOrNull()?.uppercase() ?: "M"
        nameView.text = name
        roleView.visibility = View.GONE
    }

    /** "1st", "2nd", "3rd", "4th"… for the "rescheduled Nth time" notice. */
    private fun ordinal(n: Int): String {
        val suffix = if (n % 100 in 11..13) {
            "th"
        } else {
            when (n % 10) {
                1 -> "st"
                2 -> "nd"
                3 -> "rd"
                else -> "th"
            }
        }
        return "$n$suffix"
    }

    private fun formatPersonName(rawName: String): String {
        return rawName.lowercase().split(" ").filter { it.isNotBlank() }
            .joinToString(" ") { part -> part.replaceFirstChar { it.titlecase() } }
            .ifBlank { "Client" }
    }

    /**
     * Open the granular fleet-driver trip flow (reusing the agency driver
     * detail in internal mode) for an internal fleet driver's assigned trip.
     * Mirrors [openFleetAllocate]'s pattern — the detail re-fetches phase/onSite
     * from the mms-fleet endpoints, so the initial args only drive first paint.
     */
    private fun openFleetDriverDetail(visit: TodayVisit) {
        val whenText = listOfNotNull(
            visit.scheduledDate.takeIf { it.isNotBlank() },
            visit.scheduledStartTime?.takeIf { it.isNotBlank() },
        ).joinToString(" · ")
        val today = com.manjugroups.m_connect.util.VisitExpiry.todayInIndia()
        parentFragmentManager.pushDetail(
            com.manjugroups.m_connect.ui.library.AgencyDriverTripDetailFragment.newInstance(
                id = visit.id,
                title = visit.placeName ?: "Site visit",
                whenText = whenText,
                address = visit.placeAddress.orEmpty(),
                pickupLat = visit.placeLat,
                pickupLng = visit.placeLng,
                vehicle = "",
                phase = visit.status,
                canOperateToday = visit.scheduledDate == today,
                internal = true,
            ),
        )
    }

    private fun openDriverTripDetail(visit: TodayVisit) {
        val whenText = listOfNotNull(
            visit.scheduledDate.takeIf { it.isNotBlank() },
            visit.scheduledStartTime?.takeIf { it.isNotBlank() },
        ).joinToString(" · ")

        // The detail screen can't rebuild the navigation args, so it asks us
        // to do it when the driver taps Continue.
        parentFragmentManager.setFragmentResultListener(
            DriverTripDetailFragment.RESULT_OPEN_NAVIGATION,
            viewLifecycleOwner,
        ) { _, bundle ->
            val id = bundle.getString("visitId")
            if (id == visit.id) openTripNavigationForVisit(visit)
        }

        parentFragmentManager.pushDetail(
            DriverTripDetailFragment.newInstance(
                visitId = visit.id,
                title = visit.placeName ?: "Site visit",
                whenText = whenText,
                address = visit.placeAddress.orEmpty(),
                status = visit.status,
                scheduledDate = visit.scheduledDate,
                lat = visit.placeLat,
                lng = visit.placeLng,
            ),
        )
    }

    private fun openTripNavigationForVisit(visit: TodayVisit) {
        val fragment = TripNavigationFragment.forVisit(
            visitId = visit.id,
            placeName = visit.placeName,
            placeAddress = visit.placeAddress,
            destLat = visit.placeLat,
            destLng = visit.placeLng,
            status = visit.status,
            tripType = visit.tripType,
            clientPlaceVisitId = visit.clientPlaceVisitId,
            cpClientMet = visit.cpVisit?.clientMet,
            cpOutcome = visit.cpVisit?.outcome,
            visitCategory = visit.visitCategory,
            cpType = visit.cpVisit?.cpType,
            clientMobile = visit.leadPhone,
            lmoName = visit.lmoName,
            fieldStaffName = visit.bdoName,
            deadline = com.manjugroups.m_connect.util.VisitDeadline.format(
                visit.scheduledDate,
                visit.scheduledEndTime ?: visit.scheduledStartTime,
            ),
        )
        parentFragmentManager.pushDetail(fragment)
    }

    private fun openCompletedVisitDetail(visit: TodayVisit) {
        val fragment = com.manjugroups.m_connect.ui.marketing
            .CompletedVisitDetailFragment.forVisit(visit)
        parentFragmentManager.pushDetail(fragment)
    }

    /**
     * Opens the right post-arrival flow directly from the home card.
     * Branches per cpType so the three special types
     * (gift_distribution / old_client / collection_cp) go to their
     * dedicated sheets — opening the default booking-outcome sheet
     * here is wrong UI for those flows. For special types we hop into
     * the trip-detail screen where the per-cpType handlers already
     * live; for sv_cum_cp / follow_up / booking_cp we open the
     * outcome sheet inline as before.
     *
     * Only used once the visit is arrival-verified (status == arrived),
     * so no further OTP/photo step is needed.
     */
    private fun openCpOutcomeSheetForVisit(visit: TodayVisit) {
        // The trip screen owns the explicit outcome payload and final approval
        // response. A standalone form here drops locked-SV confirmation results.
        openTripNavigationForVisit(visit)
    }

    /**
     * Open the outcome sheet for a pure site visit (fleet completed offline).
     * Two-step flow:
     *   1. AdminFleetCompleteOfflineSheet — trip details (package price,
     *      distance, driver, phone, toll). Required/optional fields match
     *      the admin fleet tab.
     *   2. CompleteCpVisitBottomSheet.forSiteVisit() — outcome (Booking /
     *      Postpone / Not Interested).
     *
     * If trip details were already filled by the admin (e.g. the admin
     * marked this SV as completed offline), the pre-filled values show
     * in the sheet; the site incharge can review/update before proceeding.
     */
    private fun openCpOutcomeSheetForSiteVisit(visit: TodayVisit) {
        val svId = visit.id
        if (svId.isNullOrBlank()) return

        // Build a minimal AdminTrip so the existing sheet can pre-fill.
        val adminTrip = com.manjugroups.m_connect.ui.library.AdminFleetTripsFragment.AdminTrip(
            id = svId,
            time = listOfNotNull(
                visit.scheduledDate,
                visit.scheduledStartTime?.takeIf { it.isNotBlank() },
            ).joinToString(" \u2022 "),
            clientName = visit.leadName?.trim()?.takeIf { it.isNotBlank() } ?: "Unknown",
            address = visit.placeAddress?.trim()?.takeIf { it.isNotBlank() }
                ?: visit.placeName?.trim()?.takeIf { it.isNotBlank() }
                ?: "Address pending",
            attendees = "\u2014",
            vehicleType = visit.vehiclePreference ?: "",
            lmoName = null,
            status = "Expired",
            expired = true,
        )

        // Step 1: trip details
        com.manjugroups.m_connect.ui.library.AdminFleetCompleteOfflineSheet
            .newInstance(adminTrip, emptyList()) { result ->
                // Submit trip details to backend, then open outcome sheet.
                val token = session.bearerToken
                if (token.isBlank()) {
                    com.manjugroups.m_connect.ui.common.AppToast.makeText(
                        requireContext(),
                        "Session expired \u2014 sign in again.",
                        com.manjugroups.m_connect.ui.common.AppToast.LENGTH_SHORT,
                    ).show()
                    return@newInstance
                }
                viewLifecycleOwner.lifecycleScope.launch {
                    val resp = runCatching {
                        val startPhotoId = uploadFleetDashboardProof(
                            result.startImageUri,
                            token,
                        )
                        val endPhotoId = uploadFleetDashboardProof(
                            result.endImageUri,
                            token,
                        )
                        fleetApi.completeOfflineMms(
                            token,
                            com.manjugroups.m_connect.network.CompleteOfflineTripRequest(
                                siteVisitId = svId,
                                packageAmount = result.packageAmount,
                                hillCharge = result.hillCharge,
                                outstationCharge = result.outstationCharge,
                                permitCharge = result.permitCharge,
                                permitTax = result.permitTax,
                                distanceKm = result.distanceKm,
                                driverName = result.driverName,
                                driverPhone = result.driverPhone,
                                fleetType = result.fleetType,
                                vehicleId = result.vehicleId,
                                agencyName = result.agencyName,
                                standingTimeMinutes = result.standingTimeMinutes,
                                standingWithAc = result.standingWithAc,
                                startKm = result.startKm,
                                endKm = result.endKm,
                                startPhotoIds = startPhotoId?.let(::listOf),
                                endPhotoIds = endPhotoId?.let(::listOf),
                            ),
                        )
                    }.getOrNull()
                    if (_binding == null) return@launch
                    if (resp?.success == true) {
                        com.manjugroups.m_connect.ui.common.AppToast.makeText(
                            requireContext(),
                            "Trip details saved.",
                            com.manjugroups.m_connect.ui.common.AppToast.LENGTH_SHORT,
                        ).show()
                        // Step 2: outcome sheet
                        CompleteCpVisitBottomSheet
                            .forSiteVisit(siteVisitId = svId)
                            .showOnce(parentFragmentManager, "fleet_sv_outcome")
                    } else {
                        com.manjugroups.m_connect.ui.common.AppToast.makeText(
                            requireContext(),
                            resp?.error ?: "Could not save trip details.",
                            com.manjugroups.m_connect.ui.common.AppToast.LENGTH_LONG,
                        ).show()
                    }
                }
            }
            .showOnce(parentFragmentManager, "fleet_sv_trip_details")
    }

    private fun openTripNavigationForPlace(place: AssignedPlace) {
        val fragment = TripNavigationFragment.forPlace(
            placeId = place.id,
            placeName = place.name,
            placeAddress = place.address,
            destLat = place.lat,
            destLng = place.lng
        )
        parentFragmentManager.pushDetail(fragment)
    }

    private fun applyItemSpacing(itemView: View, index: Int, total: Int) {
        val params = itemView.layoutParams as? LinearLayout.LayoutParams
            ?: LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        params.bottomMargin = if (index == total - 1) 0 else dpToPx(10)
        itemView.layoutParams = params
    }

    private fun formatVisitTimeOrDate(visit: TodayVisit): String {
        val startRaw = visit.scheduledStartTime
        val endRaw = visit.scheduledEndTime
        val start = startRaw?.let { formatTimeValue(it) }
        val end = endRaw?.let { formatTimeValue(it) }

        if (!start.isNullOrBlank() && !end.isNullOrBlank()) return "$start - $end"
        if (!start.isNullOrBlank()) return start
        if (!end.isNullOrBlank()) return end

        // Fallback: if scheduledDate contains a datetime, show time; else show date.
        val embeddedTime = visit.scheduledDate.let { formatTimeValue(it) }
        if (!embeddedTime.isNullOrBlank()) return embeddedTime

        return formatVisitDate(visit.scheduledDate)
    }

    private fun formatVisitDate(scheduledDate: String?): String {
        if (scheduledDate.isNullOrBlank()) return "Today"
        val parsed = runCatching {
            // Try ISO 8601 first, then plain date
            val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.getDefault())
            iso.isLenient = false
            iso.parse(scheduledDate.substringBefore(".").substringBefore("Z"))
        }.getOrNull() ?: runCatching {
            val plain = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
            plain.isLenient = false
            plain.parse(scheduledDate.take(10))
        }.getOrNull() ?: return "Today"
        return SimpleDateFormat("dd MMM yyyy", Locale.getDefault()).format(parsed)
    }

    private fun formatTimeValue(raw: String): String? {
        val value = raw.trim()
        if (value.isBlank()) return null

        // ISO 8601 datetime: extract time after the 'T' separator before any regex
        // (word-boundary \b fails between 'T' and a digit, and timezone '+HH:MM' can false-match)
        val isoMatch = Regex("""^\d{4}-\d{2}-\d{2}T(\d{2}):(\d{2})""").find(value)
        if (isoMatch != null) {
            val hour24 = isoMatch.groupValues[1].toIntOrNull() ?: return null
            val minute = isoMatch.groupValues[2]
            val hour12 = when {
                hour24 == 0 -> 12
                hour24 > 12 -> hour24 - 12
                else -> hour24
            }
            val suffix = if (hour24 < 12) "AM" else "PM"
            return String.format(Locale.getDefault(), "%02d:%s %s", hour12, minute, suffix)
        }

        val amPmMatch = Regex("(?i)\\b(\\d{1,2}:\\d{2})(?::\\d{2})?\\s*(AM|PM)\\b").find(value)
        if (amPmMatch != null) {
            return "${amPmMatch.groupValues[1]} ${amPmMatch.groupValues[2].uppercase(Locale.getDefault())}"
        }

        val h24Match = Regex("\\b([01]?\\d|2[0-3]):([0-5]\\d)(?::[0-5]\\d)?\\b").find(value)
        if (h24Match != null) {
            val hour24 = h24Match.groupValues[1].toIntOrNull() ?: return null
            val minute = h24Match.groupValues[2]
            val hour12 = when {
                hour24 == 0 -> 12
                hour24 > 12 -> hour24 - 12
                else -> hour24
            }
            val suffix = if (hour24 < 12) "AM" else "PM"
            return String.format(Locale.getDefault(), "%02d:%s %s", hour12, minute, suffix)
        }

        return null
    }

    private fun dpToPx(dp: Int): Int {
        val density = resources.displayMetrics.density
        return (dp * density).toInt()
    }

    private fun loadUnreadNotifications() {
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching {
                api.getUnreadNotificationCount(session.bearerToken)
            }.onSuccess { response ->
                if (_binding == null) return@onSuccess
                val unreadCount = response.unreadCount
                binding.homeHeader.setBellBadgeCount(unreadCount)
            }
        }
    }

    private var selectedTab = "all"

    private fun setupMarketingOverview() {
        val root = _binding?.root ?: return
        
        // Populate Grid Cards
        fun bindMarketingCard(card: View?, title: String, value: String, trend: String?, trendUp: Boolean, iconRes: Int, colorHex: String, animate: Boolean) {
            card?.findViewById<TextView>(R.id.tvKpiTitle)?.text = title
            
            val tvValue = card?.findViewById<TextView>(R.id.tvKpiValue)
            tvValue?.text = value
            tvValue?.setTextColor(android.graphics.Color.parseColor(colorHex))
            
            card?.findViewById<TextView>(R.id.tvTrendValue)?.text = trend
            card?.findViewById<ImageView>(R.id.ivKpiIcon)?.setImageResource(iconRes)
            
            val tvTrendText = card?.findViewById<TextView>(R.id.tvTrendValue)
            val arrow = card?.findViewById<ImageView>(R.id.ivTrendArrow)
            // No baseline to compare against → show no pill at all. A "↗ 12%"
            // under a value we don't have is decoration that reads as data.
            tvTrendText?.visibility = if (trend == null) View.GONE else View.VISIBLE
            arrow?.visibility = if (trend == null) View.GONE else View.VISIBLE
            if (trend != null) tvTrendText?.text = trend
            val trendColor = if (trendUp) android.graphics.Color.parseColor("#10B981") else android.graphics.Color.parseColor("#EF4444")
            arrow?.setColorFilter(trendColor)
            tvTrendText?.setTextColor(trendColor)

            // Animation
            val anim = android.view.animation.AnimationUtils.loadAnimation(requireContext(), R.anim.anim_jump_in)
            anim.startOffset = ((card?.id ?: 0) % 5) * 50L // Stagger slightly
            card?.findViewById<ImageView>(R.id.ivKpiIcon)?.startAnimation(anim)
        }

        // These six tiles shipped with hardcoded demo figures ("984", "₹1.85
        // Cr") that read exactly like live data — on a management dashboard
        // that is worse than showing nothing, because the numbers get acted on.
        // The three the dashboard endpoint actually answers for are bound to
        // it below (see bindOverviewCards, re-run whenever the day's data
        // lands or the date changes). The three it does NOT return —
        // bookings, collections, booking value — render as "–" until the
        // backend carries them, rather than inventing a figure.
        // Team Performance (web Insights cards) in place of the KPI tiles.
        root.findViewById<TeamPerformanceView>(R.id.teamPerformance)?.let { tp ->
            tp.bind(viewLifecycleOwner, session.staffId) { session.bearerToken }
            if (session.canViewVpDashboard()) tp.load()
        }
        bindMarketingCard(root.findViewById(R.id.cardTotalCalls), "Total Calls", "–", null, true, R.drawable.ic_3d_calls, "#3B82F6", true)
        bindMarketingCard(root.findViewById(R.id.cardHotLeads), "Hot Leads", "–", null, true, R.drawable.ic_3d_hot, "#10B981", true)
        bindMarketingCard(root.findViewById(R.id.cardSiteVisits), "Site Visits", "–", null, true, R.drawable.ic_3d_sv, "#8B5CF6", true)
        bindMarketingCard(root.findViewById(R.id.cardBookings), "Bookings", "–", null, true, R.drawable.ic_3d_bookings, "#F59E0B", true)
        bindMarketingCard(root.findViewById(R.id.cardCollection), "Collection", "–", null, true, R.drawable.ic_3d_collection, "#10B981", false)
        bindMarketingCard(root.findViewById(R.id.cardBookingValue), "Booking Value", "–", null, true, R.drawable.ic_3d_value, "#3B82F6", false)
        bindOverviewCards()

        // Funnel. This card shipped with the same hardcoded demo figures as
        // the tiles above it (984 → 541 → 239 → 37 → 15 → 2), so on a day
        // with 0 calls it still drew a busy funnel. It is now bound to the
        // dashboard response in bindFunnel(), stage for stage the same as the
        // iOS Home funnel ("Interested" = warm + hot leads).
        FUNNEL_STAGES.forEachIndexed { i, stage ->
            val row = root.findViewById<View>(FUNNEL_ROW_IDS[i]) ?: return@forEachIndexed
            row.findViewById<TextView>(R.id.tvFunnelLabel)?.text = stage.label
            row.findViewById<View>(R.id.vFunnelDot)?.backgroundTintList =
                android.content.res.ColorStateList.valueOf(Color.parseColor(stage.colorHex))
        }

        // Helper to create 3D clay morphism drawable
        fun createClayDrawable(colorHex: String): android.graphics.drawable.Drawable {
            val baseColor = android.graphics.Color.parseColor(colorHex)
            val cornerRadius = 32f

            val baseShape = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                setColor(baseColor)
                this.cornerRadius = cornerRadius
            }

            val highlight = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                colors = intArrayOf(android.graphics.Color.parseColor("#4DFFFFFF"), android.graphics.Color.TRANSPARENT)
                orientation = android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM
                this.cornerRadius = cornerRadius
            }

            val shadow = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                colors = intArrayOf(android.graphics.Color.TRANSPARENT, android.graphics.Color.parseColor("#4D000000"))
                orientation = android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM
                this.cornerRadius = cornerRadius
            }

            return android.graphics.drawable.LayerDrawable(arrayOf(baseShape, highlight, shadow))
        }

        // Animate funnel blocks assembling and apply clay background
        val funnelChart = root.findViewById<android.view.ViewGroup>(R.id.funnelChart)
        if (funnelChart != null) {
            // Set up LayoutAnimationController for staggered assembly animation
            val jumpAnim = android.view.animation.AnimationUtils.loadAnimation(requireContext(), R.anim.anim_jump_in)
            val controller = android.view.animation.LayoutAnimationController(jumpAnim, 0.2f)
            funnelChart.layoutAnimation = controller

            FUNNEL_STAGES.forEachIndexed { i, stage ->
                (funnelChart.getChildAt(i) as? TextView)?.background = createClayDrawable(stage.colorHex)
            }
            bindFunnel()
            funnelChart.startLayoutAnimation()
            
            // Add click interaction
            funnelChart.setOnClickListener {
                funnelChart.startLayoutAnimation()
            }
        }
        
        val funnelCard = root.findViewById<View>(R.id.funnelCard)
        funnelCard?.startAnimation(
            android.view.animation.AnimationUtils.loadAnimation(requireContext(), R.anim.anim_jump_in)
        )
        funnelCard?.setOnClickListener {
            funnelChart?.startLayoutAnimation()
        }

        // Date filter. This pill used to open its own picker and then only
        // relabel ITSELF — it never touched the date the tiles are fetched
        // for, and the label started life as a hardcoded "18 JUL 2026" in the
        // layout, so the dashboard advertised a day months in the past while
        // showing something else entirely. It now shares the one piece of
        // state the fetch actually reads (vpSelectedDate) and reloads.
        root.findViewById<View>(R.id.llOverviewDateFilter)?.setOnClickListener {
            showDashDatePicker()
        }
        applyOverviewDateLabel()

        // Team filter left exactly as it was — it opens a sheet whose only
        // option is "All Teams". Out of scope here, but flagging it: there is
        // no per-team dashboard fetch behind it, so it is a stub.
        root.findViewById<View>(R.id.llOverviewTeamFilter)?.setOnClickListener {
            com.manjugroups.m_connect.ui.common.AppBottomSheets.showOptions(
                requireContext(),
                "Select Team",
                listOf(
                    com.manjugroups.m_connect.ui.common.AppBottomSheets.Option("All Teams") {}
                )
            )
        }

        // Conversion KPIs. Same story as the funnel: "55.0% ↑3.2%" was a
        // constant. The four ratios are computed in bindConversionKpis(), as
        // on iOS. The trend pill / sparkline had no data behind them and are
        // hidden rather than decorated.
        fun setupKpi(id: Int, title: String, iconRes: Int, colorHex: String) {
            val card = root.findViewById<View>(id) ?: return
            card.findViewById<TextView>(R.id.tvConversionTitle)?.text = title
            card.findViewById<TextView>(R.id.tvConversionValue)?.setTextColor(Color.parseColor(colorHex))
            card.findViewById<View>(R.id.llConversionTrend)?.visibility = View.GONE
            card.findViewById<View>(R.id.ivConversionChart)?.visibility = View.GONE
            card.findViewById<ImageView>(R.id.ivConversionBadge)?.setImageResource(iconRes)
        }
        setupKpi(R.id.kpiInterest, "Interest\nRate", R.drawable.ic_3d_interest, "#3B82F6")
        setupKpi(R.id.kpiWarmHot, "Warm to\nHot", R.drawable.ic_3d_warm_hot, "#EF4444")
        setupKpi(R.id.kpiHotSite, "Hot to\nSite Visit", R.drawable.ic_3d_hot_site, "#F59E0B")
        setupKpi(R.id.kpiSiteBooking, "Site Visit to\nBooking", R.drawable.ic_3d_site_booking, "#10B981")
        bindConversionKpis()
    }

    private class FunnelStage(
        val label: String,
        val colorHex: String,
        val count: (com.manjugroups.m_connect.network.MobileDashboardResponse) -> Int?,
    )

    /** Top-to-bottom stages of the day's funnel, each read off the dashboard
     *  response (the web executive dashboard slices the same fields). Bookings
     *  is nullable there — permission-gated / not yet deployed — so it can be
     *  "–" while the rest are numbers. */
    private val FUNNEL_STAGES = listOf(
        FunnelStage("Total Calls", "#3B82F6") { it.totalCalls },
        FunnelStage("Interested", "#06B6D4") { it.warm + it.hot },
        FunnelStage("Warm Leads", "#F59E0B") { it.warm },
        FunnelStage("Hot Leads", "#EF4444") { it.hot },
        FunnelStage("Site Visits", "#8B5CF6") { it.svVisitsFixed },
        FunnelStage("Bookings", "#10B981") { it.bookingCount },
    )
    private val FUNNEL_ROW_IDS = listOf(R.id.rowFunnel1, R.id.rowFunnel2, R.id.rowFunnel3, R.id.rowFunnel4, R.id.rowFunnel5, R.id.rowFunnel6)
    private val FUNNEL_BAR_IDS = listOf(R.id.funnelBar1, R.id.funnelBar2, R.id.funnelBar3, R.id.funnelBar4, R.id.funnelBar5, R.id.funnelBar6)

    /**
     * Writes the selected day's counts into the funnel card. Bar widths are
     * proportional to the stage's share of the widest stage (floor 32dp so a
     * zero still has a readable block), so the shape reflects the numbers
     * instead of a fixed taper that looked identical on every day. Before
     * data lands every stage shows "–".
     */
    private fun bindFunnel() {
        val root = _binding?.root ?: return
        val d = vpDashboardData
        val counts = FUNNEL_STAGES.map { stage -> d?.let(stage.count) }
        val top = counts.firstOrNull() ?: 0
        val widest = counts.filterNotNull().maxOrNull() ?: 0
        val density = resources.displayMetrics.density
        val maxW = (120 * density).roundToInt()
        val minW = (32 * density).roundToInt()
        counts.forEachIndexed { i, n ->
            val row = root.findViewById<View>(FUNNEL_ROW_IDS[i])
            row?.findViewById<TextView>(R.id.tvFunnelValue)?.text = n?.toString() ?: "–"
            row?.findViewById<TextView>(R.id.tvFunnelPercent)?.text = when {
                n == null || top == 0 -> "–"
                i == 0 -> "100%"
                else -> "%.1f%%".format(n * 100.0 / top)
            }
            val bar = root.findViewById<TextView>(FUNNEL_BAR_IDS[i]) ?: return@forEachIndexed
            bar.text = n?.toString() ?: "–"
            val w = if (n == null || widest == 0) minW else maxOf(minW, (maxW * n.toDouble() / widest).roundToInt())
            bar.layoutParams = bar.layoutParams.apply { width = w }
        }
    }

    /**
     * Ratios for the selected day, from the same counts as the funnel (iOS
     * parity): interested ÷ calls, hot ÷ warm, site visits ÷ hot, bookings ÷
     * site visits. A zero
     * denominator (or a missing bookings figure) is "–", never 0%.
     */
    private fun bindConversionKpis() {
        val root = _binding?.root ?: return
        val d = vpDashboardData
        fun ratio(num: Int?, den: Int?): String =
            if (num == null || den == null || den == 0) "–" else "%.1f%%".format(num * 100.0 / den)
        fun set(id: Int, text: String) {
            root.findViewById<View>(id)?.findViewById<TextView>(R.id.tvConversionValue)?.text = text
        }
        set(R.id.kpiInterest, ratio(d?.let { it.warm + it.hot }, d?.totalCalls))
        set(R.id.kpiWarmHot, ratio(d?.hot, d?.warm))
        set(R.id.kpiHotSite, ratio(d?.svVisitsFixed, d?.hot))
        set(R.id.kpiSiteBooking, ratio(d?.bookingCount, d?.svVisitsFixed))
    }

    /**
     * Send a staffer whose trip is blocked on attendance to the clock-in screen.
     * The [visit] they intended to start is remembered so that, once the punch
     * succeeds, [wireClockInForTripAutoStart] opens its trip navigation straight
     * away — they clocked in purposefully to start this trip.
     */
    private fun openClockInForTrip(visit: TodayVisit? = null) {
        pendingTripVisitAfterClockIn = visit
        com.manjugroups.m_connect.ui.common.AppToast.makeText(
            requireContext(),
            "Clock in to start your trip",
            com.manjugroups.m_connect.ui.common.AppToast.LENGTH_SHORT,
        ).show()
        parentFragmentManager.pushDetail(
            com.manjugroups.m_connect.ui.hr.ClockInAreaFragment.newInstance(visit?.id),
        )
    }

    /** The trip a clocked-out staffer tapped, pending a successful clock-in. */
    private var pendingTripVisitAfterClockIn: TodayVisit? = null

    /**
     * After a clock-in launched from a trip card succeeds, auto-open that trip's
     * navigation. Registered once; keyed off a DISTINCT result key so the HR
     * dashboard's own PUNCH_COMPLETED listener is untouched.
     */
    private fun wireClockInForTripAutoStart() {
        parentFragmentManager.setFragmentResultListener(
            com.manjugroups.m_connect.ui.hr.SelfieClockInDetailFragment
                .RESULT_KEY_CLOCK_IN_FOR_TRIP,
            viewLifecycleOwner,
        ) { _, bundle ->
            val targetId = bundle.getString(
                com.manjugroups.m_connect.ui.hr.SelfieClockInDetailFragment
                    .KEY_TARGET_VISIT_ID,
            )
            val visit = pendingTripVisitAfterClockIn
            pendingTripVisitAfterClockIn = null
            // Only continue if the succeeded clock-in matches the pending trip.
            if (visit != null && !targetId.isNullOrBlank() && visit.id == targetId) {
                openTripNavigationForVisit(visit)
            }
        }
    }

    // ── Fleet administrator dispatch queue ──────────────────────────────
    //
    // "Driver • Administration" gets the same Today's Trip surface as a
    // Transport driver, but filled with the allocation queue instead of their
    // own journeys: Pending / Assigned / In progress / Completed. Rendered
    // inline here rather than behind a separate
    // screen, so the main screen IS the dispatch view.
    private val fleetApi by lazy {
        com.manjugroups.m_connect.network.TravelDeskApi.create()
    }

    private suspend fun uploadFleetDashboardProof(
        uri: android.net.Uri?,
        token: String,
    ): String? {
        if (uri == null) return null
        val file = java.io.File.createTempFile(
            "fleet-proof-",
            ".jpg",
            requireContext().cacheDir,
        )
        return try {
            requireContext().contentResolver.openInputStream(uri).use { input ->
                requireNotNull(input) { "Could not read selected image" }
                file.outputStream().use { output -> input.copyTo(output) }
            }
            val contentType =
                requireContext().contentResolver.getType(uri) ?: "image/jpeg"
            StorageUploader.upload(
                api,
                token,
                file,
                contentType = contentType,
            ).storageId
        } finally {
            file.delete()
        }
    }
    private var fleetPending: List<com.manjugroups.m_connect.network.TravelDeskTrip> = emptyList()
    private var fleetAssigned: List<com.manjugroups.m_connect.network.TravelDeskTrip> = emptyList()
    private var fleetInProgress: List<com.manjugroups.m_connect.network.TravelDeskTrip> = emptyList()
    private var fleetCompleted: List<com.manjugroups.m_connect.network.TravelDeskTrip> = emptyList()
    private var fleetVehicles: List<com.manjugroups.m_connect.network.TravelDeskVehicle> = emptyList()
    private var fleetAgencies: List<com.manjugroups.m_connect.network.TravelDeskAgency> = emptyList()
    private var fleetLoadJob: kotlinx.coroutines.Job? = null
    private var fleetError: String? = null
    // Reusable pool of inflated dispatch cards. Switching tabs re-renders the
    // list, and inflating ItemAdminFleetTrip (nested weighted layouts) on every
    // switch is the expensive part — pooling means each tab switch only rebinds
    // existing views instead of parsing XML + building a view tree again.
    private val fleetCardPool =
        mutableListOf<com.manjugroups.m_connect.databinding.ItemAdminFleetTripBinding>()

    private fun loadFleetDispatch() {
        if (!session.isInternalFleetDispatcher) return
        val token = session.bearerToken
        if (token.isBlank()) return
        fleetLoadJob?.cancel()
        fleetLoadJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val pending = fleetApi.listMmsPending(token)
                val assigned = fleetApi.listMmsAssigned(token)
                val vehicles = fleetApi.listMmsVehicles(token)
                // External agencies for the "Assign from" toggle. Best-effort —
                // an older backend without this route just yields no agencies,
                // and the allocate sheet stays internal-only.
                val agencies = runCatching { fleetApi.listMmsAgencies(token) }
                    .getOrNull()?.rows.orEmpty()
                if (_binding == null) return@launch
                fleetError = null
                // Rows with no id can't be opened or allocated; drop them
                // rather than let one odd record break the screen.
                val pendingRows = pending.rows.filter { !it.id.isNullOrBlank() }
                val assignedRows = assigned.rows.filter { !it.id.isNullOrBlank() }
                // Keep assignment, active progress, pending details, and
                // completion in the same buckets used by MMS and Travel Desk.
                fleetPending = pendingRows
                fleetAssigned = assignedRows.filter {
                    homeFleetProgressState(it) == "assigned"
                }
                fleetInProgress = assignedRows.filter {
                    homeFleetProgressState(it) in setOf("ongoing", "pending")
                }
                fleetCompleted = assignedRows.filter {
                    homeFleetProgressState(it) == "completed"
                }
                fleetVehicles = vehicles.rows
                fleetAgencies = agencies.filter {
                    (it.status ?: "active").equals("active", ignoreCase = true)
                }
                renderFleetDispatch()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (_binding == null) return@launch
                fleetError = when {
                    e is java.net.UnknownHostException ||
                        e is java.net.ConnectException ||
                        e is java.net.SocketTimeoutException ->
                        "No internet connection. Pull to refresh."
                    (e as? retrofit2.HttpException)?.code() == 403 ->
                        "You don't have fleet permissions (marketing.fleet.view)."
                    (e as? retrofit2.HttpException)?.code() == 404 ->
                        "Fleet dispatch isn't available on this server yet."
                    else -> e.message ?: "Couldn't load trips"
                }
                renderFleetDispatch()
            }
        }
    }

    private fun fleetRowsForTab(): List<com.manjugroups.m_connect.network.TravelDeskTrip> =
        when (selectedTab) {
            "upcoming" -> fleetAssigned      // tab 2 = Assigned
            "in_progress" -> fleetInProgress
            "completed" -> fleetCompleted
            else -> fleetPending             // tab 1 = Pending
        }

    private fun homeFleetProgressState(
        trip: com.manjugroups.m_connect.network.TravelDeskTrip,
    ): String {
        val outcomeRecorded = !trip.outcome.isNullOrBlank()
        val tripComplete =
            outcomeRecorded &&
                (
                    trip.travelDeskTaskStatus.equals("completed", ignoreCase = true) ||
                        (
                            trip.travelDeskTaskStatus == null &&
                                trip.travelDeskEndedAt != null &&
                                trip.travelDeskProofPending != true
                            )
                    )
        if (tripComplete) return "completed"
        if (outcomeRecorded) return "pending"
        if (
            trip.travelDeskArrivedAt != null ||
            trip.travelDeskStartedAt != null ||
            trip.travelDeskOnSiteAt != null ||
            trip.travelDeskPickedFromSiteAt != null ||
            trip.travelDeskEndedAt != null
        ) {
            return "ongoing"
        }
        return "assigned"
    }

    private fun renderFleetDispatch() {
        if (_binding == null || !session.isInternalFleetDispatcher) return
        val rows = fleetRowsForTab()
        val c = binding.visitListContent

        binding.tvVisitCountBadge.visibility =
            if (rows.isNotEmpty()) View.VISIBLE else View.GONE
        binding.tvVisitCountBadge.text = rows.size.toString()

        if (rows.isEmpty()) {
            c.removeAllViews()
            c.visibility = View.GONE
            binding.visitEmptyContent.visibility = View.VISIBLE
            binding.tvVisitEmptyTitle.text = fleetError?.let { "Couldn't load trips" }
                ?: when (selectedTab) {
                    "upcoming" -> "No assigned trips"
                    "in_progress" -> "No trips in progress"
                    "completed" -> "No completed trips"
                    else -> "Nothing to allocate"
                }
            binding.tvVisitEmptySubtitle.text = fleetError
                ?: "Trips waiting for a vehicle will appear here."
            return
        }

        binding.visitEmptyContent.visibility = View.GONE
        c.visibility = View.VISIBLE
        // Reconcile in place: grow the pool to the row count (inflating only the
        // shortfall — nothing on a repeat switch), detach all, then re-attach +
        // rebind exactly `rows.size` pooled cards. No per-switch re-inflation.
        val inflater = layoutInflater
        while (fleetCardPool.size < rows.size) {
            fleetCardPool.add(
                com.manjugroups.m_connect.databinding.ItemAdminFleetTripBinding
                    .inflate(inflater, c, false),
            )
        }
        c.removeAllViews()
        rows.forEachIndexed { i, trip ->
            val card = fleetCardPool[i]
            bindFleetCard(card, trip)
            c.addView(card.root)
        }
    }

    /** Bind one dispatch card. Extracted so the pooled card views can be
     *  rebound on tab switch instead of re-inflated each time. */
    private fun bindFleetCard(
        card: com.manjugroups.m_connect.databinding.ItemAdminFleetTripBinding,
        trip: com.manjugroups.m_connect.network.TravelDeskTrip,
    ) {
        card.tvTripTime.text = listOfNotNull(
            trip.scheduledDate,
            (trip.scheduledTime ?: trip.pickupTime)?.takeIf { it.isNotBlank() },
        ).joinToString(" • ")
        // Client identity is the primary line. Prefer the resolved clientName
        // (newer backend), fall back to the lead's contact name (already live on
        // prod — the same field the web fleet page shows), then "Unknown".
        card.tvClientName.text =
            trip.clientName?.trim()?.takeIf { it.isNotBlank() }
                ?: trip.lead?.contactName?.trim()?.takeIf { it.isNotBlank() }
                ?: "Unknown"
        card.tvTripAddress.text = trip.pickupAddress?.trim()?.ifBlank { null }
            ?: trip.project?.name?.let { "Project: $it" }
            ?: "Address pending"
        card.tvAttendeesTag.text = trip.expectedAttendeeCount?.toString() ?: "—"
        // LMO (telecaller who created the visit) in place of the vehicle tag —
        // just the name (the person icon already conveys "LMO"), or an em-dash
        // when unresolved.
        card.tvLmoTag.text = trip.lmoName?.trim()?.takeIf { it.isNotBlank() } ?: "—"

        val isPending = selectedTab == "all"
        val isInProgress = selectedTab == "in_progress"
        val outcomeRecorded = !trip.outcome.isNullOrBlank()
        card.tvTripStatus.text = when {
            selectedTab == "completed" -> "Complete"
            isInProgress && outcomeRecorded -> "Pending details"
            isInProgress -> "Ongoing"
            selectedTab == "upcoming" -> "Assigned"
            else -> "Pending"
        }
        // Pooled cards are reused, so always reset the status colour.
        card.tvTripStatus.setTextColor(
            when {
                isInProgress && outcomeRecorded ->
                    android.graphics.Color.parseColor("#B54708")
                else -> android.graphics.Color.parseColor("#EA580C")
            },
        )
        val external = trip.travelAgency?.name?.isNotBlank() == true
        val showCompleteBtn =
            isInProgress &&
                outcomeRecorded &&
                !external &&
                session.canCompleteOfflineFleet()
        card.btnAllocate.visibility = if (isPending || showCompleteBtn) View.VISIBLE else View.GONE
        if (showCompleteBtn) {
            card.btnAllocate.text = "Complete"
            card.btnAllocate.setOnClickListener {
                openHomeFleetCompleteOffline(trip)
            }
        }
        // The chip row is three equal thirds only while an action is present.
        // Once hidden, leaving the two
        // survivors weighted stretched the "1" people pill to half the card.
        // Drop their weight so they wrap to content and sit left-aligned instead.
        val chipVisible = isPending || showCompleteBtn
        val peopleChip = card.tvAttendeesTag.parent as View
        listOf(peopleChip, card.lmoTagContainer).forEach { chip ->
            (chip.layoutParams as android.widget.LinearLayout.LayoutParams).also { lp ->
                if (chipVisible) {
                    lp.width = 0
                    lp.weight = 1f
                } else {
                    lp.width = android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                    lp.weight = 0f
                }
                chip.layoutParams = lp
            }
        }
        if (isPending) {
            card.btnAllocate.setOnClickListener { openFleetAllocate(trip) }
            card.assignmentInfo.visibility = View.GONE
            card.root.setOnClickListener { openFleetAllocate(trip) }
        } else {
            card.btnAllocate.setOnClickListener(null)
            // Assigned, in-progress, and completed cards surface who the trip
            // went to and how far it's progressed.
            bindFleetAssignmentInfo(card, trip)
            card.root.setOnClickListener { openFleetTripManage(trip) }
        }
    }

    /** Map a Home dispatch [TravelDeskTrip] to the admin trip shape the manage
     *  sheet renders, then open it (progress bar + details + reassign/remove). */
    private fun openFleetTripManage(
        trip: com.manjugroups.m_connect.network.TravelDeskTrip,
    ) {
        val date = trip.scheduledDate ?: "—"
        val timePart = trip.scheduledTime ?: trip.pickupTime ?: ""
        val timeLabel = if (timePart.isBlank()) date else "$date • $timePart"
        val pickup = trip.pickupAddress?.trim()?.ifBlank { null }
        val addressLine = pickup ?: trip.project?.name?.let { "Project: $it" } ?: "Address pending"
        val progress = when {
            trip.travelDeskEndedAt != null -> "Dropped"
            trip.travelDeskPickedFromSiteAt != null -> "Picked from site"
            trip.travelDeskOnSiteAt != null -> "On site"
            trip.travelDeskStartedAt != null -> "Picked from CP"
            trip.travelDeskArrivedAt != null -> "Reached client"
            else -> "Awaiting pickup"
        }
        val state = homeFleetProgressState(trip)
        val external = trip.travelAgency?.name?.isNotBlank() == true
        val adminTrip = com.manjugroups.m_connect.ui.library.AdminFleetTripsFragment.AdminTrip(
            id = trip.id.orEmpty(),
            time = timeLabel,
            clientName = trip.clientName?.trim()?.takeIf { it.isNotBlank() }
                ?: trip.lead?.contactName?.trim()?.takeIf { it.isNotBlank() }
                ?: "Unknown",
            address = addressLine,
            attendees = trip.expectedAttendeeCount?.toString() ?: "—",
            vehicleType = trip.vehiclePreference ?: "",
            lmoName = trip.lmoName?.trim()?.ifBlank { null },
            status = when (state) {
                "completed" -> "Completed"
                "ongoing" -> "Ongoing"
                "pending" -> "Pending details"
                else -> "Assigned"
            },
            driverName = trip.driverName?.trim()?.ifBlank { null },
            driverPhone = trip.driverPhone?.trim()?.ifBlank { null },
            allocatedVehicle = trip.vehicle?.vehicleNumber?.trim()?.ifBlank { null },
            progressLabel = progress,
            started =
                trip.travelDeskArrivedAt != null ||
                    trip.travelDeskStartedAt != null ||
                    trip.travelDeskOnSiteAt != null ||
                    trip.travelDeskPickedFromSiteAt != null ||
                    trip.travelDeskEndedAt != null,
            expired = false,
            outcomeRecorded = !trip.outcome.isNullOrBlank(),
            startKm = trip.travelDeskStartKm,
            endKm = trip.travelDeskEndKm,
            distanceKm = trip.travelDeskStartKm?.let { start ->
                trip.travelDeskEndKm?.let { end -> (end - start).takeIf { it >= 0.0 } }
            },
            startPhotoId = trip.travelDeskStartPhotoIds.firstOrNull(),
            endPhotoId = trip.travelDeskEndPhotoIds.firstOrNull(),
            packageAmount = trip.travelDeskPackageAmount,
            beta = trip.travelDeskBeta,
            beta2 = trip.travelDeskBeta2,
            tollAmount = trip.travelDeskTollAmount,
            totalAmount = trip.travelDeskTotalAmount,
            external = external,
            agencyName = trip.travelAgency?.name?.trim()?.ifBlank { null },
        )
        com.manjugroups.m_connect.ui.library.AdminFleetTripManageSheet.newInstance(
            trip = adminTrip,
            onReassign = { openFleetAllocate(trip) },
            onRemove = { removeFleetTripDriver(trip) },
            onComplete = if (!external) {
                { openHomeFleetCompleteOffline(trip) }
            } else {
                null
            },
            onOpenDriverLink = null,
            onCopyDriverLink = null,
            onResendDriverWhatsapp = null,
            onUpdateTripStatus = null,
            onProgressAction = { action, km, toll, beta ->
                submitHomeFleetProgressAction(trip, action, km, toll, beta)
            },
        ).showOnce(parentFragmentManager, "home_fleet_manage")
    }

    private fun removeFleetTripDriver(
        trip: com.manjugroups.m_connect.network.TravelDeskTrip,
    ) {
        val siteVisitId = trip.id?.takeIf { it.isNotBlank() } ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            val resp = runCatching {
                fleetApi.unassignMms(
                    session.bearerToken,
                    com.manjugroups.m_connect.network.TravelDeskDriverTripRequest(siteVisitId),
                )
            }.getOrNull()
            if (_binding == null) return@launch
            val external = trip.travelAgency?.name?.isNotBlank() == true
            if (resp?.success == true) {
                com.manjugroups.m_connect.ui.common.AppToast.makeText(
                    requireContext(),
                    if (external) "Agency removed — back to Pending."
                    else "Driver removed — back to Pending.",
                    com.manjugroups.m_connect.ui.common.AppToast.LENGTH_SHORT,
                ).show()
                loadFleetDispatch()
            } else {
                com.manjugroups.m_connect.ui.common.AppToast.makeText(
                    requireContext(),
                    resp?.error
                        ?: if (external) "Could not remove the agency."
                        else "Could not remove the driver.",
                    com.manjugroups.m_connect.ui.common.AppToast.LENGTH_LONG,
                ).show()
            }
        }
    }

    private fun openHomeFleetCompleteOffline(
        trip: com.manjugroups.m_connect.network.TravelDeskTrip,
    ) {
        if (trip.outcome.isNullOrBlank()) {
            com.manjugroups.m_connect.ui.common.AppToast.makeText(
                requireContext(),
                "Record the Site Visit outcome before completing fleet details.",
                com.manjugroups.m_connect.ui.common.AppToast.LENGTH_SHORT,
            ).show()
            return
        }
        val date = trip.scheduledDate ?: "—"
        val timePart = trip.scheduledTime ?: trip.pickupTime ?: ""
        val timeLabel = if (timePart.isBlank()) date else "$date • $timePart"
        val pickup = trip.pickupAddress?.trim()?.ifBlank { null }
        val addressLine = pickup ?: trip.project?.name?.let { "Project: $it" } ?: "Address pending"
        val adminTrip = com.manjugroups.m_connect.ui.library.AdminFleetTripsFragment.AdminTrip(
            id = trip.id.orEmpty(),
            time = timeLabel,
            clientName = trip.clientName?.trim()?.takeIf { it.isNotBlank() }
                ?: trip.lead?.contactName?.trim()?.takeIf { it.isNotBlank() }
                ?: "Unknown",
            address = addressLine,
            attendees = trip.expectedAttendeeCount?.toString() ?: "—",
            vehicleType = trip.vehiclePreference ?: "",
            lmoName = trip.lmoName?.trim()?.ifBlank { null },
            status = "Pending details",
            driverName = trip.driverName?.trim()?.ifBlank { null },
            driverPhone = trip.driverPhone?.trim()?.ifBlank { null },
            allocatedVehicle = trip.vehicle?.vehicleNumber?.trim()?.ifBlank { null },
            progressLabel = "Pending details",
            started = trip.travelDeskStartedAt != null,
            expired = false,
            outcomeRecorded = true,
            startKm = trip.travelDeskStartKm,
            endKm = trip.travelDeskEndKm,
            distanceKm = trip.travelDeskStartKm?.let { start ->
                trip.travelDeskEndKm?.let { end -> (end - start).takeIf { it >= 0.0 } }
            },
            startPhotoId = trip.travelDeskStartPhotoIds.firstOrNull(),
            endPhotoId = trip.travelDeskEndPhotoIds.firstOrNull(),
            packageAmount = trip.travelDeskPackageAmount,
            beta = trip.travelDeskBeta,
            beta2 = trip.travelDeskBeta2,
            tollAmount = trip.travelDeskTollAmount,
            totalAmount = trip.travelDeskTotalAmount,
        )
        com.manjugroups.m_connect.ui.library.AdminFleetCompleteOfflineSheet.newInstance(adminTrip, fleetVehicles) { result ->
            submitHomeFleetCompleteOffline(trip, result)
        }.showOnce(parentFragmentManager, "home_fleet_complete_offline")
    }

    private fun submitHomeFleetCompleteOffline(
        trip: com.manjugroups.m_connect.network.TravelDeskTrip,
        result: com.manjugroups.m_connect.ui.library.CompleteOfflineTripResult,
    ) {
        val token = session.bearerToken
        if (token.isBlank()) {
            com.manjugroups.m_connect.ui.common.AppToast.makeText(
                requireContext(),
                "Session expired \u2014 sign in again.",
                com.manjugroups.m_connect.ui.common.AppToast.LENGTH_SHORT,
            ).show()
            return
        }
        viewLifecycleOwner.lifecycleScope.launch {
            val resp = runCatching {
                val startPhotoId = uploadFleetDashboardProof(
                    result.startImageUri,
                    token,
                )
                val endPhotoId = uploadFleetDashboardProof(
                    result.endImageUri,
                    token,
                )
                fleetApi.completeOfflineMms(
                    token,
                    com.manjugroups.m_connect.network.CompleteOfflineTripRequest(
                        siteVisitId = trip.id.orEmpty(),
                        packageAmount = result.packageAmount,
                        hillCharge = result.hillCharge,
                        outstationCharge = result.outstationCharge,
                        permitCharge = result.permitCharge,
                        permitTax = result.permitTax,
                        distanceKm = result.distanceKm,
                        driverName = result.driverName,
                        driverPhone = result.driverPhone,
                        fleetType = result.fleetType,
                        vehicleId = result.vehicleId,
                        agencyName = result.agencyName,
                        standingTimeMinutes = result.standingTimeMinutes,
                        standingWithAc = result.standingWithAc,
                        startKm = result.startKm,
                        endKm = result.endKm,
                        startPhotoIds = startPhotoId?.let(::listOf),
                        endPhotoIds = endPhotoId?.let(::listOf),
                    ),
                )
            }.getOrNull()
            if (_binding == null) return@launch
            if (resp?.success == true) {
                com.manjugroups.m_connect.ui.common.AppToast.makeText(
                    requireContext(),
                    "Trip details saved.",
                    com.manjugroups.m_connect.ui.common.AppToast.LENGTH_SHORT,
                ).show()
                loadFleetDispatch()
            } else {
                com.manjugroups.m_connect.ui.common.AppToast.makeText(
                    requireContext(),
                    resp?.error ?: "Could not complete this trip.",
                    com.manjugroups.m_connect.ui.common.AppToast.LENGTH_LONG,
                ).show()
            }
        }
    }

    /**
     * Advance a fleet trip through its lifecycle stage from the home-screen
     * manage sheet. Internal (MMS) trips use GeoTrackApi mms-fleet endpoints;
     * external (travel-desk) trips use TravelDeskApi driver endpoints.
     */
    @Suppress("UNUSED_PARAMETER")
    private fun submitHomeFleetProgressAction(
        trip: com.manjugroups.m_connect.network.TravelDeskTrip,
        action: String,
        km: Double?,
        toll: Double?,
        beta: Double?,
    ) {
        val token = session.bearerToken
        if (token.isBlank()) {
            com.manjugroups.m_connect.ui.common.AppToast.makeText(
                requireContext(),
                "Session expired \u2014 sign in again.",
                com.manjugroups.m_connect.ui.common.AppToast.LENGTH_SHORT,
            ).show()
            return
        }
        val sheet = parentFragmentManager.findFragmentByTag("home_fleet_manage")
            as? com.manjugroups.m_connect.ui.library.AdminFleetTripManageSheet

        val isExternal = trip.travelAgency?.name?.isNotBlank() == true
        val id = trip.id.orEmpty()

        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val auth = "Bearer $token"
                when (action) {
                    "reached" -> {
                        if (!isExternal) {
                            com.manjugroups.m_connect.network.GeoTrackApi.create()
                                .markMmsFleetDriverArrived(
                                    auth,
                                    com.manjugroups.m_connect.network.MmsFleetDriverSiteVisitRequest(id),
                                )
                        } else {
                            fleetApi.driverMarkArrived(
                                auth,
                                com.manjugroups.m_connect.network.TravelDeskDriverTripRequest(id),
                            )
                        }
                    }
                    "start" -> {
                        if (!isExternal) {
                            com.manjugroups.m_connect.network.GeoTrackApi.create()
                                .startMmsFleetDriverTrip(
                                    auth,
                                    com.manjugroups.m_connect.network.MmsFleetDriverStartRequest(
                                        siteVisitId = id,
                                        photoIds = emptyList(),
                                        startKm = km,
                                    ),
                                )
                        } else {
                            fleetApi.driverStartTrip(
                                auth,
                                com.manjugroups.m_connect.network.TravelDeskStartTripRequest(
                                    siteVisitId = id,
                                    otp = "0000",
                                    photoIds = emptyList(),
                                    startKm = km,
                                ),
                            )
                        }
                    }
                    "on_site" -> {
                        if (!isExternal) {
                            com.manjugroups.m_connect.network.GeoTrackApi.create()
                                .markMmsFleetDriverOnSite(
                                    auth,
                                    com.manjugroups.m_connect.network.MmsFleetDriverSiteVisitRequest(id),
                                )
                        } else {
                            fleetApi.driverMarkOnSite(
                                auth,
                                com.manjugroups.m_connect.network.TravelDeskDriverTripRequest(id),
                            )
                        }
                    }
                    "picked_from_site" -> {
                        if (!isExternal) {
                            com.manjugroups.m_connect.network.GeoTrackApi.create()
                                .markMmsFleetDriverPickedFromSite(
                                    auth,
                                    com.manjugroups.m_connect.network.MmsFleetDriverSiteVisitRequest(id),
                                )
                        } else {
                            fleetApi.driverMarkPickedFromSite(
                                auth,
                                com.manjugroups.m_connect.network.TravelDeskDriverTripRequest(id),
                            )
                        }
                    }
                    "end" -> {
                        if (!isExternal) {
                            com.manjugroups.m_connect.network.GeoTrackApi.create()
                                .endMmsFleetDriverTrip(
                                    auth,
                                    com.manjugroups.m_connect.network.MmsFleetDriverEndRequest(
                                        siteVisitId = id,
                                        photoIds = emptyList(),
                                        endKm = km,
                                    ),
                                )
                        } else {
                            fleetApi.driverEndTrip(
                                auth,
                                com.manjugroups.m_connect.network.TravelDeskEndTripRequest(
                                    siteVisitId = id,
                                    photoIds = emptyList(),
                                    endKm = km,
                                    tollAmount = toll,
                                    beta = beta,
                                ),
                            )
                        }
                    }
                }
                com.manjugroups.m_connect.ui.common.AppToast.makeText(
                    requireContext(),
                    "Progress updated",
                    com.manjugroups.m_connect.ui.common.AppToast.LENGTH_SHORT,
                ).show()
                sheet?.dismissAllowingStateLoss()
                loadFleetDispatch()
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                val msg = e.localizedMessage ?: "Update failed"
                sheet?.showProgressError(msg)
            }
        }
    }

    /**
     * Fill the assignment-tracking block on an Assigned/Completed dispatch
     * card. Works for both allocation sources: the in-house MMS fleet (a
     * vehicle + its driver, no agency) and an external agency (agency name +
     * the driver they allotted). Progress is read off the travel-desk stamps,
     * which both flows write.
     */
    private fun bindFleetAssignmentInfo(
        card: com.manjugroups.m_connect.databinding.ItemAdminFleetTripBinding,
        trip: com.manjugroups.m_connect.network.TravelDeskTrip,
    ) {
        card.assignmentInfo.visibility = View.VISIBLE

        val vehicleNo = trip.vehicle?.vehicleNumber?.takeIf { it.isNotBlank() }
        val agency = trip.travelAgency?.name?.takeIf { it.isNotBlank() }
        // An agency ref marks the trip as farmed out to an EXTERNAL agency;
        // otherwise it's the in-house (Internal / MFPL) fleet. Lead the line
        // with that source so the dispatcher can tell the two apart at a glance.
        val external = agency != null
        val source = if (external) "External" else "Internal"
        val detail = if (external) agency else vehicleNo
        card.tvAssignedVehicle.text =
            if (detail != null) "$source · $detail" else source

        val driver = trip.driverName?.takeIf { it.isNotBlank() }
        val phone = trip.driverPhone?.takeIf { it.isNotBlank() }
        card.tvAssignedDriver.text = when {
            driver != null && phone != null -> "$driver · $phone"
            driver != null -> driver
            else -> "Driver not set"
        }

        // Progress stamps only exist once the driver actually sets off. Before
        // that, "Awaiting pickup" was noise next to "Driver not set" — so show
        // the badge only once there's real progress to report and hide it while
        // the trip is still just assigned.
        val progress = when {
            trip.travelDeskEndedAt != null -> "Dropped"
            trip.travelDeskPickedFromSiteAt != null -> "Picked from site"
            trip.travelDeskOnSiteAt != null -> "On site"
            trip.travelDeskStartedAt != null -> "Picked from CP"
            trip.travelDeskArrivedAt != null -> "Reached client"
            else -> null
        }
        if (progress != null) {
            card.tvAssignedProgress.visibility = View.VISIBLE
            card.tvAssignedProgress.text = progress
        } else {
            card.tvAssignedProgress.visibility = View.GONE
        }
    }

    /**
     * Agencies for the allocate chooser. Prefer the dispatch/agencies feed;
     * when that's unavailable (older backend), fall back to the distinct
     * agencies already referenced by assigned/completed trips so the External
     * option still lists real agencies to allot to.
     */
    private fun fleetAllocateAgencies():
        List<com.manjugroups.m_connect.ui.library.AllocateAgencyOption> {
        val fromFeed = fleetAgencies.mapNotNull {
            val id = it.id?.takeIf { s -> s.isNotBlank() } ?: return@mapNotNull null
            com.manjugroups.m_connect.ui.library.AllocateAgencyOption(
                id = id,
                name = it.name?.takeIf { n -> n.isNotBlank() } ?: "Agency",
                phone = it.mobileNumber,
            )
        }
        if (fromFeed.isNotEmpty()) return fromFeed
        // Fallback: distinct travelAgency refs seen on assigned/completed trips.
        return (fleetAssigned + fleetCompleted)
            .mapNotNull { it.travelAgency }
            .mapNotNull { ref ->
                val id = ref.id?.takeIf { s -> s.isNotBlank() } ?: return@mapNotNull null
                com.manjugroups.m_connect.ui.library.AllocateAgencyOption(
                    id = id,
                    name = ref.name?.takeIf { n -> n.isNotBlank() } ?: "Agency",
                )
            }
            .distinctBy { it.id }
    }

    private fun openFleetAllocate(
        trip: com.manjugroups.m_connect.network.TravelDeskTrip,
    ) {
        val siteVisitId = trip.id?.takeIf { it.isNotBlank() } ?: return
        val options = fleetVehicles
            .filter { (it.status ?: "active").equals("active", ignoreCase = true) }
            .map {
                com.manjugroups.m_connect.ui.library.AllocateVehicleOption(
                    vehicleId = it.id,
                    label = listOfNotNull(it.vehicleNumber, it.type)
                        .joinToString(" · ")
                        .ifBlank { "Vehicle" },
                    defaultDriverName = it.defaultDriverName,
                    defaultDriverPhone = it.defaultDriverPhone,
                )
            }
        // Block only when there's nothing to assign at all — no vehicles AND no
        // agencies. With agencies available the dispatcher can still allot
        // externally even with no MFPL vehicle on file.
        if (options.isEmpty() && fleetAllocateAgencies().isEmpty()) {
            com.manjugroups.m_connect.ui.common.AppToast.makeText(
                requireContext(), "No active vehicles to allocate.",
                com.manjugroups.m_connect.ui.common.AppToast.LENGTH_SHORT,
            ).show()
            return
        }
        com.manjugroups.m_connect.ui.library.AllocateVehicleBottomSheet
            // Home dispatch is always the internal MMS fleet —
            // marketing.vehicles.list returns own + internal-agency
            // vehicles only — so per-trip pricing applies. The driver is fixed
            // to the vehicle's default (not editable) and the pickup time is
            // imported from the SV's scheduled time.
            .newInstance(
                options,
                lockDriverToVehicleDefault = true,
                fixedPickupTime = (trip.scheduledTime ?: trip.pickupTime)
                    ?.takeIf { it.isNotBlank() },
                // Always offer the Travel agency / MFPL chooser step.
                showSourceChoice = true,
                // Enables the "Assign from" toggle so the dispatcher can send the
                // trip to an external agency instead of an MFPL vehicle.
                agencies = fleetAllocateAgencies(),
            ) { result ->
                submitFleetAllocate(siteVisitId, result)
            }
            .showOnce(parentFragmentManager, "home_allocate_vehicle")
    }

    private fun submitFleetAllocate(
        siteVisitId: String,
        result: com.manjugroups.m_connect.ui.library.AllocateVehicleResult,
        allowOvercapacity: Boolean = false,
    ) {
        viewLifecycleOwner.lifecycleScope.launch {
            val external = result.assignMode == "external"
            val outcome = runCatching {
                if (external) {
                    // Allot to an external agency — sets travelAgencyId on the SV;
                    // the agency assigns the cab in Travel Desk.
                    fleetApi.allotMmsAgency(
                        session.bearerToken,
                        com.manjugroups.m_connect.network.AllotAgencyRequest(
                            siteVisitId = siteVisitId,
                            travelAgencyId = result.travelAgencyId.orEmpty(),
                        ),
                    )
                } else {
                    fleetApi.allocateMms(
                        session.bearerToken,
                        com.manjugroups.m_connect.network.AllocateTripRequest(
                            siteVisitId = siteVisitId,
                            vehicleId = result.vehicleId,
                            pickupTime = result.pickupTime,
                            driverName = result.driverName,
                            driverPhone = result.driverPhone,
                            allowOvercapacity = if (allowOvercapacity) true else null,
                        ),
                    )
                }
            }
            if (_binding == null) return@launch
            val resp = outcome.getOrNull()
            if (resp?.success == true) {
                com.manjugroups.m_connect.ui.common.AppToast.makeText(
                    requireContext(),
                    if (external) "Sent to Travel Desk." else "Trip allocated.",
                    com.manjugroups.m_connect.ui.common.AppToast.LENGTH_SHORT,
                ).show()
                loadFleetDispatch()
            } else {
                // Surface the REAL reason. Retrofit throws on non-2xx (a plain
                // body type, not Response<T>), so a 400/403 permission error or a
                // mutation rejection would otherwise collapse into a meaningless
                // "Allocation failed." Dig the backend's { error } out of the
                // HttpException body so the dispatcher sees exactly what failed.
                val msg = resp?.error
                    ?: outcome.exceptionOrNull()?.let { fleetErrorMessage(it) }
                    ?: "Allocation failed."
                val capacityQuestion = if (!external && !allowOvercapacity) {
                    com.manjugroups.m_connect.ui.library.FleetCapacityConfirm.question(msg)
                } else {
                    null
                }
                if (capacityQuestion != null) {
                    com.manjugroups.m_connect.ui.library.FleetCapacityConfirm.confirm(requireContext(), capacityQuestion) {
                        submitFleetAllocate(siteVisitId, result, allowOvercapacity = true)
                    }
                    return@launch
                }
                com.manjugroups.m_connect.ui.common.AppToast.makeText(
                    requireContext(), msg, com.manjugroups.m_connect.ui.common.AppToast.LENGTH_LONG,
                ).show()
            }
        }
    }

    /**
     * Turn a failed fleet API call into a human message. Retrofit throws
     * HttpException on any non-2xx; the backend puts the real reason in a
     * { "success": false, "error": "..." } body (e.g. a FORBIDDEN permission
     * message or "site visit not found"). Pull that out so the dispatcher sees
     * the actual cause instead of a generic failure toast.
     */
    private fun fleetErrorMessage(t: Throwable): String? = when (t) {
        is retrofit2.HttpException -> {
            val body = runCatching { t.response()?.errorBody()?.string() }.getOrNull()
            val parsed = body?.let {
                runCatching {
                    com.google.gson.JsonParser.parseString(it)
                        .asJsonObject.get("error")?.asString
                }.getOrNull()
            }
            // The backend's own capacity/timeout text, or no reason at all, gets
            // the shared wording for the status ("The server is busy right now…"
            // for 429). "Server rejected the request (429)." used to be shown,
            // and as a SUCCESS notice, because "rejected" reads as a decision.
            parsed?.takeIf {
                it.isNotBlank() && !com.manjugroups.m_connect.network.ApiErrors.isInfrastructureText(it)
            } ?: com.manjugroups.m_connect.network.ApiErrors.forStatus(t.code()).text
        }
        is java.io.IOException -> "Network error — check your connection."
        else -> null
    }

    private fun setupDriverTabs() {
        val clickListener = View.OnClickListener { v ->
            selectedTab = when (v.id) {
                R.id.tabUpcoming -> "upcoming"
                R.id.tabInProgress -> "in_progress"
                R.id.tabCompleted -> "completed"
                else -> "all"
            }
            updateTabSelectionVisuals()
            if (session.isInternalFleetDispatcher) {
                renderFleetDispatch()
            } else {
                (viewModel.uiState.value as? HomeUiState.Loaded)?.let { renderVisitCard(it) }
            }
        }
        binding.tabAll.setOnClickListener(clickListener)
        binding.tabUpcoming.setOnClickListener(clickListener)
        binding.tabInProgress.setOnClickListener(clickListener)
        binding.tabCompleted.setOnClickListener(clickListener)

        // One rounded track with three equal segments — the same segmented
        // control the fleet screen uses. Transport drivers used to get three
        // loose pills instead, which read as a different control for the same
        // job; only the labels differ by role now.
        binding.layoutDriverTabs.setBackgroundResource(
            R.drawable.bg_admin_trips_tabs_container,
        )
        val tabTrackPad = dpx(4)
        binding.layoutDriverTabs.setPadding(
            tabTrackPad, tabTrackPad, tabTrackPad, tabTrackPad,
        )
        if (session.isInternalFleetDispatcher) {
            binding.tabAll.text = "Pending"
            binding.tabUpcoming.text = "Assigned"
            binding.tabInProgress.apply {
                text = "In progress"
                visibility = View.VISIBLE
            }
            binding.tabCompleted.text = "Completed"
        } else {
            binding.tabInProgress.visibility = View.GONE
        }
        listOf(
            binding.tabAll,
            binding.tabUpcoming,
            binding.tabInProgress,
            binding.tabCompleted,
        )
            .forEach { tab ->
                tab.layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
                )
            }

        updateTabSelectionVisuals()
    }

    private fun updateTabSelectionVisuals() {
        val white = android.graphics.Color.WHITE
        val tabs = listOf(
            binding.tabAll to "all",
            binding.tabUpcoming to "upcoming",
            binding.tabInProgress to "in_progress",
            binding.tabCompleted to "completed",
        )

        run {
            // Segmented control: ONE white track (the parent), with only the
            // active segment drawing a filled pill. Inactive segments must have
            // no background at all — giving them the bordered "inactive pill"
            // drawable is what made this read as three separate pills instead
            // of one switch. Mirrors AdminFleetTripsFragment.applyFilter.
            val activeText = white
            val inactiveText = android.graphics.Color.parseColor("#475467")
            tabs.forEach { (tab, key) ->
                val isActive = selectedTab == key
                if (isActive) {
                    tab.setBackgroundResource(R.drawable.bg_my_trips_tab_active)
                    tab.backgroundTintList = android.content.res.ColorStateList
                        .valueOf(android.graphics.Color.parseColor("#0B61CA"))
                    tab.setTextColor(activeText)
                } else {
                    tab.setBackgroundResource(0)
                    tab.backgroundTintList = null
                    tab.setTextColor(inactiveText)
                }
                tab.typeface = androidx.core.content.res.ResourcesCompat.getFont(
                    requireContext(),
                    if (isActive) R.font.inter_semibold else R.font.inter_medium,
                )
                val vPad = dpx(8)
                tab.setPadding(0, vPad, 0, vPad)
            }
        }
    }

    /**
     * Driver / Executive view is auto-selected from the logged-in
     * staff's designation — see SessionManager.isDriverMode (mirrors
     * the web's `hasDriverDesignation` check). The old Executive /
     * Driver dropdown that let any operator flip this manually is
     * gone; this helper just shows the driver-only filter pills
     * when the current account actually IS a driver.
     */
    private fun setupRoleAdaptiveView() {
        // Drivers keep their three personal-trip filters. Fleet dispatchers get
        // the four-state allocation lifecycle, including In progress.
        binding.layoutDriverTabs.visibility =
            if (session.isDriverMode || session.isInternalFleetDispatcher) {
                View.VISIBLE
            } else {
                View.GONE
            }
    }

    private fun setupEdgeDragQr() {
        val screenWidth = resources.displayMetrics.widthPixels.toFloat()
        // Initialize the panel content offscreen to the right
        binding.panelContent.translationX = screenWidth

        if (!session.hasSeenEdgeQrTooltip) {
            (activity as? com.manjugroups.m_connect.MainActivity)?.setTabBarVisible(false)
            binding.edgeQrTourDimBg.alpha = 0f
            binding.edgeQrTourDimBg.visibility = android.view.View.VISIBLE
            binding.edgeQrTourDimBg.animate().alpha(1f).setDuration(400).setStartDelay(800).start()

            binding.edgeQrTooltip.alpha = 0f
            binding.edgeQrTooltip.visibility = android.view.View.VISIBLE
            binding.edgeQrTooltip.animate()
                .alpha(1f)
                .setStartDelay(800)
                .setDuration(400)
                .withEndAction {
                    // Not if it was dismissed while fading in.
                    if (!session.hasSeenEdgeQrTooltip) startFloatingAnimations()
                }
                .start()
        }

        val dismissTooltipAction = {
            if (_binding != null && (binding.edgeQrTooltip.visibility == android.view.View.VISIBLE || binding.edgeQrTourDimBg.visibility == android.view.View.VISIBLE)) {
                session.hasSeenEdgeQrTooltip = true
                stopFloatingAnimations()
                (activity as? com.manjugroups.m_connect.MainActivity)?.setTabBarVisible(true)
                // setStartDelay(0) matters: a ViewPropertyAnimator keeps its
                // settings between calls, and the fade-in set an 800 ms start
                // delay. Without resetting it the dismiss waited ~1 s before
                // anything moved, so a single tap on X looked ignored.
                binding.edgeQrTourDimBg.animate().cancel()
                binding.edgeQrTooltip.animate().cancel()
                binding.edgeQrTourDimBg.animate().alpha(0f).setStartDelay(0).setDuration(150).withEndAction {
                    if (_binding != null) binding.edgeQrTourDimBg.visibility = android.view.View.GONE
                }.start()
                binding.edgeQrTooltip.animate()
                    .alpha(0f)
                    .setStartDelay(0)
                    .setDuration(150)
                    .withEndAction {
                        if (_binding != null) {
                            binding.edgeQrTooltip.visibility = android.view.View.GONE
                        }
                    }
                    .start()
            }
        }

        binding.edgeQrTooltip.setOnClickListener { dismissTooltipAction() }
        binding.btnDismissTooltip.setOnClickListener { dismissTooltipAction() }
        // Clicking the outer screen (dim background) dismisses the onboarding tooltip.
        binding.edgeQrTourDimBg.setOnClickListener { dismissTooltipAction() }

        var startX = 0f
        var downTime = 0L

        binding.edgeDragHandle.setOnTouchListener { v, event ->
            if (_binding == null) return@setOnTouchListener false
            when (event.action) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    startX = event.rawX
                    downTime = System.currentTimeMillis()
                    binding.edgeQrPanel.visibility = android.view.View.VISIBLE
                    v.parent.requestDisallowInterceptTouchEvent(true)
                    true
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - startX
                    val dragDist = -dx
                    if (dragDist > 0) {
                        binding.panelBlurBg.alpha = (dragDist / 300f).coerceIn(0f, 1f)
                        binding.panelContent.translationX = (screenWidth - dragDist).coerceAtLeast(0f)
                    }
                    true
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    val dx = event.rawX - startX
                    val dragDist = -dx
                    val duration = System.currentTimeMillis() - downTime
                    
                    if (Math.abs(dragDist) < 15 && duration < 200) {
                        // Click / Tap detected
                        animatePanel(true)
                    } else if (dragDist > 120) {
                        // Dragged past threshold
                        animatePanel(true)
                    } else {
                        // Cancel / Spring back
                        animatePanel(false)
                    }
                    true
                }
                else -> false
            }
        }

        binding.panelBlurBg.setOnClickListener {
            animatePanel(false)
        }

        binding.btnOverlayQr.setOnClickListener {
            animatePanel(open = false, showTabBarOnClose = false)
            parentFragmentManager.pushDetail(com.manjugroups.m_connect.ui.library.frontdesk.QrScannerFragment())
        }
    }

    private fun animatePanel(open: Boolean, showTabBarOnClose: Boolean = true) {
        if (_binding == null) return
        val screenWidth = resources.displayMetrics.widthPixels.toFloat()
        if (open) {
            if (binding.edgeQrTooltip.visibility == android.view.View.VISIBLE || binding.edgeQrTourDimBg.visibility == android.view.View.VISIBLE) {
                session.hasSeenEdgeQrTooltip = true
                stopFloatingAnimations()
                binding.edgeQrTooltip.visibility = android.view.View.GONE
                binding.edgeQrTourDimBg.visibility = android.view.View.GONE
            }
            (activity as? com.manjugroups.m_connect.MainActivity)?.setTabBarVisible(false)
            binding.edgeQrPanel.visibility = android.view.View.VISIBLE
            binding.panelBlurBg.animate().alpha(1f).setDuration(250).start()
            binding.panelContent.animate().translationX(0f).setDuration(250).start()
            binding.edgeDragHandle.animate().translationX(binding.edgeDragHandle.width.toFloat()).setDuration(250).start()
        } else {
            if (showTabBarOnClose) {
                (activity as? com.manjugroups.m_connect.MainActivity)?.setTabBarVisible(true)
            }
            binding.panelBlurBg.animate().alpha(0f).setDuration(250).start()
            binding.edgeDragHandle.animate().translationX(0f).setDuration(250).start()
            binding.panelContent.animate().translationX(screenWidth).setDuration(250)
                .withEndAction {
                    if (_binding != null) {
                        binding.edgeQrPanel.visibility = android.view.View.GONE
                    }
                }
                .start()
        }
    }

    private fun startFloatingAnimations() {
        if (_binding == null || !isResumed || isHidden) return
        
        // 1. Tooltip horizontal float (moves left slightly and returns)
        val tooltipAnim = android.animation.ObjectAnimator.ofFloat(
            binding.edgeQrTooltip,
            "translationX",
            0f, -16f, 0f
        ).apply {
            duration = 2000
            repeatCount = 1
            interpolator = android.view.animation.AccelerateDecelerateInterpolator()
        }
        tooltipAnimator = tooltipAnim
        tooltipAnim.start()

        // 2. Handle horizontal float (moves left slightly and returns to nudge user)
        val handleAnim = android.animation.ObjectAnimator.ofFloat(
            binding.edgeDragHandle,
            "translationX",
            0f, -8f, 0f
        ).apply {
            duration = 2000
            repeatCount = 1
            interpolator = android.view.animation.AccelerateDecelerateInterpolator()
        }
        handleAnimator = handleAnim
        handleAnim.start()
    }

    private fun stopFloatingAnimations() {
        tooltipAnimator?.cancel()
        tooltipAnimator = null
        handleAnimator?.cancel()
        handleAnimator = null
        if (_binding != null) {
            binding.edgeQrTooltip.translationX = 0f
            binding.edgeDragHandle.translationX = 0f
        }
    }

    override fun onDestroyView() {
        stopDecorativeAnimations()
        cancelPendingVisitSkeleton()
        // A new view loads fresh visits anyway; no card is left waiting.
        refreshingVisitIds.clear()
        SkeletonUtils.stopAll()
        // Pooled dispatch cards hold views bound to this destroyed view tree.
        fleetCardPool.clear()
        super.onDestroyView()
        _binding = null
    }
}
