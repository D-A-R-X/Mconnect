package com.manjugroups.m_connect.ui.hr

import com.manjugroups.m_connect.ui.common.toastSafe

import android.app.Activity
import android.Manifest
import android.content.ClipData
import android.content.Intent
import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import android.graphics.Color
import android.location.Location
import android.os.Bundle
import android.provider.MediaStore
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.AnimationUtils
import android.widget.TextView
import com.manjugroups.m_connect.ui.common.AppToast as Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import com.manjugroups.m_connect.ui.common.applySmoothTransitions
import com.manjugroups.m_connect.ui.common.pushDetail
import com.manjugroups.m_connect.ui.common.applyShrinkableBlueHeaderBackground
import com.manjugroups.m_connect.ui.common.dismissRefresh
import com.manjugroups.m_connect.ui.common.setBottomCornerRadius
import com.manjugroups.m_connect.ui.common.setupPullToRefresh
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import com.manjugroups.m_connect.MainActivity
import com.manjugroups.m_connect.R
import com.manjugroups.m_connect.auth.SessionManager
import com.manjugroups.m_connect.databinding.FragmentHrDashboardBinding
import com.manjugroups.m_connect.network.ApiService
import com.manjugroups.m_connect.network.AttendanceRecord
import com.manjugroups.m_connect.network.HomeFenceData
import com.manjugroups.m_connect.ui.common.LocalCache
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.Calendar
import com.manjugroups.m_connect.ui.common.showOnce
import com.manjugroups.m_connect.ui.common.commitOnce

private const val FENCE_FIX_MAX_AGE_MS = 30_000L
private const val FENCE_FIX_TIMEOUT_MS = 8_000L

class HrDashboardFragment : Fragment() {

    private var _binding: FragmentHrDashboardBinding? = null
    private val binding get() = _binding!!
    private val flowViewModel: AttendanceFlowViewModel by activityViewModels()
    private val api = ApiService.create()
    private lateinit var session: SessionManager

    // Dates (yyyy-MM-dd) for which the user just submitted a remark/correction
    // from a day card on this screen. Drives the "Remark Submitted" badge so
    // the affordance reflects the pending request until the list reloads with
    // server-side state. Mirrors AttendanceHistoryFragment.
    private val submittedRemarkDates = mutableSetOf<String>()

    // Calendar.DAY_OF_WEEK values that are the staff's weekly-off, resolved
    // from their shift schedule. Gap days (no attendance row) that fall on one
    // of these render "Week Off" instead of defaulting to "Absent".
    private var weekoffWeekdays: Set<Int> = emptySet()
    private var pendingPunchMode: PunchMode? = null
    private var pendingPunchImageFile: File? = null
    private var pendingPunchImageUri: android.net.Uri? = null

    /**
     * Becomes true the first time the attendance card has rendered with real
     * (non-skeleton) content. Subsequent `state.isLoading=true` emissions —
     * e.g. the brief refresh after a punch — won't wipe the card to skeleton
     * again. Prevents the "whole container disappears and comes back"
     * flicker after a successful clock-in / clock-out.
     */
    private var hasShownAttendanceContentOnce = false
    private var isLaunchingCamera = false
    /** Last GPS fix used for the home-fence check, reused while fresh. */
    private var lastFenceFix: Location? = null
    /**
     * The home fence only gates Clock In, so GPS is read only while Clock In
     * is the available action — not while clocked in, and not after a mobile
     * clock-out (the screen then reads "Clocked Out" and nothing uses it).
     */
    private var fenceCheckNeeded = true
    /** True once a capture came back, so the dismiss callback can tell a
     *  confirmed selfie from the user backing out of the camera. */
    private var punchSelfieHandled = false
    private var isTodayLoading = true
    private var isHistoryLoading = true
    private var wasShowingSkeleton = false

    /**
     * Becomes true once the *initial* attendance load (today + history) has
     * fully resolved at least once. After that point the full skeleton is
     * never shown again: refreshes triggered by tab switches, pull-to-refresh
     * or post-punch reloads keep the clock-in summary card on screen and just
     * update its contents in place. Without this gate every `isHistoryLoading`
     * cycle wiped `cardAttendanceSummary` to skeleton, so the whole clock-in
     * section vanished and popped back on each refresh / tab return.
     */
    private var hasCompletedFirstAttendanceLoad = false
    private var recentHistoryRecords: List<AttendanceRecord> = emptyList()
    private var liveTickerJob: Job? = null
    // Fires just after midnight to reload attendance so the clocked-out Clock
    // Out lock clears for the new day.
    private var midnightRefreshJob: Job? = null
    // Reference to the dynamic "Today" history card's hours TextView, so the
    // live ticker can update it each second. Reset whenever the history list
    // is rebuilt.
    private var todayCardHoursView: TextView? = null

    // Home geofence enforcement. The web's hr.attendance.homeBlockEnabled
    // setting blocks punch-IN from inside the staff's home radius — instead
    // of letting them tap and bounce off a server error, we mirror the
    // check client-side and disable the button preemptively.
    //   homeFence            — last snapshot pulled from /home-fence; null
    //                          until the first fetch, treated as "no block"
    //                          while loading so we never falsely disable.
    //   isInsideHomeFence    — last computed boolean; drives both the
    //                          button enable state and the subtitle.
    //   geofenceWatcherJob   — re-checks distance every few seconds while
    //                          the user is on the dashboard.
    private var homeFence: HomeFenceData? = null
    private var isInsideHomeFence: Boolean = false
    private var geofenceWatcherJob: Job? = null

    // Re-polls today's attendance while the dashboard is visible so a punch
    // made OUTSIDE the app — a biometric gate punch in particular — flips the
    // clocked-in/out header without the staff having to leave and come back.
    // The status is server-authoritative; this just keeps it fresh.
    private var clockStatusWatcherJob: Job? = null
    // Live diagnostic for the fence — captured each watcher tick so the
    // subtitle can surface WHY enforcement isn't firing when staff
    // expect it (policy off / no GPS / outside radius / etc.).
    private var lastFenceStatus: String? = null

    private var pendingEntryAnimation = true
    private var hasPlayedEntryAnimation = false

