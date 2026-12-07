package com.manjugroups.m_connect.ui.home

import com.manjugroups.m_connect.ui.common.toastSafe

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.location.Location
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.manjugroups.m_connect.ui.common.AppToast as Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.content.res.ResourcesCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.setFragmentResultListener
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.maps.CameraUpdateFactory
import com.google.android.gms.maps.GoogleMap
import com.google.android.gms.maps.MapView
import com.google.android.gms.maps.OnMapReadyCallback
import com.google.android.gms.maps.model.BitmapDescriptorFactory
import com.google.android.gms.maps.model.LatLng
import com.google.android.gms.maps.model.LatLngBounds
import com.google.android.gms.maps.model.MarkerOptions
import com.google.android.gms.maps.model.Polyline
import com.google.android.gms.maps.model.PolylineOptions
import com.google.android.gms.tasks.CancellationTokenSource
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.manjugroups.m_connect.MainActivity
import com.manjugroups.m_connect.R
import com.manjugroups.m_connect.audio.MeetingAudioRecorder
import com.manjugroups.m_connect.audio.MeetingAudioUploadWorker
import com.manjugroups.m_connect.auth.SessionManager
import com.manjugroups.m_connect.geotrack.AttendanceTrackingGate
import com.manjugroups.m_connect.geotrack.GeoTrackBootstrapSync
import com.manjugroups.m_connect.ui.common.VisitRefreshSignal
import com.manjugroups.m_connect.geotrack.GeoTrackConsentActivity
import com.manjugroups.m_connect.geotrack.service.GeoTrackService
import com.manjugroups.m_connect.network.ApiService
import com.manjugroups.m_connect.network.ArrivalOtpRequestBody
import com.manjugroups.m_connect.network.CompleteVisitRequest
import com.manjugroups.m_connect.network.CpRevisitInfo
import com.manjugroups.m_connect.network.CreateVisitRequest
import com.manjugroups.m_connect.network.DirectionsClient
import com.manjugroups.m_connect.network.GeoTrackApi
import com.manjugroups.m_connect.network.JointCpParticipant
import com.manjugroups.m_connect.network.JointCpSummary
import com.manjugroups.m_connect.network.JointCpCompleteReviewRequest
import com.manjugroups.m_connect.network.JointCpSubmitReviewRequest
import com.manjugroups.m_connect.network.JointCpWorkflow
import com.manjugroups.m_connect.network.JointCpWorkflowResponse
import com.manjugroups.m_connect.network.MmsFleetDriverSiteVisitRequest
import com.manjugroups.m_connect.network.StartVisitRequest
import com.manjugroups.m_connect.network.StorageUploader
import com.manjugroups.m_connect.ui.common.navigateUp
import com.manjugroups.m_connect.ui.common.OutcomeRemarksBottomSheet
import com.manjugroups.m_connect.ui.common.OutcomeSelectionDialog
import com.manjugroups.m_connect.ui.marketing.cpTypeSupportsOtherOutcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import com.manjugroups.m_connect.ui.common.showOnce

/**
 * In-app navigation page for an active site visit.
 *
 * Two entry modes:
 *   • Existing scheduled visit  — pass `visitId` (visit row already exists)
 *   • Ad-hoc trip from a place  — pass `placeId` (creates visit then starts)
 *
 * Once the start API succeeds the map renders origin + destination + a
 * straight-line route. The "I've Arrived" button currently completes the
 * visit; this will be replaced with the OTP-verify flow in a later step.
 */
class TripNavigationFragment : Fragment(), OnMapReadyCallback {

    private val geoApi = GeoTrackApi.create()
    private val api = ApiService.create()
    private lateinit var session: SessionManager

    private var mapView: MapView? = null
    private var googleMap: GoogleMap? = null
    private var routePolyline: Polyline? = null
    private var routeRequestGeneration: Long = 0
    private var lastUnavailableRouteKey: String? = null

    // CP map: the staff ON this CP (both on a Joint CP) — their latest
    // heartbeat fix, travelled path and distance. Read-only display state.
    // involvedStaffIds is null until known (CP list arg or CP detail); while
    // null the map keeps its original viewer-centred behaviour.
    private var involvedStaffIds: Set<String>? = null
    private var staffTracksInvolved: List<CpInvolvedStaff> = emptyList()
    private var staffTracks: List<CpStaffTrack> = emptyList()
    private var staffTracksLoaded = false
    private var staffTracksJob: Job? = null
    private var staffTracksPollJob: Job? = null
    private var staffTracksSkeleton: android.animation.ObjectAnimator? = null
    private var staffTracksCard: View? = null
    private var staffTracksRows: LinearLayout? = null

    // Full-screen map expand/collapse. We reparent the single MapView between
    // the small preview card and the full-screen host so all markers/camera
    // state survive the toggle (no second map, no re-render).
    private var mapCard: FrameLayout? = null
    private var mapFullScreenContainer: FrameLayout? = null
    private var mapFullScreenHost: FrameLayout? = null
    private var isMapFullScreen = false
    private var mapBackCallback: androidx.activity.OnBackPressedCallback? = null

    private var currentLocation: LatLng? = null
    private var destination: LatLng? = null
    private var destinationAddress: String? = null
    private var geocodeAttempted = false
    private var visitId: String? = null
    private var visitStarted = false
    private var arrivalInProgress = false
    private var pendingArrivalPhoto: File? = null
    private var pendingArrivalPhotoUri: Uri? = null
    private var pendingArrivalOtpPhoneMasked: String? = null
    private var pendingArrivalLat: Double? = null
    private var pendingArrivalLng: Double? = null
    // KOS-37: CP-visit context — set from fragment args. The decision flag
    // tracks whether we already collected Client Met + Outcome for this run.
    private var tripType: String? = null
    private var cpVisitId: String? = null
    private var cpClientMet: Boolean? = null
    private var cpOutcome: String? = null
    private var cpOutcomeNotes: String? = null
    private var cpPostponeReasons: List<String>? = null
    private var cpFollowUpDate: String? = null
    private var cpFollowUpTime: String? = null
    private var cpVisitDecisionCaptured: Boolean = false
    private var cpDecisionSelectedLocally = false
    private var serverOutcomePendingFinalClose = false
    private var verifiedArrivalLat: Double? = null
    private var verifiedArrivalLng: Double? = null
    // CP Type from the row's cpType field. When this is
    // "gift_distribution" the post-arrival flow finalises directly
    // after photo + OTP (Yes path) or photo only (No path) — the big
    // CompleteCpVisitBottomSheet booking-outcome flow is skipped.
    private var cpType: String? = null
    private val isGiftDistribution: Boolean
        get() = cpType?.equals("gift_distribution", ignoreCase = true) == true
    private val isOldClient: Boolean
        get() = cpType?.equals("old_client", ignoreCase = true) == true
    // Collection CP — Yes path opens the Payment Entry sheet which
    // writes a customerCollections row and closes the visit with
    // outcome="collection_done". No path mirrors the gift / old-client
    // behaviour (photo only, terminal outcome=collection_done).
    private val isCollectionCp: Boolean
        get() = cpType?.equals("collection_cp", ignoreCase = true) == true
    // Mobile of the CP's client — passed in from the home / CP-list
    // call sites (which already carry it as `leadPhone`). Used by the
    // Collection CP Yes path to look up confirmed bookings without
    // round-tripping back to creation state.
    private var clientMobile: String? = null
    // True once the reconcile detects this CP visit was opened as part of
    // a telecaller-fixed SV (proposedSiteVisit / lead.sv_fixed / party
    // data). Drives two UI changes:
    //   - the post-arrival CTA reads "Complete SV details" instead of
    //     "Complete CP details"
    //   - the outcome sheet opens directly in locked SV mode (no flash
    //     of the Booking tab while detect runs async inside the sheet)
    private var cpIsSvFixed: Boolean = false
    private var jointSummary: JointCpSummary? = null
    private var jointWorkflow: JointCpWorkflow? = null
    private var jointWorkflowPollJob: Job? = null
    private var jointMutationInProgress = false
    private var autoOpenedJointReview = false

    // True when this Trip Details is rendering a pure SV row (no CP
    // behind it). Set from the visitCategory arg; lets renderPreStartPhase
    // skip "Start Trip" and surface the outcome flow directly via
    // CompleteCpVisitBottomSheet.forSiteVisit. Pure-SV visits don't go
    // through the trip-tracking lifecycle on mobile — staff arrive
    // directly and record the outcome.
    private var isPureSiteVisit: Boolean = false
    private var showClientNotSeenCompletion = false
    private var pendingCpRevisit: CpRevisitInfo? = null
    // KOS-52: Set when the user picked "No, didn't see client" on the Yes/No
    // sheet. We still capture an arrival photo for proof but skip the OTP
    // request and the outcome form, then mark the visit as not-met.
    private var cpNoPathPhotoCapture = false

    // Debounce flag for the "Complete CP details" (and its per-cpType
    // variants — Submit Payment Entry / Add Visit Remarks / Confirm
    // Gift Distribution) button. The bottom sheets we open here are
    // async — show() returns before the dialog actually renders, so
    // a quick double-tap from a confused user stacks two sheets on top
    // of each other. Set on first tap, reset after the open completes
    // OR after a short backstop delay so the user can retry if the
    // open silently failed.
    private var isOpeningOutcomeSheet = false
    private val outcomeSheetGuardResetDelayMs = 1200L

    // Gift Distribution post-OTP photo capture flag — true while we
    // wait for the user to take a picture of the gift handover AFTER
    // OTP verify. The pre-OTP photo step is skipped entirely for
    // gift_distribution; the proof we care about is the gift being
    // handed over, which only happens once OTP confirms the client.
    // The camera-result handler branches on this flag to route into
    // `completeGiftDistributionWithPhoto()` instead of the usual
    // arrival-photo + OTP path.
    private var isGiftDistributionPostOtpPhotoCapture = false

    // Remarks for a Gift Distribution "Others" close that is waiting on the
    // handover photo. The gift path verifies the OTP without a photo, and
    // setOutcome refuses any CP close without photo proof, so "Others" runs
    // the same post-OTP camera step as "Gift distributed" and then closes
    // with outcome="other" + these remarks. Null on every other path.
    private var pendingGiftOtherRemarks: String? = null

    private var tvTitle: TextView? = null
    private var tvDestName: TextView? = null
    private var tvDestAddress: TextView? = null
    private var tvDistance: TextView? = null
    private var tvEta: TextView? = null
    private var tvStatus: TextView? = null
    private var tvTripStartTime: TextView? = null
    /** Real trip start (CP detail, or the moment this phone started it); null = unknown. */
    private var tripStartedAtMs: Long? = null
    private var tvStartTripLabel: TextView? = null
    private var tripStatusPill: LinearLayout? = null
    private var btnBack: View? = null
    private var btnOpenMaps: LinearLayout? = null
    private var swipeArrived: SwipeToConfirmButton? = null
    /** "● Recording 00:00:05" above Complete Trip while the CP meeting records. */
    private var btnCompleteCpDetails: Button? = null
    private var loadingOverlay: FrameLayout? = null
    /** Full-screen "Saving outcome…" shown while an SV outcome's visit completes. */
    private var svSavingOverlay: View? = null
    // Set when an SV outcome was just saved on this trip, so the completion
    // that follows shows "Saving outcome…", runs the tracking sync in the
    // background and tells Home / the Site Visits list to reload the card.
    // Cleared only once that completion succeeds, so a retry behaves the same.
    private var completingSvOutcome = false

    // Trip Progress card (Figma 5-stage stepper)
    private var tvTripStateLabel: TextView? = null
    private var tripStepStart: FrameLayout? = null
    private var tripStepEnroute: FrameLayout? = null
    private var tripStepReaching: FrameLayout? = null
    private var tripStepComplete: FrameLayout? = null
    private var tripStepStartIcon: ImageView? = null
    private var tripStepEnrouteIcon: ImageView? = null
    private var tripStepReachingIcon: ImageView? = null
    private var tripStepCompleteIcon: ImageView? = null
    private var tripStepStartLabel: TextView? = null
    private var tripStepEnrouteLabel: TextView? = null
    private var tripStepReachingLabel: TextView? = null
    private var tripStepCompleteLabel: TextView? = null
    private var tripLineSegment1: View? = null
    private var tripLineSegment2: View? = null
    private var tripLineSegment3: View? = null
    private var arrivalConfirmedForProgress = false
    /** Driver tapped "Picked from Site" — the return leg has begun. */
    private var pickedFromSiteConfirmed = false