    private val capturePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { permissions ->
        if (!isAdded || _binding == null) return@registerForActivityResult
        val cameraGranted = permissions[Manifest.permission.CAMERA] == true
        val fineGranted = permissions[Manifest.permission.ACCESS_FINE_LOCATION] == true
        val coarseGranted = permissions[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if (cameraGranted && (fineGranted || coarseGranted)) {
            launchSelfieCamera()
        } else {
            isLaunchingCamera = false
            Toast.makeText(
                requireContext(),
                "Camera and GPS permissions are required for punch.",
                Toast.LENGTH_SHORT,
            ).show()
        }
    }


    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentHrDashboardBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        session = SessionManager(requireContext())
        updateAttendanceLoadingUi()

        binding.hrScroll.setOnScrollChangeListener(androidx.core.widget.NestedScrollView.OnScrollChangeListener { _, _, scrollY, _, oldScrollY ->
            val dy = scrollY - oldScrollY
            if (dy > 10) {
                (activity as? com.manjugroups.m_connect.MainActivity)?.setBottomNavScrollState(false)
            } else if (scrollY <= 10) {
                (activity as? com.manjugroups.m_connect.MainActivity)?.setBottomNavScrollState(true)
            }
        })

        binding.btnClockInNow.setOnClickListener {
            // Button stays active visually so the user can always reach
            // for it. If they're inside their home fence, refuse the tap
            // and show the "You are at Home!" warning dialog.
            if (isInsideHomeFence) {
                HomeFenceWarningDialog.show(parentFragmentManager)
                return@setOnClickListener
            }
            parentFragmentManager.pushDetail(ClockInAreaFragment())
        }

        binding.btnOnDutyDisabled.setOnClickListener {
            Toast.makeText(
                requireContext(),
                "Please clock in first to start on duty.",
                Toast.LENGTH_SHORT
            ).show()
        }

        binding.btnOnDuty.setOnClickListener {
            if (session.isOnDuty) {
                completeOnDutyTrip()
            } else {
                OnDutyFormBottomSheet.newInstance().showOnce(parentFragmentManager, "on_duty_form")
            }
        }

        parentFragmentManager.setFragmentResultListener(
            OnDutyFormBottomSheet.RESULT_KEY,
            viewLifecycleOwner
        ) { _, bundle ->
            if (bundle.getBoolean(OnDutyFormBottomSheet.KEY_STARTED, false)) {
                updateOnDutyButtonUi()
                val isClockedIn = flowViewModel.uiState.value.isClockedIn
                updateHeaderTexts(isClockedIn, animateDynamicIsland = true)
            }
        }

        // Public Transport on-duty routes through the proof sheet; once the
        // travel proof is uploaded it hands the storageIds + note back here
        // and we close the trip with them attached.
        parentFragmentManager.setFragmentResultListener(
            OnDutyProofBottomSheet.RESULT_KEY,
            viewLifecycleOwner
        ) { _, bundle ->
            val ids = bundle.getStringArrayList(OnDutyProofBottomSheet.KEY_PROOF_IDS)
            val note = bundle.getString(OnDutyProofBottomSheet.KEY_PROOF_NOTE)
            finishOnDuty(proofPhotoIds = ids, proofNote = note)
        }

        binding.btnClockOut.setOnClickListener {
            // Show the SAME "Today" figure the dashboard card displays.
            // While the session is open the API's todayMinutes is 0 (it
            // only sums CLOSED sessions), so reading it directly made the
            // sheet say 00:00:00 even after hours on the clock. The card
            // instead runs a live ticker of `now - firstPunchIn`; mirror
            // that here so the confirm sheet and the card always agree.
            // Once clocked out, the ticker stops and todayMinutes holds
            // the real total, so we fall back to it. Standard workday =
            // 8h (480m); anything above lands in the overtime bucket.
            val state = flowViewModel.uiState.value
            val firstIso = state.firstPunchInIso
            val today = if (state.isClockedIn && !firstIso.isNullOrBlank()) {
                val firstMs = parseIsoMillisOrNull(firstIso)
                if (firstMs != null) {
                    ((System.currentTimeMillis() - firstMs).coerceAtLeast(0) / 60_000L).toInt()
                } else {
                    state.todayMinutes
                }
            } else {
                state.todayMinutes
            }
            val overtime = (today - 480).coerceAtLeast(0)
            // Badged in at the gate only: say that clocking out ends that day.
            val gateBadgedAt = if (state.startedAtGate && state.hasOpenPunchNow) {
                firstIso?.let(::formatIsoTime) ?: ""
            } else {
                null
            }
            ClockOutConfirmBottomSheet.newInstance(
                todayMinutes = today,
                overtimeMinutes = overtime,
                gateBadgedAt = gateBadgedAt,
            ).showOnce(parentFragmentManager, "clock_out_confirm")
        }

        parentFragmentManager.setFragmentResultListener(
            ClockOutConfirmBottomSheet.RESULT_KEY,
            viewLifecycleOwner
        ) { _, bundle ->
            if (bundle.getBoolean(ClockOutConfirmBottomSheet.KEY_CONFIRMED, false)) {
                beginPunchCapture(PunchMode.PUNCH_OUT)
            }
        }

        parentFragmentManager.setFragmentResultListener(
            SelfieClockInDetailFragment.RESULT_KEY_PUNCH_COMPLETED,
            viewLifecycleOwner,
        ) { _, bundle ->
            val rawMode = bundle.getString(SelfieClockInDetailFragment.KEY_MODE)
            val mode = runCatching { PunchMode.valueOf(rawMode ?: "") }.getOrNull()
            when (mode) {
                PunchMode.PUNCH_OUT -> {
                    session.clearOnDutyDetails()
                    ClockOutSuccessBottomSheet()
                        .showOnce(parentFragmentManager, "clock_out_success")
                }
                PunchMode.PUNCH_IN -> {
                    ClockInSuccessBottomSheet().showOnce(parentFragmentManager, "clock_in_success")
                }
                null -> Unit
            }
        }

        collectState()
        collectEvents()
        // Prewarmed tabs are created while hidden. Load only when shown/resumed.

        // Pull-to-refresh: same two loads as the initial open. There's no
        // single completion signal across both calls, so dismiss after a
        // short delay — feels instant on cached data and honest on slow
        // networks.
        binding.hrRefresh.setupPullToRefresh {
            flowViewModel.loadTodayAttendance(session.bearerToken, requireContext())
            loadRecentHistoryCards()
            binding.hrRefresh.postDelayed({ _binding?.hrRefresh?.dismissRefresh() }, 800)
        }

        // Header pieces start hidden — content pieces are wired to enter once their
        // skeleton drops in updateAttendanceLoadingUi.
        primeHeaderForEntryAnimation()
        binding.attendanceHeader.post { playHeaderEntryAnimation() }

        setupAttendanceScrollAnimation()
    }

    /**
     * Collapsing-header effect — same pattern as App Library:
     *  - subtitle + illustration fade out as the user scrolls down
     *  - the header shrinks from 172dp → 120dp (just enough to keep
     *    the title at marginTop=71dp + ~30dp content + ~16dp padding
     *    visible without the title clipping or crossing the status
     *    bar)
     *  - content cards scroll up underneath the sticky header.
     * Effect saturates within ~140dp of scroll.
     */
    /**
     * "Panel slides up over fixed header" scroll effect.
     * The blue attendance header stays fixed at full size; the scroll
     * panel translates UP over it as the user scrolls. The header's
     * rounded bottom corners flatten in step with the slide.
     */
    private fun setupAttendanceScrollAnimation() {
        val density = binding.root.resources.displayMetrics.density
        val maxPanelRadiusPx = 30f * density

        // Blue header — full rectangular background (no rounded bottom corners).
        binding.attendanceHeader.applyShrinkableBlueHeaderBackground()

        // White card — rounded TOP corners + white bg applied to
        // `hrWhitePanel`, which lives INSIDE the NestedScrollView. The
        // white card IS the scrolling content, so it moves up at
        // exactly 1× rate (no parallax, no shrinking, no separate
        // translation). The ancestors set clipChildren=false in XML so
        // the rounded top edge can draw OUTSIDE the panel and over the
        // blue header — that's how the white visually "overlays" the
        // blue as it scrolls up.
        val whiteCardBg = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            setColor(android.graphics.Color.WHITE)
            cornerRadii = floatArrayOf(
                maxPanelRadiusPx, maxPanelRadiusPx, // top-left
                maxPanelRadiusPx, maxPanelRadiusPx, // top-right
                0f, 0f,                              // bottom-right
                0f, 0f,                              // bottom-left
            )
        }
        binding.hrWhitePanel.background = whiteCardBg
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (hidden) {
            stopGeofenceWatcher()
            stopClockStatusWatcher()
        }
        if (!hidden && _binding != null) {
            applyHrChrome()
            refreshVisibleDashboard()
            // Replay when returning to the Attendance tab.
            primeHeaderForEntryAnimation()
            binding.attendanceHeader.post { playHeaderEntryAnimation() }
            // Re-trigger content entry if data is already loaded.
            if (!isTodayLoading && !isHistoryLoading) {
                pendingEntryAnimation = true
                binding.root.post { playContentEntryAnimation() }
            }
        }
    }

    private fun primeHeaderForEntryAnimation() {
        if (_binding == null) return
        val density = binding.root.resources.displayMetrics.density
        binding.attendanceHeaderTextGroup.animate().cancel()
        binding.attendanceHeaderTextGroup.alpha = 0f
        binding.attendanceHeaderTextGroup.translationX = -30f * density
        binding.ivAttendanceHeaderIllustration.animate().cancel()
        binding.ivAttendanceHeaderIllustration.alpha = 0f
        binding.ivAttendanceHeaderIllustration.translationX = 30f * density
        binding.ivAttendanceHeaderIllustration.scaleX = 0.85f
        binding.ivAttendanceHeaderIllustration.scaleY = 0.85f
    }

    private fun playHeaderEntryAnimation() {
        if (_binding == null) return
        val emphasized = android.view.animation.PathInterpolator(0.4f, 0f, 0.2f, 1f)
        val expoOut = android.view.animation.PathInterpolator(0.19f, 1f, 0.22f, 1f)

        binding.attendanceHeaderTextGroup.animate()
            .alpha(1f).translationX(0f)
            .setStartDelay(80L)
            .setDuration(420L)
            .setInterpolator(emphasized)
            .start()

        binding.ivAttendanceHeaderIllustration.animate()
            .alpha(1f).translationX(0f).scaleX(1f).scaleY(1f)
            .setStartDelay(200L)
            .setDuration(520L)
            .setInterpolator(expoOut)
            .start()
    }

    private fun playContentEntryAnimation() {
        if (_binding == null || !pendingEntryAnimation) return
        pendingEntryAnimation = false
        val density = binding.root.resources.displayMetrics.density
        val riseTravel = 32f * density
        val easeOut = android.view.animation.DecelerateInterpolator(1.5f)

        // Cards rise from below in a stagger — same "ascending content" feel as the
        // Home curtain + Apps section reveal.
        val cards = listOfNotNull(
            binding.cardAttendanceSummary.takeIf { it.visibility == View.VISIBLE },
            binding.cardHistory1.takeIf { it.visibility == View.VISIBLE },
            binding.cardHistory2.takeIf { it.visibility == View.VISIBLE },
            binding.cardHistory3.takeIf { it.visibility == View.VISIBLE },
        )
        cards.forEachIndexed { index, card ->
            card.animate().cancel()
            card.alpha = 0f
            card.translationY = riseTravel
            card.animate()
                .alpha(1f).translationY(0f)
                .setStartDelay(60L + index * 90L)
                .setDuration(440L)
                .setInterpolator(easeOut)
                .start()
        }
        hasPlayedEntryAnimation = true
    }

    override fun onResume() {
        super.onResume()
        if (!isHidden) {
            applyHrChrome()
            refreshVisibleDashboard()
        }
    }

    private fun refreshVisibleDashboard() {
        if (_binding == null || isHidden || !isResumed) return
        flowViewModel.loadTodayAttendance(session.bearerToken, requireContext())
        loadRecentHistoryCards()
        // Refresh the geofence policy each time the dashboard becomes
        // visible (so an HR-side radius change picks up without restart),
        // then start the periodic watcher.
        loadHomeFence()
        startGeofenceWatcher()
        startClockStatusWatcher()
    }

    private fun applyHrChrome() {
        (activity as? MainActivity)?.let { main ->
            main.setTabBarVisible(true)
            main.setTopBarAppearance(Color.parseColor("#0B61CA"), false, fullBleed = true)
        }
    }

    override fun onPause() {
        super.onPause()
        stopGeofenceWatcher()
        stopClockStatusWatcher()
    }

    private fun collectState() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                flowViewModel.uiState.collect { state ->
                    // Only show the full skeleton on the FIRST load. Subsequent
                    // isLoading=true emissions (refresh after a punch, etc.)
                    // should update content in place — otherwise the whole
                    // attendance card vanishes briefly and the user sees a
                    // jarring blank-and-pop after Take a Break / Resume.
                    isTodayLoading = state.isLoading && !hasShownAttendanceContentOnce
                    updateAttendanceLoadingUi()
                    if (!state.isLoading) hasShownAttendanceContentOnce = true
                    // While clocked in, show the LIVE elapsed (now - firstPunchIn)
                    // right here — not the server's todayHours, which only sums
                    // closed sessions and lags the live ticker. Setting the stale
                    // server value on every emit was flashing an old number (e.g.
                    // "07:46") on each refresh until the ticker's next tick (up to
                    // 1s later) corrected it. Now the emit already matches the tick.
                    binding.tvTodayHours.text = liveTodayHoursText(state)
                    // The old static "Today" card (cardHistory1) is permanently
                    // hidden — today's log is now injected as the FIRST item in
                    // the history list below, in the same card style as past
                    // days, tagged "Today". See bindRecentHistoryCards.
                    binding.cardHistory1.visibility = View.GONE
                    binding.tvPayPeriodLabel.text = state.payPeriodLabel.ifBlank { "Paid Period" }
                        .ifBlank { binding.tvPayPeriodLabel.text }
                    binding.tvPayPeriodHours.text = if (state.payPeriodLabel.isBlank()) "--" else state.payPeriodHours

                    // The top "Clocked in" box was moved down into the
                    // history strip: the "Today" log card now carries the
                    // clock-in time alongside the other day logs, so this
                    // summary box stays hidden to avoid showing the same
                    // info twice.
                    binding.todayPunchSummary.visibility = View.GONE
                    binding.btnClockInNow.isEnabled = !state.isLoading && !state.isSubmitting
                    binding.btnClockOut.isEnabled = !state.isLoading && !state.isSubmitting

                    // Mobile clock button — three states driven by
                    // clockedOutOnMobile (the person's LATEST attendance event
                    // is a *mobile* clock-out):
                    //   1. No punch today → "Clock In Now" (mobile clock-in).
                    //   2. On the clock (punched in via biometric OR mobile, and
                    //      no mobile clock-out is the latest event) → enabled
                    //      "Clock Out". Internal biometric gate punches keep it
                    //      here (a gate punch-out never clocks him out).
                    //   3. Latest event IS a mobile clock-out → disabled
                    //      "Clocked Out" (tracking stopped). A later biometric
                    //      gate punch (in OR out) becomes the latest event and
                    //      returns to state 2 — so he can clock out again
                    //      whenever he wants.
                    fenceCheckNeeded = !(state.hasClockedInToday || state.clockedOutOnMobile)
                    // A gate (or HR) punch-in counts as clocked in: Clock Out,
                    // whose confirmation says it ends the gate-started day.
                    if (state.hasClockedInToday && !state.clockedOutOnMobile) {
                        binding.clockInButtonGroup.visibility = View.GONE
                        binding.clockedInButtonGroup.visibility = View.VISIBLE
                        binding.btnOnDuty.visibility = View.VISIBLE
                        binding.btnClockOut.isEnabled = !state.isSubmitting
                        binding.btnClockOut.text = "Clock Out"
                        binding.btnClockOut.setTextColor(Color.WHITE)
                        binding.btnClockOut.setBackgroundResource(
                            R.drawable.bg_attendance_btn_primary
                        )
                        binding.btnClockOut.alpha = 1.0f
                        binding.btnOnDuty.isEnabled = !state.isSubmitting
                        updateOnDutyButtonUi()
                        startLiveTodayTicker(state.firstPunchInIso)
                        updateHeaderTexts(true)
                        updateLocationSharingStatus(clockedIn = true)
                        if (state.startedAtGate && state.hasOpenPunchNow) {
                            val badgedAt = state.firstPunchInIso?.let(::formatIsoTime)
                            binding.tvAttendanceHeaderSubtitle.text =
                                if (badgedAt != null) "Badged in at the gate at $badgedAt"
                                else "Badged in at the gate"
                        }
                    } else if (state.clockedOutOnMobile) {
                        // Clocked out on mobile → dead "Clocked Out" until a
                        // later punch. Only a mobile clock-out lands here (a
                        // biometric gate punch-out never does), so tracking
                        // stops exactly when the person ends their day here; a
                        // later gate punch flips back to the enabled Clock Out.
                        binding.clockInButtonGroup.visibility = View.GONE
                        binding.clockedInButtonGroup.visibility = View.VISIBLE
                        binding.btnOnDuty.visibility = View.GONE
                        binding.btnClockOut.isEnabled = false
                        binding.btnClockOut.text = "Clocked Out"
                        binding.btnClockOut.setTextColor(Color.WHITE)
                        binding.btnClockOut.setBackgroundResource(
                            R.drawable.bg_attendance_btn_primary
                        )
                        binding.btnClockOut.alpha = 0.5f
                        stopLiveTodayTicker()
                        updateHeaderTexts(false)
                        scheduleMidnightRefresh()
                        updateLocationSharingStatus(clockedIn = false, clockedOut = true)
                    } else {
                        // On-duty is intentionally NOT cleared here (see the
                        // clocked-out branch above). The not-clocked-in render
                        // must never wipe a persisted on-duty session — that
                        // was the relaunch/crash data-loss bug.
                        binding.clockInButtonGroup.visibility = View.VISIBLE
                        binding.clockedInButtonGroup.visibility = View.GONE
                        binding.btnOnDutyDisabled.isEnabled = !state.isSubmitting
                        stopLiveTodayTicker()
                        updateLocationSharingStatus(clockedIn = false)
                        // Title + subtitle + Dynamic Island handled
                        // centrally by updateHeaderTexts; reset the
                        // button drawable + hide the fence status line
                        // since the home-fence check is now enforced
                        // only in the click handler (top Toast).
                        updateHeaderTexts(false)
                        binding.btnClockInNow.setBackgroundResource(
                            R.drawable.bg_attendance_btn_primary
                        )
                        binding.btnClockInNow.alpha = 1f
                        binding.tvClockInFenceStatus.visibility = View.GONE
                    }
                    binding.tvAttendanceHeaderSubtitle.contentDescription = state.pendingPunchReview
                    state.pendingPunchReview?.let {
                        binding.tvAttendanceHeaderSubtitle.text = "Offline punch needs HR review. Evidence saved."
                    }
                }
            }
        }
    }

    private fun updateOnDutyButtonUi() {
        if (!isAdded || _binding == null) return
        if (session.isOnDuty) {
            binding.btnOnDuty.text = "Complete On Duty"
            binding.btnOnDuty.setTextColor(Color.WHITE)
            binding.btnOnDuty.setBackgroundResource(R.drawable.bg_attendance_btn_blue_gradient)
        } else {
            binding.btnOnDuty.text = "On Duty"
            binding.btnOnDuty.setTextColor(Color.parseColor("#1BCA0B"))
            binding.btnOnDuty.setBackgroundResource(R.drawable.bg_attendance_btn_outline)
        }
    }

    private fun showDynamicIslandWithAnimation(animate: Boolean) {
        if (!isAdded || _binding == null) return
        val pill = binding.layoutDynamicIslandOnduty
        if (pill.visibility == View.VISIBLE) return

        if (!animate) {
            pill.visibility = View.VISIBLE
            pill.alpha = 1f
            pill.scaleX = 1f
            pill.scaleY = 1f
            pill.translationY = 0f
            return
        }

        pill.visibility = View.VISIBLE
        pill.alpha = 0f
        pill.scaleX = 0.4f
        pill.scaleY = 0.4f
        pill.translationY = -60f

        pill.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .translationY(0f)
            .setDuration(500)
            .setInterpolator(android.view.animation.OvershootInterpolator(1.4f))
            .start()
    }

    private fun hideDynamicIslandWithAnimation(animate: Boolean) {
        if (!isAdded || _binding == null) return
        val pill = binding.layoutDynamicIslandOnduty
        if (pill.visibility == View.GONE) return

        if (!animate) {
            pill.visibility = View.GONE
            return
        }

        pill.animate()
            .alpha(0f)
            .scaleX(0.4f)
            .scaleY(0.4f)
            .translationY(-60f)
            .setDuration(400)
            .setInterpolator(android.view.animation.AnticipateInterpolator())
            .withEndAction {
                pill.visibility = View.GONE
            }
            .start()
    }

    /**
     * In-app disclosure of GeoTrack location sharing, next to the clock
     * buttons. Google Play's foreground-service policy needs location
     * tracking to be started by the user and visible while it runs. The
     * ongoing notification covers "visible"; this line tells the staff
     * member, at the button that starts and stops it, that Clock In starts
     * sharing and Clock Out ends it. Shown only to geo-tracked staff, so
     * nobody whose tracking is off is told otherwise. Display only: it
     * starts or stops nothing.
     */
    private fun updateLocationSharingStatus(clockedIn: Boolean, clockedOut: Boolean = false) {
        val b = _binding ?: return
        if (!session.geoTrackingEnabled) {
            b.tvLocationSharingStatus.visibility = View.GONE
            return
        }
        b.tvLocationSharingStatus.text = when {
            clockedIn -> "Location sharing is on · it stops when you clock out"
            clockedOut -> "Location sharing stopped when you clocked out"
            else -> "Clocking in shares your location until you clock out"
        }
        b.tvLocationSharingStatus.visibility = View.VISIBLE
    }

    private fun updateHeaderTexts(isClockedIn: Boolean, animateDynamicIsland: Boolean = false) {
        if (!isAdded || _binding == null) return
        
        // Show/hide the dynamic island pill based on On Duty status
        if (session.isOnDuty) {
            showDynamicIslandWithAnimation(animateDynamicIsland)
        } else {
            hideDynamicIslandWithAnimation(animateDynamicIsland)
        }

        if (isClockedIn) {
            binding.tvAttendanceHeaderTitle.text = "You're Clocked In"
            binding.tvAttendanceHeaderSubtitle.text = "Have a productive day ahead"
        } else {
            val hasClockedOutToday = !flowViewModel.uiState.value.isClockedIn && !flowViewModel.uiState.value.firstPunchInIso.isNullOrBlank()
            if (hasClockedOutToday) {
                binding.tvAttendanceHeaderTitle.text = "Clocked Out"
                binding.tvAttendanceHeaderSubtitle.text =
                    "You're done for the day — attendance finalizes at midnight"
            } else {
                binding.tvAttendanceHeaderTitle.text = "Let’s Clock-In!"
                binding.tvAttendanceHeaderSubtitle.text =
                    "Don’t miss your clock in schedule"
            }
        }
    }

    /**
     * While clocked-in, refresh the "Today" stat every second as
     * `now - firstPunchIn`. Falls back to the server-reported total
     * when no first-punch timestamp is available.
     */
    /** "Today" hours for the top stat: while clocked in, the LIVE elapsed
     *  (now - firstPunchIn) so it never flashes the server's lagging
     *  closed-session total on refresh; once clocked out, the server total.
     *  Matches the live ticker's value + format so an emit and a tick agree. */
    private fun liveTodayHoursText(state: AttendanceFlowState): String {
        val firstIso = state.firstPunchInIso
        if (state.isClockedIn && !firstIso.isNullOrBlank()) {
            val firstMs = parseIsoMillisOrNull(firstIso)
            if (firstMs != null) {
                val mins = ((System.currentTimeMillis() - firstMs).coerceAtLeast(0) / 60_000L).toInt()
                return AttendanceFlowViewModel.formatMinutesForToday(mins)
            }
        }
        return state.todayHours
    }

    private fun startLiveTodayTicker(firstPunchIso: String?) {
        if (liveTickerJob?.isActive == true) return
        if (firstPunchIso.isNullOrBlank()) return
        val firstMillis = parseIsoMillisOrNull(firstPunchIso) ?: return

        liveTickerJob = viewLifecycleOwner.lifecycleScope.launch {
            while (isActive && _binding != null) {
                val elapsedMs = (System.currentTimeMillis() - firstMillis).coerceAtLeast(0)
                val totalMinutes = (elapsedMs / 60_000L).toInt()
                _binding?.tvTodayHours?.text =
                    AttendanceFlowViewModel.formatMinutesForToday(totalMinutes)
                // Keep the inline "Today" history card's Total Hours live too,
                // so it agrees with the top stat instead of sitting at 00:00:00.
                todayCardHoursView?.text = formatMinutesAsPeriod(totalMinutes)
                delay(1000L)
            }
        }
    }

    private fun stopLiveTodayTicker() {
        liveTickerJob?.cancel()
        liveTickerJob = null
    }

    /**
     * When the user is clocked out for the day, the Clock Out button is
     * locked. Schedule a reload just after midnight so the day rolls over and
     * the button becomes actionable again for the new day (the finalize of
     * the previous day happens server-side). Reopening the app on a new day
     * already picks up the fresh state via onResume; this covers the case
     * where the app is left open across midnight.
     */
    private fun scheduleMidnightRefresh() {
        if (midnightRefreshJob?.isActive == true) return
        val now = Calendar.getInstance()
        val nextMidnight = (now.clone() as Calendar).apply {
            add(Calendar.DAY_OF_MONTH, 1)
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 2)
            set(Calendar.MILLISECOND, 0)
        }
        val delayMs = (nextMidnight.timeInMillis - now.timeInMillis).coerceAtLeast(0L)
        midnightRefreshJob = viewLifecycleOwner.lifecycleScope.launch {
            delay(delayMs)
            if (_binding == null) return@launch
            flowViewModel.loadTodayAttendance(session.bearerToken, requireContext())
        }
    }

    private fun parseIsoMillisOrNull(iso: String): Long? {
        // Handle both "2026-04-27T09:30:00+05:30" and "...Z" / no offset.
        val patterns = listOf(
            "yyyy-MM-dd'T'HH:mm:ssXXX",
            "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
            "yyyy-MM-dd'T'HH:mm:ssZ",
            "yyyy-MM-dd'T'HH:mm:ss.SSSZ",
        )
        for (p in patterns) {
            try {
                return SimpleDateFormat(p, Locale.US).parse(iso)?.time
            } catch (_: Exception) {
                /* try next */
            }
        }
        return null
    }

    private fun collectEvents() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                flowViewModel.events.collect { event ->
                    when (event) {
                        is AttendanceFlowEvent.Error -> {
                            toastSafe(event.message)
                        }

                        is AttendanceFlowEvent.SubmissionFailed -> {
                            Toast.makeText(
                                requireContext(),
                                "${event.message} Please retry.",
                                Toast.LENGTH_LONG,
                            ).show()
                            loadRecentHistoryCards()
                        }

                        is AttendanceFlowEvent.Success -> {
                            loadRecentHistoryCards()
                        }

                        is AttendanceFlowEvent.AlreadyRecorded -> {
                            loadRecentHistoryCards()
                        }

                        else -> Unit
                    }
                }
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        stopLiveTodayTicker()
        _binding = null
        pendingEntryAnimation = true
        hasPlayedEntryAnimation = false
    }


    private fun hasPunchPermissions(): Boolean {
        val cameraGranted = ContextCompat.checkSelfPermission(
            requireContext(),
            Manifest.permission.CAMERA,
        ) == PackageManager.PERMISSION_GRANTED
        val fineGranted = ContextCompat.checkSelfPermission(
            requireContext(),
            Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
        val coarseGranted = ContextCompat.checkSelfPermission(
            requireContext(),
            Manifest.permission.ACCESS_COARSE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
        return cameraGranted && (fineGranted || coarseGranted)
    }

    private fun beginPunchCapture(mode: PunchMode) {
        if (isLaunchingCamera) return
        pendingPunchMode = mode
        if (hasPunchPermissions()) {
            launchSelfieCamera()
            return
        }
        isLaunchingCamera = true
        capturePermissionLauncher.launch(
            arrayOf(
                Manifest.permission.CAMERA,
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION,
            ),
        )
    }

    /**
     * Location and address fetched while the selfie camera is open. They used
     * to start only after the selfie (up to 6 s GPS plus an untimed address
     * lookup) before the confirm screen could open.
     */
    private var punchPlacePrefetch: kotlinx.coroutines.Deferred<Pair<Location?, String?>>? = null

    private fun prefetchPunchPlace() {
        punchPlacePrefetch?.cancel()
        val appContext = requireContext().applicationContext
        punchPlacePrefetch = viewLifecycleOwner.lifecycleScope.async {
            val location = fetchLocationOrNull()
            location to PunchAddressLookup.resolve(appContext, location)
        }
    }

    private fun launchSelfieCamera() {
        prefetchPunchPlace()
        val imageFile = createPunchPhotoFile()
        if (imageFile == null) {
            isLaunchingCamera = false
            toastSafe("Unable to create selfie file.")
            return
        }
        pendingPunchImageFile = imageFile
        val imageUri = FileProvider.getUriForFile(
            requireContext(),
            "${requireContext().packageName}.fileprovider",
            imageFile,
        )
        pendingPunchImageUri = imageUri
        // In-app FRONT-lens-only camera. The system ACTION_IMAGE_CAPTURE
        // intent used before could not enforce a selfie: its camera-facing
        // extras are OEM hints that most camera apps ignore, and the user
        // could always flip to the rear lens (or pick a gallery image on some
        // OEM camera apps). CustomCameraBottomSheet in selfieOnly mode locks
        // the front lens and hides the switch / gallery / video controls.
        // Plain local, NOT .apply{} — inside apply the sheet becomes the
        // implicit receiver and unqualified requireContext() resolves to IT.
        val camera = com.manjugroups.m_connect.ui.chat.CustomCameraBottomSheet()
        camera.setSelfieOnly(true)
        camera.setListener(object :
            com.manjugroups.m_connect.ui.chat.CustomCameraBottomSheet.CameraResultListener {
            override fun onMediaCaptured(uri: android.net.Uri, isVideo: Boolean) {
                if (isVideo) return
                onPunchSelfieCaptured(uri)
            }

            // Unreachable in selfieOnly mode (the gallery button is hidden),
            // but the interface requires it.
            override fun onGalleryClicked() = Unit
        })
        // Closing the camera without capturing must release the re-entrancy
        // guard, otherwise the Clock In button stays dead for the rest of the
        // screen's life. A confirmed capture sets punchSelfieHandled first, so
        // this only fires for a genuine cancel.
        punchSelfieHandled = false
        camera.setOnDismissedListener {
            if (!punchSelfieHandled) isLaunchingCamera = false
        }
        isLaunchingCamera = true
        camera.showOnce(parentFragmentManager, "punch_selfie_camera")
    }

    /**
     * Shared post-capture path for the punch selfie: copy the captured photo
     * into the pending punch file, resolve a best-effort location, and hand
     * off to the punch-detail screen. Mirrors what the old
     * ActivityResultLauncher callback did.
     */
    private fun onPunchSelfieCaptured(uri: android.net.Uri) {
        punchSelfieHandled = true
        if (!isAdded || _binding == null) return
        val mode = pendingPunchMode
        val target = pendingPunchImageFile
        if (mode == null || target == null) {
            isLaunchingCamera = false
            return
        }
        val copied = SelfieFiles.copyCaptured(requireContext(), uri, target)
        if (!copied || !target.exists() || target.length() <= 0L) {
            isLaunchingCamera = false
            toastSafe("Couldn't save the selfie. Please take it again.")
            return
        }

        viewLifecycleOwner.lifecycleScope.launch {
            // Best-effort location. Offline / indoors it may be null — that must
            // NOT block the clock-in. The punch still records and queues offline
            // when there's no network; the backend accepts an optional location.
            val prefetched = punchPlacePrefetch
            punchPlacePrefetch = null
            val (location, address) = prefetched
                ?.let { runCatching { it.await() }.getOrNull() }
                ?: fetchLocationOrNull().let { it to PunchAddressLookup.resolve(requireContext(), it) }
            isLaunchingCamera = false
            navigateToPunchDetail(
                mode = mode,
                photoPath = target.absolutePath,
                latitude = location?.latitude,
                longitude = location?.longitude,
                address = address,
            )
        }
    }

    private fun createPunchPhotoFile(): File? {
        return try {
            val dir = File(requireContext().cacheDir, "punch_photos")
            if (!dir.exists()) dir.mkdirs()
            File.createTempFile("punch_selfie_", ".jpg", dir)
        } catch (_: Exception) {
            null
        }
    }

    private fun loadRecentHistoryCards() {
        isHistoryLoading = true
        updateAttendanceLoadingUi()
        viewLifecycleOwner.lifecycleScope.launch {
            // Resolve weekly-off weekdays first so the gap-fill below can flag
            // off days as "Week Off". Best-effort — failure leaves the set
            // unchanged and gap days fall back to the punch-derived verdict.
            refreshWeekoffWeekdays()
            val ctx = context?.applicationContext
            val cacheKey = monthHistoryCacheKey()
            // Cache-first paint: show the last-known month immediately so an
            // OFFLINE open doesn't flash a wall of synthesized "Absent" days
            // (the reported bug — an empty list makes every past day Absent).
            if (ctx != null && cacheKey != null && recentHistoryRecords.isEmpty()) {
                val cached: List<AttendanceRecord>? = LocalCache.get(
                    ctx, cacheKey, object : TypeToken<List<AttendanceRecord>>() {}.type,
                )
                if (!cached.isNullOrEmpty()) bindRecentHistoryCards(cached)
            }
            try {
                // Show the full current calendar month, not just the trailing 31 days.
                val cal = Calendar.getInstance()
                val ymd = SimpleDateFormat("yyyy-MM-dd", Locale.US)
                val toDate = ymd.format(cal.time)
                val fromDate = String.format(
                    Locale.US,
                    "%04d-%02d-01",
                    cal.get(Calendar.YEAR),
                    cal.get(Calendar.MONTH) + 1
                )
                val response = api.getMyAttendance(
                    token = session.bearerToken,
                    fromDate = fromDate,
                    toDate = toDate,
                )
                if (!response.success) {
                    // Server unreachable/refused → keep whatever cached month we
                    // already painted rather than collapsing to all-Absent.
                    if (recentHistoryRecords.isEmpty()) bindRecentHistoryCards(emptyList())
                } else {
                    bindRecentHistoryCards(response.records)
                    // Persist a non-empty authoritative month for offline paints.
                    if (response.records.isNotEmpty() && ctx != null && cacheKey != null) {
                        LocalCache.put(ctx, cacheKey, response.records, System.currentTimeMillis())
                    }
                }
            } catch (_: Exception) {
                // Offline: keep the cached month we painted above. Only fall back
                // to the empty gap-fill when there is genuinely nothing cached.
                if (recentHistoryRecords.isEmpty()) bindRecentHistoryCards(emptyList())
            } finally {
                isHistoryLoading = false
                updateAttendanceLoadingUi()
            }
        }
    }

    /** Cache key for the current month's attendance records, namespaced by staff
     *  + month so it never crosses users or months. */
    private fun monthHistoryCacheKey(): String? {
        val staffId = session.staffId?.takeIf { it.isNotBlank() } ?: return null
        val month = SimpleDateFormat("yyyy-MM", Locale.US).format(Date())
        return "attn_month:$staffId:$month"
    }

    /**
     * Pull the staff's shift schedule and cache which weekdays are weekly-off
     * (isWorkDay == false). Only an explicit `false` counts — unknown/null
     * days stay work days so a real absence is never masked as "Week Off".
     */
    private suspend fun refreshWeekoffWeekdays() {
        val staffId = session.staffId
        val token = session.bearerToken
        if (staffId.isNullOrBlank() || token.isBlank()) return
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val resp = runCatching { api.getTodayShift(token, staffId, today) }.getOrNull() ?: return
        val schedule = resp.shift?.schedule ?: return
        val offDays = mutableSetOf<Int>()
        if (schedule.sunday?.isWorkDay == false) offDays.add(Calendar.SUNDAY)
        if (schedule.monday?.isWorkDay == false) offDays.add(Calendar.MONDAY)
        if (schedule.tuesday?.isWorkDay == false) offDays.add(Calendar.TUESDAY)
        if (schedule.wednesday?.isWorkDay == false) offDays.add(Calendar.WEDNESDAY)
        if (schedule.thursday?.isWorkDay == false) offDays.add(Calendar.THURSDAY)
        if (schedule.friday?.isWorkDay == false) offDays.add(Calendar.FRIDAY)
        if (schedule.saturday?.isWorkDay == false) offDays.add(Calendar.SATURDAY)
        weekoffWeekdays = offDays
    }

    private fun bindRecentHistoryCards(records: List<AttendanceRecord>) {
        // The loader coroutine runs on viewLifecycleOwner.lifecycleScope, but a
        // view torn down mid-request resumes the suspended call with a
        // CancellationException that the broad `catch (_: Exception)` swallows —
        // then this runs with _binding already null. Bail before touching views.
        if (_binding == null) return
        recentHistoryRecords = records
        // Fill gaps: walk every date from the start of the current
        // month to today and inject a placeholder AttendanceRecord
        // for any day the backend didn't return. The backend's
        // getMyAttendance only includes days that have a row in the
        // staffAttendance table — if a staff didn't clock in
        // yesterday, yesterday silently vanished from this list,
        // which read as "yesterday's attendance is not showing"
        // even though the real cause was "no row was ever created".
        // With this fill, every day in the period appears with
        // 00:00:00 hrs / "-- - --" so the gap is visible and
        // actionable instead of invisible.
        val byDate = records.associateBy { it.date.orEmpty() }
        val ymd = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val cal = Calendar.getInstance()
        val today = ymd.format(cal.time)
        cal.set(Calendar.DAY_OF_MONTH, 1)
        val filled = mutableListOf<AttendanceRecord>()
        while (true) {
            val day = ymd.format(cal.time)
            if (day > today) break
            // For a missing day, pre-mark it as a week-off when its weekday is
            // in the staff's weekly-off set so the badge reads "Week Off"
            // rather than the punch-derived "Absent". Real backend rows are
            // never overridden.
            val isWeekoffDay = weekoffWeekdays.contains(cal.get(Calendar.DAY_OF_WEEK))
            filled.add(
                byDate[day] ?: AttendanceRecord(
                    date = day,
                    status = null,
                    totalMinutes = 0,
                    approvedAttendance = if (isWeekoffDay) "weekoff" else null,
                    punchInTime = null,
                    punchOutTime = null,
                    hasOpenSession = false,
                    sessions = emptyList(),
                ),
            )
            cal.add(Calendar.DAY_OF_MONTH, 1)
        }
        val sorted = filled.sortedByDescending { it.date ?: "" }
        // Static cardHistory1 is retired; today lives inline in the list.
        binding.cardHistory1.visibility = View.GONE

        val container = binding.historyListContainer
        val childCount = container.childCount
        val targetCount = sorted.size

        if (childCount > targetCount) {
            container.removeViews(targetCount, childCount - targetCount)
        }

        todayCardHoursView = null
        val liveState = flowViewModel.uiState.value
        val liveInIso = liveState.firstPunchInIso
        val liveInMs = liveInIso?.let { parseIsoMillisOrNull(it) }

        sorted.forEachIndexed { index, record ->
            val card = if (index < childCount) {
                container.getChildAt(index)
            } else {
                val newCard = LayoutInflater.from(requireContext()).inflate(
                    R.layout.item_attendance_history_card,
                    container,
                    false
                )
                container.addView(newCard)
                newCard
            }
            val dateView = card.findViewById<TextView>(R.id.tvHistoryItemDate)
            val hoursView = card.findViewById<TextView>(R.id.tvHistoryItemHours)
            val rangeView = card.findViewById<TextView>(R.id.tvHistoryItemRange)

            if (index == 0) {
                // TODAY row — tag, live clock-in, clock-out time once the user
                // has clocked out ("--" while on the clock), hours stay live
                // (server total is 0 for an open session; the ticker keeps it
                // advancing).
                dateView.text = "Today"
                val recordInIso = record.punchInTime
                    ?: record.sessions?.firstOrNull()?.punchInTime
                val todayInIso = liveInIso?.takeIf { it.isNotBlank() } ?: recordInIso
                val todayInLabel = todayInIso?.takeIf { it.isNotBlank() }
                    ?.let(::formatIsoTime) ?: "--"
                val todayOutIso = AttendanceFlowViewModel.todayPunchOutIso(
                    hasPunchIn = !todayInIso.isNullOrBlank(),
                    liveLoaded = liveState.hasLoaded,
                    isClockedIn = liveState.isClockedIn,
                    liveOutIso = liveState.lastPunchOutIso,
                    recordOutIso = record.punchOutTime
                        ?: record.sessions?.lastOrNull()
                            ?.let { AttendanceSessions.realPunchOut(it, record.date) },
                    recordHasOpenSession = record.hasOpenSession == true,
                )
                val todayOutLabel = todayOutIso?.let(::formatIsoTime) ?: "--"
                rangeView.text = "$todayInLabel - $todayOutLabel"
                hoursView.text =
                    if (liveState.isClockedIn && liveInMs != null) {
                        val mins = ((System.currentTimeMillis() - liveInMs)
                            .coerceAtLeast(0) / 60_000L).toInt()
                        formatMinutesAsPeriod(mins)
                    } else {
                        liveState.latestTotalHours
                            .ifBlank { formatMinutesAsPeriod(record.totalMinutes ?: 0) }
                    }
                todayCardHoursView = hoursView
            } else {
                dateView.text = formatDashboardDate(record.date)
                hoursView.text = formatMinutesAsPeriod(record.totalMinutes ?: 0)
                rangeView.text = buildPunchRange(record)
            }

            // Attendance remark + time-correction feature removed: no edit icon
            // and no "remark submitted" badge on the dashboard day cards.
            card.findViewById<android.widget.ImageView>(R.id.btnHistoryItemEdit).visibility = View.GONE
            card.findViewById<View>(R.id.badgeRemarkSubmitted).visibility = View.GONE

            // Present / Absent pill on every past-day card. Today's row
            // (index 0) is skipped — the day is still running so a verdict
            // would be premature; the helper also short-circuits on
            // today's date as a second guard.
            if (index > 0) {
                AttendanceStatusBadge.bind(
                    card.findViewById(R.id.tvHistoryItemStatus),
                    record,
                )
            }
        }
    }

    private fun bindHistoryCard(
        card: View,
        dateView: TextView,
        hoursView: TextView,
        rangeView: TextView,
        record: AttendanceRecord?,
    ) {
        if (record == null) {
            card.visibility = View.GONE
            return
        }
        card.visibility = View.VISIBLE
        dateView.text = formatDashboardDate(record.date)
        hoursView.text = formatMinutesAsPeriod(record.totalMinutes ?: 0)
        rangeView.text = buildPunchRange(record)
    }

    private fun formatDashboardDate(date: String?): String {
        val raw = date ?: SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date())
        return try {
            val parsed = SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(raw)
            SimpleDateFormat("dd MMMM yyyy", Locale.getDefault()).format(parsed ?: Date())
        } catch (_: Exception) {
            raw
        }
    }

    private fun formatMinutesAsPeriod(totalMinutes: Int): String {
        val safe = totalMinutes.coerceAtLeast(0)
        val hours = safe / 60
        val minutes = safe % 60
        return String.format(Locale.US, "%02d:%02d:00 hrs", hours, minutes)
    }

    private fun buildPunchRange(record: AttendanceRecord): String {
        val firstIn = record.punchInTime ?: record.sessions?.firstOrNull()?.punchInTime
        val lastOut = record.punchOutTime
            ?: record.sessions?.lastOrNull()?.let { AttendanceSessions.realPunchOut(it, record.date) }
        val inLabel = firstIn?.let(::formatIsoTime) ?: "--"
        val outLabel = if (record.hasOpenSession == true) "--" else (lastOut?.let(::formatIsoTime) ?: "--")
        return "$inLabel - $outLabel"
    }

    private fun formatIsoTime(iso: String): String {
        val millis = parseIsoMillis(iso) ?: return "--"
        return SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date(millis))
    }

    private fun parseIsoMillis(iso: String): Long? {
        val patterns = listOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
            "yyyy-MM-dd'T'HH:mm:ssXXX",
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
        )
        for (pattern in patterns) {
            try {
                val fmt = SimpleDateFormat(pattern, Locale.US)
                if (pattern.endsWith("'Z'")) {
                    fmt.timeZone = TimeZone.getTimeZone("UTC")
                }
                return fmt.parse(iso)?.time
            } catch (_: Exception) {
                // try next pattern
            }
        }
        return null
    }

    @android.annotation.SuppressLint("MissingPermission")
    private suspend fun fetchLocationOrNull(): Location? {
        return try {
            val client = LocationServices.getFusedLocationProviderClient(requireContext())
            // TIME-BOX the fresh fix. A high-accuracy fix can hang indefinitely
            // offline / indoors — exactly when staff still need to clock in — so
            // never block the punch on it. Fall back to the last known location,
            // then null (a null location is allowed downstream; the punch still
            // records + queues offline).
            val fresh = kotlinx.coroutines.withTimeoutOrNull(6000L) {
                val token = CancellationTokenSource().token
                client.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, token).await()
            }
            fresh ?: runCatching { client.lastLocation.await() }.getOrNull()
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Application-context variant used by the background on-duty complete.
     * The fragment may already be gone by the time this runs, so it takes a
     * captured Context instead of requireContext(), and it is time-boxed so
     * a slow GPS fix can never stall the (now already-cleared) flow — it
     * just falls back to the last known location or null.
     */
    @android.annotation.SuppressLint("MissingPermission")
    private suspend fun fetchLocationForContextOrNull(ctx: android.content.Context): Location? {
        return try {
            kotlinx.coroutines.withTimeoutOrNull(4000L) {
                val client = LocationServices.getFusedLocationProviderClient(ctx)
                val token = CancellationTokenSource().token
                client.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, token).await()
                    ?: client.lastLocation.await()
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Entry point for the "Complete On Duty" tap. Public Transport trips
     * must attach travel proof first (Rapido/bus ticket, etc.), so they
     * detour through [OnDutyProofBottomSheet]; every other vehicle closes
     * straight away.
     */
    private fun completeOnDutyTrip() {
        val isPublicTransport =
            session.onDutyVehicleType.equals("Public Transport", ignoreCase = true) ||
                session.onDutyVehicleOwnership.equals("Public Vehicle", ignoreCase = true)
        if (isPublicTransport) {
            OnDutyProofBottomSheet.newInstance().showOnce(parentFragmentManager, "on_duty_proof")
            return
        }
        finishOnDuty(proofPhotoIds = null, proofNote = null)
    }

    /**
     * Close the active OnDuty trip. Optimistic by design: the local
     * session flags + UI clear *immediately* so the button flips back the
     * instant it's tapped — the old flow blocked on a high-accuracy GPS
     * fix before doing anything, which is what made completion feel like
     * it hung for several seconds. The network complete (with a
     * best-effort, time-boxed location fix) runs on the activity scope so
     * it survives this fragment being destroyed. Local state is cleared
     * regardless of server outcome; the server falls back to the most
     * recent active on-duty trip on the next call, and the nightly
     * trip-finalize cron closes any orphan.
     */
    private fun finishOnDuty(proofPhotoIds: List<String>?, proofNote: String?) {
        val tripId = session.onDutyTripId
        val token = session.bearerToken
        val appCtx = requireContext().applicationContext

        session.clearOnDutyDetails()
        // Field activity ended → return the tracking notification to its
        // neutral shift line.
        com.manjugroups.m_connect.geotrack.service.TrackingNotification.refresh(appCtx)
        toastSafe("On Duty completed.")
        updateOnDutyButtonUi()
        val isClockedIn = flowViewModel.uiState.value.isClockedIn
        updateHeaderTexts(isClockedIn, animateDynamicIsland = true)

        requireActivity().lifecycleScope.launch {
            val loc = fetchLocationForContextOrNull(appCtx)
            runCatching {
                api.completeOnDutyTrip(
                    token,
                    com.manjugroups.m_connect.network.CompleteOnDutyTripRequest(
                        tripId = tripId,
                        lat = loc?.latitude,
                        lng = loc?.longitude,
                        address = null,
                        proofPhotoIds = proofPhotoIds?.takeIf { it.isNotEmpty() },
                        proofNote = proofNote?.takeIf { it.isNotBlank() },
                    ),
                )
            }
        }
    }

    // ── Home geofence enforcement ──────────────────────────────────────
    //
    // Mirrors checkHomeBlock in convex/staffAttendance.ts. The endpoint
    // returns one snapshot per session (the home pin + per-staff/global
    // radius + the enabled flag); the watcher loop below periodically
    // grabs the last-known location and recomputes distance so the button
    // disable state reflects movement in/out of the fence in near-real
    // time without burning battery on high-accuracy fixes.

    private fun loadHomeFence() {
        val token = session.bearerToken
        if (token.isBlank()) return
        viewLifecycleOwner.lifecycleScope.launch {
            val snapshot = try {
                api.getHomeFence(token)
            } catch (_: Exception) {
                null
            }
            if (_binding == null) return@launch
            homeFence = snapshot?.fence?.takeIf { it.enabled }
            // Fresh fetch → recompute right away so the button reacts to
            // the new policy without waiting for the next watcher tick.
            refreshGeofenceState()
        }
    }

    /** Returns true when the staff is enforceably inside their home radius. */
    private suspend fun computeInsideHomeFence(): Boolean {
        val fence = homeFence
        if (fence == null) {
            lastFenceStatus = "Home-block policy off (HR setting)"
            return false
        }
        if (!fence.enabled) {
            lastFenceStatus = "Home-block policy off"
            return false
        }
        val lat = fence.lat
        val lng = fence.lng
        if (lat == null || lng == null) {
            lastFenceStatus = "No home pin set for this staff"
            return false
        }
        val hasFine = ContextCompat.checkSelfPermission(
            requireContext(), Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(
            requireContext(), Manifest.permission.ACCESS_COARSE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse) {
            lastFenceStatus = "Grant location permission to enforce home fence"
            return false
        }
        // Reuse a fix from the last 30 s. Every 5 s this used to start a new
        // high-accuracy request with no timeout (one could hang on a cold
        // GPS), which piled up and made the Attendance screen lag.
        val recent = lastFenceFix
        val loc = if (recent != null && System.currentTimeMillis() - recent.time <= FENCE_FIX_MAX_AGE_MS) {
            recent
        } else {
            val cts = CancellationTokenSource()
            try {
                val client = LocationServices.getFusedLocationProviderClient(requireContext())
                kotlinx.coroutines.withTimeoutOrNull(FENCE_FIX_TIMEOUT_MS) {
                    client.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, cts.token).await()
                } ?: run { cts.cancel(); client.lastLocation.await() }
            } catch (_: Exception) {
                cts.cancel()
                null
            }?.also { lastFenceFix = it }
        }
        if (loc == null) {
            lastFenceStatus = "Waiting for GPS fix…"
            return false
        }
        if (loc.latitude == 0.0 && loc.longitude == 0.0) {
            lastFenceStatus = "Waiting for GPS fix…"
            return false
        }
        val distanceMeters = haversineMeters(
            loc.latitude, loc.longitude, lat, lng,
        ).toInt()
        val inside = distanceMeters <= fence.radiusMeters
        lastFenceStatus = if (inside) {
            "Inside home fence (${distanceMeters} m ≤ ${fence.radiusMeters} m)"
        } else {
            "Outside home fence (${distanceMeters} m, allowed when ≤ ${fence.radiusMeters} m)"
        }
        return inside
    }

    /** Recompute inside-fence and update the button + subtitle. */
    private fun refreshGeofenceState() {
        if (_binding == null || isHidden || !isResumed) return
        viewLifecycleOwner.lifecycleScope.launch {
            val inside = computeInsideHomeFence()
            if (_binding == null) return@launch
            if (inside == isInsideHomeFence) return@launch
            isInsideHomeFence = inside
            applyGeofenceToButton()
        }
    }

    /**
     * Drives the Clock-In button's enabled state + the header subtitle
     * from `isInsideHomeFence`. Safe to call from collectState (when the
     * flow state changes) and from refreshGeofenceState (when GPS does).
     */
    private fun applyGeofenceToButton() {
        // Intentionally no visual cue — the button stays active green,
        // header stays "Let's Clock-In!", no diagnostic banner. The
        // only enforcement is in the click listener: if isInsideHomeFence
        // is true at tap time, we refuse with a top-of-screen Toast.
        if (_binding == null) return
        binding.tvClockInFenceStatus.visibility = View.GONE
    }

    /** Brief top-of-screen Toast for the geofence refusal. */
    private fun showTopToast(message: String) {
        val act = activity ?: return
        com.manjugroups.m_connect.ui.common.TopToast.show(act, message)
    }

    private fun startGeofenceWatcher() {
        if (_binding == null || isHidden || !isResumed) return
        if (geofenceWatcherJob?.isActive == true) return
        geofenceWatcherJob = viewLifecycleOwner.lifecycleScope.launch {
            while (isActive && _binding != null && !isHidden && isResumed) {
                if (!fenceCheckNeeded) {
                    delay(5_000L)
                    continue
                }
                // One check at a time (see computeInsideHomeFence).
                val inside = computeInsideHomeFence()
                if (_binding == null) break
                if (inside != isInsideHomeFence) {
                    isInsideHomeFence = inside
                    applyGeofenceToButton()
                }
                // Tighter than the original 15 s so the button reacts
                // within a few seconds of the staff stepping in/out of
                // their home radius.
                delay(5_000L)
            }
        }
    }

    private fun stopGeofenceWatcher() {
        geofenceWatcherJob?.cancel()
        geofenceWatcherJob = null
    }

    /** Keep the clocked-in/out header in step with the server while the
     *  dashboard is on screen. A biometric gate punch never goes through the
     *  app, so without this the header stays stale until the fragment is
     *  resumed again. Re-loads are painted in place (no skeleton flash). */
    private fun startClockStatusWatcher() {
        if (_binding == null || isHidden || !isResumed) return
        if (clockStatusWatcherJob?.isActive == true) return
        clockStatusWatcherJob = viewLifecycleOwner.lifecycleScope.launch {
            while (isActive && _binding != null) {
                delay(20_000L)
                if (_binding == null || isHidden || !isResumed) break
                flowViewModel.loadTodayAttendance(session.bearerToken, requireContext())
            }
        }
    }

    private fun stopClockStatusWatcher() {
        clockStatusWatcherJob?.cancel()
        clockStatusWatcherJob = null
    }

    /** Great-circle distance in meters — mirrors convex/lib/geo.ts. */
    private fun haversineMeters(
        lat1: Double, lng1: Double, lat2: Double, lng2: Double,
    ): Double {
        val r = 6_371_000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLng = Math.toRadians(lng2 - lng1)
        val a = Math.sin(dLat / 2) * Math.sin(dLat / 2) +
            Math.cos(Math.toRadians(lat1)) *
            Math.cos(Math.toRadians(lat2)) *
            Math.sin(dLng / 2) * Math.sin(dLng / 2)
        val c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a))
        return r * c
    }

    private fun navigateToPunchDetail(
        mode: PunchMode,
        photoPath: String,
        latitude: Double?,
        longitude: Double?,
        address: String?,
    ) {
        if (!isAdded || parentFragmentManager.isStateSaved) return
        parentFragmentManager.pushDetail(
            SelfieClockInDetailFragment.newInstance(
                mode = mode.name,
                photoPath = photoPath,
                latitude = latitude,
                longitude = longitude,
                address = address,
            ),
        )
    }

    private fun updateAttendanceLoadingUi() {
        if (_binding == null) return
        val stillLoading = isTodayLoading || isHistoryLoading
        // Mark the first load complete the moment both feeds have resolved.
        if (!stillLoading) hasCompletedFirstAttendanceLoad = true
        // The full skeleton is a FIRST-LOAD affordance only. Once we've shown
        // real content, subsequent refreshes must never hide the clock-in card
        // back to skeleton — keep it visible and update in place.
        val showSkeleton = stillLoading && !hasCompletedFirstAttendanceLoad
        if (showSkeleton) {
            com.manjugroups.m_connect.ui.common.SkeletonUtils.startSkeletonPulse(binding.attendanceSkeletonContainer)
            binding.cardAttendanceSummary.visibility = View.GONE
            binding.cardHistory1.visibility = View.GONE
            binding.cardHistory2.visibility = View.GONE
            binding.cardHistory3.visibility = View.GONE
        } else {
            com.manjugroups.m_connect.ui.common.SkeletonUtils.stopSkeletonPulse(binding.attendanceSkeletonContainer)
            binding.cardAttendanceSummary.visibility = View.VISIBLE
            bindRecentHistoryCards(recentHistoryRecords)
            // Trigger the staggered card entrance once we have real content to show.
            if (wasShowingSkeleton || !hasPlayedEntryAnimation) {
                binding.root.post { playContentEntryAnimation() }
            }
        }
        wasShowingSkeleton = showSkeleton
    }

    private fun forEachLeafBlock(group: android.view.ViewGroup, action: (View) -> Unit) {
        // Not used anymore with SkeletonUtils
    }
}