    private val arrivalCameraLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val photoFile = pendingArrivalPhoto
        val uri = pendingArrivalPhotoUri
        if (uri != null) {
            runCatching {
                requireContext().revokeUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
        }
        if (!isAdded) return@registerForActivityResult

        val ok = result.resultCode == Activity.RESULT_OK && photoFile != null && photoFile.exists()
        if (!ok) {
            arrivalInProgress = false
            cpNoPathPhotoCapture = false
            isGiftDistributionPostOtpPhotoCapture = false
            pendingGiftOtherRemarks = null
            swipeArrived?.reset(newLabel = arrivalSwipeLabel)
            toastSafe("Photo capture cancelled")
            return@registerForActivityResult
        }
        // Photo captured — branch by flow:
        // - Gift Distribution post-OTP: upload, then close visit
        //   with outcome=gift_distributed + the photo as proof of
        //   the handover.
        // - Yes path (default): upload, then ask the client OTP
        // - No path (CP only): review photo and optional remarks, then upload
        when {
            isGiftDistributionPostOtpPhotoCapture ->
                uploadGiftDistributionPhotoThenComplete(photoFile!!)
            cpNoPathPhotoCapture ->
                showClientNotMetProofReview(photoFile!!)
            else ->
                uploadArrivalPhotoThenAskOtp(photoFile!!)
        }
    }

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            when {
                isGiftDistributionPostOtpPhotoCapture -> launchArrivalCamera()
                cpNoPathPhotoCapture -> {
                    arrivalInProgress = true
                    launchArrivalCamera()
                }
                else -> requestArrivalOtpThenOpenCamera()
            }
        }
        else {
            arrivalInProgress = false
            cpNoPathPhotoCapture = false
            isGiftDistributionPostOtpPhotoCapture = false
            pendingGiftOtherRemarks = null
            swipeArrived?.reset(newLabel = arrivalSwipeLabel)
            Toast.makeText(
                requireContext(),
                "Camera permission required to mark arrival",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        restoreArrivalCaptureState(savedInstanceState)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // The system camera is a separate app. On phones with little free
        // memory Android destroys this screen while it is open and rebuilds it
        // when the photo comes back. Without this, the in-memory photo path was
        // gone, so a photo the staff DID take was reported as
        // "Photo capture cancelled" and the arrival flow reset.
        pendingArrivalPhoto?.let { outState.putString(STATE_ARRIVAL_PHOTO_PATH, it.absolutePath) }
        pendingArrivalPhotoUri?.let { outState.putParcelable(STATE_ARRIVAL_PHOTO_URI, it) }
        pendingArrivalLat?.let { outState.putDouble(STATE_ARRIVAL_LAT, it) }
        pendingArrivalLng?.let { outState.putDouble(STATE_ARRIVAL_LNG, it) }
        pendingArrivalOtpPhoneMasked?.let { outState.putString(STATE_ARRIVAL_PHONE_MASKED, it) }
        pendingArrivalStorageId?.let { outState.putString(STATE_ARRIVAL_STORAGE_ID, it) }
        meetingRecordedForVisit?.let { outState.putString(STATE_MEETING_RECORDED, it) }
        outState.putBoolean(STATE_ARRIVAL_IN_PROGRESS, arrivalInProgress)
        outState.putBoolean(STATE_CP_NO_PATH_CAPTURE, cpNoPathPhotoCapture)
        outState.putBoolean(STATE_GIFT_POST_OTP_CAPTURE, isGiftDistributionPostOtpPhotoCapture)
        pendingGiftOtherRemarks?.let { outState.putString(STATE_GIFT_OTHER_REMARKS, it) }
    }

    private fun restoreArrivalCaptureState(state: Bundle?) {
        state ?: return
        state.getString(STATE_ARRIVAL_PHOTO_PATH)?.let { pendingArrivalPhoto = File(it) }
        @Suppress("DEPRECATION")
        (state.getParcelable<Uri>(STATE_ARRIVAL_PHOTO_URI))?.let { pendingArrivalPhotoUri = it }
        if (state.containsKey(STATE_ARRIVAL_LAT)) pendingArrivalLat = state.getDouble(STATE_ARRIVAL_LAT)
        if (state.containsKey(STATE_ARRIVAL_LNG)) pendingArrivalLng = state.getDouble(STATE_ARRIVAL_LNG)
        state.getString(STATE_ARRIVAL_PHONE_MASKED)?.let { pendingArrivalOtpPhoneMasked = it }
        state.getString(STATE_ARRIVAL_STORAGE_ID)?.let { pendingArrivalStorageId = it }
        state.getString(STATE_MEETING_RECORDED)?.let { meetingRecordedForVisit = it }
        arrivalInProgress = state.getBoolean(STATE_ARRIVAL_IN_PROGRESS, false)
        cpNoPathPhotoCapture = state.getBoolean(STATE_CP_NO_PATH_CAPTURE, false)
        isGiftDistributionPostOtpPhotoCapture = state.getBoolean(STATE_GIFT_POST_OTP_CAPTURE, false)
        pendingGiftOtherRemarks = state.getString(STATE_GIFT_OTHER_REMARKS)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        return inflater.inflate(R.layout.fragment_trip_navigation, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        session = SessionManager(requireContext())

        tvTitle = view.findViewById(R.id.tvTripTitle)
        tvDestName = view.findViewById(R.id.tvTripDestinationName)
        tvDestAddress = view.findViewById(R.id.tvTripDestinationAddress)
        tvDistance = view.findViewById(R.id.tvTripDistance)
        tvEta = view.findViewById(R.id.tvTripEta)
        tvStatus = view.findViewById(R.id.tvTripStatus)
        tvTripStartTime = view.findViewById(R.id.tvTripStartTime)
        tvStartTripLabel = view.findViewById(R.id.tvStartTripLabel)
        tripStatusPill = view.findViewById(R.id.tripStatusPill)
        btnBack = view.findViewById(R.id.btnTripBack)
        btnOpenMaps = view.findViewById(R.id.btnOpenInMaps)
        swipeArrived = view.findViewById(R.id.swipeArrived)
        btnCompleteCpDetails = view.findViewById(R.id.btnCompleteCpDetails)
        loadingOverlay = view.findViewById(R.id.tripLoadingOverlay)
        svSavingOverlay = view.findViewById(R.id.svSavingOverlay)
        mapView = view.findViewById(R.id.mapViewTrip)
        mapCard = view.findViewById(R.id.mapCard)
        mapFullScreenContainer = view.findViewById(R.id.mapFullScreenContainer)
        mapFullScreenHost = view.findViewById(R.id.mapFullScreenHost)
        view.findViewById<View>(R.id.btnMapExpand)?.setOnClickListener { expandMap() }
        // NOTE: R.id.btnOpenInMaps is the misnamed START TRIP cta (it holds
        // ivStartTripIcon / tvStartTripLabel). The maps action is the separate
        // button inside the client address card.
        view.findViewById<View>(R.id.btnOpenClientInMaps)
            ?.setOnClickListener { openInGoogleMaps() }
        view.findViewById<View>(R.id.btnMapCollapse)?.setOnClickListener { collapseMap() }

        // NO status-bar padding here on purpose. onResume calls
        // MainActivity.setTopBarAppearance(fullBleed = false), which gives the
        // activity's statusBarBackground a real height of resolveTopInset() —
        // the fragment container already starts BELOW the status bar. Adding
        // the inset again as padding pushed the header down by a second full
        // status-bar height, which is the excessive gap under "Trip Details".

        // Edge-to-edge shell: lift the pinned action row above the gesture nav
        // bar (and the main tab bar when visible) so the swipe button isn't
        // jammed against the bottom edge.
        view.findViewById<View>(R.id.bottomActions)?.let {
            com.manjugroups.m_connect.ui.common.BottomActionInsets
                .applyAboveSystemNavAndTabs(it)
        }

        tvTripStateLabel = view.findViewById(R.id.tvTripStateLabel)
        tripStepStart = view.findViewById(R.id.tripStepStart)
        tripStepEnroute = view.findViewById(R.id.tripStepEnroute)
        tripStepReaching = view.findViewById(R.id.tripStepReaching)
        tripStepComplete = view.findViewById(R.id.tripStepComplete)
        tripStepStartIcon = view.findViewById(R.id.tripStepStartIcon)
        tripStepEnrouteIcon = view.findViewById(R.id.tripStepEnrouteIcon)
        tripStepReachingIcon = view.findViewById(R.id.tripStepReachingIcon)
        tripStepCompleteIcon = view.findViewById(R.id.tripStepCompleteIcon)
        tripStepStartLabel = view.findViewById(R.id.tripStepStartLabel)
        tripStepEnrouteLabel = view.findViewById(R.id.tripStepEnrouteLabel)
        tripStepReachingLabel = view.findViewById(R.id.tripStepReachingLabel)
        tripStepCompleteLabel = view.findViewById(R.id.tripStepCompleteLabel)
        tripLineSegment1 = view.findViewById(R.id.tripLineSegment1)
        tripLineSegment2 = view.findViewById(R.id.tripLineSegment2)
        tripLineSegment3 = view.findViewById(R.id.tripLineSegment3)

        val args = requireArguments()
        visitId = args.getString(ARG_VISIT_ID)
        val placeName = args.getString(ARG_PLACE_NAME) ?: "Destination"
        val placeAddress = args.getString(ARG_PLACE_ADDRESS)
        destinationAddress = placeAddress
        val destLat = if (args.containsKey(ARG_DEST_LAT)) args.getDouble(ARG_DEST_LAT) else null
        val destLng = if (args.containsKey(ARG_DEST_LNG)) args.getDouble(ARG_DEST_LNG) else null
        if (destLat != null && destLng != null) {
            destination = LatLng(destLat, destLng)
        }
        tripType = args.getString(ARG_TRIP_TYPE)
        cpVisitId = args.getString(ARG_CP_VISIT_ID)
        staffTracksCard = view.findViewById(R.id.cpStaffTracksCard)
        staffTracksRows = view.findViewById(R.id.cpStaffTracksRows)
        involvedStaffIds = args.getStringArrayList(ARG_INVOLVED_STAFF_IDS)
            ?.filter { it.isNotBlank() }
            ?.toSet()
            ?.takeIf { it.isNotEmpty() }
        cpClientMet = if (args.containsKey(ARG_CP_CLIENT_MET)) args.getBoolean(ARG_CP_CLIENT_MET) else null
        // List arguments can contain a draft or a pre-created SV linkage.
        // Only reconciliation or an explicit outcome result confirms a decision.
        cpOutcome = null
        cpType = args.getString(ARG_CP_TYPE)
        clientMobile = args.getString(ARG_CLIENT_MOBILE)
        // A CP visit decision is complete only when an outcome exists. Client
        // Met alone can be saved before the staff exits, so reopen the sheet
        // later until outcome/project conversion is captured.
        cpVisitDecisionCaptured = false

        // LMO (telecaller) + deadline — shown only when the caller supplied
        // them (both are optional args threaded from the visit row).
        bindTripMeta(
            view,
            lmoName = args.getString(ARG_LMO_NAME),
            fieldStaffName = args.getString(ARG_FIELD_STAFF_NAME),
            deadline = args.getString(ARG_DEADLINE),
        )

        tvTitle?.text = "Trip Details"
        // The "Type" cell on the Trip Details card now surfaces the visit
        // category rather than echoing the client name (which the header
        // already shows). Same vocabulary as Home / CP Visits rows so the
        // user gets one consistent label across surfaces.
        val visitCategory = args.getString(ARG_VISIT_CATEGORY)
        val cpVisitIdLocal = args.getString(ARG_CP_VISIT_ID)
        val isPlaceOnly = args.containsKey(ARG_PLACE_ID) && args.getString(ARG_VISIT_ID).isNullOrBlank()
        // Pure-SV detection. visitCategory=site_visit AND no CP visit id
        // behind it → this is a real siteVisits row whose trip lifecycle
        // doesn't go through the legacy fieldVisits flow. The CTA at
        // the bottom of the screen becomes "Complete Outcome" instead
        // of "Start Trip"; tap opens the outcome sheet in SV mode.
        // A driver's fleet trip is mapped to visitCategory=site_visit too
        // (HomeViewModel.toTodayVisitOrNull), but drivers never record the
        // SV outcome — they run On Site → Picked from Site → End Trip.
        isPureSiteVisit = (visitCategory == "site_visit") &&
            cpVisitIdLocal.isNullOrBlank() &&
            !session.isDriverMode
        tvDestName?.text = com.manjugroups.m_connect.ui.marketing.formatCpVisitTypeLabel(
            visitCategory = visitCategory,
            cpType = cpType,
            isPlaceOnly = isPlaceOnly,
            hasCpRow = !cpVisitIdLocal.isNullOrBlank(),
        )
        tvDestAddress?.text = placeAddress?.takeIf { it.isNotBlank() } ?: "Address not available"
        // Full client address card above the map — wraps, no truncation.
        // Never fall back to the client name here: showing the name in the
        // address slot reads as a real address and hides that coordinates /
        // address are actually missing. Show an explicit placeholder instead.
        view.findViewById<TextView>(R.id.tvClientAddressFull)?.text =
            placeAddress?.takeIf { it.isNotBlank() }
                ?: "Address not available"
        bindTripClientHeader(view, placeName)

        // Full-width "Call client" action above the address card. Hidden when
        // the trip carries no client mobile so the constraint chain collapses
        // cleanly (the address card slides up under the trip-info card).
        val btnCallClient = view.findViewById<View>(R.id.btnCallClient)
        val callDigits = clientMobile?.filter { it.isDigit() }.orEmpty()
        if (callDigits.length >= 10) {
            btnCallClient?.visibility = View.VISIBLE
            btnCallClient?.setOnClickListener { dialPhone(callDigits) }
        } else {
            btnCallClient?.visibility = View.GONE
        }

        btnBack?.setOnClickListener { navigateUp() }
        // System back closes the full-screen map first (if open), otherwise
        // falls through to normal up-navigation.
        requireActivity().onBackPressedDispatcher.addCallback(
            viewLifecycleOwner,
            object : androidx.activity.OnBackPressedCallback(false) {
                override fun handleOnBackPressed() {
                    if (isMapFullScreen) collapseMap()
                }
            }.also { mapBackCallback = it },
        )
        btnOpenMaps?.setOnClickListener { ensureVisitStarted() }
        swipeArrived?.onConfirmed = { onArrivalSwipeConfirmed() }
        btnCompleteCpDetails?.setOnClickListener { onCompleteCpDetailsClicked() }

        // MMS-278: meeting recorded (or skipped) → arrival photo → OTP.
        setFragmentResultListener(MeetingAudioBottomSheet.RESULT_KEY) { _, _ ->
            val id = visitId ?: return@setFragmentResultListener
            val photoAlreadyTaken = !pendingArrivalStorageId.isNullOrBlank()
            meetingRecordedForVisit = id
            if (photoAlreadyTaken) askArrivalOtp(id) else startCpYesPath()
        }

        // Listen for OTP verify result from the bottom sheet.
        setFragmentResultListener(ArrivalOtpBottomSheet.RESULT_KEY) { _, bundle ->
            if (bundle.getBoolean(ArrivalOtpBottomSheet.KEY_CANCELLED, false)) {
                // Sheet closed without verifying: release the arrival guard
                // so the next swipe runs the flow again.
                arrivalInProgress = false
                swipeArrived?.reset(newLabel = arrivalSwipeLabel)
                return@setFragmentResultListener
            }
            val otp = bundle.getString(ArrivalOtpBottomSheet.KEY_OTP).orEmpty()
            onArrivalOtpVerified(otp)
        }

        // KOS-37: CP-visit only — listen for the Client Met / Outcome sheet
        // result and finalize completion afterward.
        setFragmentResultListener(CompleteCpVisitBottomSheet.RESULT_KEY) { _, bundle ->
            isOpeningOutcomeSheet = false
            cpDecisionSelectedLocally = true
            cpVisitDecisionCaptured = true
            pendingCpRevisit = CpRevisitConfirmation.fromResult(bundle)
            val outcome = bundle.getString(CompleteCpVisitBottomSheet.KEY_OUTCOME)
            cpClientMet = if (bundle.containsKey(CompleteCpVisitBottomSheet.KEY_CLIENT_MET)) {
                bundle.getBoolean(CompleteCpVisitBottomSheet.KEY_CLIENT_MET)
            } else {
                cpClientMet
            }
            cpOutcome = outcome ?: cpOutcome
            // MMS-278: an SV outcome saved here also ends this phone's session recording.
            if (isPureSiteVisit && !outcome.isNullOrBlank()) {
                completingSvOutcome = true
                arguments?.getString(ARG_VISIT_ID)?.takeIf { it.isNotBlank() }?.let { svId ->
                    val app = requireContext().applicationContext
                    com.manjugroups.m_connect.audio.MeetingAudioRecorder
                        .stop(app, com.manjugroups.m_connect.audio.MeetingAudioRecorder.svKey(svId))
                        ?.let { rec ->
                            com.manjugroups.m_connect.audio.MeetingAudioUploadWorker.enqueue(
                                app,
                                com.manjugroups.m_connect.audio.MeetingAudioUploadWorker.KIND_SV,
                                svId,
                                rec,
                            )
                        }
                }
            }
            cpOutcomeNotes = bundle.getString(CompleteCpVisitBottomSheet.KEY_OUTCOME_NOTES)
            cpPostponeReasons = bundle.getStringArrayList(CompleteCpVisitBottomSheet.KEY_POSTPONE_REASONS)
            cpFollowUpDate = bundle.getString(CompleteCpVisitBottomSheet.KEY_FOLLOW_UP_DATE)
            cpFollowUpTime = bundle.getString(CompleteCpVisitBottomSheet.KEY_FOLLOW_UP_TIME)
            if (outcome == "cancelled" || outcome == "rejected") {
                // These atomic outcome routes already close the CP row, linked
                // SV, field visit and daily task. Completing the field visit a
                // second time can turn a successful outcome into a false error.
                clearVisitLocallyStarted()
                pendingArrivalStorageId = null
                arrivalInProgress = false
                val message = if (outcome == "rejected") {
                    "Visit rejected and follow-up created"
                } else {
                    "Site visit cancelled"
                }
                toastSafe(message)
                navigateUp()
            } else if (isJointCpWorkflow() && jointWorkflow?.actorRole == "outcome_owner") {
                submitJointCpForReview()
            } else if (isJointCpWorkflow() && jointWorkflow?.actorRole == "reviewer") {
                view?.post { requestJointReviewerRemarkThenComplete() }
            } else {
                finalizeCompleteVisit()
            }
        }
        setFragmentResultListener(CpClientSeenBottomSheet.RESULT_KEY) { _, bundle ->
            if (bundle.getBoolean(CpClientSeenBottomSheet.KEY_CANCELLED, false)) {
                arrivalInProgress = false
                swipeArrived?.reset(newLabel = arrivalSwipeLabel)
                return@setFragmentResultListener
            }
            val clientSeen = bundle.getBoolean(CpClientSeenBottomSheet.KEY_CLIENT_SEEN)
            if (clientSeen) {
                recordClientMetEarly()
                startCpYesPath()
            } else {
                startCpNoPath()
            }
        }
        setFragmentResultListener(CpClientNotMetProofBottomSheet.RESULT_KEY) { _, bundle ->
            val photo = bundle.getString(CpClientNotMetProofBottomSheet.KEY_PHOTO_PATH)
                ?.takeIf { it.isNotBlank() }
                ?.let(::File)
            when (bundle.getString(CpClientNotMetProofBottomSheet.KEY_ACTION)) {
                CpClientNotMetProofBottomSheet.ACTION_SUBMIT -> {
                    if (photo == null || !photo.exists()) {
                        resetClientNotMetCapture("Captured photo is no longer available. Please retake it.")
                    } else {
                        uploadArrivalPhotoThenCompleteWithoutClient(
                            photo,
                            bundle.getString(CpClientNotMetProofBottomSheet.KEY_REMARKS),
                        )
                    }
                }
                CpClientNotMetProofBottomSheet.ACTION_RETAKE -> {
                    photo?.let(::discardUploadedArrivalPhoto)
                    cpNoPathPhotoCapture = true
                    arrivalInProgress = true
                    launchArrivalCamera()
                }
                else -> {
                    photo?.let(::discardUploadedArrivalPhoto)
                    resetClientNotMetCapture()
                }
            }
        }
        setFragmentResultListener(CpTripCompletedBottomSheet.RESULT_KEY) { _, _ ->
            navigateUp()
        }

        mapView?.onCreate(savedInstanceState)
        mapView?.getMapAsync(this)

        // Opening the card is view-only. The trip start API must run only
        // from the explicit Start Trip button.
        renderPreStartPhase()

        // KOS: status pill must mirror the home card. If the visit is already
        // in-progress/arrived, override the "Start" pill rendered above so
        // there's no flicker where the detail page disagrees with the list.
        val incomingStatus = args.getString(ARG_STATUS).orEmpty().lowercase(Locale.getDefault())
        if (incomingStatus == "pending_gm_approval" || incomingStatus == "pending-gm-approval") {
            renderHeldForApproval()
        }
        when (incomingStatus) {
            "arrived", "arrival_verified", "arrival-verified", "on_site", "on-site" -> {
                visitStarted = true
                arrivalConfirmedForProgress = true
                showTripStartTime()
                applyStatusPill(if (session.isDriverMode) "On Site" else "Reaching")
                btnOpenMaps?.visibility = View.GONE
                renderArrivalPhase(alreadyArrived = true)
            }
            // Driver return leg (fleet phase picked_from_site). Without this
            // branch the screen stayed on the pre-start view, so a driver
            // reopening the trip saw "Complete Outcome" instead of End Trip.
            "picked_from_site", "picked-from-site" -> if (session.isDriverMode) {
                visitStarted = true
                arrivalConfirmedForProgress = true
                pickedFromSiteConfirmed = true
                showTripStartTime()
                applyStatusPill("Picked from Site")
                btnOpenMaps?.visibility = View.GONE
                renderArrivalPhase(alreadyArrived = true)
            }
            "in-progress", "in_progress", "ongoing", "started", "active" -> {
                visitStarted = true
                showTripStartTime()
                applyStatusPill("Enroute")
                btnOpenMaps?.visibility = View.GONE
                renderArrivalPhase(alreadyArrived = false)
            }
                    "completed", "complete", "done", "closed" -> {
                        visitStarted = true
                        showTripStartTime()
                        btnOpenMaps?.visibility = View.GONE
                        if (isJointCpWorkflow() && jointWorkflow?.state != "completed") {
                            arrivalConfirmedForProgress = true
                            applyStatusPill("Waiting review")
                            renderArrivalPhase(alreadyArrived = true)
                        } else {
                            applyStatusPill("Complete")
                            swipeArrived?.visibility = View.GONE
                            btnCompleteCpDetails?.visibility = View.GONE
                        }
                    }
        }

        // Deploy-independent bridge: if the backend list still reports a
        // pre-start status but this device already started the trip, show the
        // enroute/arrival phase so re-opening the card doesn't reset to
        // "Start Trip". A backend arrived/completed status above already took
        // over and skipped this.
        val isPreStartStatus =
            incomingStatus.isBlank() ||
                incomingStatus in setOf("scheduled", "assigned", "pending", "in_progress_cp")
        if (isPreStartStatus && !visitStarted && isVisitLocallyStarted()) {
            visitStarted = true
            showTripStartTime()
            applyStatusPill("Enroute")
            btnOpenMaps?.visibility = View.GONE
            renderArrivalPhase(alreadyArrived = false)
        }

        // Self-healing: ARG_STATUS comes from whatever the home list said,
        // which can lag the server (e.g. the legacy /today-visits row
        // says "scheduled" but the spawned fieldVisits row is already
        // "arrived" because the staff finished arrival OTP on a prior
        // session). For CP visits, re-check the server-side truth and
        // jump straight to the post-arrival phase so we never push the
        // user through Start Trip → Swipe again on a trip they've
        // already done.
        if (!cpVisitId.isNullOrBlank()) {
            reconcileCpVisitStatusFromServer()
        }

        setFragmentResultListener(DriverEndTripBottomSheet.RESULT_KEY) { _, bundle ->
            val success = bundle.getBoolean("success")
            if (success) {
                toastSafe("Trip completed successfully")
                navigateUp()
            }
        }
    }

    // ---------- Joint CP ----------

    // Same rule as the completion sheet: the argument may carry the Joint CP
    // category rather than "joint_cp", and it arrives unnormalised, so match
    // on the normalised value and accept a loaded workflow as proof.
    private fun isJointCpWorkflow(): Boolean =
        isJointCpTypeValue(cpType) || jointWorkflow != null

    private suspend fun setConfirmedCpOutcome(
        request: com.manjugroups.m_connect.network.SetOutcomeRequest,
    ) = geoApi.setCpVisitOutcomeConfirmed(
        token = session.bearerToken,
        request = request,
        actingStaffId = session.staffId,
        jointCp = isJointCpWorkflow(),
    )

    private fun startJointWorkflowPolling() {
        if (!isJointCpWorkflow() || cpVisitId.isNullOrBlank() || jointWorkflowPollJob != null) return
        jointWorkflowPollJob = viewLifecycleOwner.lifecycleScope.launch {
            while (isActive) {
                refreshJointWorkflow()
                delay(JOINT_WORKFLOW_POLL_MS)
            }
        }
    }

    private suspend fun refreshJointWorkflow() {
        val cpId = cpVisitId ?: return
        runCatching { geoApi.getJointCpWorkflow(session.bearerToken, cpId) }
            .onSuccess { response ->
                if (!response.success || response.workflow == null || !isAdded) return@onSuccess
                response.visit?.joint?.let { jointSummary = it }
                val workflow = resolvedJointCpWorkflowForActor(
                    response.workflow,
                    session.staffId,
                    response.visit?.joint ?: jointSummary,
                )
                jointWorkflow = workflow
                view?.let {
                    bindJointCp(it, response.visit?.joint ?: jointSummary)
                    applyJointWorkflowPresentation(it, workflow)
                }
                // Offer the review once per screen. Keying this on the outcome
                // revision reopened the form on every poll after the reviewer's
                // own edits bumped the revision, stacking it over the remarks
                // dialog.
                if (jointCpReviewerCanReview(workflow) &&
                    !autoOpenedJointReview &&
                    !isOpeningOutcomeSheet
                ) {
                    autoOpenedJointReview = true
                    btnCompleteCpDetails?.post { showJointReviewChoice() }
                }
            }
            .onFailure {
                // The endpoint is additive. Until the backend deployment lands,
                // preserve the existing trip flow instead of disabling a live CP.
                android.util.Log.d("TripNav", "Joint workflow refresh unavailable", it)
            }
    }

    private fun applyJointWorkflowPresentation(view: View, workflow: JointCpWorkflow) {
        view.findViewById<TextView>(R.id.tvJointPendingFor)?.apply {
            text = jointWorkflowCardMessage(workflow)
            visibility = View.VISIBLE
        }
        if (workflow.state == "completed") {
            applyStatusPill("Complete")
            swipeArrived?.visibility = View.GONE
            btnCompleteCpDetails?.visibility = View.GONE
            return
        }
        if (visitStarted) renderArrivalPhase(arrivalConfirmedForProgress)
    }

    private fun jointWaitingMessage(workflow: JointCpWorkflow): String {
        val owner = workflow.outcomeOwnerName?.trim()?.takeIf { it.isNotEmpty() }
            ?: "the outcome owner"
        return when {
        workflow.state == "completed" -> {
            val reviewer = workflow.reviewedByTemplateName ?: workflow.reviewedByName ?: "reviewer"
            "Outcome reviewed by $reviewer"
        }
        workflow.state == "pending_review" && workflow.actorRole == "outcome_owner" -> {
            val reviewer = workflow.reviewerName?.trim()?.takeIf { it.isNotEmpty() }
                ?: "the higher-level partner"
            "Waiting for $reviewer to add remarks and complete"
        }
        jointCpReviewerCanReview(workflow) ->
            "Review $owner's outcome and make any required changes"
        workflow.actorRole == "reviewer" ->
            "Waiting for $owner to submit the outcome"
        workflow.actorRole == "outcome_owner" && jointCpAwaitingReviewerTrip(workflow) -> {
            val reviewer = workflow.reviewerName?.trim()?.takeIf { it.isNotEmpty() }
                ?: "the higher-level partner"
            "Waiting for $reviewer to start their trip"
        }
        jointCpOutcomeOwnerCanEnterOutcome(workflow) ->
            "OTP verified. Complete the outcome and send it for review"
        workflow.actorRole == "outcome_owner" ->
            "Complete OTP and photo, then submit the outcome"
        workflow.outcomeOwnerStaffId != null || workflow.reviewerStaffId != null ->
            "Joint CP role assignment is out of sync. Refresh this visit or ask admin to repair it"
        else -> "Waiting for Joint CP workflow update"
        }
    }

    private fun jointWorkflowCardMessage(workflow: JointCpWorkflow): String {
        val owner = workflow.outcomeOwnerName?.trim()?.takeIf { it.isNotEmpty() }
            ?: "Lower-level staff"
        val reviewer = workflow.reviewerName?.trim()?.takeIf { it.isNotEmpty() }
            ?: "Higher-level staff"
        return "Outcome & OTP: $owner\nRemarks, review & complete: $reviewer\n${jointWaitingMessage(workflow)}"
    }

    /** Returns true when Joint CP owns the bottom actions for this phase. */
    private fun renderJointWorkflowActions(alreadyArrived: Boolean): Boolean {
        val workflow = jointWorkflow ?: return false
        if (!visitStarted) return false

        if (!alreadyArrived && workflow.actorRole == "outcome_owner") {
            return false
        }

        swipeArrived?.visibility = View.GONE
        btnCompleteCpDetails?.visibility = View.VISIBLE
        val reviewerCanReview = jointCpReviewerCanReview(workflow)
        val ownerCanEnterOutcome = jointCpOutcomeOwnerCanEnterOutcome(workflow)
        btnCompleteCpDetails?.isEnabled = !jointMutationInProgress &&
            (ownerCanEnterOutcome || reviewerCanReview)
        btnCompleteCpDetails?.text = when {
            jointMutationInProgress -> "Updating Joint CP..."
            reviewerCanReview -> "Review outcome"
            ownerCanEnterOutcome -> "Enter outcome"
            workflow.actorRole == "reviewer" -> {
                val owner = workflow.outcomeOwnerName?.trim()?.takeIf { it.isNotEmpty() }
                    ?: "outcome owner"
                "Waiting for $owner"
            }
            jointCpAwaitingReviewerTrip(workflow) -> {
                val reviewer = workflow.reviewerName?.trim()?.takeIf { it.isNotEmpty() }
                    ?: "partner"
                "Waiting for $reviewer to start"
            }
            else -> "Waiting for partner"
        }
        return true
    }

    private fun submitJointCpForReview() {
        if (jointMutationInProgress) return
        val cpId = cpVisitId ?: return
        val fieldId = com.manjugroups.m_connect.ui.marketing.jointCpFieldVisitIdOrNull(visitId, cpId)
        var expectedOutcomeRevision = jointWorkflow?.outcomeRevision
        jointMutationInProgress = true
        renderArrivalPhase(alreadyArrived = true)
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                // Saving the outcome writes a new draft revision on the server,
                // so the revision cached before the sheet opened is now stale
                // and submit-review rejects it ("outcome changed"). Read the
                // revision the save just produced.
                val latest = runCatching { geoApi.getJointCpWorkflow(session.bearerToken, cpId) }
                    .getOrNull()
                    ?.takeIf { it.success }
                    ?.workflow
                latest?.outcomeRevision?.let { expectedOutcomeRevision = it }
                checkNotNull(expectedOutcomeRevision) {
                    "Couldn't load the Joint CP outcome. Check your connection and try again."
                }
                val response = geoApi.submitJointCpReview(
                    session.bearerToken,
                    java.util.UUID.randomUUID().toString(),
                    JointCpSubmitReviewRequest(
                        id = cpId,
                        fieldVisitId = fieldId,
                        lat = pendingArrivalLat,
                        lng = pendingArrivalLng,
                        capturedAt = System.currentTimeMillis(),
                        arrivalPhotoStorageId = pendingArrivalStorageId,
                        expectedOutcomeRevision = expectedOutcomeRevision,
                    ),
                )
                check(response.success && response.workflow != null) {
                    jointCpResponseErrorMessage(response, "Could not send outcome for review")
                }
                jointWorkflow = resolvedJointCpWorkflowForActor(
                    response.workflow,
                    session.staffId,
                    response.visit?.joint ?: jointSummary,
                )
                clearVisitLocallyStarted()
                toastSafe("Outcome sent for review")
            } catch (e: Exception) {
                val readback = runCatching {
                    geoApi.getJointCpWorkflow(session.bearerToken, cpId)
                }.getOrNull()
                val recovered = readback
                    ?.takeIf { it.success && it.workflow != null }
                    ?.let {
                        resolvedJointCpWorkflowForActor(
                            it.workflow!!,
                            session.staffId,
                            it.visit?.joint ?: jointSummary,
                        )
                    }
                if (isJointCpSubmissionConfirmed(recovered, expectedOutcomeRevision)) {
                    jointWorkflow = recovered
                    clearVisitLocallyStarted()
                    Toast.makeText(
                        requireContext(),
                        "Outcome sent for review",
                        Toast.LENGTH_SHORT,
                    ).show()
                } else {
                    Toast.makeText(
                        requireContext(),
                        jointCpThrowableMessage(e, "Could not send review"),
                        Toast.LENGTH_LONG,
                    ).show()
                }
            } finally {
                jointMutationInProgress = false
                jointWorkflow?.let { view?.let { root -> applyJointWorkflowPresentation(root, it) } }
            }
        }
    }

    /**
     * The reviewer's decision: complete the owner's outcome as submitted, or
     * edit it first.
     *
     * Reviewing used to force the full outcome form. Saving it re-recorded the
     * outcome (a client-not-met outcome was flipped to met, then rejected), and
     * every save bumped the draft revision so completion failed with
     * OUTCOME_REVISION_CONFLICT. Completing as submitted needs no re-save.
     */
    private fun showJointReviewChoice() {
        if (!isAdded || jointMutationInProgress) return
        // Read the workflow first. The cached copy can be a poll old — and a
        // stale one silently did nothing, so "Review outcome" looked dead until
        // the staff member refreshed the screen.
        viewLifecycleOwner.lifecycleScope.launch {
            refreshJointWorkflow()
            if (!isAdded) return@launch
            showJointReviewChoiceNow()
        }
    }

    private fun showJointReviewChoiceNow() {
        val workflow = jointWorkflow ?: return
        if (!jointCpReviewerCanReview(workflow)) {
            Toast.makeText(
                requireContext(),
                com.manjugroups.m_connect.ui.marketing.JointCpReviewFlow.reviewUnavailableMessage(workflow),
                Toast.LENGTH_LONG,
            ).show()
            return
        }
        val owner = workflow.outcomeOwnerName?.trim()?.takeIf { it.isNotEmpty() } ?: "The outcome owner"
        val summary = workflow.outcomeSummary?.trim()?.takeIf { it.isNotEmpty() }
            ?: workflow.outcome?.replace('_', ' ')?.trim()?.takeIf { it.isNotEmpty() }
            ?: "No outcome details were returned."
        AlertDialog.Builder(requireContext())
            .setTitle("Review Joint CP outcome")
            .setMessage("$owner submitted:\n\n$summary")
            .setPositiveButton("Complete with remarks") { _, _ -> requestJointReviewerRemarkThenComplete() }
            .setNeutralButton("Edit outcome") { _, _ ->
                if (!isOpeningOutcomeSheet) {
                    isOpeningOutcomeSheet = true
                    showCpCompletionSheet()
                }
            }
            .setNegativeButton("Later", null)
            .show()
    }

    private fun requestJointReviewerRemarkThenComplete() {
        if (jointMutationInProgress) return
        val input = EditText(requireContext()).apply {
            hint = "Enter review remarks"
            minLines = 3
            maxLines = 5
            setPadding(dpToPx(16), dpToPx(12), dpToPx(16), dpToPx(12))
        }
        val container = android.widget.FrameLayout(requireContext()).apply {
            setPadding(dpToPx(20), 0, dpToPx(20), 0)
            addView(input, android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
        }
        val dialog = AlertDialog.Builder(requireContext())
            .setTitle("Complete Joint CP")
            .setMessage("Add the higher-level staff review remarks. Completion will close the trip for both staff.")
            .setView(container)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Complete", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val remarks = input.text?.toString()?.trim().orEmpty()
                if (remarks.isEmpty()) {
                    input.error = "Review remarks are required"
                    return@setOnClickListener
                }
                dialog.dismiss()
                completeJointCpReview(remarks)
            }
        }
        dialog.show()
    }

    private fun completeJointCpReview(reviewerRemarks: String) {
        if (jointMutationInProgress) return
        val cpId = cpVisitId ?: return
        var expectedCredits = setOfNotNull(
            jointWorkflow?.outcomeOwnerStaffId,
            jointWorkflow?.reviewerStaffId,
        )
        jointMutationInProgress = true
        renderArrivalPhase(alreadyArrived = true)
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val latest = runCatching { geoApi.getJointCpWorkflow(session.bearerToken, cpId) }
                    .getOrNull()
                    ?.takeIf { it.success && it.workflow != null }
                    ?.let {
                        resolvedJointCpWorkflowForActor(
                            it.workflow!!,
                            session.staffId,
                            it.visit?.joint ?: jointSummary,
                        )
                    }
                latest?.let { jointWorkflow = it }
                val workflow = latest ?: jointWorkflow
                    ?: error("The submitted outcome is not ready for review completion")
                val revision = jointCpReviewRevision(workflow)
                    ?: error("The submitted outcome is not ready for review completion")
                val response = geoApi.completeJointCpReview(
                    session.bearerToken,
                    java.util.UUID.randomUUID().toString(),
                    JointCpCompleteReviewRequest(cpId, revision, reviewerRemarks),
                )
                check(response.success && response.workflow?.state == "completed") {
                    jointCpResponseErrorMessage(response, "Could not complete Joint CP review")
                }
                expectedCredits = setOfNotNull(
                    workflow.outcomeOwnerStaffId,
                    workflow.reviewerStaffId,
                )
                val returnedCredits = response.creditedStaffIds
                    ?: response.workflow.creditedStaffIds
                check(returnedCredits == null || returnedCredits.toSet().containsAll(expectedCredits)) {
                    "Joint CP completed without crediting both participants"
                }
                jointWorkflow = resolvedJointCpWorkflowForActor(
                    response.workflow,
                    session.staffId,
                    response.visit?.joint ?: jointSummary,
                )
                clearVisitLocallyStarted()
                val reviewedBy = response.workflow.reviewedByTemplateName
                    ?: response.workflow.reviewedByName
                    ?: "reviewer"
                toastSafe("Outcome reviewed by $reviewedBy", Toast.LENGTH_LONG)
                navigateUp()
            } catch (e: Exception) {
                val readback = runCatching {
                    geoApi.getJointCpWorkflow(session.bearerToken, cpId)
                }.getOrNull()
                val recovered = readback
                    ?.takeIf { it.success && it.workflow != null }
                    ?.let {
                        resolvedJointCpWorkflowForActor(
                            it.workflow!!,
                            session.staffId,
                            it.visit?.joint ?: jointSummary,
                        )
                    }
                if (isJointCpCompletionConfirmed(recovered, expectedCredits)) {
                    jointWorkflow = recovered
                    clearVisitLocallyStarted()
                    Toast.makeText(
                        requireContext(),
                        "Joint CP completed",
                        Toast.LENGTH_LONG,
                    ).show()
                    navigateUp()
                } else {
                    Toast.makeText(
                        requireContext(),
                        jointCpThrowableMessage(e, "Could not complete review"),
                        Toast.LENGTH_LONG,
                    ).show()
                }
            } finally {
                jointMutationInProgress = false
            }
        }
    }

    /**
     * Renders a Joint CP onto the field-staff card: both participants with
     * their own progress, and who the visit is still waiting on.
     *
     * A Joint CP has two independently tracked trips against one client place, so a
     * single "Field Staff" name would be actively misleading — the person
     * reading this screen may be either participant, or a manager looking at
     * both. Called with null for every other cpType, which restores the plain
     * single-name card.
     */
    private fun bindJointCp(view: View, joint: JointCpSummary?) {
        val block = view.findViewById<LinearLayout>(R.id.jointParticipantsBlock)
        val pill = view.findViewById<TextView>(R.id.tvJointCpPill)
        val rows = view.findViewById<LinearLayout>(R.id.jointParticipantRows)
        val pending = view.findViewById<TextView>(R.id.tvJointPendingFor)
        val label = view.findViewById<TextView>(R.id.tvFieldStaffLabel)
        val nameView = view.findViewById<TextView>(R.id.tvTripFieldStaff)
        val card = view.findViewById<View>(R.id.fieldStaffCard)

        if (joint != null) jointSummary = joint
        val workflow = joint?.workflow ?: jointWorkflow
        val participants = joint?.participants.orEmpty().ifEmpty {
            listOfNotNull(
                workflow?.outcomeOwnerStaffId?.let { staffId ->
                    JointCpParticipant(
                        staffId = staffId,
                        staffName = workflow.outcomeOwnerName,
                        isPrimary = true,
                        workflowRole = "outcome_owner",
                    )
                },
                workflow?.reviewerStaffId?.let { staffId ->
                    JointCpParticipant(
                        staffId = staffId,
                        staffName = workflow.reviewerName,
                        workflowRole = "reviewer",
                    )
                },
            ).distinctBy { it.staffId }
        }
        if (participants.isEmpty()) {
            block?.visibility = View.GONE
            pill?.visibility = View.GONE
            label?.text = "Field Staff"
            return
        }

        card?.visibility = View.VISIBLE
        pill?.visibility = View.VISIBLE
        block?.visibility = View.VISIBLE
        label?.text = "Field Staff (2) · Joint"
        // The headline names both, because "assigned to" on a Joint CP means
        // both people, not the one whose id happens to sit on the visit row.
        nameView?.text = participants
            .mapNotNull { it.staffName?.takeIf { n -> n.isNotBlank() } }
            .joinToString(" & ")
            .ifBlank { "—" }

        rows?.removeAllViews()
        participants.forEach { p -> rows?.addView(jointParticipantRow(p)) }

        // Workflow roles are resolved from IAM templates by the backend. Never
        // infer authority from the displayed designation or participant order.
        if (workflow == null) {
            pending?.visibility = View.GONE
        } else {
            val verified = resolvedJointCpWorkflowForActor(workflow, session.staffId, joint ?: jointSummary)
            jointWorkflow = verified
            pending?.text = jointWorkflowCardMessage(verified)
            pending?.visibility = View.VISIBLE
        }
    }

    /** One participant line: name on the left, their own status chip right. */
    private fun jointParticipantRow(p: JointCpParticipant): View {
        val ctx = requireContext()
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, dpToPx(8), 0, dpToPx(8))
        }
        row.addView(TextView(ctx).apply {
            text = p.staffName?.takeIf { it.isNotBlank() } ?: "Unnamed staff"
            textSize = 13f
            setTextColor(android.graphics.Color.parseColor("#101828"))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            )
        })
        // The outcome matters as much as the status: a manager wants to see
        // that one said Interested and the other did not.
        p.outcome?.takeIf { it.isNotBlank() }?.let { outcome ->
            row.addView(TextView(ctx).apply {
                text = com.manjugroups.m_connect.ui.marketing.formatCpOutcomeLabel(outcome)
                textSize = 11f
                setTextColor(android.graphics.Color.parseColor("#475467"))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dpToPx(8) }
            })
        }
        row.addView(jointStatusChip(p.status))
        return row
    }

    private fun jointStatusChip(status: String?): View {
        val (text, fg, bg) = when (status) {
            "completed" -> Triple("Done", "#067647", "#ECFDF3")
            "in_progress" -> Triple("On the way", "#B54708", "#FFFAEB")
            "pending_gm_approval" -> Triple("Awaiting GM", "#B54708", "#FFFAEB")
            "cancelled" -> Triple("Cancelled", "#B42318", "#FEF3F2")
            else -> Triple("Not started", "#475467", "#F2F4F7")
        }
        return TextView(requireContext()).apply {
            this.text = text
            textSize = 10f
            setTextColor(android.graphics.Color.parseColor(fg))
            setPadding(dpToPx(8), dpToPx(3), dpToPx(8), dpToPx(3))
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dpToPx(9).toFloat()
                setColor(android.graphics.Color.parseColor(bg))
            }
        }
    }

    private fun dpToPx(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    /** Fill (or hide) the LMO + Deadline cells on the Trip Details card. */
    private fun bindTripMeta(
        view: View,
        lmoName: String?,
        fieldStaffName: String?,
        deadline: String?,
    ) {
        // Assigned field staff, on its own full-width card above Call Client.
        // Hidden when unknown rather than showing a dash — an empty labelled
        // card is worse than no card.
        val staffCard = view.findViewById<View>(R.id.fieldStaffCard)
        val staff = fieldStaffName?.takeIf { it.isNotBlank() }
        if (staff != null) {
            view.findViewById<TextView>(R.id.tvTripFieldStaff)?.text = staff
            staffCard?.visibility = View.VISIBLE
        } else {
            staffCard?.visibility = View.GONE
        }

        val lmoRow = view.findViewById<View>(R.id.lmoCard)
        val lmo = lmoName?.takeIf { it.isNotBlank() }
        if (lmo != null) {
            view.findViewById<TextView>(R.id.tvTripLmo)?.text = lmo
            lmoRow?.visibility = View.VISIBLE
        } else {
            lmoRow?.visibility = View.GONE
        }

        val deadlineRow = view.findViewById<View>(R.id.rowTripDeadline)
        val dl = deadline?.takeIf { it.isNotBlank() }
        if (dl != null) {
            view.findViewById<TextView>(R.id.tvTripDeadline)?.text = dl
            deadlineRow?.visibility = View.VISIBLE
        } else {
            deadlineRow?.visibility = View.GONE
        }
    }

    private fun reconcileCpVisitStatusFromServer() {
        val cpId = cpVisitId ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val detail = runCatching {
                    geoApi.getCpVisitDetail(session.bearerToken, cpId)
                }.getOrNull()
                val cp = detail?.visit?.takeIf { detail.success }
                    ?: geoApi.getMyMarketingCpVisits(
                        session.bearerToken,
                        fromDate = null,
                        toDate = null,
                        limit = 200,
                    ).takeIf { it.success }
                        ?.visits
                        ?.firstOrNull { it.id == cpId }
                    ?: return@launch
                if (!isAdded) return@launch
                cpType = cp.cpType ?: cpType
                cpClientMet = cp.clientMet ?: cpClientMet
                val persistedOutcome = com.manjugroups.m_connect.ui.marketing.confirmedCpOutcome(
                    cp.status, cp.outcome, cp.convertedSiteVisitId, cp.convertedBookingId,
                )
                if (!cpDecisionSelectedLocally) {
                    cpOutcome = persistedOutcome
                    cpVisitDecisionCaptured = com.manjugroups.m_connect.ui.marketing.isCpDecisionCommitted(cp.status)
                }
                cp.arrivalProof?.let { proof ->
                    pendingArrivalStorageId = proof.photoStorageId ?: pendingArrivalStorageId
                    if (proof.otpVerifiedAt != null) {
                        arrivalConfirmedForProgress = true
                        verifiedArrivalLat = proof.gpsLat
                        verifiedArrivalLng = proof.gpsLng
                    }
                }
                jointSummary = cp.joint ?: jointSummary
                // Read-only CP map overlay: who is on this CP and their
                // tracks. Never alters the trip state handled below.
                onStaffTracksCpDetail(cp)
                visitId = com.manjugroups.m_connect.ui.marketing.resolveCpFieldVisitId(
                    cpVisitId = cpId,
                    parentFieldVisitId = cp.fieldVisitId,
                    joint = cp.joint,
                    currentStaffId = session.staffId,
                )
                cp.joint?.workflow?.let {
                    jointWorkflow = resolvedJointCpWorkflowForActor(it, session.staffId, cp.joint)
                }
                startJointWorkflowPolling()

                // Detect SV-fix mode from the same three signals the
                // outcome sheet uses (proposedSiteVisit / lead.sv_fixed
                // / party data). Drives two surfaces: the CTA label on
                // this screen flips to "Complete SV details", and the
                // sheet open is hinted so it skips the Booking-tab
                // default render that was causing the visible flash.
                val proposedHasFields = cp.proposedSiteVisit?.let { p ->
                    !p.projectId.isNullOrBlank() ||
                        !p.scheduledDate.isNullOrBlank() ||
                        !p.scheduledTime.isNullOrBlank() ||
                        !p.inchargeStaffId.isNullOrBlank() ||
                        !p.hodStaffId.isNullOrBlank() ||
                        !p.bdoStaffId.isNullOrBlank() ||
                        !p.avpStaffId.isNullOrBlank() ||
                        !p.gmStaffId.isNullOrBlank() ||
                        !p.seniorManagerStaffId.isNullOrBlank()
                } ?: false
                val leadFlaggedSvFixed = cp.lead?.followUpStatus
                    ?.lowercase(Locale.getDefault())
                    ?.let { s -> s == "sv_fixed" || s.contains("sv_fixed") || s.contains("sv-fixed") }
                    ?: false
                val hasSvFixParty = (cp.expectedAttendeeCount ?: 0) > 0 ||
                    (cp.attendees?.isNotEmpty() == true) ||
                    !cp.foodPreferences.isNullOrBlank() ||
                    !cp.vehiclePreference.isNullOrBlank()
                cpIsSvFixed = proposedHasFields || leadFlaggedSvFixed || hasSvFixParty
                if (cpIsSvFixed) {
                    btnCompleteCpDetails?.text = "Complete SV details"
                }
                android.util.Log.d(
                    "TripNav",
                    "reconcile: cpIsSvFixed=$cpIsSvFixed (proposed=$proposedHasFields " +
                        "lead=$leadFlaggedSvFixed party=$hasSvFixParty)",
                )

                // Joint CP: paint both participants and who the visit is
                // still waiting on. Done on the reconcile rather than at
                // bind time because the partner's leg advances while this
                // staff is on the road, and this is the call that already
                // re-reads the server's view of the visit.
                view?.let { bindJointCp(it, cp.joint) }

                // Pick the most-advanced authoritative status: prefer the
                // spawned fieldVisits row (where "arrived" lives) over
                // the CP-side lifecycle (which only tracks
                // scheduled/in_progress/completed).
                val participantStatus = com.manjugroups.m_connect.ui.marketing.resolveParticipantCpEffectiveStatus(
                    cp.effectiveStatus,
                    cp.status,
                    cp.fieldVisit?.status,
                    cp.joint,
                    session.staffId,
                    cpCompletedAt = cp.completedAt,
                    fieldVisitCompletedAt = cp.fieldVisit?.completedAt,
                    arrivalOtpVerifiedAt = cp.arrivalProof?.otpVerifiedAt,
                    parentFieldVisitId = cp.fieldVisitId,
                )
                    .lowercase(Locale.getDefault())
                val effective = com.manjugroups.m_connect.ui.marketing.cpOutcomeCaptureStatus(cp.status, participantStatus)
                heldForApproval = effective.replace('-', '_') == "pending_gm_approval"
                serverOutcomePendingFinalClose = persistedOutcome != null && effective !in setOf(
                    "completed", "complete", "done", "closed", "cancelled", "canceled",
                    "postponed", "pending_gm_approval",
                )
                when (effective) {
                    "arrived", "arrival_verified", "arrival-verified", "on_site", "on-site" -> {
                        visitStarted = true
                        arrivalConfirmedForProgress = true
                        showTripStartTime()
                        applyStatusPill(if (session.isDriverMode) "On Site" else "Reaching")
                        btnOpenMaps?.visibility = View.GONE
                        renderArrivalPhase(alreadyArrived = true)
                    }
                    "in-progress", "in_progress", "ongoing", "started", "active" -> {
                        // Only flip if we weren't already past the
                        // enroute phase locally. Don't downgrade the UI
                        // from arrived to enroute.
                        if (!arrivalConfirmedForProgress) {
                            visitStarted = true
                            showTripStartTime()
                            applyStatusPill("Enroute")
                            btnOpenMaps?.visibility = View.GONE
                            renderArrivalPhase(alreadyArrived = false)
                        }
                    }
                    com.manjugroups.m_connect.ui.marketing.JOINT_PENDING_REVIEW -> {
                        // Owner has sent the outcome; the reviewer still has to
                        // add remarks and complete. Both OTP and outcome are
                        // done, so this must never fall to the "Start Trip"
                        // else-branch — renderJointWorkflowActions shows
                        // "Review outcome" or "Waiting for …" instead.
                        visitStarted = true
                        arrivalConfirmedForProgress = true
                        cpVisitDecisionCaptured = true
                        serverOutcomePendingFinalClose = false
                        showTripStartTime()
                        applyStatusPill("Pending Review")
                        btnOpenMaps?.visibility = View.GONE
                        swipeArrived?.visibility = View.GONE
                        renderArrivalPhase(alreadyArrived = true)
                    }
                    "completed", "complete", "done", "closed" -> {
                        visitStarted = true
                        cpVisitDecisionCaptured = true
                        serverOutcomePendingFinalClose = false
                        showTripStartTime()
                        applyStatusPill("Complete")
                        btnOpenMaps?.visibility = View.GONE
                        swipeArrived?.visibility = View.GONE
                        btnCompleteCpDetails?.visibility = View.GONE
                        // Terminal on the server — drop the local started bridge
                        // so it never masks a genuinely finished trip.
                        clearVisitLocallyStarted()
                    }
                    "pending_gm_approval" -> renderHeldForApproval()
                    "cancelled", "canceled", "postponed" -> {
                        visitStarted = false
                        arrivalInProgress = false
                        val label = when (effective) {
                            "cancelled", "canceled" -> "Cancelled"
                            else -> "Postponed"
                        }
                        applyStatusPill(label)
                        btnOpenMaps?.visibility = View.GONE
                        swipeArrived?.visibility = View.GONE
                        btnCompleteCpDetails?.visibility = View.GONE
                        clearVisitLocallyStarted()
                    }
                    // "scheduled" or empty: the server hasn't advanced the row
                    // yet. If THIS device started it, surface the enroute phase
                    // instead of leaving the user on "Start Trip".
                    else -> {
                        if (!arrivalConfirmedForProgress && !visitStarted && isVisitLocallyStarted()) {
                            visitStarted = true
                            showTripStartTime()
                            applyStatusPill("Enroute")
                            btnOpenMaps?.visibility = View.GONE
                            renderArrivalPhase(alreadyArrived = false)
                        }
                    }
                }
            } catch (_: Exception) {
                // Network blip: don't disturb the locally-rendered UI.
            }
        }
    }

    // ── Local "trip started on this device" bridge ───────────────────────────
    // The backend CP list reports the clientPlaceVisit's own lifecycle status
    // ("scheduled" until the outcome is recorded) — the authoritative
    // in-progress state lives on the spawned fieldVisit, which older backends
    // don't surface in the list. Without a bridge, exiting and re-opening Trip
    // Details after Start Trip drops the staff back on "Start Trip". We record
    // the started ids on-device and treat them as enroute on re-open, until the
    // backend advances the row itself (arrived/completed still win below).
    private fun localStartedIds(): MutableSet<String> =
        requireContext()
            .getSharedPreferences("trip_local_started", android.content.Context.MODE_PRIVATE)
            .getStringSet("ids", emptySet())
            ?.toMutableSet() ?: mutableSetOf()

    private fun startedKeys(): List<String> =
        listOfNotNull(visitId, cpVisitId, arguments?.getString(ARG_PLACE_ID))
            .filter { it.isNotBlank() }

    private fun markVisitLocallyStarted() {
        if (!isAdded) return
        val set = localStartedIds()
        set.addAll(startedKeys())
        requireContext()
            .getSharedPreferences("trip_local_started", android.content.Context.MODE_PRIVATE)
            .edit().putStringSet("ids", set).apply()
    }

    private fun clearVisitLocallyStarted() {
        if (!isAdded) return
        val set = localStartedIds()
        if (set.removeAll(startedKeys().toSet())) {
            requireContext()
                .getSharedPreferences("trip_local_started", android.content.Context.MODE_PRIVATE)
                .edit().putStringSet("ids", set).apply()
        }
    }

    private fun isVisitLocallyStarted(): Boolean {
        val set = localStartedIds()
        return startedKeys().any { it in set }
    }

    override fun onResume() {
        super.onResume()
        (activity as? MainActivity)?.let { main ->
            main.setTabBarVisible(false)
            // The trip top bar is white (#FEFEFE) and only has paddingTop=14dp,
            // which is not enough to clear the OS status bar when the previous
            // screen left the activity in full-bleed mode. Tell MainActivity to
            // paint a matching white strip behind the status bar with dark
            // icons, so the back button + "Trip Details" title sit cleanly
            // below the notification icons instead of overlapping them.
            main.setTopBarAppearance(
                android.graphics.Color.parseColor("#FEFEFE"),
                darkStatusIcons = true,
                fullBleed = false,
            )
        }
        mapView?.onResume()
    }

    override fun onStart() {
        super.onStart()
        mapView?.onStart()
        startJointWorkflowPolling()
        startStaffTracksPolling()
    }

    override fun onPause() {
        mapView?.onPause()
        // Only restore the tab bar when the fragment is actually being
        // removed (back navigation, parent pop). When onPause fires
        // because a BottomSheetDialog is overlaying us (sheet show()
        // pauses the host fragment), `isRemoving` and
        // `activity.isFinishing` are both false — in that case we must
        // KEEP the tab bar hidden, otherwise it briefly pops up
        // underneath every outcome / remarks / payment-entry sheet we
        // open from this screen.
        if (isRemoving || activity?.isFinishing == true) {
            (activity as? MainActivity)?.setTabBarVisible(true)
        }
        super.onPause()
    }

    override fun onStop() {
        jointWorkflowPollJob?.cancel()
        jointWorkflowPollJob = null
        staffTracksPollJob?.cancel()
        staffTracksPollJob = null
        mapView?.onStop()
        super.onStop()
    }

    override fun onLowMemory() {
        super.onLowMemory()
        mapView?.onLowMemory()
    }

    override fun onDestroyView() {
        staffTracksJob?.cancel()
        staffTracksJob = null
        staffTracksSkeleton?.cancel()
        staffTracksSkeleton = null
        staffTracksCard = null
        staffTracksRows = null
        mapView?.onDestroy()
        googleMap = null
        mapView = null
        super.onDestroyView()
    }

    override fun onMapReady(map: GoogleMap) {
        googleMap = map.apply {
            uiSettings.isMapToolbarEnabled = false
            uiSettings.isCompassEnabled = true
            uiSettings.isZoomControlsEnabled = false
            uiSettings.isMyLocationButtonEnabled = false
            // The map sits inside a NestedScrollView; let vertical drags scroll
            // the page instead of panning this small preview (otherwise the map
            // swallows the gesture and the page feels stuck over it).
            uiSettings.isScrollGesturesEnabled = false
        }
        applyViewerLocationLayer()
        renderMapMarkersAndRoute()
        geocodeDestinationIfNeeded()
        fetchCurrentLocationAndUpdate()
    }

    /**
     * Reparent the single MapView from the preview card into the full-screen
     * host and show the overlay. Keeping one MapView means all markers, the
     * route line and the camera survive the toggle. In full view we allow
     * panning + zoom controls (the preview locks them so page scroll works).
     */
    private fun expandMap() {
        if (isMapFullScreen) return
        val mv = mapView ?: return
        val host = mapFullScreenHost ?: return
        (mv.parent as? ViewGroup)?.removeView(mv)
        host.addView(
            mv,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        mapFullScreenContainer?.visibility = View.VISIBLE
        googleMap?.uiSettings?.isScrollGesturesEnabled = true
        googleMap?.uiSettings?.isZoomControlsEnabled = true
        isMapFullScreen = true
        mapBackCallback?.isEnabled = true
        renderMapMarkersAndRoute()
    }

    /** Reparent the MapView back into the preview card (below the loading
     *  overlay + expand button) and hide the full-screen overlay. */
    private fun collapseMap() {
        if (!isMapFullScreen) return
        val mv = mapView ?: return
        val card = mapCard ?: return
        (mv.parent as? ViewGroup)?.removeView(mv)
        card.addView(
            mv,
            0,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        mapFullScreenContainer?.visibility = View.GONE
        googleMap?.uiSettings?.isScrollGesturesEnabled = false
        googleMap?.uiSettings?.isZoomControlsEnabled = false
        isMapFullScreen = false
        mapBackCallback?.isEnabled = false
        renderMapMarkersAndRoute()
    }

    private fun bindTripClientHeader(view: View, clientName: String) {
        val avatar = view.findViewById<TextView>(R.id.tvTripStaffAvatar)
        val nameView = view.findViewById<TextView>(R.id.tvTripStaffName)
        val roleView = view.findViewById<TextView>(R.id.tvTripStaffRole)
        val name = clientName.ifBlank { "Client" }.lowercase().split(" ").filter { it.isNotBlank() }
            .joinToString(" ") { part -> part.replaceFirstChar { it.titlecase() } }
            .ifBlank { "Client" }
        avatar.text = name.firstOrNull()?.uppercase() ?: "M"
        nameView.text = name
        // Primary area / locality shown right under the client name (e.g.
        // "Medavakkam", "Ashok Nagar"), parsed from the client address. Hidden
        // when we can't derive an area.
        val area = primaryAreaFromAddress(destinationAddress)
        if (area.isNullOrBlank()) {
            roleView.visibility = View.GONE
        } else {
            roleView.text = area
            roleView.visibility = View.VISIBLE
            val px = (14 * view.resources.displayMetrics.density).toInt()
            val pin = androidx.core.content.ContextCompat
                .getDrawable(view.context, R.drawable.ic_cp_locality)?.mutate()
            pin?.setBounds(0, 0, px, px)
            roleView.setCompoundDrawables(pin, null, null, null)
        }
    }

    /**
     * The client's primary area — i.e. the "Address Line 1" the CP form
     * captures. CP addresses are the labeled, comma-joined shape from
     * CreateCpVisit: "Door/Plot No: .., Street: .., Address: <line1>,
     * Landmark: .., City: .., State: .., Pincode: ..". So the area is the
     * value of the `Address:` segment — NOT the first token (which is the
     * door/plot number). Falls back to the first non-door token for an
     * unlabeled backend-composed address. Returns null when nothing usable.
     */
    private fun primaryAreaFromAddress(address: String?): String? {
        val s = address?.trim().orEmpty()
        if (s.isEmpty()) return null
        val segments = s.split(",").map { it.trim() }.filter { it.isNotBlank() }
        // Preferred: the value after the "Address:" label (= addressLine1).
        val addressLabel = Regex("^Address\\s*:\\s*(.+)$", RegexOption.IGNORE_CASE)
        segments.firstNotNullOfOrNull { seg ->
            addressLabel.find(seg)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotBlank() }
        }?.let { return it }
        // Fallback (unlabeled "doorNo, area, city, .." shape): skip any other
        // labeled segments and bare door/plot numbers, take the first real name.
        val otherLabel = Regex(
            "^(Door/Plot No|Door No|Street|Landmark|City|State|District|Pincode|Pin)\\s*:",
            RegexOption.IGNORE_CASE,
        )
        val looksLikeDoorNo: (String) -> Boolean = { t ->
            val cleaned = t.replace(Regex("(?i)\\b(no|door|plot|flat|d\\.?no|#)\\.?\\b"), "").trim()
            cleaned.isNotEmpty() && cleaned.all { it.isDigit() || it == '/' || it == '-' || it == ' ' }
        }
        return segments.firstOrNull { seg ->
            !otherLabel.containsMatchIn(seg) && !looksLikeDoorNo(seg)
        }?.takeIf { it.isNotBlank() }
    }

    /**
     * Apply pill background + text color matching the home card's status colors.
     * Home card uses: bg_home_trip_status_ready (green) for Start/Ready,
     * bg_home_trip_status_progress (orange) for Enroute/Reaching,
     * bg_home_trip_status_done (gray) for Complete.
     */
    private fun applyStatusPill(label: String) {
        tvStatus?.text = label
        val ctx = context ?: return
        when (label.lowercase(Locale.getDefault())) {
            "enroute", "en route", "in progress", "in-progress", "reaching" -> {
                tripStatusPill?.background = ctx.getDrawable(R.drawable.bg_home_trip_status_progress)
                tvStatus?.setTextColor(Color.parseColor("#B54708"))
            }
            "complete", "completed", "done" -> {
                tripStatusPill?.background = ctx.getDrawable(R.drawable.bg_home_trip_status_done)
                tvStatus?.setTextColor(Color.parseColor("#475467"))
            }
            "cancelled", "canceled" -> {
                tripStatusPill?.background = ctx.getDrawable(R.drawable.bg_cpv_status_cancelled)
                tvStatus?.setTextColor(Color.parseColor("#B42318"))
            }
            "postponed", "pending approval", "pending review" -> {
                tripStatusPill?.background = ctx.getDrawable(R.drawable.bg_home_trip_status_progress)
                tvStatus?.setTextColor(Color.parseColor("#B54708"))
            }
            else -> {
                tripStatusPill?.background = ctx.getDrawable(R.drawable.bg_home_trip_status_ready)
                tvStatus?.setTextColor(Color.parseColor("#169B2F"))
            }
        }
        applyTripProgressFromLabel(label)
    }

    /**
     * Drives the 5-stage Trip Progress stepper card (matches Figma frames
     * 331:12144 / 331:12190 / 331:12328 / 331:12375 / 331:12423).
     *
     *  Stage 0 — Trip not started   (label = "Start" / "Starting…")
     *  Stage 1 — Trip started       (label = "Enroute")
     *  Stage 2 — Enroute (close)    (label = "Reaching", before arrival confirm)
     *  Stage 3 — Trip reached       (label = "Reaching", after arrival confirm)
     *  Stage 4 — Trip completed     (label = "Complete" / "Completed")
     */
    private fun applyTripProgressFromLabel(label: String) {
        val stage = when (label.lowercase(Locale.getDefault())) {
            "complete", "completed", "done" -> 4
            "reaching" -> if (arrivalConfirmedForProgress) 3 else 2
            "pending review" -> 3
            "enroute", "en route", "in progress", "in-progress" -> 1
            else -> 0
        }
        applyTripProgressStage(stage)
    }

    private fun applyTripProgressStage(stageRaw: Int) {
        // The "Complete" step fills only once the visit's OUTCOME decision is
        // recorded (booking / not interested / postponed / SV outcome).
        // Physically finishing the trip = "Reached", not "Complete", until the
        // decision is captured. Driver-mode fleet trips have no outcome sheet,
        // so they complete as usual.
        val stage = if (
            stageRaw >= 4 && !session.isDriverMode && !cpVisitDecisionCaptured
        ) 3 else stageRaw

        // Right-side state label
        val (rightLabel, rightColor) = when (stage) {
            0 -> "Not Started" to "#8E8E93"
            1 -> "Started" to "#19B900"
            2 -> "En Route" to "#19B900"
            3 -> "Reached" to "#19B900"
            else -> "Completed" to "#19B900"
        }
        tvTripStateLabel?.text = rightLabel
        tvTripStateLabel?.setTextColor(Color.parseColor(rightColor))

        bindTripStep(
            container = tripStepStart,
            icon = tripStepStartIcon,
            label = tripStepStartLabel,
            stepStateFor(stage, ownIndex = 0),
            doneIcon = R.drawable.ic_trip_progress_play_white,
            activeIcon = R.drawable.ic_trip_progress_play_white,
            inactiveIcon = R.drawable.ic_trip_progress_play_gray
        )
        bindTripStep(
            container = tripStepEnroute,
            icon = tripStepEnrouteIcon,
            label = tripStepEnrouteLabel,
            stepStateFor(stage, ownIndex = 1),
            doneIcon = R.drawable.ic_trip_progress_location_white,
            activeIcon = R.drawable.ic_trip_progress_location_green,
            inactiveIcon = R.drawable.ic_trip_progress_location_gray
        )
        bindTripStep(
            container = tripStepReaching,
            icon = tripStepReachingIcon,
            label = tripStepReachingLabel,
            stepStateFor(stage, ownIndex = 2),
            doneIcon = R.drawable.ic_trip_progress_location_white,
            activeIcon = R.drawable.ic_trip_progress_location_green,
            inactiveIcon = R.drawable.ic_trip_progress_location_gray
        )
        bindTripStep(
            container = tripStepComplete,
            icon = tripStepCompleteIcon,
            label = tripStepCompleteLabel,
            stepStateFor(stage, ownIndex = 3),
            doneIcon = R.drawable.ic_trip_progress_flag_white,
            activeIcon = R.drawable.ic_trip_progress_flag_green,
            inactiveIcon = R.drawable.ic_trip_progress_flag_gray_exact
        )

        // Connector line segments — green from step1 onwards as stages advance.
        bindTripLine(tripLineSegment1, isActive = stage >= 1)
        bindTripLine(tripLineSegment2, isActive = stage >= 2)
        bindTripLine(tripLineSegment3, isActive = stage >= 3)
    }

    private enum class TripStepState { DONE, ACTIVE, INACTIVE }

    private fun stepStateFor(stage: Int, ownIndex: Int): TripStepState {
        return when {
            ownIndex < stage -> TripStepState.DONE
            ownIndex == stage && stage in 1..3 -> TripStepState.ACTIVE
            stage == 4 -> TripStepState.DONE
            else -> TripStepState.INACTIVE
        }
    }

    private fun bindTripStep(
        container: FrameLayout?,
        icon: ImageView?,
        label: TextView?,
        state: TripStepState,
        doneIcon: Int,
        activeIcon: Int,
        inactiveIcon: Int
    ) {
        val ctx = context ?: return
        when (state) {
            TripStepState.DONE -> {
                container?.background = ctx.getDrawable(R.drawable.bg_trip_progress_figma_active)
                icon?.setImageResource(doneIcon)
                label?.setTextColor(Color.parseColor("#19B900"))
                label?.typeface = ResourcesCompat.getFont(ctx, R.font.inter_medium)
            }
            TripStepState.ACTIVE -> {
                // "Current step" look: same green fill + white icon as a DONE
                // step, but with the halo-ring drawable so the user can tell
                // at a glance which step they're on right now (matches the
                // En Route circle in the reference design).
                container?.background = ctx.getDrawable(R.drawable.bg_trip_progress_figma_active_current)
                icon?.setImageResource(doneIcon)
                label?.setTextColor(Color.parseColor("#19B900"))
                label?.typeface = ResourcesCompat.getFont(ctx, R.font.inter_semibold)
            }
            TripStepState.INACTIVE -> {
                container?.background = ctx.getDrawable(R.drawable.bg_trip_progress_figma_inactive)
                icon?.setImageResource(inactiveIcon)
                label?.setTextColor(Color.parseColor("#8E8E93"))
                label?.typeface = ResourcesCompat.getFont(ctx, R.font.inter_regular)
            }
        }
    }

    private fun bindTripLine(view: View?, isActive: Boolean) {
        val ctx = context ?: return
        view?.background = ctx.getDrawable(
            if (isActive) R.drawable.bg_trip_progress_line_active
            else R.drawable.bg_trip_progress_line_inactive
        )
    }

    private fun renderPreStartPhase() {
        applyStatusPill("Start")
        hideTripStartTime()
        loadingOverlay?.visibility = View.GONE
        btnOpenMaps?.visibility = View.VISIBLE
        // Pure SV: skip "Start Trip" entirely — the staff is already at
        // the project; tap routes straight to the outcome sheet so
        // they can record Booking / Postpone / Not Interested. Trip
        // tracking on a real SV happens server-side on the parent row
        // when the office side advances status. CP-derived visits
        // keep the original "Start Trip" → trip-lifecycle flow.
        if (isPureSiteVisit) {
            tvStartTripLabel?.text = "Complete Outcome"
            btnOpenMaps?.setOnClickListener { openSiteVisitOutcomeSheet() }
        } else {
            tvStartTripLabel?.text = "Start Trip"
            btnOpenMaps?.setOnClickListener { ensureVisitStarted() }
        }
        swipeArrived?.visibility = View.GONE
        btnCompleteCpDetails?.visibility = View.GONE
        tvDistance?.text = "Calculating..."
        tvEta?.text = "Calculating..."
        geocodeDestinationIfNeeded()
        fetchCurrentLocationAndUpdate()
    }

    /**
     * The outcome was recorded outside the client geofence and is waiting for
     * the approver. OTP, proof and outcome are all done, so nothing here may
     * start or complete the trip again — the screen used to fall through to
     * "Start Trip" because this status had no branch on open.
     */
    private var heldForApproval = false

    private fun renderHeldForApproval() {
        heldForApproval = true
        visitStarted = false
        arrivalInProgress = false
        cpVisitDecisionCaptured = true
        serverOutcomePendingFinalClose = false
        loadingOverlay?.visibility = View.GONE
        applyStatusPill("Pending Approval")
        btnOpenMaps?.visibility = View.GONE
        swipeArrived?.visibility = View.GONE
        btnCompleteCpDetails?.visibility = View.GONE
        clearVisitLocallyStarted()
    }

    private fun ensureVisitStarted() {
        if (heldForApproval) {
            toastSafe("This visit is waiting for approval")
            return
        }
        loadingOverlay?.visibility = View.VISIBLE
        applyStatusPill("Starting…")
        hideTripStartTime()
        btnOpenMaps?.isEnabled = false
        tvStartTripLabel?.text = "Starting..."

        val args = requireArguments()
        val placeId = args.getString(ARG_PLACE_ID)
        val existingVisit = visitId
        val existingStatus = args.getString(ARG_STATUS).orEmpty().lowercase(Locale.getDefault())
        val alreadyInFlight = existingStatus in setOf(
            "in-progress", "in_progress", "ongoing", "started", "active", "arrived", "on_site", "on-site"
        )
        val alreadyArrived = existingStatus in setOf("arrived", "arrival_verified", "arrival-verified", "on_site", "on-site")

        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val attendanceActive = AttendanceTrackingGate.isClockedInForToday(
                    session.bearerToken,
                    api,
                )
                if (!attendanceActive) {
                    failAndClose("Please clock in before starting a trip.")
                    return@launch
                }
                val location = if (hasLocationPermission()) fetchCurrentLocation() else null
                val effectiveVisitId = when {
                    existingVisit != null -> existingVisit
                    placeId != null -> {
                        val today = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
                            .format(Date())
                        val createResp = geoApi.createVisit(
                            session.bearerToken,
                            CreateVisitRequest(
                                clientPlaceId = placeId,
                                scheduledDate = today,
                                notes = "Ad-hoc trip started from mobile"
                            )
                        )
                        if (!createResp.success || createResp.visitId == null) {
                            failAndClose(createResp.error ?: "Failed to create visit")
                            return@launch
                        }
                        createResp.visitId
                    }
                    else -> {
                        failAndClose("Missing visit or place identifier")
                        return@launch
                    }
                }
                visitId = effectiveVisitId

                if (!alreadyInFlight) {
                    val startResp = geoApi.startVisit(
                        session.bearerToken,
                        StartVisitRequest(effectiveVisitId, location?.latitude, location?.longitude)
                    )
                    // The route answers 200 {success:false} with the reason
                    // (completed / cancelled / not assigned). Treating that as
                    // started pinned the trip "Enroute" locally while the
                    // server still had it scheduled, so the arrival OTP always
                    // failed and Start Trip never came back.
                    if (!startResp.success) {
                        btnOpenMaps?.isEnabled = true
                        tvStartTripLabel?.text = "Start Trip"
                        failAndClose(
                            com.manjugroups.m_connect.network.ApiErrors.clean(startResp.error)
                                ?: "Failed to start trip"
                        )
                        return@launch
                    }
                }

                GeoTrackBootstrapSync.sync(requireContext(), api = geoApi)

                visitStarted = true
                // Remember locally that this device started the trip so a
                // later exit + re-open doesn't reset to "Start Trip" while the
                // backend list still reports the CP as "scheduled".
                markVisitLocallyStarted()
                if (alreadyArrived) arrivalConfirmedForProgress = true
                // Started by this tap: now IS the start. A trip that was
                // already in flight keeps the server's time (from reconcile).
                if (tripStartedAtMs == null && !alreadyInFlight) tripStartedAtMs = System.currentTimeMillis()
                showTripStartTime()
                if (location != null) currentLocation = LatLng(location.latitude, location.longitude)
                loadingOverlay?.visibility = View.GONE
                btnOpenMaps?.visibility = View.GONE
                btnOpenMaps?.isEnabled = true
                applyStatusPill(when {
                    alreadyArrived && session.isDriverMode -> "On Site"
                    alreadyArrived && !cpVisitDecisionCaptured -> "Reaching"
                    alreadyInFlight -> "Enroute"
                    else -> "Enroute"
                })
                renderMapMarkersAndRoute()
                geocodeDestinationIfNeeded()
                renderArrivalPhase(alreadyArrived)
                if (!alreadyInFlight) {
                    toastSafe("Trip started")
                }
            } catch (e: Exception) {
                btnOpenMaps?.isEnabled = true
                tvStartTripLabel?.text = "Start Trip"
                failAndClose("Failed to start trip: ${e.message}")
            }
        }
    }

    private fun failAndClose(message: String) {
        if (!isAdded) return
        loadingOverlay?.visibility = View.GONE
        toastSafe(message, Toast.LENGTH_LONG)
        navigateUp()
    }

    private fun hideTripStartTime() {
        tvTripStartTime?.visibility = View.GONE
    }

    /**
     * The trip's real start time, from the visit (or the moment this phone
     * started it). It used to print Date() — the time the screen was opened —
     * so a trip started days ago read "Start 01:40". Hidden when unknown.
     */
    private fun showTripStartTime() {
        val startedAt = tripStartedAtMs
        if (startedAt == null || startedAt <= 0L) {
            tvTripStartTime?.visibility = View.GONE
            return
        }
        tvTripStartTime?.text = CpStaffTrackPolicy.clockLabel(startedAt, System.currentTimeMillis())
        tvTripStartTime?.visibility = View.VISIBLE
    }

    private fun fetchCurrentLocationAndUpdate() {
        if (!hasLocationPermission()) return
        viewLifecycleOwner.lifecycleScope.launch {
            val location = fetchCurrentLocation() ?: return@launch
            currentLocation = LatLng(location.latitude, location.longitude)
            renderMapMarkersAndRoute()
            geocodeDestinationIfNeeded()
        }
    }

    @android.annotation.SuppressLint("MissingPermission")
    private suspend fun fetchCurrentLocation(maxUpdateAgeMillis: Long = 10_000L): Location? {
        if (!hasLocationPermission()) return null
        return try {
            val client = LocationServices.getFusedLocationProviderClient(requireContext())
            val token = CancellationTokenSource()
            // Force a FRESH fix. The old getCurrentLocation(priority) overload
            // could hand back a cached fused location from where the trip
            // STARTED — so a staff who has reached the client read as
            // "79 km away" and could never complete. maxUpdateAge=10s rejects
            // that stale cache; the GeoTrackService running during the trip
            // keeps a sub-second fix ready, so this still resolves fast. Wait
            // up to 20s for GPS before giving up.
            val request = CurrentLocationRequest.Builder()
                .setPriority(Priority.PRIORITY_HIGH_ACCURACY)
                .setMaxUpdateAgeMillis(maxUpdateAgeMillis)
                .setDurationMillis(20_000L)
                .build()
            client.getCurrentLocation(request, token.token).await()
        } catch (_: Exception) {
            null
        }
    }

    private fun renderMapMarkersAndRoute() {
        val map = googleMap ?: return
        val requestGeneration = ++routeRequestGeneration
        val dest = destination
        if (dest == null) {
            tvDistance?.text = "—"
            tvEta?.text = "—"
            // No destination yet, but the CP staff overlay can still show
            // where the staff are. Only once there is something to draw.
            if (staffTracks.isNotEmpty() || isViewerObserver()) {
                map.clear()
                routePolyline = null
                staffOverlayHandles.clear()
                val trackPoints = drawStaffTrackOverlays(map)
                drawMutedViewerMarker(map)
                if (isViewerObserver()) fitCameraTo(map, trackPoints)
            }
            return
        }
        map.clear()
        routePolyline = null
        staffOverlayHandles.clear()

        map.addMarker(
            MarkerOptions()
                .position(dest)
                .title(tvDestName?.text?.toString() ?: "Destination")
                .icon(BitmapDescriptorFactory.defaultMarker(BitmapDescriptorFactory.HUE_RED))
        )
        // The CP staff's own paths + latest fixes (both on a Joint CP).
        val trackPoints = drawStaffTrackOverlays(map)

        // Someone who is not on this CP (a manager opening it from the CP
        // list): their own phone position is not the point of this screen.
        // Show it muted, and measure distance / ETA from the CP staff instead.
        if (isViewerObserver()) {
            renderObserverRoute(map, dest, trackPoints, requestGeneration)
            return
        }

        val origin = currentLocation
        if (origin != null) {
            // The live "My Location" blue dot (map.isMyLocationEnabled,
            // enabled in onMapReady) already marks the user and tracks
            // their real position as they move. Dropping a second STATIC
            // azure pin at the one-time fix sat on top of that dot and
            // read as "the app thinks I'm parked here" — which is what
            // looked wrong. Only add a fallback "You" pin when the live
            // layer is unavailable (location permission not granted), so
            // the user still sees their start point in that case.
            if (!hasLocationPermission()) {
                map.addMarker(
                    MarkerOptions()
                        .position(origin)
                        .title("You")
                        .icon(BitmapDescriptorFactory.defaultMarker(BitmapDescriptorFactory.HUE_AZURE))
                )
            }
            // A direct line is not a driving route. Keep the map clear until
            // the route service returns validated road geometry.
            updateDistanceAndEtaFromHaversine(origin, dest)
            val bounds = LatLngBounds.Builder().include(origin).include(dest).build()
            map.animateCamera(CameraUpdateFactory.newLatLngBounds(bounds, 160))
            fetchAndRenderRoadRoute(origin, dest, requestGeneration)
        } else {
            map.animateCamera(CameraUpdateFactory.newLatLngZoom(dest, 14f))
            tvDistance?.text = "—"
            tvEta?.text = "—"
        }
    }

    // ── CP staff tracks (read-only map overlay + legend) ─────────────────────

    /** Overlay objects drawn for the CP staff, so a refresh can replace them
     *  without clearing the destination pin or the road route. */
    private val staffOverlayHandles = mutableListOf<Any>()

    /**
     * True only when we KNOW the viewer is not one of the staff on this CP.
     * Unknown (null) keeps the original viewer-centred map for everyone.
     */
    private fun isViewerObserver(): Boolean {
        val ids = involvedStaffIds ?: return false
        // A phone that started this trip is running it, whatever the
        // assignment data says: never mute its own location.
        if (visitStarted && isVisitLocallyStarted()) return false
        return !CpStaffTrackPolicy.viewerIsInvolved(session.staffId, ids)
    }

    /** The live "My Location" dot is for staff on the trip; observers get a muted pin. */
    private fun applyViewerLocationLayer() {
        val map = googleMap ?: return
        if (!hasLocationPermission()) return
        try {
            map.isMyLocationEnabled = !isViewerObserver()
        } catch (_: SecurityException) { /* race: permission revoked */ }
    }

    private fun renderObserverRoute(
        map: GoogleMap,
        dest: LatLng,
        trackPoints: List<LatLng>,
        requestGeneration: Long,
    ) {
        drawMutedViewerMarker(map)
        // Distance / ETA from the CP staff member still on the way (primary
        // first), never from the viewer's phone.
        val origin = staffTracks
            .firstOrNull { it.tripInProgress && it.live?.trackingActive == true }
            ?.live
            ?.let { LatLng(it.lat, it.lng) }
        if (origin != null) {
            updateDistanceAndEtaFromHaversine(origin, dest, adjustStatusPill = false)
            fitCameraTo(map, trackPoints + listOf(origin, dest))
            fetchAndRenderRoadRoute(
                origin,
                dest,
                requestGeneration,
                adjustStatusPill = false,
                extraBounds = trackPoints,
            )
        } else {
            tvDistance?.text = "—"
            tvEta?.text = "—"
            fitCameraTo(map, trackPoints + dest)
        }
    }

    private fun fitCameraTo(map: GoogleMap, points: List<LatLng>) {
        val unique = points.distinct()
        runCatching {
            when {
                unique.size >= 2 -> {
                    val builder = LatLngBounds.Builder()
                    unique.forEach { builder.include(it) }
                    map.animateCamera(CameraUpdateFactory.newLatLngBounds(builder.build(), 160))
                }
                unique.size == 1 -> map.animateCamera(CameraUpdateFactory.newLatLngZoom(unique.first(), 14f))
            }
        }
    }

    /** Muted, low-contrast "You" pin for a viewer who is not on this CP. */
    private fun drawMutedViewerMarker(map: GoogleMap) {
        if (!isViewerObserver()) return
        val here = currentLocation ?: return
        val ctx = context ?: return
        map.addMarker(
            MarkerOptions()
                .position(here)
                .title("You")
                .snippet("Your location, for reference")
                .icon(dotMarkerIcon(ctx, themeColor(ctx, R.attr.colorForegroundMuted), 12))
                .anchor(0.5f, 0.5f)
                .alpha(0.55f)
                .zIndex(0f)
        )
    }

    /**
     * Draws every CP staff member's travelled path and latest fix. Returns the
     * drawn positions so the caller can frame them. The involved viewer's own
     * fix is skipped: the live blue dot already shows them.
     */
    private fun drawStaffTrackOverlays(map: GoogleMap): List<LatLng> {
        val ctx = context ?: return emptyList()
        val drawn = mutableListOf<LatLng>()
        val now = System.currentTimeMillis()
        staffTracks.forEachIndexed { index, track ->
            val color = staffTrackColor(ctx, track, index)
            // One polyline per segment: a gap (overnight, no signal, a GPS
            // jump) stays open instead of being bridged by a straight line.
            track.segments.filter { it.points.size >= 2 }.forEach { segment ->
                val points = segment.points.map { LatLng(it.lat, it.lng) }
                val options = PolylineOptions()
                    .addAll(points)
                    .width(9f)
                    .color(androidx.core.graphics.ColorUtils.setAlphaComponent(color, 0xD9))
                    .zIndex(1f + index)
                if (segment.dashed) {
                    options.pattern(
                        listOf(
                            com.google.android.gms.maps.model.Dash(24f),
                            com.google.android.gms.maps.model.Gap(16f),
                        ),
                    )
                }
                map.addPolyline(options)?.let { staffOverlayHandles += it }
                drawn += points
            }
            val live = track.live ?: return@forEachIndexed
            val isSelf = track.staffId == session.staffId
            if (isSelf && !isViewerObserver() && hasLocationPermission()) return@forEachIndexed
            val position = LatLng(live.lat, live.lng)
            // Not live now (tracking off / older than the live threshold):
            // a hollow, faded marker at that staff member's OWN last fix.
            val stale = CpStaffTrackPolicy.isStale(live, now)
            map.addMarker(
                MarkerOptions()
                    .alpha(if (stale) 0.6f else 1f)
                    .position(position)
                    .title(track.name)
                    .snippet(
                        listOfNotNull(
                            CpStaffTrackPolicy.motionToShow(track, now)?.label,
                            CpStaffTrackPolicy.locationLabel(live, now, CpStaffTracksLoader::formatClock),
                            CpStaffTrackPolicy.travelLabel(track),
                        ).joinToString(" · "),
                    )
                    .icon(if (stale) hollowMarkerIcon(ctx, color, 16) else dotMarkerIcon(ctx, color, 18))
                    .anchor(0.5f, 0.5f)
                    .zIndex(if (stale) 5f + index else 10f + index)
            )?.let { staffOverlayHandles += it }
            drawn += position
        }
        return drawn
    }

    /** Replace only the staff overlay (refresh), leaving pin + road route alone. */
    private fun redrawStaffOverlaysOnly() {
        val map = googleMap ?: return
        staffOverlayHandles.forEach {
            when (it) {
                is Polyline -> it.remove()
                is com.google.android.gms.maps.model.Marker -> it.remove()
            }
        }
        staffOverlayHandles.clear()
        drawStaffTrackOverlays(map)
    }

    private fun staffTrackColor(ctx: Context, track: CpStaffTrack, index: Int): Int {
        track.routeColor
            ?.takeIf { Regex("^#[0-9a-fA-F]{6}$").matches(it) }
            ?.let { return Color.parseColor(it) }
        val palette = intArrayOf(R.attr.colorSuccess, R.attr.colorWarning, R.attr.colorAccentPrimary)
        return themeColor(ctx, palette[index % palette.size])
    }

    private fun themeColor(ctx: Context, attr: Int): Int {
        val value = android.util.TypedValue()
        return if (ctx.theme.resolveAttribute(attr, value, true)) {
            if (value.resourceId != 0) androidx.core.content.ContextCompat.getColor(ctx, value.resourceId) else value.data
        } else {
            Color.GRAY
        }
    }

    /** A filled dot with a surface-coloured ring, so it reads on any map tile. */
    private fun dotMarkerIcon(ctx: Context, fill: Int, sizeDp: Int): com.google.android.gms.maps.model.BitmapDescriptor {
        val density = ctx.resources.displayMetrics.density
        val px = (sizeDp * density).roundToInt().coerceAtLeast(8)
        val ring = (2.5f * density)
        val bitmap = android.graphics.Bitmap.createBitmap(px, px, android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bitmap)
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        val r = px / 2f
        paint.color = themeColor(ctx, R.attr.colorSurfacePrimary)
        canvas.drawCircle(r, r, r, paint)
        paint.color = fill
        canvas.drawCircle(r, r, r - ring, paint)
        return BitmapDescriptorFactory.fromBitmap(bitmap)
    }

    /** A ring in the staff colour with a surface centre: a last-seen (not live) position. */
    private fun hollowMarkerIcon(ctx: Context, ring: Int, sizeDp: Int): com.google.android.gms.maps.model.BitmapDescriptor {
        val density = ctx.resources.displayMetrics.density
        val px = (sizeDp * density).roundToInt().coerceAtLeast(8)
        val stroke = 3f * density
        val bitmap = android.graphics.Bitmap.createBitmap(px, px, android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bitmap)
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        val r = px / 2f
        paint.color = themeColor(ctx, R.attr.colorSurfacePrimary)
        canvas.drawCircle(r, r, r - stroke / 2f, paint)
        paint.style = android.graphics.Paint.Style.STROKE
        paint.strokeWidth = stroke
        paint.color = ring
        canvas.drawCircle(r, r, r - stroke / 2f, paint)
        return BitmapDescriptorFactory.fromBitmap(bitmap)
    }

    /** CP detail arrived (reconcile): learn who is on the CP, then load their tracks. */
    private fun onStaffTracksCpDetail(cp: com.manjugroups.m_connect.network.CpVisitDetail) {
        runCatching {
            // The real trip start for the Trip Progress "Start" time (display
            // only). The trip-state branches below this call show it.
            CpStaffTrackPolicy.tripStartedAt(cp, session.staffId)?.let { startedAt ->
                tripStartedAtMs = startedAt
                if (visitStarted) showTripStartTime()
            }
            if (isPureSiteVisit || session.isDriverMode) return
            val involved = CpStaffTrackPolicy.involvedStaff(cp)
            if (involved.isEmpty()) return
            staffTracksInvolved = involved
            val wasObserver = isViewerObserver()
            involvedStaffIds = involved.map { it.staffId }.toSet()
            if (wasObserver != isViewerObserver()) {
                applyViewerLocationLayer()
                renderMapMarkersAndRoute()
            }
            if (isViewerObserver() && currentLocation == null) fetchObserverReferenceLocation()
            if (!staffTracksLoaded) loadStaffTracks(showSkeleton = true)
        }.onFailure { android.util.Log.w("TripNav", "CP staff tracks setup failed", it) }
    }

    /**
     * An observer has no live My Location layer, and the fresh high-accuracy
     * fix can time out indoors, so the muted "You" pin never appeared. Use a
     * one-shot fix (last known, else a balanced current fix) only for that
     * pin; no route or distance is ever measured from it.
     */
    @android.annotation.SuppressLint("MissingPermission")
    private fun fetchObserverReferenceLocation() {
        if (!hasLocationPermission()) return
        viewLifecycleOwner.lifecycleScope.launch {
            val location = runCatching {
                val client = LocationServices.getFusedLocationProviderClient(requireContext())
                client.lastLocation.await()
                    ?: client.getCurrentLocation(Priority.PRIORITY_BALANCED_POWER_ACCURACY, CancellationTokenSource().token).await()
            }.getOrNull() ?: return@launch
            if (!isAdded || view == null || currentLocation != null) return@launch
            currentLocation = LatLng(location.latitude, location.longitude)
            if (isViewerObserver()) {
                renderMapMarkersAndRoute()
                if (staffTracksLoaded) renderStaffTracksLegend()
            }
        }
    }

    private fun loadStaffTracks(showSkeleton: Boolean) {
        val cpId = cpVisitId?.takeIf { it.isNotBlank() } ?: return
        if (staffTracksInvolved.isEmpty()) return
        if (staffTracksJob?.isActive == true) return
        val rows = staffTracksRows
        if (showSkeleton && !staffTracksLoaded && rows != null) {
            staffTracksCard?.visibility = View.VISIBLE
            if (staffTracksSkeleton == null) {
                rows.removeAllViews()
                staffTracksSkeleton = com.manjugroups.m_connect.ui.common.SkeletonLoader.show(
                    rows,
                    count = staffTracksInvolved.size.coerceIn(1, 2),
                )
            }
        }
        val previousOrigin = observerOriginKey()
        staffTracksJob = viewLifecycleOwner.lifecycleScope.launch {
            val result = CpStaffTracksLoader(geoApi, session.bearerToken).load(
                cpId = cpId,
                involved = staffTracksInvolved,
                viewerStaffId = session.staffId,
                viewerCanViewAllTracking = session.hasPermission("attendance.liveTracking"),
            )
            if (!isAdded || view == null) return@launch
            staffTracksSkeleton?.cancel()
            staffTracksSkeleton = null
            staffTracksRows?.alpha = 1f
            when (result) {
                is CpStaffTracksLoader.Result.Loaded -> {
                    val firstLoad = !staffTracksLoaded
                    staffTracks = result.tracks
                    staffTracksLoaded = true
                    renderStaffTracksLegend()
                    // Observers' distance / ETA follow the staff member, so a
                    // moved origin needs the full render; otherwise only the
                    // overlay changes and the road route is left alone.
                    if (isViewerObserver() && (firstLoad || observerOriginKey() != previousOrigin)) {
                        renderMapMarkersAndRoute()
                    } else {
                        redrawStaffOverlaysOnly()
                    }
                }
                CpStaffTracksLoader.Result.Forbidden -> {
                    staffTracks = emptyList()
                    staffTracksLoaded = true
                    staffTracksRows?.removeAllViews()
                    staffTracksCard?.visibility = View.GONE
                    redrawStaffOverlaysOnly()
                }
                CpStaffTracksLoader.Result.Unavailable -> {
                    if (!staffTracksLoaded) {
                        staffTracksRows?.removeAllViews()
                        staffTracksCard?.visibility = View.GONE
                    }
                }
            }
        }
    }

    /** ~100 m grid key of the observer's route origin; changes only on real movement. */
    private fun observerOriginKey(): String? =
        staffTracks.firstOrNull { it.tripInProgress && it.live?.trackingActive == true }?.live?.let {
            "%.3f,%.3f".format(Locale.US, it.lat, it.lng)
        }

    /** Refresh while the screen is visible and someone on the CP is still moving. */
    private fun startStaffTracksPolling() {
        staffTracksPollJob?.cancel()
        if (cpVisitId.isNullOrBlank()) return
        staffTracksPollJob = viewLifecycleOwner.lifecycleScope.launch {
            while (true) {
                kotlinx.coroutines.delay(STAFF_TRACKS_POLL_MS)
                if (!staffTracksLoaded) continue
                if (staffTracks.none { it.tripInProgress || it.live?.trackingActive == true }) continue
                loadStaffTracks(showSkeleton = false)
            }
        }
    }

    private fun renderStaffTracksLegend() {
        val card = staffTracksCard ?: return
        val rows = staffTracksRows ?: return
        val ctx = context ?: return
        rows.removeAllViews()
        if (staffTracks.isEmpty()) {
            card.visibility = View.GONE
            return
        }
        card.visibility = View.VISIBLE
        val now = System.currentTimeMillis()
        staffTracks.forEachIndexed { index, track ->
            val name = if (track.staffId == session.staffId) "${track.name} (you)" else track.name
            val location = CpStaffTrackPolicy.locationLabel(track.live, now, CpStaffTracksLoader::formatClock)
            // Trips open since an earlier day count today's travel only;
            // no multi-day totals, and no text when there is nothing to say.
            val detail = listOfNotNull(location, CpStaffTrackPolicy.travelLabel(track)).joinToString(" · ")
            rows.addView(
                staffLegendRow(
                    ctx,
                    staffTrackColor(ctx, track, index),
                    name,
                    detail,
                    muted = false,
                    motion = CpStaffTrackPolicy.motionToShow(track, now),
                ),
            )
        }
        if (isViewerObserver()) {
            rows.addView(
                staffLegendRow(
                    ctx,
                    themeColor(ctx, R.attr.colorForegroundMuted),
                    "You",
                    if (currentLocation != null) "Your location, shown faded for reference" else "Your location is not shown",
                    muted = true,
                ),
            )
        }
    }

    /** Semantic colour for a motion status pill. */
    private fun motionColor(ctx: Context, motion: CpStaffTrack.Motion): Int = themeColor(
        ctx,
        when (motion) {
            CpStaffTrack.Motion.MOVING -> R.attr.colorSuccess
            CpStaffTrack.Motion.WALKING -> R.attr.colorInfo
            CpStaffTrack.Motion.IDLE -> R.attr.colorForegroundMuted
        },
    )

    private fun staffLegendRow(
        ctx: Context,
        color: Int,
        title: String,
        detail: String,
        muted: Boolean,
        motion: CpStaffTrack.Motion? = null,
    ): View {
        val density = ctx.resources.displayMetrics.density
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, (6 * density).roundToInt(), 0, (6 * density).roundToInt())
            alpha = if (muted) 0.7f else 1f
            addView(
                View(ctx).apply {
                    background = android.graphics.drawable.GradientDrawable().apply {
                        shape = android.graphics.drawable.GradientDrawable.OVAL
                        setColor(color)
                    }
                },
                LinearLayout.LayoutParams((10 * density).roundToInt(), (10 * density).roundToInt()).apply {
                    marginEnd = (10 * density).roundToInt()
                },
            )
            addView(
                LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(TextView(ctx).apply {
                        text = title
                        includeFontPadding = false
                        setTextAppearance(R.style.TextAppearance_Mconnect_Label)
                        setTextColor(themeColor(ctx, if (muted) R.attr.colorForegroundMuted else R.attr.colorForegroundPrimary))
                    })
                    addView(TextView(ctx).apply {
                        text = detail
                        includeFontPadding = false
                        setTextAppearance(R.style.TextAppearance_Mconnect_BodySmall)
                        setTextColor(themeColor(ctx, if (muted) R.attr.colorForegroundMuted else R.attr.colorForegroundSecondary))
                        setPadding(0, (3 * density).roundToInt(), 0, 0)
                    })
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            // Moving / Walking / Idle — only while this staff member's trip
            // on this CP is running (see CpStaffTrackPolicy.motionToShow).
            if (motion != null) {
                val tint = motionColor(ctx, motion)
                addView(
                    TextView(ctx).apply {
                        text = motion.label
                        includeFontPadding = false
                        setTextAppearance(R.style.TextAppearance_Mconnect_LabelSmall)
                        setTextColor(tint)
                        val padH = (8 * density).roundToInt()
                        val padV = (3 * density).roundToInt()
                        setPadding(padH, padV, padH, padV)
                        background = android.graphics.drawable.GradientDrawable().apply {
                            cornerRadius = 999f
                            setColor(androidx.core.graphics.ColorUtils.setAlphaComponent(tint, 0x24))
                        }
                    },
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { marginStart = (8 * density).roundToInt() },
                )
            }
        }
    }

    private fun geocodeDestinationIfNeeded() {
        if (destination != null || geocodeAttempted) return
        val address = destinationAddress?.takeIf { it.isNotBlank() } ?: return
        geocodeAttempted = true
        tvDistance?.text = "Resolving…"
        tvEta?.text = "—"
        viewLifecycleOwner.lifecycleScope.launch {
            val result = DirectionsClient.geocodeAddress(session.bearerToken, address)
            if (!isAdded) return@launch
            if (result == null) {
                tvDistance?.text = "—"
                tvEta?.text = "—"
                Toast.makeText(
                    requireContext(),
                    "Could not locate address on map. Paste exact Maps link for best route.",
                    Toast.LENGTH_LONG
                ).show()
                return@launch
            }
            destination = result.latLng
            val formatted = result.formattedAddress?.takeIf { it.isNotBlank() }
            if (formatted != null) {
                destinationAddress = formatted
                tvDestAddress?.text = formatted
            }
            renderMapMarkersAndRoute()
        }
    }

    private fun fetchAndRenderRoadRoute(
        origin: LatLng,
        dest: LatLng,
        requestGeneration: Long,
        // Observer view: the route starts at a CP staff member, so it must not
        // drive this screen's own trip-status pill, and the camera also frames
        // the staff tracks.
        adjustStatusPill: Boolean = true,
        extraBounds: List<LatLng> = emptyList(),
    ) {
        viewLifecycleOwner.lifecycleScope.launch {
            val routeKey = routeRequestKey(origin, dest)
            val result = DirectionsClient.fetchDriving(session.bearerToken, origin, dest)
            if (requestGeneration != routeRequestGeneration) return@launch
            val map = googleMap ?: return@launch
            if (result == null || result.polyline.size < 2) {
                routePolyline?.remove()
                routePolyline = null
                // Only tell the user when they can see this screen. A fetch that
                // finishes while the camera app (or anything else) is on top
                // used to toast over it. Leave the key unset so the next
                // visible attempt can still explain a real failure.
                val visible = isAdded &&
                    viewLifecycleOwner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
                if (visible && lastUnavailableRouteKey != routeKey) {
                    lastUnavailableRouteKey = routeKey
                    // Do NOT promise a retry. The usual cause is the tracking
                    // service having no GOOGLE_MAPS_SERVER_KEY, which makes
                    // DrivingRoute fail every time, not intermittently — so
                    // "try again shortly" sent staff into a loop. Point at the
                    // thing that does work instead: the Maps app itself.
                    Toast.makeText(
                        requireContext(),
                        "Route line unavailable. Use Open in Google Maps for directions.",
                        Toast.LENGTH_LONG,
                    ).show()
                }
                return@launch
            }
            lastUnavailableRouteKey = null
            routePolyline?.remove()
            routePolyline = map.addPolyline(
                PolylineOptions()
                    .addAll(result.polyline)
                    .width(10f)
                    .color(Color.parseColor("#0B56A8"))
            )
            val boundsBuilder = LatLngBounds.Builder()
            for (p in result.polyline) boundsBuilder.include(p)
            for (p in extraBounds) boundsBuilder.include(p)
            map.animateCamera(CameraUpdateFactory.newLatLngBounds(boundsBuilder.build(), 160))

            tvDistance?.text =
                if (result.distanceText.isNotBlank()) result.distanceText
                else formatDistance(result.distanceMeters.toDouble())
            tvEta?.text =
                if (result.durationText.isNotBlank()) result.durationText
                else formatDuration(result.durationSeconds)
            if (adjustStatusPill && !visitStarted) applyStatusPill("Start")
        }
    }

    private fun routeRequestKey(origin: LatLng, dest: LatLng): String =
        listOf(origin.latitude, origin.longitude, dest.latitude, dest.longitude)
            .joinToString(":") { value -> "%.5f".format(Locale.US, value) }

    private fun updateDistanceAndEtaFromHaversine(origin: LatLng, dest: LatLng, adjustStatusPill: Boolean = true) {
        val meters = haversineMeters(origin, dest)
        tvDistance?.text = formatDistance(meters)
        if (adjustStatusPill && visitStarted && meters <= REACHING_RADIUS_METERS && tvStatus?.text?.toString() != "Complete") {
            applyStatusPill("Reaching")
        }
        // Rough urban-driving ETA: 30 km/h average. Replaced by Directions API
        // result if/when the road-route call succeeds.
        val minutes = (meters / 500.0).roundToInt()
        tvEta?.text = if (minutes < 1) "<1 min" else "$minutes min"
    }

    private fun formatDuration(seconds: Int): String {
        val minutes = (seconds / 60.0).roundToInt()
        if (minutes < 60) return "$minutes min"
        val h = minutes / 60
        val m = minutes % 60
        return if (m == 0) "$h hr" else "$h hr $m min"
    }

    private fun openInGoogleMaps() {
        val dest = destination ?: return openMapsForAddress()
        val uri = Uri.parse("google.navigation:q=${dest.latitude},${dest.longitude}&mode=d")
        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            setPackage("com.google.android.apps.maps")
        }
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            // Fallback: any maps-capable app
            val webUri = Uri.parse(
                "https://www.google.com/maps/dir/?api=1&destination=${dest.latitude},${dest.longitude}&travelmode=driving"
            )
            try {
                startActivity(Intent(Intent.ACTION_VIEW, webUri))
            } catch (_: ActivityNotFoundException) {
                toastSafe("No maps app available")
            }
        }
    }

    /**
     * No coordinates on the visit — search Maps for the client's address text
     * instead of refusing outright. Plenty of CP rows carry a full address but
     * were never geocoded, and "Destination unavailable" left the field staff
     * with nothing to tap.
     */
    private fun openMapsForAddress() {
        val address = view?.findViewById<TextView>(R.id.tvClientAddressFull)
            ?.text?.toString()?.trim()
            ?.takeIf { it.isNotEmpty() && !it.equals("Address not available", ignoreCase = true) }
        if (address == null) {
            toastSafe("Destination unavailable")
            return
        }
        val uri = Uri.parse("geo:0,0?q=" + Uri.encode(address))
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (_: ActivityNotFoundException) {
            val webUri = Uri.parse(
                "https://www.google.com/maps/search/?api=1&query=" + Uri.encode(address),
            )
            try {
                startActivity(Intent(Intent.ACTION_VIEW, webUri))
            } catch (_: ActivityNotFoundException) {
                toastSafe("No maps app available")
            }
        }
    }

    // ── Arrival flow: swipe → camera → upload → OTP → completeVisit ──────────

    private fun onArrivalSwipeConfirmed() {
        if (visitId == null) {
            toastSafe("No active visit")
            swipeArrived?.reset(newLabel = arrivalSwipeLabel)
            return
        }
        if (!visitStarted) {
            toastSafe("Trip is still starting")
            swipeArrived?.reset(newLabel = arrivalSwipeLabel)
            return
        }
        if (arrivalInProgress) return
        arrivalInProgress = true

        if (session.isDriverMode) {
            markDriverOnSite()
            return
        }

        if (isJointCpWorkflow()) {
            val workflow = jointWorkflow
            when (workflow?.actorRole) {
                "outcome_owner" -> checkReachingAndAskClientSeen()
                "reviewer" -> {
                    arrivalInProgress = false
                    swipeArrived?.reset(newLabel = arrivalSwipeLabel)
                    Toast.makeText(
                        requireContext(),
                        jointWaitingMessage(workflow),
                        Toast.LENGTH_LONG,
                    ).show()
                }
                else -> {
                    arrivalInProgress = false
                    swipeArrived?.reset(newLabel = arrivalSwipeLabel)
                    Toast.makeText(
                        requireContext(),
                        "Joint CP role assignment is unavailable. Refresh the visit.",
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
            return
        }
        if (isCpVisit()) {
            checkReachingAndAskClientSeen()
            return
        }

        if (ContextCompat.checkSelfPermission(
                requireContext(),
                Manifest.permission.CAMERA
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            return
        }
        requestArrivalOtpThenOpenCamera()
    }

    private fun markDriverOnSite() {
        val id = visitId ?: run {
            arrivalInProgress = false
            swipeArrived?.reset(newLabel = "Swipe if Onsite Reached")
            toastSafe("No active visit")
            return
        }
        swipeArrived?.lockAsBusy("Updating on-site…")
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val response = geoApi.markMmsFleetDriverOnSite(
                    session.bearerToken,
                    MmsFleetDriverSiteVisitRequest(id),
                )
                if (!response.success) {
                    throw IllegalStateException(response.error ?: "Failed to mark on-site")
                }
                arrivalConfirmedForProgress = true
                session.saveDriverTripArrival(id)
                applyStatusPill("On Site")
                renderArrivalPhase(alreadyArrived = true)
                toastSafe("On Site Reached")
            } catch (e: Exception) {
                swipeArrived?.reset(newLabel = "Swipe if Onsite Reached")
                Toast.makeText(
                    requireContext(),
                    "Failed to mark on-site: ${e.message ?: "Network error"}",
                    Toast.LENGTH_LONG,
                ).show()
            } finally {
                arrivalInProgress = false
            }
        }
    }

    /**
     * The return pickup: the client is done at the site and back in the
     * vehicle. Sits between on-site and end-trip so the SV timeline records
     * when the return leg actually started instead of inferring it from the
     * drop.
     */
    private fun markDriverPickedFromSite() {
        val id = visitId ?: run {
            toastSafe("No active visit")
            return
        }
        btnCompleteCpDetails?.isEnabled = false
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val response = geoApi.markMmsFleetDriverPickedFromSite(
                    session.bearerToken,
                    MmsFleetDriverSiteVisitRequest(id),
                )
                if (!response.success) {
                    throw IllegalStateException(
                        response.error ?: "Failed to mark picked from site"
                    )
                }
                pickedFromSiteConfirmed = true
                session.saveDriverTripPickedFromSite(id)
                applyStatusPill("Picked from Site")
                renderArrivalPhase(alreadyArrived = true)
                Toast.makeText(
                    requireContext(),
                    "Picked from site",
                    Toast.LENGTH_SHORT,
                ).show()
            } catch (e: Exception) {
                Toast.makeText(
                    requireContext(),
                    "Failed to mark picked from site: ${e.message ?: "Network error"}",
                    Toast.LENGTH_LONG,
                ).show()
            } finally {
                btnCompleteCpDetails?.isEnabled = true
            }
        }
    }

    private fun checkReachingAndAskClientSeen() {
        swipeArrived?.lockAsBusy("Checking location...")
        viewLifecycleOwner.lifecycleScope.launch {
            // Only a FRESH fix decides the geofence — never the cached
            // currentLocation, which may be the (far-away) trip-start point and
            // would wrongly report the staff as kilometres from a client they
            // have already reached.
            val freshLocation = fetchCurrentLocation()
            val dest = destination
            if (freshLocation == null || dest == null) {
                arrivalInProgress = false
                swipeArrived?.reset(newLabel = arrivalSwipeLabel)
                Toast.makeText(
                    requireContext(),
                    "Couldn't get a fresh GPS fix. Stand in the open and swipe again.",
                    Toast.LENGTH_LONG
                ).show()
                return@launch
            }
            val effLat = freshLocation.latitude
            val effLng = freshLocation.longitude
            currentLocation = LatLng(effLat, effLng)
            // Keep the displayed line and distance aligned with the same fresh
            // fix used for the arrival decision. The live blue dot moves on its
            // own, but the road polyline otherwise remains at the older origin.
            renderMapMarkersAndRoute()

            // Continue into the normal completion flow (client-seen → photo →
            // OTP). Extracted so the out-of-geofence warning below can gate it.
            val proceed = {
                // Arrival is confirmed only when the OTP verifies. Setting this
                // here let the joint workflow poll swap the swipe for the
                // outcome button mid-arrival; a cancelled or failed OTP then
                // left no way back to the swipe.
                applyStatusPill("Reaching")
                swipeArrived?.reset(newLabel = arrivalSwipeLabel)
                CpClientSeenBottomSheet().showOnce(parentFragmentManager, "cp_client_seen")
            }

            // Geofence is no longer a HARD block (the arrival OTP is the real
            // proof of presence, and the old block mis-fired on stale client
            // coordinates), but when the staff is clearly away from the client's
            // saved location, warn first: completing from here is allowed but the
            // server holds it for GM approval. Cancel aborts; Complete runs the
            // normal photo + OTP flow.
            val distance = haversineMeters(currentLocation!!, dest)
            if (distance > GEOFENCE_APPROVAL_RADIUS_METERS) {
                swipeArrived?.reset(newLabel = arrivalSwipeLabel)
                val sheet = OutOfGeofenceWarningBottomSheet.newInstance(formatDistance(distance))
                sheet.onCancel = { arrivalInProgress = false }
                sheet.onComplete = onComplete@ { reason ->
                    val cpId = cpVisitId ?: visitId
                    if (cpId == null) {
                        arrivalInProgress = false
                        toastSafe("Visit information is missing. Refresh and retry.", Toast.LENGTH_LONG)
                        return@onComplete
                    }
                    viewLifecycleOwner.lifecycleScope.launch {
                        try {
                            val response = geoApi.setCpGeofenceRemark(
                                session.bearerToken,
                                com.manjugroups.m_connect.network.CpGeofenceRemarkRequest(
                                    id = cpId,
                                    remark = reason,
                                    lat = effLat,
                                    lng = effLng,
                                    distanceMeters = distance.toDouble(),
                                ),
                            )
                            check(response.success) {
                                response.error ?: "Could not save the completion reason"
                            }
                            proceed()
                        } catch (error: Exception) {
                            arrivalInProgress = false
                            swipeArrived?.reset(newLabel = arrivalSwipeLabel)
                            Toast.makeText(
                                requireContext(),
                                httpErrorMessage(error) ?: error.message ?: "Could not save the completion reason",
                                Toast.LENGTH_LONG,
                            ).show()
                        }
                    }
                }
                sheet.showOnce(parentFragmentManager, "out_of_geofence_warning")
                return@launch
            }
            proceed()
        }
    }

    private fun requestArrivalOtpThenOpenCamera() {
        val id = visitId ?: run {
            arrivalInProgress = false
            swipeArrived?.reset(newLabel = arrivalSwipeLabel)
            return
        }
        swipeArrived?.lockAsBusy("Checking location…")
        viewLifecycleOwner.lifecycleScope.launch {
            // Require a FRESH fix — the server re-checks arrival distance
            // against this, so a stale cached location (trip-start point) would
            // make the server reject a staff who is actually at the client.
            val freshLocation = fetchCurrentLocation()
            val effLat = freshLocation?.latitude
            val effLng = freshLocation?.longitude
            if (effLat == null || effLng == null) {
                arrivalInProgress = false
                swipeArrived?.reset(newLabel = arrivalSwipeLabel)
                Toast.makeText(
                    requireContext(),
                    "Could not read your GPS. Try again in open sky.",
                    Toast.LENGTH_LONG
                ).show()
                return@launch
            }

            try {
                val resp = geoApi.requestArrivalOtp(
                    session.bearerToken,
                    ArrivalOtpRequestBody(visitId = id, lat = effLat, lng = effLng)
                )
                if (!resp.success) {
                    // If the server tells us this visit is already in the
                    // "arrived" state (e.g. the user swiped successfully on
                    // a prior session, the OTP was verified, but the
                    // outcome step was never finished), don't dump them
                    // back on the "Swipe to Complete Trip" loop forever —
                    // jump straight to the post-arrival phase so the
                    // "Complete CP details" button surfaces.
                    val errMsg = resp.error.orEmpty().lowercase(Locale.getDefault())
                    val alreadyVerified =
                        errMsg.contains("already verified") ||
                            errMsg.contains("finish the outcome")
                    if (alreadyVerified) {
                        arrivalInProgress = false
                        arrivalConfirmedForProgress = true
                        renderArrivalPhase(alreadyArrived = true)
                        return@launch
                    }
                    // Fallback for the OTP request rate-limit ("Maximum OTP
                    // requests reached"): an admin — or a staff member with
                    // access to the client's OTP — can relay the code
                    // out-of-band. Don't dead-end the trip on a toast; no NEW
                    // OTP is sent, but we continue into the normal proof + OTP
                    // entry flow so the staff has a field to type the relayed
                    // code. Verification still checks the code the server
                    // already issued AND re-validates arrival location, so
                    // integrity holds even though the send was rate-limited.
                    val otpLimitReached =
                        errMsg.contains("maximum otp") ||
                            errMsg.contains("otp requests reached") ||
                            errMsg.contains("max otp") ||
                            errMsg.contains("too many otp")
                    if (!otpLimitReached) {
                        arrivalInProgress = false
                        swipeArrived?.reset(newLabel = arrivalSwipeLabel)
                        Toast.makeText(
                            requireContext(),
                            arrivalBlockedMessage(resp),
                            Toast.LENGTH_LONG
                        ).show()
                        return@launch
                    }
                    Toast.makeText(
                        requireContext(),
                        "OTP limit reached — enter the code shared by your admin to complete.",
                        Toast.LENGTH_LONG
                    ).show()
                    // fall through to the normal proof + OTP entry flow below.
                }

                continueAfterArrivalOtpRequest(id, effLat, effLng, resp.contactPhoneMasked)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isAmbiguousOtpRequestTimeout(e)) {
                    // OTP sending may already be committed even though the
                    // response missed the client deadline. Continue to proof
                    // and OTP entry instead of resetting the swipe.
                    continueAfterArrivalOtpRequest(id, effLat, effLng, null)
                    return@launch
                }
                arrivalInProgress = false
                swipeArrived?.reset(newLabel = arrivalSwipeLabel)
                context?.let { ctx ->
                    Toast.makeText(
                        ctx,
                        "Network error: ${e.message ?: "unknown"}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun continueAfterArrivalOtpRequest(
        visitId: String,
        lat: Double,
        lng: Double,
        phoneMasked: String?,
    ) {
        pendingArrivalOtpPhoneMasked = phoneMasked
        pendingArrivalLat = lat
        pendingArrivalLng = lng
        if (isGiftDistribution) {
            pendingArrivalStorageId = null
            swipeArrived?.lockAsBusy("Enter OTP to confirm")
            ArrivalOtpBottomSheet.newInstance(
                visitId = visitId,
                cpVisitId = cpVisitId,
                phoneMasked = pendingArrivalOtpPhoneMasked,
                lat = lat,
                lng = lng,
                arrivalPhotoStorageId = null,
            ).showOnce(parentFragmentManager, "arrival_otp")
            return
        }
        swipeArrived?.lockAsBusy("Opening camera…")
        launchArrivalCamera()
    }

    private fun arrivalBlockedMessage(resp: com.manjugroups.m_connect.network.ArrivalOtpRequestResponse): String {
        val distance = resp.distance
        val radius = resp.radius
        if (distance != null && radius != null) {
            return "You are ${formatDistance(distance.toDouble())} away. Move within ${formatDistance(radius.toDouble())} to mark arrival."
        }
        return resp.error ?: "Could not verify arrival location"
    }

    private fun launchArrivalCamera() {
        val photoFile = createArrivalPhotoFile()
        if (photoFile == null) {
            arrivalInProgress = false
            swipeArrived?.reset(newLabel = arrivalSwipeLabel)
            toastSafe("Unable to create photo file")
            return
        }
        pendingArrivalPhoto = photoFile
        val uri = FileProvider.getUriForFile(
            requireContext(),
            "${requireContext().packageName}.fileprovider",
            photoFile
        )
        pendingArrivalPhotoUri = uri
        val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
            putExtra(MediaStore.EXTRA_OUTPUT, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            clipData = ClipData.newUri(
                requireContext().contentResolver,
                "ArrivalSelfie",
                uri
            )
        }
        try {
            arrivalCameraLauncher.launch(intent)
        } catch (_: ActivityNotFoundException) {
            arrivalInProgress = false
            swipeArrived?.reset(newLabel = arrivalSwipeLabel)
            toastSafe("No camera app available")
        }
    }

    private fun uploadArrivalPhotoThenAskOtp(photoFile: File) {
        val id = visitId ?: run {
            arrivalInProgress = false
            swipeArrived?.reset(newLabel = arrivalSwipeLabel)
            return
        }
        uploadProofPhotoWithRetry(
            photoFile = photoFile,
            onGiveUp = {
                arrivalInProgress = false
                swipeArrived?.reset(newLabel = arrivalSwipeLabel)
            },
        ) { storageId ->
            pendingArrivalStorageId = storageId
            discardUploadedArrivalPhoto(photoFile)

            // MMS-278: the meeting is recorded before the photo. Only if that
            // was skipped (e.g. the screen was rebuilt) ask for it here.
            if (!isPureSiteVisit && isCpVisit() &&
                MeetingAudioBottomSheet.cpTypeNeedsMeetingAudio(cpType) &&
                meetingRecordedForVisit != id
            ) {
                swipeArrived?.lockAsBusy("Record the meeting")
                MeetingAudioBottomSheet
                    .newInstance(visitId = id, arrivalPhotoStorageId = storageId)
                    .showOnce(parentFragmentManager, "cp_meeting_audio")
                return@uploadProofPhotoWithRetry
            }
            askArrivalOtp(id)
        }
    }

    private var cpAiPollJob: kotlinx.coroutines.Job? = null

    /** Checks every 5 s for up to 2 min; shows "AI suggests …" once ready. */
    private fun showCpAiSuggestionWhenReady() {
        val id = cpVisitId?.takeIf { it.isNotBlank() } ?: return
        if (!MeetingAudioBottomSheet.cpTypeNeedsMeetingAudio(cpType)) return
        if (cpAiPollJob?.isActive == true) return
        cpAiPollJob = viewLifecycleOwner.lifecycleScope.launch {
            repeat(24) {
                val response = runCatching { geoApi.getCpAiSuggestion(session.bearerToken, id) }.getOrNull()
                if (!isAdded) return@launch
                if (response?.success == true) {
                    when (response.status) {
                        "disabled", "failed" -> return@launch
                        "completed" -> {
                            val suggestion = response.suggestion ?: return@launch
                            val confidence = suggestion.confidence?.let { " ($it confidence)" }.orEmpty()
                            com.manjugroups.m_connect.ui.common.Floater.info(
                                "✨ AI suggests: ${suggestion.outcomeLabel ?: suggestion.suggestedOutcome}$confidence. You decide the outcome.",
                            )
                            return@launch
                        }
                    }
                }
                kotlinx.coroutines.delay(5_000)
            }
        }
    }

    /** Arrival OTP step (after the photo, and the meeting audio for client-meeting CPs). */
    private fun askArrivalOtp(id: String) {
        run {
            val otpLat = pendingArrivalLat
            val otpLng = pendingArrivalLng
            if (otpLat == null || otpLng == null) {
                arrivalInProgress = false
                swipeArrived?.reset(newLabel = arrivalSwipeLabel)
                Toast.makeText(
                    requireContext(),
                    "Arrival location expired. Swipe again.",
                    Toast.LENGTH_LONG
                ).show()
                return
            }
            swipeArrived?.lockAsBusy("Enter OTP to confirm")
            ArrivalOtpBottomSheet.newInstance(
                visitId = id,
                cpVisitId = cpVisitId,
                phoneMasked = pendingArrivalOtpPhoneMasked,
                lat = otpLat,
                lng = otpLng,
                // Hand the already-uploaded photo's storage id to the
                // OTP sheet so it can attach the photo to the
                // fieldVisit row at OTP-verify time. Without this the
                // photo only got linked at completeVisit (trip-end),
                // which left the web admin showing "No arrival photo
                // yet" for the entire in-flight window.
                arrivalPhotoStorageId = pendingArrivalStorageId,
            ).showOnce(parentFragmentManager, "arrival_otp")
        }
    }

    /**
     * Uploads a CP proof photo (arrival, gift handover, client-not-met).
     *
     * On a failed upload the photo is KEPT and the staffer is asked to retry
     * just the upload. Every failure used to reset the whole arrival to
     * "Swipe to Complete Trip" — new GPS fix, new photo, new upload — so on a
     * weak signal staff looped through the flow from the start. [onGiveUp]
     * runs only if they choose Cancel.
     */
    private fun uploadProofPhotoWithRetry(
        photoFile: File,
        onGiveUp: () -> Unit,
        onUploaded: (storageId: String) -> Unit,
    ) {
        swipeArrived?.lockAsBusy("Optimizing and uploading photo…")
        viewLifecycleOwner.lifecycleScope.launch {
            val upload = uploadArrivalPhoto(photoFile)
            val storageId = upload.storageId
            if (storageId != null) {
                onUploaded(storageId)
                return@launch
            }
            val ctx = context ?: return@launch
            if (!isAdded) return@launch
            swipeArrived?.lockAsBusy("Photo not uploaded yet")
            com.manjugroups.m_connect.ui.common.AppBottomSheets.showRetry(
                ctx = ctx,
                title = "Photo didn't upload",
                message = (upload.errorMessage ?: "The connection dropped.") +
                    " Your photo is saved on this phone, so you don't need to take it again.",
                retryLabel = "Retry upload",
                onRetry = { uploadProofPhotoWithRetry(photoFile, onGiveUp, onUploaded) },
                secondaryLabel = "Cancel",
                onSecondary = onGiveUp,
            )
        }
    }

    private suspend fun uploadArrivalPhoto(file: File): StorageUploader.Result =
        StorageUploader.upload(
            api = api,
            token = session.bearerToken,
            file = file,
            attempts = 2,
            contentType = "image/jpeg",
            // Arrival proof is viewed on a phone/web card, not printed. 1024 px
            // keeps faces and text readable and is roughly a third smaller than
            // the previous 1280 px / q74, which matters on the weak uplinks
            // where this upload was timing out.
            imageMaxEdge = 1024,
            imageQuality = 70,
            imageSkipBelowBytes = 250_000L,
        )

    private fun onArrivalOtpVerified(@Suppress("UNUSED_PARAMETER") otp: String) {
        // The OTP itself is already verified server-side by /verify; here we
        // route through the CP-visit decision sheet when applicable, then
        // finalize the visit with the photo proof.
        if (visitId == null) return
        if (heldForApproval) return
        if (isPureSiteVisit) {
            openSiteVisitOutcomeSheet()
            return
        }

        val isCpVisit = isCpVisit()

        // Gift Distribution: after OTP verify we DO NOT auto-complete.
        // The proof photo for gift_distribution is of the gift
        // handover itself (which only happens after OTP confirms the
        // right client), so we render the arrival phase with the
        // "Confirm Gift Distribution" button visible — the user taps
        // it once the gift is actually handed over, which launches
        // the camera + uploads the photo + closes the visit.
        if (isCpVisit && isGiftDistribution && !cpVisitDecisionCaptured) {
            renderArrivalPhase(alreadyArrived = true)
            return
        }

        // Old Client shortcut: photo + OTP, then a remarks popup
        // captures free-text notes before we close the visit. Skips
        // the full booking-outcome sheet for the same reason as
        // Gift Distribution — this is a re-engagement touch, not a
        // booking funnel step.
        if (isCpVisit && isOldClient && !cpVisitDecisionCaptured) {
            renderArrivalPhase(alreadyArrived = true)
            promptOldClientOutcome()
            return
        }

        // Collection CP shortcut: photo + OTP, then ask whether collection
        // happened. Yes opens Payment Entry; No asks only for the next
        // follow-up date and optional reason.
        // On submit we write a customerCollections row in
        // pending_accounts and close the visit with
        // outcome="collection_done". Same booking-outcome-sheet bypass
        // as gift_distribution / old_client.
        if (isCpVisit && isCollectionCp && !cpVisitDecisionCaptured) {
            renderArrivalPhase(alreadyArrived = true)
            promptCollectionDecision()
            return
        }

        if (isCpVisit && !cpVisitDecisionCaptured) {
            renderArrivalPhase(alreadyArrived = true)
            onCompleteCpDetailsClicked()
            // MMS-278: the AI's view of the recorded meeting, shown as a notice
            // while the staff fill the outcome. It never chooses for them.
            showCpAiSuggestionWhenReady()
            return
        }
        finalizeCompleteVisit()
    }

    /** Yes-path entry for Old Client CPs. Opens the remarks popup and
     *  listens for the result; on Submit we close the visit with
     *  outcome="old_client_visited" and the remarks as notes. On
     *  cancel we reset the swipe so the user can retry without
     *  losing the trip-arrived state. */
    private fun promptOldClientRemarks() {
        val cpId = cpVisitId ?: run {
            finalizeCompleteVisit()
            return
        }
        setFragmentResultListener(OldClientRemarksBottomSheet.RESULT_KEY) { _, bundle ->
            isOpeningOutcomeSheet = false
            val submitted = bundle.getBoolean(OldClientRemarksBottomSheet.KEY_SUBMITTED, false)
            if (!submitted) {
                swipeArrived?.reset(newLabel = arrivalSwipeLabel)
                Toast.makeText(
                    requireContext(),
                    "Add remarks to close this old-client visit.",
                    Toast.LENGTH_SHORT,
                ).show()
                return@setFragmentResultListener
            }
            val remarks = bundle.getString(OldClientRemarksBottomSheet.KEY_REMARKS).orEmpty()
            completeOldClientVisit(cpId, remarks)
        }
        // Must use parentFragmentManager: the result listener above is
        // registered via setFragmentResultListener (which targets THIS
        // fragment's parentFragmentManager). Showing the sheet on
        // childFragmentManager posts the submit result to a different
        // manager, so the listener never fires and the visit never
        // completes after Submit.
        OldClientRemarksBottomSheet.newInstance()
            .showOnce(parentFragmentManager, "old_client_remarks")
    }

    /** Old Client and Gift Distribution are dedicated CP flows, so they do
     *  not use the shared Booking/SV/Postpone picker. Give only these two
     *  approved special categories their normal action plus Others. */
    private fun promptOldClientOutcome() {
        showSpecialCpOutcomeChoice(
            primaryKey = "OLD_CLIENT_VISITED",
            primaryLabel = "Old client visited",
            primaryIcon = R.drawable.ic_outcome_site_visit,
            onPrimary = ::promptOldClientRemarks,
        )
    }

    private fun promptGiftDistributionOutcome() {
        showSpecialCpOutcomeChoice(
            primaryKey = "GIFT_DISTRIBUTED",
            primaryLabel = "Gift distributed",
            primaryIcon = R.drawable.ic_outcome_booking,
            onPrimary = {
                pendingGiftOtherRemarks = null
                completeGiftDistributionMet()
            },
        )
    }

    private fun showSpecialCpOutcomeChoice(
        primaryKey: String,
        primaryLabel: String,
        primaryIcon: Int,
        onPrimary: () -> Unit,
    ) {
        val options = mutableListOf(
            OutcomeSelectionDialog.Option(primaryKey, primaryLabel, primaryIcon),
        )
        if (cpTypeSupportsOtherOutcome(cpType)) {
            options += OutcomeSelectionDialog.Option(
                "OTHER",
                "Others",
                R.drawable.ic_chat_more_dots,
            )
        }
        OutcomeSelectionDialog.show(
            context = requireContext(),
            title = "What happened with the client?",
            subtitle = "Choose an outcome to continue.",
            options = options,
            onSelect = { selected ->
                if (selected == "OTHER") promptOtherCpRemarks() else onPrimary()
            },
        )
    }

    private fun promptOtherCpRemarks() {
        if (!cpTypeSupportsOtherOutcome(cpType)) return
        setFragmentResultListener(OutcomeRemarksBottomSheet.RESULT_KEY) { _, bundle ->
            isOpeningOutcomeSheet = false
            val submitted = bundle.getBoolean(OutcomeRemarksBottomSheet.KEY_SUBMITTED, false)
            if (!submitted) {
                swipeArrived?.reset(newLabel = arrivalSwipeLabel)
                return@setFragmentResultListener
            }
            val remarks = bundle.getString(OutcomeRemarksBottomSheet.KEY_REMARKS).orEmpty().trim()
            completeOtherCpVisit(remarks)
        }
        OutcomeRemarksBottomSheet.newInstance(
            title = "Other outcome",
            subtitle = "Add remarks to explain why this visit is being closed.",
            hint = "What happened with the client?",
        ).showOnce(parentFragmentManager, "other_cp_outcome_remarks")
    }

    private fun completeOtherCpVisit(remarks: String) {
        val cpId = cpVisitId ?: return
        if (!cpTypeSupportsOtherOutcome(cpType) || remarks.isBlank()) return
        // Gift Distribution verifies the OTP without a photo; the handover
        // photo is taken after it. Without one, setOutcome("other") always
        // failed the server's photo-proof check. Take it first, exactly like
        // "Gift distributed"; the camera result comes back through
        // uploadGiftDistributionPhotoThenComplete and re-enters here.
        if (isGiftDistribution && pendingArrivalStorageId.isNullOrBlank()) {
            pendingGiftOtherRemarks = remarks
            completeGiftDistributionMet()
            return
        }
        swipeArrived?.lockAsBusy("Completing visit…")
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val metResp = geoApi.markClientMet(
                    session.bearerToken,
                    com.manjugroups.m_connect.network.MarkClientMetRequest(
                        id = cpId,
                        clientMet = true,
                        clientNoShowReason = null,
                    ),
                )
                if (!metResp.success) {
                    swipeArrived?.reset(newLabel = arrivalSwipeLabel)
                    Toast.makeText(
                        requireContext(),
                        metResp.error ?: "Failed to mark client met",
                        Toast.LENGTH_LONG,
                    ).show()
                    return@launch
                }
                val outcomeResp = setConfirmedCpOutcome(
                    com.manjugroups.m_connect.network.SetOutcomeRequest(
                        id = cpId,
                        outcome = "other",
                        notes = remarks,
                        arrivalPhotoStorageId = pendingArrivalStorageId,
                    ),
                )
                if (!outcomeResp.success) {
                    swipeArrived?.reset(newLabel = arrivalSwipeLabel)
                    Toast.makeText(
                        requireContext(),
                        outcomeResp.error ?: "Failed to close visit",
                        Toast.LENGTH_LONG,
                    ).show()
                    return@launch
                }
                pendingCpRevisit = outcomeResp.revisit
                cpClientMet = true
                cpOutcome = "other"
                cpOutcomeNotes = remarks
                cpVisitDecisionCaptured = true
                finalizeCompleteVisit()
            } catch (e: Exception) {
                swipeArrived?.reset(newLabel = arrivalSwipeLabel)
                Toast.makeText(
                    requireContext(),
                    httpErrorMessage(e) ?: e.message ?: "Network error",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    /** Finalises an Old Client CP after remarks are captured. Same
     *  shape as completeGiftDistributionMet(), just with a different
     *  outcome literal + the remarks as notes. */
    private fun completeOldClientVisit(cpId: String, remarks: String) {
        swipeArrived?.lockAsBusy("Completing visit…")
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val metResp = geoApi.markClientMet(
                    session.bearerToken,
                    com.manjugroups.m_connect.network.MarkClientMetRequest(
                        id = cpId,
                        clientMet = true,
                        clientNoShowReason = null,
                    ),
                )
                if (!metResp.success) {
                    swipeArrived?.reset(newLabel = arrivalSwipeLabel)
                    Toast.makeText(
                        requireContext(),
                        metResp.error ?: "Failed to mark client met",
                        Toast.LENGTH_LONG,
                    ).show()
                    return@launch
                }
                val outcomeResp = setConfirmedCpOutcome(
                    com.manjugroups.m_connect.network.SetOutcomeRequest(
                        id = cpId,
                        outcome = "old_client_visited",
                        notes = remarks,
                    ),
                )
                if (!outcomeResp.success) {
                    swipeArrived?.reset(newLabel = arrivalSwipeLabel)
                    Toast.makeText(
                        requireContext(),
                        outcomeResp.error ?: "Failed to set outcome",
                        Toast.LENGTH_LONG,
                    ).show()
                    return@launch
                }
                pendingCpRevisit = outcomeResp.revisit
                cpClientMet = true
                cpOutcome = "old_client_visited"
                cpOutcomeNotes = remarks
                cpVisitDecisionCaptured = true
                finalizeCompleteVisit()
            } catch (e: Exception) {
                swipeArrived?.reset(newLabel = arrivalSwipeLabel)
                Toast.makeText(
                    requireContext(),
                    httpErrorMessage(e) ?: e.message ?: "Network error",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    /** Yes-path entry for Collection CPs. Looks up the client's
     *  confirmed bookings by mobile, opens the Payment Entry sheet,
     *  and on Submit writes a customerCollections row + closes the
     *  visit with outcome="collection_done". Cancel resets the swipe
     *  so the user can retry. */
    private fun promptCollectionPayment() {
        val cpId = cpVisitId ?: run {
            finalizeCompleteVisit()
            return
        }
        val mobile = clientMobile?.filter { it.isDigit() }?.takeLast(10).orEmpty()
        if (mobile.length != 10) {
            swipeArrived?.reset(newLabel = arrivalSwipeLabel)
            Toast.makeText(
                requireContext(),
                "Client mobile is missing — re-open this visit from the CP list.",
                Toast.LENGTH_LONG,
            ).show()
            return
        }
        swipeArrived?.lockAsBusy("Loading bookings…")
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val resp = geoApi.getPostSaleCasesByMobile(session.bearerToken, mobile)
                if (!resp.success) {
                    swipeArrived?.reset(newLabel = arrivalSwipeLabel)
                    Toast.makeText(
                        requireContext(),
                        resp.error ?: "Failed to load bookings",
                        Toast.LENGTH_LONG,
                    ).show()
                    return@launch
                }
                if (resp.cases.isEmpty()) {
                    // No bookings → the visit was created against a
                    // client who isn't eligible for Collection CP (the
                    // web gate should have blocked this; legacy /
                    // pre-gate visits can still slip through). Don't
                    // reset the swipe to leave the user in limbo where
                    // they'd fall back into the booking outcome sheet —
                    // auto-close the visit as "rejected" with a clear
                    // reason so the trip ends cleanly. Photo + OTP have
                    // already been captured and stand as proof of the
                    // attempt.
                    Toast.makeText(
                        requireContext(),
                        "No confirmed bookings for this client — closing visit as not eligible.",
                        Toast.LENGTH_LONG,
                    ).show()
                    closeCollectionCpAsNotEligible(cpId)
                    return@launch
                }
                setFragmentResultListener(CollectionPaymentEntryBottomSheet.RESULT_KEY) { _, bundle ->
                    isOpeningOutcomeSheet = false
                    // "Nothing collected" — close as Not Collected (₹0), no
                    // customerCollections row, optional remarks.
                    val notCollected = bundle.getBoolean(
                        CollectionPaymentEntryBottomSheet.KEY_NOT_COLLECTED,
                        false,
                    )
                    if (notCollected) {
                        completeNotCollectedVisit(cpId, bundle)
                        return@setFragmentResultListener
                    }
                    val submitted = bundle.getBoolean(
                        CollectionPaymentEntryBottomSheet.KEY_SUBMITTED,
                        false,
                    )
                    if (!submitted) {
                        swipeArrived?.reset(newLabel = arrivalSwipeLabel)
                        Toast.makeText(
                            requireContext(),
                            "Add the collection details to close this visit.",
                            Toast.LENGTH_SHORT,
                        ).show()
                        return@setFragmentResultListener
                    }
                    completeCollectionVisit(cpId, bundle)
                }
                // parentFragmentManager so the submit result reaches the
                // setFragmentResultListener registered above (same reason as
                // the old-client remarks sheet) — otherwise the collection
                // visit never completes after Submit.
                CollectionPaymentEntryBottomSheet.newInstance(resp.cases)
                    .showOnce(parentFragmentManager, "collection_payment_entry")
            } catch (e: Exception) {
                swipeArrived?.reset(newLabel = arrivalSwipeLabel)
                Toast.makeText(
                    requireContext(),
                    httpErrorMessage(e) ?: e.message ?: "Network error",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    /**
     * Collection CPs branch before the payment form so a zero-collection visit
     * does not fetch bookings or expose irrelevant payment fields.
     */
    private fun promptCollectionDecision() {
        if (isOpeningOutcomeSheet) return
        val cpId = cpVisitId ?: run {
            finalizeCompleteVisit()
            return
        }
        isOpeningOutcomeSheet = true
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("Collection done?")
            .setMessage("Choose Yes only when an amount was collected from the client.")
            .setNegativeButton("No") { _, _ -> showNotCollectedDialog(cpId) }
            .setPositiveButton("Yes") { _, _ ->
                isOpeningOutcomeSheet = false
                promptCollectionPayment()
            }
            .setOnCancelListener {
                isOpeningOutcomeSheet = false
                swipeArrived?.reset(newLabel = arrivalSwipeLabel)
            }
            .show()
    }

    /** No-path form: follow-up date is required; reason is optional. */
    private fun showNotCollectedDialog(cpId: String) {
        val content = layoutInflater.inflate(R.layout.dialog_collection_not_collected, null)
        val dateInput = content.findViewById<TextInputEditText>(R.id.etCollectionFollowUpDate)
        val reasonInput = content.findViewById<TextInputEditText>(R.id.etCollectionNotCollectedReason)
        val calendar = Calendar.getInstance().apply { add(Calendar.DAY_OF_MONTH, 1) }
        val formatter = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        dateInput.setText(formatter.format(calendar.time))
        dateInput.setOnClickListener {
            val picker = android.app.DatePickerDialog(
                requireContext(),
                { _, year, month, day ->
                    calendar.set(year, month, day, 0, 0, 0)
                    dateInput.setText(formatter.format(calendar.time))
                },
                calendar.get(Calendar.YEAR),
                calendar.get(Calendar.MONTH),
                calendar.get(Calendar.DAY_OF_MONTH),
            )
            val today = Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            picker.datePicker.minDate = today.timeInMillis
            picker.datePicker.maxDate = today.timeInMillis + 5L * 24 * 60 * 60 * 1000
            picker.show()
        }

        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle("Collection not done")
            .setMessage("Choose the follow-up date. This visit will close as Not Collected with amount ₹0.")
            .setView(content)
            .setNegativeButton("Back") { _, _ ->
                isOpeningOutcomeSheet = false
                promptCollectionDecision()
            }
            .setPositiveButton("Close visit", null)
            .setOnCancelListener {
                isOpeningOutcomeSheet = false
                swipeArrived?.reset(newLabel = arrivalSwipeLabel)
            }
            .create()
        dialog.setOnShowListener {
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val followUpDate = dateInput.text?.toString()?.trim().orEmpty()
                if (followUpDate.isBlank()) {
                    dateInput.error = "Follow-up date is required"
                    return@setOnClickListener
                }
                val result = Bundle().apply {
                    putBoolean(CollectionPaymentEntryBottomSheet.KEY_NOT_COLLECTED, true)
                    putString(CollectionPaymentEntryBottomSheet.KEY_NOTES, reasonInput.text?.toString()?.trim().orEmpty())
                    putString(CollectionPaymentEntryBottomSheet.KEY_FOLLOWUP_DATE, followUpDate)
                }
                dialog.dismiss()
                isOpeningOutcomeSheet = false
                completeNotCollectedVisit(cpId, result)
            }
        }
        dialog.show()
    }

    /** Auto-closes a Collection CP visit when no confirmed booking
     *  exists for the client. Marks the client as met (photo + OTP
     *  were already captured upstream) and stamps outcome="rejected"
     *  with a clear reason so the trip ends terminally — without
     *  this, the post-arrival CTA falls back to "Complete CP
     *  details" → booking-outcome sheet, which is unrelated to
     *  Collection CP. The web type-pick gate prevents this for new
     *  visits; this path covers visits created before the gate
     *  landed or via paths that skip it. */
    private fun closeCollectionCpAsNotEligible(cpId: String) {
        swipeArrived?.lockAsBusy("Closing visit…")
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val metResp = geoApi.markClientMet(
                    session.bearerToken,
                    com.manjugroups.m_connect.network.MarkClientMetRequest(
                        id = cpId,
                        clientMet = true,
                        clientNoShowReason = null,
                    ),
                )
                if (!metResp.success) {
                    swipeArrived?.reset(newLabel = arrivalSwipeLabel)
                    Toast.makeText(
                        requireContext(),
                        metResp.error ?: "Failed to mark client met",
                        Toast.LENGTH_LONG,
                    ).show()
                    return@launch
                }
                val outcomeResp = setConfirmedCpOutcome(
                    com.manjugroups.m_connect.network.SetOutcomeRequest(
                        id = cpId,
                        outcome = "rejected",
                        notes = "Collection CP not eligible — client has no confirmed booking",
                    ),
                )
                if (!outcomeResp.success) {
                    swipeArrived?.reset(newLabel = arrivalSwipeLabel)
                    Toast.makeText(
                        requireContext(),
                        outcomeResp.error ?: "Failed to close visit",
                        Toast.LENGTH_LONG,
                    ).show()
                    return@launch
                }
                pendingCpRevisit = outcomeResp.revisit
                cpClientMet = true
                cpOutcome = "rejected"
                cpOutcomeNotes = "Collection CP not eligible — client has no confirmed booking"
                cpVisitDecisionCaptured = true
                finalizeCompleteVisit()
            } catch (e: Exception) {
                swipeArrived?.reset(newLabel = arrivalSwipeLabel)
                Toast.makeText(
                    requireContext(),
                    httpErrorMessage(e) ?: e.message ?: "Network error",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    /** Finalises a Collection CP after the Payment Entry sheet
     *  submits. Posts to /api/postsales/collections/submit (writes a
     *  customerCollections row in pending_accounts), then closes the
     *  CP visit with outcome="collection_done" and the money summary
     *  as notes so the web detail page surfaces it next to the badge. */
    private fun completeCollectionVisit(cpId: String, bundle: Bundle) {
        val caseId = bundle.getString(CollectionPaymentEntryBottomSheet.KEY_CASE_ID).orEmpty()
        val bookingRef = bundle.getString(CollectionPaymentEntryBottomSheet.KEY_BOOKING_REF).orEmpty()
        val amount = bundle.getDouble(CollectionPaymentEntryBottomSheet.KEY_AMOUNT, 0.0)
        val mode = bundle.getString(CollectionPaymentEntryBottomSheet.KEY_PAYMENT_MODE).orEmpty()
        val modeLabel = bundle.getString(CollectionPaymentEntryBottomSheet.KEY_PAYMENT_MODE_LABEL).orEmpty()
        val reference = bundle.getString(CollectionPaymentEntryBottomSheet.KEY_TRANSACTION_REF).orEmpty()
        val bankName = bundle.getString(CollectionPaymentEntryBottomSheet.KEY_BANK_NAME).orEmpty()
        val branchName = bundle.getString(CollectionPaymentEntryBottomSheet.KEY_BRANCH_NAME).orEmpty()
        val instrumentDate = bundle.getString(CollectionPaymentEntryBottomSheet.KEY_INSTRUMENT_DATE).orEmpty()
        val notes = bundle.getString(CollectionPaymentEntryBottomSheet.KEY_NOTES).orEmpty()
        val proofStorageId = bundle.getString(CollectionPaymentEntryBottomSheet.KEY_PROOF_STORAGE_ID).orEmpty()
        val proofFileName = bundle.getString(CollectionPaymentEntryBottomSheet.KEY_PROOF_FILE_NAME).orEmpty()
        // Present only for a PARTIAL collection — spawns a follow-up collection CP.
        val followUpDate = bundle.getString(CollectionPaymentEntryBottomSheet.KEY_FOLLOWUP_DATE)
            ?.takeIf { it.isNotBlank() }
        val followUpTime = bundle.getString(CollectionPaymentEntryBottomSheet.KEY_FOLLOWUP_TIME)
            ?.takeIf { it.isNotBlank() }

        if (caseId.isBlank() || amount <= 0 || mode.isBlank()) {
            swipeArrived?.reset(newLabel = arrivalSwipeLabel)
            toastSafe("Collection details incomplete")
            return
        }

        swipeArrived?.lockAsBusy("Submitting collection…")
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val submitResp = geoApi.submitCustomerCollection(
                    session.bearerToken,
                    com.manjugroups.m_connect.network.SubmitCollectionRequest(
                        cpVisitId = cpId,
                        caseId = caseId,
                        amount = amount,
                        paymentMode = mode,
                        transactionReference = reference.takeIf { it.isNotBlank() },
                        bankName = bankName.takeIf { it.isNotBlank() },
                        branchName = branchName.takeIf { it.isNotBlank() },
                        paymentInstrumentDate = instrumentDate.takeIf { it.isNotBlank() },
                        proofStorageId = proofStorageId.takeIf { it.isNotBlank() },
                        proofFileName = proofFileName.takeIf { it.isNotBlank() },
                        notes = notes.takeIf { it.isNotBlank() },
                    ),
                )
                if (!submitResp.success) {
                    swipeArrived?.reset(newLabel = arrivalSwipeLabel)
                    Toast.makeText(
                        requireContext(),
                        submitResp.error ?: "Failed to submit collection",
                        Toast.LENGTH_LONG,
                    ).show()
                    return@launch
                }
                val metResp = geoApi.markClientMet(
                    session.bearerToken,
                    com.manjugroups.m_connect.network.MarkClientMetRequest(
                        id = cpId,
                        clientMet = true,
                        clientNoShowReason = null,
                    ),
                )
                if (!metResp.success) {
                    swipeArrived?.reset(newLabel = arrivalSwipeLabel)
                    Toast.makeText(
                        requireContext(),
                        metResp.error ?: "Failed to mark client met",
                        Toast.LENGTH_LONG,
                    ).show()
                    return@launch
                }
                val summary = buildCollectionSummary(
                    bookingRef = bookingRef,
                    amount = amount,
                    modeLabel = modeLabel.ifBlank { mode.uppercase() },
                    reference = reference,
                    refNo = submitResp.collectionRefNo,
                    notes = notes,
                )
                val outcomeResp = setConfirmedCpOutcome(
                    com.manjugroups.m_connect.network.SetOutcomeRequest(
                        id = cpId,
                        outcome = "collection_done",
                        notes = summary,
                        // Present only for a partial collection — the backend
                        // spawns a follow-up collection CP for the pending amount.
                        followUpDate = followUpDate,
                        followUpTime = followUpTime,
                    ),
                )
                if (!outcomeResp.success) {
                    swipeArrived?.reset(newLabel = arrivalSwipeLabel)
                    Toast.makeText(
                        requireContext(),
                        outcomeResp.error ?: "Failed to set outcome",
                        Toast.LENGTH_LONG,
                    ).show()
                    return@launch
                }
                pendingCpRevisit = outcomeResp.revisit
                cpClientMet = true
                cpOutcome = "collection_done"
                cpOutcomeNotes = notes
                cpVisitDecisionCaptured = true
                Toast.makeText(
                    requireContext(),
                    "Collection submitted for Accounts review",
                    Toast.LENGTH_SHORT,
                ).show()
                finalizeCompleteVisit()
            } catch (e: Exception) {
                swipeArrived?.reset(newLabel = arrivalSwipeLabel)
                Toast.makeText(
                    requireContext(),
                    httpErrorMessage(e) ?: e.message ?: "Network error",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    /** Closes a Collection CP visit when the client was met but nothing
     *  was collected. No customerCollections row is written; the CP visit
     *  is stamped outcome="not_collected" (₹0) with the optional remarks,
     *  so the web shows a "Not Collected" badge. */
    private fun completeNotCollectedVisit(cpId: String, bundle: Bundle) {
        val notes = bundle.getString(CollectionPaymentEntryBottomSheet.KEY_NOTES).orEmpty()
        val followUpDate = bundle.getString(CollectionPaymentEntryBottomSheet.KEY_FOLLOWUP_DATE)
            ?.takeIf { it.isNotBlank() }
        val followUpTime = bundle.getString(CollectionPaymentEntryBottomSheet.KEY_FOLLOWUP_TIME)
            ?.takeIf { it.isNotBlank() }
        val summary =
            if (notes.isNotBlank()) "Not collected — $notes" else "Not collected"

        swipeArrived?.lockAsBusy("Closing visit…")
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val metResp = geoApi.markClientMet(
                    session.bearerToken,
                    com.manjugroups.m_connect.network.MarkClientMetRequest(
                        id = cpId,
                        clientMet = true,
                        clientNoShowReason = null,
                    ),
                )
                if (!metResp.success) {
                    swipeArrived?.reset(newLabel = arrivalSwipeLabel)
                    Toast.makeText(
                        requireContext(),
                        metResp.error ?: "Failed to mark client met",
                        Toast.LENGTH_LONG,
                    ).show()
                    return@launch
                }
                val outcomeResp = setConfirmedCpOutcome(
                    com.manjugroups.m_connect.network.SetOutcomeRequest(
                        id = cpId,
                        outcome = "not_collected",
                        notes = summary,
                        // The backend spawns the next collection CP for this slot.
                        followUpDate = followUpDate,
                        followUpTime = followUpTime,
                    ),
                )
                if (!outcomeResp.success) {
                    swipeArrived?.reset(newLabel = arrivalSwipeLabel)
                    Toast.makeText(
                        requireContext(),
                        outcomeResp.error ?: "Failed to close visit",
                        Toast.LENGTH_LONG,
                    ).show()
                    return@launch
                }
                pendingCpRevisit = outcomeResp.revisit
                cpClientMet = true
                cpOutcome = "not_collected"
                cpOutcomeNotes = notes
                cpFollowUpDate = followUpDate
                cpFollowUpTime = followUpTime
                cpVisitDecisionCaptured = true
                Toast.makeText(
                    requireContext(),
                    "Visit closed — nothing collected",
                    Toast.LENGTH_SHORT,
                ).show()
                finalizeCompleteVisit()
            } catch (e: Exception) {
                swipeArrived?.reset(newLabel = arrivalSwipeLabel)
                Toast.makeText(
                    requireContext(),
                    httpErrorMessage(e) ?: e.message ?: "Network error",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    private fun buildCollectionSummary(
        bookingRef: String,
        amount: Double,
        modeLabel: String,
        reference: String,
        refNo: String?,
        notes: String,
    ): String {
        val amountStr = "₹" + "%,.0f".format(amount)
        val parts = mutableListOf<String>()
        parts += "$amountStr collected"
        if (modeLabel.isNotBlank()) parts += "via $modeLabel"
        if (bookingRef.isNotBlank()) parts += "for $bookingRef"
        if (reference.isNotBlank()) parts += "ref $reference"
        if (!refNo.isNullOrBlank()) parts += "($refNo)"
        val base = parts.joinToString(" · ")
        return if (notes.isNotBlank()) "$base — $notes" else base
    }

    /** Yes-path completion for Gift Distribution CPs.
     *
     *  Flow after the OTP-only refactor: we DON'T auto-finalise here.
     *  Instead we launch the camera so the staff can capture proof of
     *  the gift handover — the photo is of the actual gift being given
     *  to the (now OTP-verified) client. The camera result handler at
     *  the top of the file routes the captured file into
     *  [uploadGiftDistributionPhotoThenComplete], which uploads it,
     *  attaches the storage id to the visit, stamps the outcome, and
     *  finalises.
     *
     *  If the user cancels the camera, the visit stays in the
     *  arrival-verified state and the "Confirm Gift Distribution"
     *  button on the trip nav reopens this same flow so they can
     *  retry. */
    private fun completeGiftDistributionMet() {
        if (cpVisitId == null) {
            finalizeCompleteVisit()
            return
        }
        if (ContextCompat.checkSelfPermission(
                requireContext(),
                Manifest.permission.CAMERA,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            isGiftDistributionPostOtpPhotoCapture = true
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            return
        }
        isGiftDistributionPostOtpPhotoCapture = true
        swipeArrived?.lockAsBusy("Opening camera…")
        launchArrivalCamera()
    }

    /** Camera-result handler for the post-OTP gift handover photo.
     *  Uploads the photo to convex storage, attaches the storage id
     *  to the field-visit row (via finalizeCompleteVisit's existing
     *  pendingArrivalStorageId plumbing), then closes the CP visit
     *  with outcome="gift_distributed". */
    private fun uploadGiftDistributionPhotoThenComplete(photoFile: java.io.File) {
        val cpId = cpVisitId ?: run {
            isGiftDistributionPostOtpPhotoCapture = false
            pendingGiftOtherRemarks = null
            finalizeCompleteVisit()
            return
        }
        val otherRemarks = pendingGiftOtherRemarks
        if (otherRemarks != null) {
            // "Others" on a Gift Distribution CP: the photo is the proof the
            // server needs; the close itself is the normal Others close.
            uploadProofPhotoWithRetry(
                photoFile = photoFile,
                onGiveUp = {
                    isGiftDistributionPostOtpPhotoCapture = false
                    pendingGiftOtherRemarks = null
                    swipeArrived?.reset(newLabel = arrivalSwipeLabel)
                },
            ) { storageId ->
                isGiftDistributionPostOtpPhotoCapture = false
                pendingGiftOtherRemarks = null
                pendingArrivalStorageId = storageId
                discardUploadedArrivalPhoto(photoFile)
                completeOtherCpVisit(otherRemarks)
            }
            return
        }
        uploadProofPhotoWithRetry(
            photoFile = photoFile,
            onGiveUp = {
                isGiftDistributionPostOtpPhotoCapture = false
                swipeArrived?.reset(newLabel = arrivalSwipeLabel)
            },
        ) { storageId ->
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                pendingArrivalStorageId = storageId
                discardUploadedArrivalPhoto(photoFile)

                swipeArrived?.lockAsBusy("Completing visit…")
                val metResp = geoApi.markClientMet(
                    session.bearerToken,
                    com.manjugroups.m_connect.network.MarkClientMetRequest(
                        id = cpId,
                        clientMet = true,
                        clientNoShowReason = null,
                    ),
                )
                if (!metResp.success) {
                    isGiftDistributionPostOtpPhotoCapture = false
                    swipeArrived?.reset(newLabel = arrivalSwipeLabel)
                    Toast.makeText(
                        requireContext(),
                        metResp.error ?: "Failed to mark client met",
                        Toast.LENGTH_LONG,
                    ).show()
                    return@launch
                }
                val outcomeResp = setConfirmedCpOutcome(
                    com.manjugroups.m_connect.network.SetOutcomeRequest(
                        id = cpId,
                        outcome = "gift_distributed",
                        notes = "Gift distributed — handover photo attached",
                        // Hand the just-uploaded handover photo to setOutcome so the
                        // backend attaches it before its arrival-photo proof check;
                        // otherwise this completes with a 500 (photo not linked yet).
                        arrivalPhotoStorageId = pendingArrivalStorageId,
                    ),
                )
                if (!outcomeResp.success) {
                    isGiftDistributionPostOtpPhotoCapture = false
                    swipeArrived?.reset(newLabel = arrivalSwipeLabel)
                    Toast.makeText(
                        requireContext(),
                        outcomeResp.error ?: "Failed to set outcome",
                        Toast.LENGTH_LONG,
                    ).show()
                    return@launch
                }
                pendingCpRevisit = outcomeResp.revisit
                cpClientMet = true
                cpOutcome = "gift_distributed"
                cpOutcomeNotes = "Gift distributed — handover photo attached"
                cpVisitDecisionCaptured = true
                isGiftDistributionPostOtpPhotoCapture = false
                finalizeCompleteVisit()
            } catch (e: Exception) {
                isGiftDistributionPostOtpPhotoCapture = false
                swipeArrived?.reset(newLabel = arrivalSwipeLabel)
                // Show the backend's real {error:"..."} instead of a bare "HTTP 500".
                val msg = httpErrorMessage(e) ?: e.message ?: "Network error"
                toastSafe(msg, Toast.LENGTH_LONG)
            }
        }
        }
    }

    /** Pull the backend {error:"..."} out of a Retrofit 5xx body (else null). */
    private fun httpErrorMessage(e: Throwable): String? {
        val httpEx = e as? retrofit2.HttpException ?: return null
        val raw = runCatching { httpEx.response()?.errorBody()?.string() }
            .getOrNull() ?: return null
        return runCatching {
            val obj = com.google.gson.JsonParser.parseString(raw).asJsonObject
            (obj.get("error")?.asString ?: obj.get("message")?.asString)
                ?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private fun renderArrivalPhase(alreadyArrived: Boolean) {
        if (alreadyArrived) arrivalConfirmedForProgress = true

        if (session.isDriverMode) {
            if (alreadyArrived) {
                // A reopened screen has to recover the return-pickup state,
                // otherwise the driver would be asked to mark it twice.
                if (!pickedFromSiteConfirmed) {
                    pickedFromSiteConfirmed = visitId
                        ?.let { session.getDriverTrip(it)?.status }
                        ?.equals("picked_from_site", ignoreCase = true) == true
                }
                swipeArrived?.visibility = View.GONE
                btnCompleteCpDetails?.visibility = View.VISIBLE
                if (pickedFromSiteConfirmed) {
                    btnCompleteCpDetails?.text = "End Trip"
                    btnCompleteCpDetails?.setOnClickListener {
                        DriverEndTripBottomSheet.newInstance(visitId!!)
                            .showOnce(parentFragmentManager, "driver_end_trip")
                    }
                } else {
                    btnCompleteCpDetails?.text = "Picked from Site"
                    btnCompleteCpDetails?.setOnClickListener { markDriverPickedFromSite() }
                }
            } else {
                btnCompleteCpDetails?.visibility = View.GONE
                swipeArrived?.visibility = View.VISIBLE
                swipeArrived?.reset(newLabel = "Swipe if Onsite Reached")
            }
            return
        }

        // MMS-279: the CP meeting is still recording (screen reopened or a
        // poll re-rendered) → keep "Complete Trip".
        if (!alreadyArrived && meetingRecordingActive()) {
            renderMeetingRecordingPhase()
            return
        }

        if (renderJointWorkflowActions(alreadyArrived)) return

        // Use cpVisitId presence as the gate for showing the outcome-sheet CTA.
        // Stale Home cache, older Home merge code, or a missing
        // tripType arg on legacy rows would otherwise drop the user
        // back onto the swipe path with no way out ("deadlock"). If
        // we have a CP visit id, we have everything needed to open the
        // outcome sheet — tripType is just an annotation.
        //
        // We also intentionally IGNORE cpVisitDecisionCaptured here.
        // The flag can be set from an ARG_CP_OUTCOME that originated
        // in a *prior* aborted attempt (e.g. user opened the sheet,
        // tapped a tab, dismissed without completing); the visit's
        // real terminal state has to come from the server (the
        // reconcile path will hide both buttons on "completed"). In
        // any non-terminal "arrived" state we always want the
        // outcome-sheet CTA visible, since that's the only way to
        // actually finish the trip.
        val hasCpRow = !cpVisitId.isNullOrBlank()
        if (alreadyArrived && hasCpRow && serverOutcomePendingFinalClose) {
            arrivalInProgress = false
            applyStatusPill("Reaching")
            swipeArrived?.visibility = View.GONE
            btnCompleteCpDetails?.visibility = View.VISIBLE
            btnCompleteCpDetails?.text = "Finish saved visit"
            btnCompleteCpDetails?.setOnClickListener { finalizeCompleteVisit() }
            return
        }
        val shouldFillCpDetails = alreadyArrived && hasCpRow

        android.util.Log.d(
            "TripNav",
            "renderArrivalPhase alreadyArrived=$alreadyArrived hasCpRow=$hasCpRow " +
                "tripType=$tripType cpVisitId=$cpVisitId " +
                "cpVisitDecisionCaptured=$cpVisitDecisionCaptured " +
                "-> showCpButton=$shouldFillCpDetails",
        )

        if (shouldFillCpDetails) {
            arrivalInProgress = false
            applyStatusPill("Reaching")
            swipeArrived?.visibility = View.GONE
            btnCompleteCpDetails?.visibility = View.VISIBLE
            btnCompleteCpDetails?.setOnClickListener { onCompleteCpDetailsClicked() }
            // Per-cpType button label — the user has different flows
            // for each branch (Payment Entry for collection, remarks
            // popup for old client, no form for gift distribution),
            // so the button name + click handler should match. Without
            // this, every CP showed "Complete CP details" and tapping
            // it opened the default booking-outcome sheet — wrong for
            // the three special types.
            btnCompleteCpDetails?.text = when {
                cpIsSvFixed -> "Complete SV details"
                isCollectionCp -> "Complete Collection"
                isOldClient -> "Add Visit Remarks"
                isGiftDistribution -> "Confirm Gift Distribution"
                else -> "Complete CP details"
            }
            return
        }

        btnCompleteCpDetails?.visibility = View.GONE
        swipeArrived?.visibility = View.VISIBLE
        swipeArrived?.reset(newLabel = arrivalSwipeLabel)

        // Non-CP arrival with decision captured (plain field visit where
        // OTP verify is the only decision needed) — finalize the trip
        // without further user action. CP visits never reach this branch
        // because shouldFillCpDetails captures every arrived CP above.
        if (alreadyArrived && isCpVisit() && cpVisitDecisionCaptured) {
            finalizeCompleteVisit()
        }
    }

    /** Dispatcher for the "Complete CP details" button. Routes each
     *  cpType to its dedicated flow instead of the default booking
     *  outcome sheet — without this branching, closing the Payment
     *  Entry sheet (or any of the special-type sheets) and tapping
     *  the CTA again opens the wrong form.
     *
     *  Debounced via `isOpeningOutcomeSheet`: bottom-sheet show() is
     *  async on Android, so a confused user can tap the button twice
     *  before the first sheet visibly renders and stack two copies.
     *  The flag short-circuits subsequent taps; it auto-resets after
     *  outcomeSheetGuardResetDelayMs so a silent open-failure doesn't
     *  permanently brick the button. */
    private fun onCompleteCpDetailsClicked() {
        if (heldForApproval) return
        val workflow = jointWorkflow
        if (isJointCpWorkflow() && workflow != null) {
            if (jointCpReviewerCanReview(workflow)) {
                showJointReviewChoice()
            } else if (jointCpOutcomeOwnerCanEnterOutcome(workflow)) {
                showCpCompletionSheet()
            } else {
                Toast.makeText(
                    requireContext(),
                    jointWaitingMessage(workflow),
                    Toast.LENGTH_LONG,
                ).show()
            }
            return
        }
        // Collection owns its own two-stage dialog guard. Route it before the
        // generic sheet guard so repeated taps cannot stack decision dialogs.
        if (!cpIsSvFixed && isCollectionCp && cpVisitId != null) {
            promptCollectionDecision()
            return
        }
        if (isOpeningOutcomeSheet) return
        isOpeningOutcomeSheet = true
        btnCompleteCpDetails?.postDelayed(
            { isOpeningOutcomeSheet = false },
            outcomeSheetGuardResetDelayMs,
        )
        val cpId = cpVisitId
        when {
            cpId == null -> showCpCompletionSheet()
            // SV-fixed CPs still go through the outcome sheet (in
            // locked SV mode), so leave that path alone.
            cpIsSvFixed -> showCpCompletionSheet()
            isCollectionCp -> promptCollectionDecision()
            isOldClient -> promptOldClientOutcome()
            isGiftDistribution -> promptGiftDistributionOutcome()
            else -> showCpCompletionSheet()
        }
    }

    private fun showCpCompletionSheet() {
        val cpId = cpVisitId ?: return
        // Belt-and-braces guard — any caller that bypassed the
        // onCompleteCpDetailsClicked dispatcher (older code paths,
        // reconcile races, async result listeners) STILL routes to
        // the dedicated sheet for our three special CP types. The
        // booking-outcome sheet (Booking / SV / Postpone / Not
        // Interested) is wrong UI for these flows.
        if (!cpIsSvFixed) {
            when {
                isCollectionCp -> { promptCollectionDecision(); return }
                isOldClient -> { promptOldClientOutcome(); return }
                isGiftDistribution -> { promptGiftDistributionOutcome(); return }
            }
        }
        arrivalConfirmedForProgress = true
        applyStatusPill("Reaching")
        // Treat the row as SV-fix when EITHER signal fires:
        //   - cpIsSvFixed (set by the async reconcile when it completes)
        //   - visitCategory == "sv_cum_cp" (handed down synchronously
        //     from the caller — Home or CP list — which already
        //     classified this row via the same payload signals)
        // The visitCategory check fixes the visible flicker where users
        // tap Complete-Outcome before reconcile finishes, briefly see
        // the Booking tab body, then watch it snap to locked SV. With
        // the synchronous hint the very first paint is already locked.
        val visitCategory = arguments?.getString(ARG_VISIT_CATEGORY)
        val svFix = cpIsSvFixed || visitCategory == "sv_cum_cp"
        CompleteCpVisitBottomSheet
            .newInstance(
                cpVisitId = cpId,
                cpClientMet = cpClientMet,
                cpOutcome = cpOutcome,
                isSvFixedHint = svFix,
                cpType = cpType,
                cpClientPhone = clientMobile,
                jointCtaMode = when (jointWorkflow?.actorRole) {
                    "outcome_owner" -> "send_review"
                    "reviewer" -> "complete_review"
                    else -> null
                },
                jointOutcomeSummary = jointWorkflow?.outcomeSummary,
            )
            .showOnce(parentFragmentManager, "cp_visit_complete")
    }

    /**
     * Pure-SV outcome flow. Opens [CompleteCpVisitBottomSheet] in
     * SV-mode (Site Visit tab disabled, Booking / Postpone /
     * Not Interested all persisting to the
     * /api/marketing/siteVisits/setOutcome endpoint).
     * Triggered by the "Complete Outcome" CTA that replaces "Start
     * Trip" on pure-SV trip detail screens.
     */
    private fun openSiteVisitOutcomeSheet() {
        val svId = arguments?.getString(ARG_VISIT_ID)
        if (svId.isNullOrBlank()) {
            com.manjugroups.m_connect.ui.common.AppToast.makeText(
                requireContext(),
                "Site visit id is missing",
                com.manjugroups.m_connect.ui.common.AppToast.LENGTH_SHORT,
            ).show()
            return
        }
        CompleteCpVisitBottomSheet
            .forSiteVisit(svId)
            .showOnce(parentFragmentManager, "sv_outcome")
    }

    // KOS-52: After the user confirms "Yes, I saw the client" we still need
    // to capture the arrival photo and validate the visit against the client
    // OTP before showing the outcome form. Reuse the non-CP arrival pipeline:
    // requestArrivalOtp → camera → upload → OTP sheet → onArrivalOtpVerified
    // (which already routes CP visits to the outcome bottom sheet).
    /**
     * Tells the server the moment the staff says they met the client, so the
     * web CP flow shows "Did you see the client?: YES" before the OTP. Best
     * effort and non-blocking: the outcome save records it again, and a failure
     * here never stops the photo + OTP flow.
     *
     * Single-staff CPs only. For a Joint CP the same call also starts that
     * person's leg and saves an outcome draft, which must stay with the
     * existing Joint CP workflow.
     */
    private fun recordClientMetEarly() {
        if (isJointCpWorkflow()) return
        val cpId = cpVisitId?.takeIf { it.isNotBlank() } ?: return
        val token = session.bearerToken
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching {
                geoApi.markClientMet(
                    token,
                    com.manjugroups.m_connect.network.MarkClientMetRequest(id = cpId, clientMet = true),
                )
            }.onFailure {
                android.util.Log.d("TripNav", "Early client-met update failed", it)
            }
        }
    }

    /** Visit whose CP meeting was already recorded in this run (record → photo → OTP). */
    private var meetingRecordedForVisit: String? = null

    private fun startCpYesPath() {
        cpNoPathPhotoCapture = false
        // MMS-278: client-meeting CPs record the meeting first, then the
        // arrival photo and the client's OTP (Yes → record → end → photo → OTP).
        val id = visitId
        if (id != null && recordsMeetingOnTrip() && meetingRecordedForVisit != id) {
            startMeetingRecording(id)
            return
        }
        if (ContextCompat.checkSelfPermission(
                requireContext(),
                Manifest.permission.CAMERA
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            return
        }
        requestArrivalOtpThenOpenCamera()
    }

    // ── MMS-279: background meeting recording on the trip ────────────────
    // "Client Place Reached" → Yes (met the client) → recording starts by
    // itself and runs in the background, with no recording line on screen →
    // "Complete Trip" stops it (upload goes to WorkManager) → arrival photo →
    // OTP → outcome with the AI suggestion.

    /**
     * Every CP type records the meeting once the staff confirms they met the
     * client; it shows with its transcript on the web CP detail. The Joint CP
     * reviewer doesn't meet the client, so only the outcome owner records.
     * (The old "Record the meeting" fallback sheet and the AI outcome hint stay
     * on the client-meeting types: MeetingAudioBottomSheet.cpTypeNeedsMeetingAudio.)
     */
    private fun recordsMeetingOnTrip(): Boolean =
        isCpVisit() && !isPureSiteVisit &&
            !(isJointCpWorkflow() && jointWorkflow?.actorRole == "reviewer")

    /** Swipe label before arrival: "Client Place Reached" when Complete Trip comes after the meeting. */
    private val arrivalSwipeLabel: String
        get() = if (recordsMeetingOnTrip()) "Swipe to Client Place Reached" else "Swipe to Complete Trip"

    private fun meetingRecordingActive(): Boolean {
        val id = visitId ?: return false
        return recordsMeetingOnTrip() && MeetingAudioRecorder.isRecording(MeetingAudioRecorder.cpKey(id))
    }

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val id = visitId ?: return@registerForActivityResult
        if (granted) {
            startMeetingRecording(id)
        } else {
            toastSafe("Microphone not allowed. Continuing without the meeting recording.", Toast.LENGTH_LONG)
            continueWithoutMeetingRecording(id)
        }
    }

    private fun startMeetingRecording(id: String) {
        val ctx = context ?: return
        if (!MeetingAudioRecorder.hasMicPermission(ctx)) {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        val started = MeetingAudioRecorder.start(
            ctx.applicationContext,
            MeetingAudioRecorder.cpKey(id),
            "Recording the client meeting",
        )
        if (!started) {
            MaterialAlertDialogBuilder(ctx)
                .setTitle("Recording didn't start")
                .setMessage("The microphone may be busy (is a call on?).")
                .setCancelable(false)
                .setPositiveButton("Try again") { _, _ -> startMeetingRecording(id) }
                .setNegativeButton("Continue without recording") { _, _ -> continueWithoutMeetingRecording(id) }
                .show()
            return
        }
        renderMeetingRecordingPhase()
    }

    private fun continueWithoutMeetingRecording(id: String) {
        meetingRecordedForVisit = id
        startCpYesPath()
    }

    /** Trip screen while the meeting records: timer line + "Complete Trip". */
    /** Recording runs in the background; only "Complete Trip" shows (it stops it). */
    private fun renderMeetingRecordingPhase() {
        arrivalInProgress = true
        swipeArrived?.visibility = View.GONE
        btnCompleteCpDetails?.visibility = View.VISIBLE
        btnCompleteCpDetails?.isEnabled = true
        btnCompleteCpDetails?.text = "Complete Trip"
        btnCompleteCpDetails?.setOnClickListener { onCompleteMeetingTripClicked() }
    }

    /** Stops the recording, hands the upload to WorkManager, then photo → OTP. */
    private fun onCompleteMeetingTripClicked() {
        val id = visitId ?: return
        val app = context?.applicationContext ?: return
        val recording = MeetingAudioRecorder.stop(app, MeetingAudioRecorder.cpKey(id))
        if (recording != null) {
            MeetingAudioUploadWorker.enqueue(app, MeetingAudioUploadWorker.KIND_CP, id, recording)
        } else {
            toastSafe("The meeting recording could not be saved.", Toast.LENGTH_LONG)
        }
        meetingRecordedForVisit = id
        btnCompleteCpDetails?.visibility = View.GONE
        swipeArrived?.visibility = View.VISIBLE
        swipeArrived?.lockAsBusy("Arrival photo")
        startCpYesPath()
    }

    // KOS-52: "No, didn't see client" path — capture a photo for proof, upload
    // it, then mark the visit as not-met with the existing API. No OTP and no
    // outcome form for this branch.
    private fun startCpNoPath() {
        isGiftDistributionPostOtpPhotoCapture = false
        cpNoPathPhotoCapture = true
        if (ContextCompat.checkSelfPermission(
                requireContext(),
                Manifest.permission.CAMERA
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            return
        }
        arrivalInProgress = true
        launchArrivalCamera()
    }

    private fun showClientNotMetProofReview(photoFile: File) {
        swipeArrived?.lockAsBusy("Review captured photo")
        CpClientNotMetProofBottomSheet
            .newInstance(photoFile.absolutePath)
            .showOnce(parentFragmentManager, "cp_client_not_met_proof")
    }

    private fun resetClientNotMetCapture(message: String? = null) {
        arrivalInProgress = false
        cpNoPathPhotoCapture = false
        swipeArrived?.reset(newLabel = arrivalSwipeLabel)
        message?.let {
            toastSafe(it, Toast.LENGTH_LONG)
        }
    }

    private fun uploadArrivalPhotoThenCompleteWithoutClient(
        photoFile: File,
        optionalRemark: String?,
    ) {
        uploadProofPhotoWithRetry(
            photoFile = photoFile,
            onGiveUp = {
                arrivalInProgress = false
                cpNoPathPhotoCapture = false
                swipeArrived?.reset(newLabel = arrivalSwipeLabel)
            },
        ) { storageId ->
            pendingArrivalStorageId = storageId
            discardUploadedArrivalPhoto(photoFile)
            completeCpVisitWithoutClient(optionalRemark)
        }
    }

    private fun completeCpVisitWithoutClient(optionalRemark: String?) {
        val cpId = cpVisitId ?: run {
            arrivalInProgress = false
            swipeArrived?.reset(newLabel = arrivalSwipeLabel)
            return
        }
        swipeArrived?.lockAsBusy("Completing visit...")
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                // Gift Distribution + Old Client both close with their
                // own terminal outcome on the No path so dashboards can
                // separate "didn't deliver gift" / "didn't find old
                // client" from the generic "Client not seen — needs HR
                // review" bucket that everything else falls into. Photo
                // is the sole proof for either flow — no OTP.
                val noShowReason = when {
                    isGiftDistribution -> "Gift distribution — client not present"
                    isOldClient -> "Old client visit — client not present"
                    isCollectionCp -> "Collection visit — client not present"
                    else -> "Client not seen"
                }
                val terminalOutcome = when {
                    isGiftDistribution -> "gift_distributed"
                    isOldClient -> "old_client_visited"
                    isCollectionCp -> "not_collected"
                    else -> "other"
                }
                val completionNotes = optionalRemark
                    ?.trim()
                    ?.takeIf { it.isNotBlank() }
                    ?.let { "$noShowReason. Staff remark: $it" }
                    ?: noShowReason

                val metResp = geoApi.markClientMet(
                    session.bearerToken,
                    com.manjugroups.m_connect.network.MarkClientMetRequest(
                        id = cpId,
                        clientMet = false,
                        clientNoShowReason = noShowReason,
                    )
                )
                if (!metResp.success) {
                    arrivalInProgress = false
                    cpNoPathPhotoCapture = false
                    swipeArrived?.reset(newLabel = arrivalSwipeLabel)
                    toastSafe(metResp.error ?: "Failed to record client status", Toast.LENGTH_LONG)
                    return@launch
                }
                val outcomeResp = setConfirmedCpOutcome(
                    com.manjugroups.m_connect.network.SetOutcomeRequest(
                        id = cpId,
                        outcome = terminalOutcome,
                        notes = completionNotes,
                        // Not-met completions have NO arrival OTP (the client
                        // wasn't there) — the proof photo is the sole evidence.
                        // Pass it so the backend attaches it to the field visit
                        // before the completion-proof check (which, for a
                        // client-not-met visit, requires only the photo).
                        arrivalPhotoStorageId = pendingArrivalStorageId,
                    )
                )
                if (!outcomeResp.success) {
                    arrivalInProgress = false
                    cpNoPathPhotoCapture = false
                    swipeArrived?.reset(newLabel = arrivalSwipeLabel)
                    toastSafe(outcomeResp.error ?: "Failed to set outcome", Toast.LENGTH_LONG)
                    return@launch
                }
                pendingCpRevisit = outcomeResp.revisit
                cpClientMet = false
                cpOutcome = terminalOutcome
                cpOutcomeNotes = completionNotes
                cpVisitDecisionCaptured = true
                cpNoPathPhotoCapture = false
                if (isJointCpWorkflow()) {
                    arrivalInProgress = false
                    submitJointCpForReview()
                    return@launch
                }
                showClientNotSeenCompletion = true
                finalizeCompleteVisit()
            } catch (e: Exception) {
                // Leaving the screen is not a failure: never show it as one.
                if (e is kotlinx.coroutines.CancellationException) throw e
                arrivalInProgress = false
                cpNoPathPhotoCapture = false
                swipeArrived?.reset(newLabel = arrivalSwipeLabel)
                Toast.makeText(
                    requireContext(),
                    serverErrorMessage(e) ?: e.message ?: "Network error",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    /**
     * Pull the server's `error`/`message` out of a non-2xx response body so the
     * user sees the real reason (e.g. "A photo proof of the visit must be
     * uploaded…") instead of a bare "HTTP 500". Returns null for non-HTTP
     * errors, so callers fall back to e.message.
     */
    /** Opens the phone dialer pre-filled with the client's number (ACTION_DIAL,
     *  so no CALL_PHONE permission is needed and the staff confirms the call). */
    private fun dialPhone(phone: String) {
        val intent = android.content.Intent(
            android.content.Intent.ACTION_DIAL,
            android.net.Uri.parse("tel:$phone"),
        )
        runCatching { startActivity(intent) }.onFailure {
            toastSafe("No dialer app available")
        }
    }

    private fun serverErrorMessage(e: Throwable): String? {
        val httpEx = e as? retrofit2.HttpException ?: return null
        val raw = runCatching { httpEx.response()?.errorBody()?.string() }.getOrNull()
            ?: return null
        return runCatching {
            val obj = com.google.gson.JsonParser.parseString(raw).asJsonObject
            (obj.get("error")?.asString ?: obj.get("message")?.asString)
                ?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private fun jointCpResponseErrorMessage(
        response: JointCpWorkflowResponse,
        fallback: String,
    ): String = jointCpApiErrorMessage(
        code = response.code,
        raw = response.error,
        requiredRadiusMeters = response.requiredRadiusMeters ?: response.workflow?.requiredRadiusMeters,
        maximumAccuracyMeters = response.maximumAccuracyMeters,
        maximumLocationAgeMs = response.maximumLocationAgeMs,
        fallback = fallback,
    )

    private fun jointCpThrowableMessage(error: Throwable, fallback: String): String {
        val response = (error as? retrofit2.HttpException)
            ?.response()
            ?.errorBody()
            ?.let { body ->
                runCatching {
                    com.google.gson.Gson().fromJson(
                        body.string(),
                        JointCpWorkflowResponse::class.java,
                    )
                }.getOrNull()
            }
        return response?.let { jointCpResponseErrorMessage(it, fallback) }
            ?: jointCpUserMessage(error.message, fallback)
    }

    private fun finalizeCompleteVisit() {
        val id = visitId ?: return
        if (heldForApproval) return
        if (isCpBackedTrip(cpVisitId) && !cpVisitDecisionCaptured) {
            onCompleteCpDetailsClicked()
            return
        }
        val hasPersistedCpOutcome = isCpBackedTrip(cpVisitId) && !cpOutcome.isNullOrBlank()
        if (hasPersistedCpOutcome) serverOutcomePendingFinalClose = true
        // The trip is being finished — drop the local "started" bridge so a
        // future re-open reflects the real (completed) state, not enroute.
        clearVisitLocallyStarted()
        val storageId = pendingArrivalStorageId
        swipeArrived?.lockAsBusy("Completing visit…")
        val svOutcomeCompletion = isPureSiteVisit && completingSvOutcome
        if (svOutcomeCompletion) svSavingOverlay?.visibility = View.VISIBLE
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val loc = if (verifiedArrivalLat != null && verifiedArrivalLng != null) {
                    null
                } else {
                    fetchCurrentLocation()
                }
                // Photo + OTP are tracked in dedicated columns
                // (arrivalPhotoStorageId, arrivalVerifiedAt). `remarks` stays
                // human-readable so it can carry future free-text notes
                // without us having to parse it again.
                // Once sent, the completion must finish even if this screen is torn
                // down (activity recreate, back). Cancelling it mid-flight left the
                // server possibly done while the staff member was told "Failed to
                // complete: Job was cancelled" and invited to submit again.
                val completion = withContext(kotlinx.coroutines.NonCancellable) {
                    geoApi.completeVisit(
                    session.bearerToken,
                    CompleteVisitRequest(
                        visitId = id,
                        lat = verifiedArrivalLat ?: loc?.latitude,
                        lng = verifiedArrivalLng ?: loc?.longitude,
                        remarks = "Arrival verified",
                        arrivalPhotoStorageId = storageId,
                        clientMet = cpClientMet.takeIf { !cpVisitId.isNullOrBlank() },
                        outcome = cpOutcome?.takeIf { !cpVisitId.isNullOrBlank() },
                        cpOutcomeNotes = cpOutcomeNotes?.takeIf { !cpVisitId.isNullOrBlank() },
                        postponeReasons = cpPostponeReasons?.takeIf { !cpVisitId.isNullOrBlank() },
                        followUpDate = cpFollowUpDate?.takeIf { !cpVisitId.isNullOrBlank() },
                        followUpTime = cpFollowUpTime?.takeIf { !cpVisitId.isNullOrBlank() },
                    ),
                    )
                }
                // Screen gone while the request ran: the result is on the server and
                // the trip list reloads it; there is no view left to update.
                ensureActive()
                check(completion.success) {
                    completion.error ?: "Visit completion was rejected"
                }
                serverOutcomePendingFinalClose = false
                cpVisitDecisionCaptured = true
                val isCpBackedVisit = !cpVisitId.isNullOrBlank()
                val cpStatus = resolvedCpCompletionStatus(
                    effectiveStatus = completion.effectiveStatus,
                    status = completion.status,
                    visitEffectiveStatus = completion.visit?.effectiveStatus,
                    visitStatus = completion.visit?.status,
                )?.lowercase(Locale.US)?.replace('-', '_')
                heldForApproval = cpStatus == "pending_gm_approval"
                if (isCpBackedVisit && !cpOutcome.isNullOrBlank()) {
                    // Older/current backends confirm the field-visit mutation with
                    // { success:true, fieldVisitId } and omit `status`. The CP
                    // outcome was already committed immediately before this call,
                    // so a missing status must not turn a successful completion
                    // into an error or invite the staff to submit it twice.
                    check(isCompatibleCpCompletionStatus(cpStatus)) {
                        "The trip was saved, but the CP outcome state was not confirmed. Refresh before retrying."
                    }
                }
                applyStatusPill(when {
                    cpStatus == "pending_gm_approval" -> "Pending Approval"
                    isCpBackedVisit && cpStatus == null -> "Saved"
                    else -> "Complete"
                })
                if (svOutcomeCompletion) {
                    completingSvOutcome = false
                    // The outcome and the visit are saved. The tracking sync
                    // only refreshes tracking state, so it finishes after this
                    // screen closes instead of holding the staff here, and
                    // Home / the Site Visits list reload this visit's card.
                    GeoTrackBootstrapSync.syncInBackground(requireContext(), api = geoApi)
                    VisitRefreshSignal.outcomeSaved(id)
                } else {
                    // Completion is already committed. A dashboard refresh failure
                    // must not tell staff the visit failed and tempt a duplicate.
                    runCatching {
                        GeoTrackBootstrapSync.sync(requireContext(), api = geoApi)
                    }.onFailure {
                        android.util.Log.w("TripNav", "Post-completion refresh failed", it)
                    }
                }
                val revisit = pendingCpRevisit
                // MMS-279: a CP outcome ends on an "Outcome Completed" sheet
                // naming the outcome; "Back to Home" leaves the trip.
                val outcomeLabel = if (isCpBackedVisit) {
                    cpOutcomeCompletedLabel(
                        cpOutcome,
                        svFixed = cpIsSvFixed || arguments?.getString(ARG_VISIT_CATEGORY) == "sv_cum_cp",
                    )
                } else {
                    null
                }
                if (cpStatus == "pending_gm_approval" && (revisit != null || outcomeLabel == null)) {
                    toastSafe("Outcome saved and waiting for GM approval")
                }
                if (revisit != null) {
                    showClientNotSeenCompletion = false
                    CpRevisitConfirmation.show(this@TripNavigationFragment, revisit) {
                        pendingCpRevisit = null
                        navigateUp()
                    }
                } else if (cpStatus == "pending_gm_approval" && showClientNotSeenCompletion) {
                    // Client not met on a Same Area SV's CP: the SV isn't
                    // cancelled; the GM confirms it or sends the CP back.
                    showClientNotSeenCompletion = false
                    CpTripCompletedBottomSheet.clientNotMetWaitingForGm()
                        .showOnce(parentFragmentManager, "cp_not_met_waiting_for_gm")
                } else if (cpStatus == "pending_gm_approval") {
                    showClientNotSeenCompletion = false
                    if (outcomeLabel != null) {
                        CpTripCompletedBottomSheet.outcomeCompleted(outcomeLabel, waitingForGmApproval = true)
                            .showOnce(parentFragmentManager, "cp_outcome_completed")
                    } else {
                        navigateUp()
                    }
                } else if (showClientNotSeenCompletion) {
                    showClientNotSeenCompletion = false
                    CpTripCompletedBottomSheet().showOnce(parentFragmentManager, "cp_trip_completed")
                } else if (
                    outcomeLabel != null && cpStatus != null && completion.alreadyCompleted != true
                ) {
                    CpTripCompletedBottomSheet.outcomeCompleted(outcomeLabel, waitingForGmApproval = false)
                        .showOnce(parentFragmentManager, "cp_outcome_completed")
                } else {
                    val message = if (cpStatus == "pending_gm_approval") {
                        "Outcome saved and waiting for GM approval"
                    } else if (isCpBackedVisit && cpStatus == null) {
                        "Outcome saved. Refresh the visit to confirm approval status."
                    } else if (completion.alreadyCompleted == true) {
                        "Visit was already completed"
                    } else {
                        "Visit completed"
                    }
                    toastSafe(message)
                    navigateUp()
                }
            } catch (e: Exception) {
                // Leaving the screen is not a failure: never show it as one.
                if (e is kotlinx.coroutines.CancellationException) throw e
                svSavingOverlay?.visibility = View.GONE
                arrivalInProgress = false
                if (hasPersistedCpOutcome) {
                    arrivalConfirmedForProgress = true
                    renderArrivalPhase(alreadyArrived = true)
                } else {
                    swipeArrived?.reset(newLabel = arrivalSwipeLabel)
                }
                Toast.makeText(
                    requireContext(),
                    "Failed to complete: ${serverErrorMessage(e) ?: e.message}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun createArrivalPhotoFile(): File? {
        return try {
            val dir = File(requireContext().cacheDir, "arrival_photos")
            if (!dir.exists()) dir.mkdirs()
            File.createTempFile("arrival_", ".jpg", dir)
        } catch (_: Exception) {
            null
        }
    }

    private fun discardUploadedArrivalPhoto(file: File) {
        runCatching { file.delete() }
        if (pendingArrivalPhoto?.absolutePath == file.absolutePath) {
            pendingArrivalPhoto = null
            pendingArrivalPhotoUri = null
        }
    }

    private var pendingArrivalStorageId: String? = null

    private fun hasLocationPermission(): Boolean {
        val ctx = requireContext()
        return ContextCompat.checkSelfPermission(
            ctx, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(
                ctx, Manifest.permission.ACCESS_COARSE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
    }

    private fun haversineMeters(a: LatLng, b: LatLng): Double {
        val r = 6_371_000.0
        val dLat = Math.toRadians(b.latitude - a.latitude)
        val dLng = Math.toRadians(b.longitude - a.longitude)
        val sa = sin(dLat / 2).let { it * it } +
            cos(Math.toRadians(a.latitude)) *
            cos(Math.toRadians(b.latitude)) *
            sin(dLng / 2).let { it * it }
        val c = 2 * atan2(sqrt(sa), sqrt(1 - sa))
        return r * c
    }

    private fun formatDistance(meters: Double): String =
        if (meters >= 1000) String.format(Locale.getDefault(), "%.1f km", meters / 1000.0)
        else "${meters.roundToInt()} m"

    private fun isCpVisit(): Boolean = isCpBackedTrip(cpVisitId)

    companion object {
        private const val REACHING_RADIUS_METERS = 500
        // Client geofence used for the out-of-range completion warning. Matches
        // the backend default (CP_GEOFENCE_DEFAULT_RADIUS_M) so the warning
        // fires for the same completions the server holds for GM approval.
        private const val GEOFENCE_APPROVAL_RADIUS_METERS = 300.0
        private const val JOINT_WORKFLOW_POLL_MS = 5_000L
        // CP staff tracks refresh: once a minute, only while someone on the
        // CP is still moving (see startStaffTracksPolling).
        private const val STAFF_TRACKS_POLL_MS = 60_000L
        private const val STATE_ARRIVAL_PHOTO_PATH = "state_arrival_photo_path"
        private const val STATE_ARRIVAL_PHOTO_URI = "state_arrival_photo_uri"
        private const val STATE_ARRIVAL_LAT = "state_arrival_lat"
        private const val STATE_ARRIVAL_LNG = "state_arrival_lng"
        private const val STATE_ARRIVAL_PHONE_MASKED = "state_arrival_phone_masked"
        private const val STATE_ARRIVAL_STORAGE_ID = "state_arrival_storage_id"
        private const val STATE_MEETING_RECORDED = "state_meeting_recorded"
        private const val STATE_ARRIVAL_IN_PROGRESS = "state_arrival_in_progress"
        private const val STATE_CP_NO_PATH_CAPTURE = "state_cp_no_path_capture"
        private const val STATE_GIFT_POST_OTP_CAPTURE = "state_gift_post_otp_capture"
        private const val STATE_GIFT_OTHER_REMARKS = "state_gift_other_remarks"
        private const val ARG_VISIT_ID = "arg_visit_id"
        private const val ARG_PLACE_ID = "arg_place_id"
        private const val ARG_PLACE_NAME = "arg_place_name"
        private const val ARG_PLACE_ADDRESS = "arg_place_address"
        private const val ARG_DEST_LAT = "arg_dest_lat"
        private const val ARG_DEST_LNG = "arg_dest_lng"
        private const val ARG_STATUS = "arg_status"
        // KOS-37: CP-visit context. tripType=client_place gates the
        // Client-Met / Outcome flow on completion. cpClientMet / cpOutcome let
        // us skip the bottom sheet when those decisions are already recorded
        // (e.g. resuming a visit that was partially completed).
        private const val ARG_TRIP_TYPE = "arg_trip_type"
        private const val ARG_CP_VISIT_ID = "arg_cp_visit_id"
        private const val ARG_CP_CLIENT_MET = "arg_cp_client_met"
        private const val ARG_CP_OUTCOME = "arg_cp_outcome"
        // Visit category — feeds the Trip Details "Type" cell. Same
        // vocabulary the Home + CP Visits lists use:
        // "sv_cum_cp" / "direct_cp" / "site_visit" / null (places).
        private const val ARG_VISIT_CATEGORY = "arg_visit_category"
        // CP Type (sv_cum_cp / follow_up / booking_cp / collection_cp /
        // old_client / gift_distribution). Drives the post-arrival
        // branch: gift_distribution finalises straight from photo+OTP
        // without the booking-outcome sheet.
        private const val ARG_CP_TYPE = "arg_cp_type"
        // Mobile of the CP's client (= TodayVisit.leadPhone). Threaded
        // through so the Collection CP Yes path can look up confirmed
        // bookings via /api/postsales/cases/byMobile without going
        // back to a prior creation step.
        private const val ARG_CLIENT_MOBILE = "arg_client_mobile"
        private const val ARG_LMO_NAME = "arg_lmo_name"
        private const val ARG_FIELD_STAFF_NAME = "arg_field_staff_name"
        private const val ARG_INVOLVED_STAFF_IDS = "arg_involved_staff_ids"
        private const val ARG_DEADLINE = "arg_deadline"

        fun forVisit(
            visitId: String,
            placeName: String?,
            placeAddress: String?,
            destLat: Double?,
            destLng: Double?,
            status: String? = null,
            tripType: String? = null,
            clientPlaceVisitId: String? = null,
            cpClientMet: Boolean? = null,
            cpOutcome: String? = null,
            visitCategory: String? = null,
            cpType: String? = null,
            clientMobile: String? = null,
            lmoName: String? = null,
            /** Who the visit is assigned to — shown so a manager viewing
             *  someone else's trip can tell whose it is. */
            fieldStaffName: String? = null,
            deadline: String? = null,
            /** Staff ON this CP (assigned / both Joint CP participants), when
             *  the caller knows them. Lets the map tell straight away whether
             *  the viewer is one of them; the CP detail confirms it later. */
            involvedStaffIds: List<String>? = null,
        ): TripNavigationFragment = TripNavigationFragment().apply {
            arguments = Bundle().apply {
                putString(ARG_VISIT_ID, visitId)
                putString(ARG_PLACE_NAME, placeName)
                putString(ARG_PLACE_ADDRESS, placeAddress)
                if (destLat != null) putDouble(ARG_DEST_LAT, destLat)
                if (destLng != null) putDouble(ARG_DEST_LNG, destLng)
                if (status != null) putString(ARG_STATUS, status)
                if (tripType != null) putString(ARG_TRIP_TYPE, tripType)
                if (clientPlaceVisitId != null) putString(ARG_CP_VISIT_ID, clientPlaceVisitId)
                if (cpClientMet != null) putBoolean(ARG_CP_CLIENT_MET, cpClientMet)
                if (cpOutcome != null) putString(ARG_CP_OUTCOME, cpOutcome)
                if (visitCategory != null) putString(ARG_VISIT_CATEGORY, visitCategory)
                if (cpType != null) putString(ARG_CP_TYPE, cpType)
                if (clientMobile != null) putString(ARG_CLIENT_MOBILE, clientMobile)
                if (lmoName != null) putString(ARG_LMO_NAME, lmoName)
                if (fieldStaffName != null) putString(ARG_FIELD_STAFF_NAME, fieldStaffName)
                if (deadline != null) putString(ARG_DEADLINE, deadline)
                involvedStaffIds?.filter { it.isNotBlank() }?.distinct()?.takeIf { it.isNotEmpty() }?.let {
                    putStringArrayList(ARG_INVOLVED_STAFF_IDS, ArrayList(it))
                }
            }
        }

        fun forPlace(
            placeId: String,
            placeName: String?,
            placeAddress: String?,
            destLat: Double?,
            destLng: Double?
        ): TripNavigationFragment = TripNavigationFragment().apply {
            arguments = Bundle().apply {
                putString(ARG_PLACE_ID, placeId)
                putString(ARG_PLACE_NAME, placeName)
                putString(ARG_PLACE_ADDRESS, placeAddress)
                if (destLat != null) putDouble(ARG_DEST_LAT, destLat)
                if (destLng != null) putDouble(ARG_DEST_LNG, destLng)
            }
        }
    }
}
